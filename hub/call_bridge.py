"""P4-T2: the laptop as the phone's Bluetooth hands-free device — a free way to put PAA's voice into a real phone call.

The phone is paired with this laptop (Windows exposes it as "Hands-Free HF Audio (<phone>)": an 8 kHz input = what the
other side says, and an 8 kHz output = what goes into the call). When the phone places an AI call, the call audio
moves to the laptop; this module listens (Vosk speech-to-text, the same Indian-English model the app uses), lets
voice_agent.VoiceAgent decide what to say, and speaks it (Windows' built-in speech, no installs).

Nothing is recorded: audio lives only in memory for the current sentence. The transcript stays on the laptop until
the phone fetches the result.
"""
from __future__ import annotations

import io
import json
import os
import subprocess
import tempfile
import threading
import time
import uuid
import wave
from pathlib import Path

RATE = 8000                     # Bluetooth hands-free (CVSD) narrowband
FRAME = 160                     # 20 ms
MAX_CALL_S = 300                # hard stop
WAIT_AUDIO_S = 75               # dialling + ringing
SILENCE_END_S = 0.9             # end of their sentence
QUIET_HANGUP_S = 25             # nobody talks → end
ROOT = Path(__file__).resolve().parent.parent
MODELS = {"en": ROOT / "app/src/main/assets/model-en-in", "hi": ROOT / "app/src/main/assets/model-hi"}

CALLS: dict[str, dict] = {}     # id → {"state", "result", "started"}
_lock = threading.Lock()
_vosk_models: dict = {}


def devices(refresh: bool = False) -> tuple[int, int] | None:
    """(input, output) indices of the phone's hands-free audio, or None (Bluetooth off / phone not connected).
    refresh: re-read the device list (Windows re-creates the hands-free device when a call's audio starts)."""
    try:
        import sounddevice as sd
    except ImportError:
        return None
    if refresh:
        try:
            sd._terminate(); sd._initialize()
        except Exception:
            pass
    ins = outs = None
    for i, d in enumerate(sd.query_devices()):
        if "Hands-Free HF Audio" not in d["name"]:
            continue
        if d["max_input_channels"] and ins is None:
            ins = i
        if d["max_output_channels"] and outs is None:
            outs = i
    return (ins, outs) if ins is not None and outs is not None else None


def busy() -> bool:
    with _lock:
        return any(c["state"] in ("waiting", "talking") for c in CALLS.values())


# ── speech ──
def _model(lang: str):
    import vosk
    vosk.SetLogLevel(-1)
    if lang not in _vosk_models:
        _vosk_models[lang] = vosk.Model(str(MODELS[lang]))
    return _vosk_models[lang]


def transcribe(pcm: bytes, lang: str = "en") -> str:
    import vosk
    rec = vosk.KaldiRecognizer(_model(lang), RATE)
    rec.AcceptWaveform(pcm)
    return json.loads(rec.FinalResult()).get("text", "").strip()


_PS_TTS = r"""
Add-Type -AssemblyName System.Speech
$s = New-Object System.Speech.Synthesis.SpeechSynthesizer
$v = $s.GetInstalledVoices() | Where-Object { $_.VoiceInfo.Culture.Name -eq $env:PAA_TTS_CULTURE } | Select-Object -First 1
if ($v) { $s.SelectVoice($v.VoiceInfo.Name) }
$s.Rate = 0
$f = New-Object System.Speech.AudioFormat.SpeechAudioFormatInfo(8000, [System.Speech.AudioFormat.AudioBitsPerSample]::Sixteen, [System.Speech.AudioFormat.AudioChannel]::Mono)
$s.SetOutputToWaveFile($env:PAA_TTS_OUT, $f)
$s.Speak([IO.File]::ReadAllText($env:PAA_TTS_TEXT, [Text.Encoding]::UTF8))
$s.Dispose()
"""


def has_devanagari(text: str) -> bool:
    return any("ऀ" <= ch <= "ॿ" for ch in text)


_PS_WINRT = r"""
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Media.SpeechSynthesis.SpeechSynthesizer, Windows.Media.SpeechSynthesis, ContentType = WindowsRuntime]
$null = [Windows.Storage.Streams.DataReader, Windows.Storage.Streams, ContentType = WindowsRuntime]
$asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
function Await($op, $type) { $t = $asTask.MakeGenericMethod($type).Invoke($null, @($op)); $t.Wait(-1) | Out-Null; $t.Result }
$s = New-Object Windows.Media.SpeechSynthesis.SpeechSynthesizer
$v = [Windows.Media.SpeechSynthesis.SpeechSynthesizer]::AllVoices | Where-Object { $_.Language -eq $env:PAA_TTS_CULTURE } | Select-Object -First 1
if ($v) { $s.Voice = $v }
$text = [IO.File]::ReadAllText($env:PAA_TTS_TEXT, [Text.Encoding]::UTF8)
$stream = Await ($s.SynthesizeTextToStreamAsync($text)) ([Windows.Media.SpeechSynthesis.SpeechSynthesisStream])
$r = New-Object Windows.Storage.Streams.DataReader($stream.GetInputStreamAt(0))
$n = [uint32]$stream.Size
Await ($r.LoadAsync($n)) ([uint32]) | Out-Null
$bytes = New-Object byte[] $n
$r.ReadBytes($bytes)
[IO.File]::WriteAllBytes($env:PAA_TTS_OUT, $bytes)
"""


def _to_8k(pcm16k: bytes) -> bytes:
    import numpy as np
    a = np.frombuffer(pcm16k, dtype=np.int16).astype(np.int32)
    a = a[: len(a) // 2 * 2].reshape(-1, 2).mean(axis=1)   # 16 kHz → 8 kHz (average pairs = gentle low-pass)
    return a.astype(np.int16).tobytes()


def speak_pcm(text: str) -> bytes:
    """Text → 8 kHz 16-bit mono PCM with Windows' own voices: Windows' newer speech (has the Hindi voices) first,
    the older one as a fallback. hi-IN when the text is in Devanagari."""
    culture = "hi-IN" if has_devanagari(text) else "en-IN"
    with tempfile.TemporaryDirectory() as d:
        tf, wf, ps = os.path.join(d, "t.txt"), os.path.join(d, "o.wav"), os.path.join(d, "tts.ps1")
        Path(tf).write_text(text, encoding="utf-8")
        env = dict(os.environ, PAA_TTS_TEXT=tf, PAA_TTS_OUT=wf, PAA_TTS_CULTURE=culture)
        flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        Path(ps).write_text(_PS_WINRT, encoding="utf-8-sig")
        subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", ps],
                       env=env, timeout=60, capture_output=True, creationflags=flags)
        if os.path.exists(wf) and os.path.getsize(wf) > 1000:
            with wave.open(wf, "rb") as w:
                data, rate = w.readframes(w.getnframes()), w.getframerate()
            if rate == 16000:
                return _to_8k(data)
        subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-Command", _PS_TTS], env=env, timeout=60,
                       capture_output=True, creationflags=flags)
        with wave.open(wf, "rb") as w:
            return w.readframes(w.getnframes())


def rms(frame: bytes) -> float:
    import numpy as np
    a = np.frombuffer(frame, dtype=np.int16).astype(np.float32)
    return float(np.sqrt((a * a).mean())) if a.size else 0.0


# ── the call ──
class _Line:
    """Read/write on the hands-free devices. Windows exposes them through WDM-KS, which has no blocking API, so both
    directions run on PortAudio callbacks: input frames go to a queue, output plays from a buffer."""
    def __init__(self, ins: int, outs: int):
        import queue
        import sounddevice as sd
        self.q: "queue.Queue[bytes]" = queue.Queue(maxsize=500)
        self.out = bytearray()
        self.lock = threading.Lock()

        def on_in(data, frames, t, status):
            try:
                self.q.put_nowait(bytes(data))
            except queue.Full:
                pass

        def on_out(data, frames, t, status):
            n = len(data)
            with self.lock:
                chunk = bytes(self.out[:n]); del self.out[:n]
            data[:len(chunk)] = chunk
            if len(chunk) < n:
                data[len(chunk):] = b"\x00" * (n - len(chunk))

        self.i = sd.RawInputStream(device=ins, samplerate=RATE, channels=1, dtype="int16", blocksize=FRAME, callback=on_in)
        self.o = sd.RawOutputStream(device=outs, samplerate=RATE, channels=1, dtype="int16", blocksize=FRAME, callback=on_out)
        self.i.start(); self.o.start()

    def read(self) -> bytes:
        import queue
        try:
            return self.q.get(timeout=0.5)
        except queue.Empty:
            return b"\x00\x00" * FRAME      # no audio yet (call not connected): silence

    def play(self, pcm: bytes):
        with self.lock:
            self.out += pcm
        time.sleep(len(pcm) / (2 * RATE) + 0.1)
        # drop what came in while we spoke (our own echo), so it isn't heard as their reply
        while not self.q.empty():
            try:
                self.q.get_nowait()
            except Exception:
                break

    def close(self):
        for st in (self.i, self.o):
            try:
                st.stop(); st.close()
            except Exception:
                pass


def _noise_floor(samples: list[float]) -> float:
    s = sorted(samples)
    return s[len(s) // 5] if s else 50.0


def run_call(agent, line, clock=time.monotonic, stt=transcribe, tts=speak_pcm, status=lambda s: None) -> dict:
    """Drive one call: wait for the line to come alive, introduce, then listen → think → speak until done."""
    t0 = clock()
    levels: list[float] = []
    # 1. wait for call audio (ringing tone / their "hello")
    heard = False
    while clock() - t0 < WAIT_AUDIO_S:
        lv = rms(line.read())
        levels.append(lv)
        if len(levels) > 25 and lv > max(4 * _noise_floor(levels), 300):
            heard = True
            break
    if not heard:
        agent._finish("", "Nobody answered (or the call audio didn't reach the laptop)", False)
        return agent.result()
    # let their greeting finish
    quiet_since = clock()
    while clock() - quiet_since < SILENCE_END_S and clock() - t0 < WAIT_AUDIO_S + 10:
        if rms(line.read()) > 3 * _noise_floor(levels):
            quiet_since = clock()
    status("talking")
    line.play(tts(agent.opening()))
    # 2. conversation
    buf = bytearray()
    talking = False
    last_voice = clock()
    floor = _noise_floor(levels)
    while not agent.done and clock() - t0 < MAX_CALL_S:
        f = line.read()
        voiced = rms(f) > max(3 * floor, 250)
        now = clock()
        if voiced:
            talking, last_voice = True, now
            buf += f
            continue
        if talking:
            buf += f
            if now - last_voice >= SILENCE_END_S:
                text = stt(bytes(buf)) if len(buf) > RATE * 2 * 0.3 else ""
                buf.clear(); talking = False
                if text:
                    say = agent.hear(text)
                    if say:
                        line.play(tts(say))
                last_voice = clock()
        elif now - last_voice > QUIET_HANGUP_S:
            agent._finish("I'll let you go now. Goodbye!", "The other side went quiet; call ended", False)
            line.play(tts("I'll let you go now. Goodbye!"))
    if not agent.done:
        agent._finish("Sorry, I have to go. Goodbye!", "Call ended: time limit", False)
        line.play(tts("Sorry, I have to go. Goodbye!"))
    return agent.result()


def start(brief: str, owner: str, llm_url: str, language: str = "english") -> str:
    """Prepare a bridged call; the phone dials right after. Returns the call id."""
    import voice_agent
    dev = devices()
    if dev is None:
        raise RuntimeError("no hands-free device")
    cid = uuid.uuid4().hex[:12]
    with _lock:
        CALLS[cid] = {"state": "waiting", "result": None, "started": time.time()}

    def work():
        agent = voice_agent.VoiceAgent(brief, owner, voice_agent.llama_llm(llm_url), language)
        lang = "hi" if agent.language in ("hindi", "hinglish") else "en"
        line = None
        try:
            _model(lang)   # load before audio starts
            # Windows only switches the Bluetooth call audio on once the phone's call is up: keep trying to open it
            t0, last = time.monotonic(), None
            while line is None and time.monotonic() - t0 < WAIT_AUDIO_S:
                try:
                    line = _Line(*(devices(refresh=True) or dev))
                except Exception as e:
                    last = e
                    time.sleep(1.0)
            if line is None:
                raise ConnectionError(f"call audio never reached the laptop ({type(last).__name__})")
            res = run_call(agent, line, stt=lambda pcm: transcribe(pcm, lang), status=lambda s: CALLS[cid].__setitem__("state", s))
        except Exception as e:
            why = ("The call's sound never reached the laptop over Bluetooth, so PAA couldn't talk. Keep the phone connected "
                   "to the laptop (Bluetooth) and close to it.") if isinstance(e, ConnectionError) else f"The call bridge failed ({type(e).__name__})"
            res = agent.result() | {"outcome": why, "success": False, "done": True}
        finally:
            if line:
                line.close()
        with _lock:
            CALLS[cid].update(state="done", result=res)
        # keep only the last few calls in memory
        with _lock:
            for k in sorted(CALLS, key=lambda k: CALLS[k]["started"])[:-5]:
                CALLS.pop(k, None)

    threading.Thread(target=work, daemon=True, name="paa-call").start()
    return cid


def status(cid: str) -> dict | None:
    with _lock:
        c = CALLS.get(cid)
        return None if c is None else {"state": c["state"], "result": c["result"]}


if __name__ == "__main__":   # quick self-check: devices, speech-to-text model, Windows voice
    import sys
    print("hands-free devices:", devices())
    pcm = speak_pcm("Hello, this is a test of the PAA call bridge.")
    print("tts bytes:", len(pcm))
    print("stt:", transcribe(pcm))
    sys.exit(0)
