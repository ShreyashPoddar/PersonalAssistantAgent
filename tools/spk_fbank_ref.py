"""Reference Kaldi fbank (as WeSpeaker computes it for its ResNet34 speaker model) in numpy, to check the app's
Kotlin port (core/audio/Fbank.kt). Writes a small test vector for app/src/test/resources/fbank_ref.json:
    python tools/spk_fbank_ref.py
Settings = torchaudio.compliance.kaldi.fbank(wave * 32768, num_mel_bins=80, frame_length=25, frame_shift=10,
dither=0, sample_frequency=16000, window_type='hamming', use_energy=False), then per-utterance mean subtraction.
"""
import json
from pathlib import Path

import numpy as np

SR, WIN, HOP, NFFT, MELS, LOW, PRE = 16000, 400, 160, 512, 80, 20.0, 0.97


def mel(f):
    return 1127.0 * np.log(1.0 + f / 700.0)


def mel_banks():
    nfft_bins = NFFT // 2
    width = SR / NFFT
    lo, hi = mel(LOW), mel(SR / 2)
    delta = (hi - lo) / (MELS + 1)
    m = mel(width * np.arange(nfft_bins))
    banks = np.zeros((MELS, nfft_bins + 1))
    for b in range(MELS):
        left, center, right = lo + b * delta, lo + (b + 1) * delta, lo + (b + 2) * delta
        up = (m - left) / (center - left)
        down = (right - m) / (right - center)
        banks[b, :nfft_bins] = np.maximum(0.0, np.minimum(up, down))
    return banks


def fbank(wave: np.ndarray) -> np.ndarray:
    """wave: float samples in [-1, 1) at 16 kHz → [frames, 80] log mel energies, mean-normalised."""
    x = wave.astype(np.float64) * 32768.0
    n = 1 + (len(x) - WIN) // HOP
    window = 0.54 - 0.46 * np.cos(2 * np.pi * np.arange(WIN) / (WIN - 1))
    banks = mel_banks()
    out = np.zeros((n, MELS))
    for i in range(n):
        f = x[i * HOP:i * HOP + WIN].copy()
        f -= f.mean()
        f = np.concatenate([[f[0] - PRE * f[0]], f[1:] - PRE * f[:-1]])
        f *= window
        p = np.abs(np.fft.rfft(f, NFFT)) ** 2
        out[i] = np.log(np.maximum(banks @ p, np.finfo(np.float32).eps))
    return out - out.mean(axis=0, keepdims=True)


if __name__ == "__main__":
    t = np.arange(int(0.5 * SR)) / SR
    wave = 0.3 * np.sin(2 * np.pi * (200 + 1500 * t) * t) + 0.05 * np.sin(2 * np.pi * 3100 * t)   # chirp + tone
    fb = fbank(wave)
    out = Path(__file__).resolve().parent.parent / "app/src/test/resources/fbank_ref.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps({"frames": fb.shape[0], "rows": {str(r): [round(float(v), 4) for v in fb[r]] for r in (0, 10, 30)}}))
    print("frames", fb.shape, "->", out)
