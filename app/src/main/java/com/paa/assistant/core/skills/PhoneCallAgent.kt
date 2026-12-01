package com.paa.assistant.core.skills

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.paa.assistant.core.audio.VoskEngine
import com.paa.assistant.core.hub.HubClient
import com.paa.assistant.core.shell.PhonePowers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * A silent AI call carried by the phone itself (phone powers): PAA dials, mutes the phone's microphone, listens to the
 * other person through the call's own audio, turns it into text on the phone (Vosk), asks the laptop's agent what to
 * say (over Tailscale, from anywhere), and speaks the answer into the call. Nothing plays out loud; nothing is stored.
 */
object PhoneCallAgent {
    private const val RATE = 8000
    private const val FRAME = 320                  // 20 ms of 16-bit PCM
    private const val SILENCE_END_MS = 700
    private const val QUIET_HANGUP_MS = 25_000L
    private const val MAX_CALL_MS = 5 * 60_000
    private const val WAIT_ANSWER_MS = 60_000L

    data class Outcome(val text: String, val success: Boolean)

    /** True while PAA is carrying an AI call (the "Oyee PA" companion stays out of it). */
    @Volatile var active = false

    /** Speak [text] on the current call (Android's own voice; Hindi voice for Devanagari). */
    suspend fun say(ctx: Context, text: String, to: PhonePowers.To = PhonePowers.To.BOTH) {
        val tts = Tts(ctx, text.any { it in 'ऀ'..'ॿ' })
        try { speak(tts, text, to) } finally { tts.close() }
    }

    suspend fun run(ctx: Context, hub: HubClient, number: String, brief: String, owner: String, language: String): Outcome =
        try { active = true; runCall(ctx, hub, number, brief, owner, language) } finally { active = false }

    private suspend fun runCall(ctx: Context, hub: HubClient, number: String, brief: String, owner: String, language: String): Outcome =
        withContext(Dispatchers.IO) {
            val hindi = language == "hindi" || language == "hinglish"
            val vosk = VoskEngine(ctx)
            val model: Model = (if (hindi) vosk.loadHindiModel() else null) ?: vosk.loadModel()
                ?: return@withContext Outcome("The speech model isn't ready, so PAA didn't call.", false)
            val (id, opening) = hub.agentStart(brief, owner, language).getOrElse {
                return@withContext Outcome("PAA couldn't reach your laptop's AI, so it didn't call.", false)
            }
            val tts = Tts(ctx, hindi)
            val am = ctx.getSystemService(AudioManager::class.java)

            withContext(Dispatchers.Main) {
                ctx.startActivity(Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(number)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            if (withTimeoutOrNull(20_000) { while (am.mode != AudioManager.MODE_IN_CALL) delay(250) } == null) {
                tts.close(); return@withContext Outcome("The call didn't start.", false)
            }
            PhonePowers.mute(true)
            // Sound for the owner: only in earbuds/headphones; otherwise the phone stays (practically) silent
            val earbuds = hasEarbuds(am)
            val voiceTo = if (earbuds) PhonePowers.To.BOTH else PhonePowers.To.CALL
            val oldVol = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            if (!earbuds) runCatching {
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, am.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL), 0)
                PhonePowers.silent(true)   // earpiece path off; PAA keeps hearing (tested on this phone) and speaking
            }
            val audio = PhonePowers.tap(3) ?: run {
                if (!earbuds) runCatching { PhonePowers.silent(false); am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, oldVol, 0) }
                PhonePowers.mute(false); tts.close()
                return@withContext Outcome("PAA powers aren't on, so PAA couldn't talk on the call. Tap the PAA powers tile.", false)
            }
            try {
                val line = Line(audio)
                // 1) wait for them to answer and say something ("hello?")
                val greeting = line.utterance(WAIT_ANSWER_MS)
                if (greeting == null || !inCall(am)) return@withContext Outcome("Nobody answered.", false)
                speak(tts, opening, voiceTo)
                line.drain()
                // 2) conversation
                val t0 = System.currentTimeMillis()
                var result: JSONObject? = null
                while (System.currentTimeMillis() - t0 < MAX_CALL_MS && inCall(am)) {
                    var session: com.paa.assistant.core.audio.OnDeviceStt.Session? = null
                    val gain = com.paa.assistant.core.audio.RoomGain()
                    fun feed(f: ByteArray) {
                        val up = upsample(f); gain.apply(up, up.size); session?.write(up)
                    }
                    val pcm = line.utterance(QUIET_HANGUP_MS,
                        onStart = { leadIn ->
                            session = kotlinx.coroutines.runBlocking {
                                com.paa.assistant.core.audio.OnDeviceStt.start(ctx, if (hindi) "hi-IN" else "en-IN")
                            }
                            leadIn.forEach { feed(it) }
                        },
                        onFrame = { feed(it) })
                    if (pcm == null) { session?.cancel(); break }
                    val streamed = session?.finish()
                    val heard = streamed ?: hear(ctx, model, pcm, hindi)
                    if (streamed != null) com.paa.assistant.services.DetectionLog.add("system", "AI call",
                        "turn: ${streamed.split(' ').size} words heard (live, android)")
                    if (heard.isBlank()) continue
                    val r = hub.agentHear(id, heard).getOrNull() ?: break
                    result = r
                    r.optString("say").takeIf { it.isNotBlank() }?.let { speak(tts, it, voiceTo); line.drain() }
                    if (r.optBoolean("done")) break
                }
                val outcome = result?.optString("outcome")?.takeIf { it.isNotBlank() && it != "null" }
                    ?: "The call ended before the task was finished."
                Outcome(outcome, result?.optBoolean("success") == true)
            } finally {
                runCatching { audio.close() }
                if (!earbuds) runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, oldVol, 0) }
                PhonePowers.mute(false)
                tts.close()
                hangUp(ctx)
            }
        }

    private fun inCall(am: AudioManager) = am.mode == AudioManager.MODE_IN_CALL || am.mode == 5 /* call redirect */

    /** Earbuds / headphones (Bluetooth, wired or USB) connected right now. */
    fun hasEarbuds(am: AudioManager): Boolean = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
        it.type in setOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET, android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)
    }

    @Suppress("DEPRECATION")
    private fun hangUp(ctx: Context) {
        runCatching { ctx.getSystemService(android.telecom.TelecomManager::class.java)?.endCall() }
    }

    private suspend fun speak(tts: Tts, text: String, to: PhonePowers.To = PhonePowers.To.BOTH) {
        val pcm = tts.synth(text) ?: return
        val out = PhonePowers.speak(to) ?: return
        out.use { it.write(pcm) }
        delay(pcm.size * 1000L / (2 * RATE) + 200)   // let it finish before listening again
    }

    /**
     * The other person's sentence → text: boosted to a normal level (silent mode makes it quieter), then Android's
     * on-device recognizer (much better on phone audio), else Vosk. Logs only counts (words, level, engine).
     */
    private suspend fun hear(ctx: Context, model: Model, pcm8k: ByteArray, hindi: Boolean): String {
        val up = com.paa.assistant.core.audio.VoiceCalibration.louder(upsample(pcm8k))
        val level = com.paa.assistant.core.audio.VoiceCalibration.speechLevel(upsample(pcm8k)).toInt()
        var engine = "android"
        val text = com.paa.assistant.core.audio.OnDeviceStt.transcribe(ctx, up, if (hindi) "hi-IN" else "en-IN")
            ?: run { engine = "vosk"; transcribeVosk(model, up) }
        com.paa.assistant.services.DetectionLog.add("system", "AI call", "turn: ${text.split(Regex("\\s+")).count { it.isNotBlank() }} words heard (level $level, $engine)")
        return text
    }

    private fun transcribeVosk(model: Model, up: ShortArray): String {
        Recognizer(model, VoskEngine.SAMPLE_RATE).use { r ->
            r.acceptWaveForm(up, up.size)
            return JSONObject(r.finalResult).optString("text").trim()
        }
    }

    private fun transcribe(model: Model, pcm8k: ByteArray): String {
        val up = upsample(pcm8k)
        Recognizer(model, VoskEngine.SAMPLE_RATE).use { r ->
            r.acceptWaveForm(up, up.size)
            return JSONObject(r.finalResult).optString("text").trim()
        }
    }

    /** 8 kHz → 16 kHz (linear) for the phone's speech models. */
    private fun upsample(b: ByteArray): ShortArray {
        val s = ShortArray(b.size / 2).also { ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }
        return ShortArray(s.size * 2) { i -> val k = i / 2; if (i % 2 == 0 || k + 1 >= s.size) s[k] else ((s[k] + s[k + 1]) / 2).toShort() }
    }

    /** Reads the other side's audio and cuts it into utterances (energy-based). */
    private class Line(private val inp: InputStream) {
        private val frame = ByteArray(FRAME)
        private val levels = ArrayDeque<Double>()

        private fun read(): ByteArray? {
            var got = 0
            while (got < FRAME) { val n = inp.read(frame, got, FRAME - got); if (n < 0) return null; got += n }
            return frame
        }

        private fun rms(f: ByteArray): Double {
            var sum = 0.0
            for (i in 0 until FRAME step 2) { val v = ((f[i + 1].toInt() shl 8) or (f[i].toInt() and 0xff)).toShort().toDouble(); sum += v * v }
            return sqrt(sum / (FRAME / 2))
        }

        private fun floor(): Double = levels.sorted().let { if (it.isEmpty()) 50.0 else it[it.size / 5] }

        /** Skip what's buffered (e.g. while PAA was speaking). */
        fun drain() { while (inp.available() >= FRAME) read() }

        /**
         * Next stretch of speech, or null if nothing within [waitMs]. [onStart] fires at the first word (with ~0.3 s of
         * lead-in), then [onFrame] for every frame while they talk, so speech-to-text can run as they speak.
         * Sensitive to soft voices: anything clearly above the line's own background counts.
         */
        fun utterance(waitMs: Long, onStart: (List<ByteArray>) -> Unit = {}, onFrame: (ByteArray) -> Unit = {}): ByteArray? {
            val buf = java.io.ByteArrayOutputStream()
            val lead = ArrayDeque<ByteArray>()
            val start = System.currentTimeMillis()
            var talking = false; var lastVoice = 0L
            while (true) {
                val f = read()?.copyOf() ?: return null
                val lv = rms(f)
                levels.addLast(lv); if (levels.size > 500) levels.removeFirst()
                val now = System.currentTimeMillis()
                val voiced = lv > maxOf(2.2 * floor(), 90.0)
                if (voiced) {
                    if (!talking) { talking = true; lead.forEach { buf.write(it) }; onStart(lead.toList()) }
                    lastVoice = now; buf.write(f); onFrame(f)
                } else if (talking) {
                    buf.write(f); onFrame(f)
                    if (now - lastVoice >= SILENCE_END_MS) {
                        val u = buf.toByteArray()
                        if (u.size > RATE * 2 * 3 / 10) return u     // >= 0.3 s: real speech, not a click
                        buf.reset(); talking = false
                    }
                } else {
                    lead.addLast(f); if (lead.size > 15) lead.removeFirst()
                    if (now - start > waitMs) return null
                }
            }
        }
    }

    /** Android's own text-to-speech → 8 kHz 16-bit mono PCM (Hindi voice for Devanagari). */
    private class Tts(private val ctx: Context, hindi: Boolean) {
        private val ready = CompletableDeferred<Boolean>()
        private val tts: TextToSpeech = TextToSpeech(ctx) { ready.complete(it == TextToSpeech.SUCCESS) }
        private val locale = if (hindi) java.util.Locale("hi", "IN") else java.util.Locale("en", "IN")

        suspend fun synth(text: String): ByteArray? {
            if (!ready.await()) return null
            tts.language = if (text.any { it in 'ऀ'..'ॿ' }) java.util.Locale("hi", "IN") else locale
            val f = File(ctx.cacheDir, "paa_call_tts.wav")
            val done = CompletableDeferred<Unit>()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { done.complete(Unit) }
                @Deprecated("") override fun onError(id: String?) { done.complete(Unit) }
            })
            tts.synthesizeToFile(text, null, f, "u")
            withTimeoutOrNull(20_000) { done.await() }
            return runCatching { to8k(f.readBytes()) }.getOrNull().also { f.delete() }
        }

        fun close() = runCatching { tts.shutdown() }

        /** WAV (16-bit mono, any rate) → 8 kHz PCM bytes. */
        private fun to8k(wav: ByteArray): ByteArray? {
            val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
            val rate = b.getInt(24)
            var p = 12
            while (p + 8 <= b.limit()) {
                val id = String(wav, p, 4); val len = b.getInt(p + 4)
                if (id == "data") {
                    val n = minOf(len, b.limit() - p - 8) / 2
                    val src = ShortArray(n) { b.getShort(p + 8 + 2 * it) }
                    val outN = (n.toLong() * RATE / rate).toInt()
                    val out = ByteBuffer.allocate(outN * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until outN) {
                        // average over the source span (cheap low-pass) when downsampling
                        val a = (i.toLong() * rate / RATE).toInt(); val z = minOf(n, ((i + 1).toLong() * rate / RATE).toInt()).coerceAtLeast(a + 1)
                        var sum = 0; for (k in a until minOf(z, n)) sum += src[k]
                        out.putShort((sum / maxOf(1, minOf(z, n) - a)).toShort())
                    }
                    return out.array()
                }
                p += 8 + len + (len and 1)
            }
            return null
        }
    }
}
