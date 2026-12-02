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
import kotlinx.coroutines.async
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
    private const val SILENCE_END_MS = 500       // end of their sentence: quicker turn-taking
    private const val BARGE_IN_MS = 450            // they talk over PA this long → PA stops and listens
    private const val FILLER_AFTER_MS = 600L       // the laptop is slower than this → a short "hmm / acha" first
    private const val QUIET_HANGUP_MS = 25_000L
    private const val MAX_CALL_MS = 5 * 60_000
    private const val WAIT_ANSWER_MS = 60_000L

    data class Outcome(val text: String, val success: Boolean)

    /** True while PAA is carrying an AI call (the "Oyee PA" companion stays out of it). */
    @Volatile var active = false

    /** Speak [text] on the current call (Android's own voice; Hindi voice for Devanagari). */
    suspend fun say(ctx: Context, text: String, to: PhonePowers.To = PhonePowers.To.BOTH) {
        val tts = Tts(ctx, text.any { it in 'ऀ'..'ॿ' })
        try {
            val pcm = tts.synth(text) ?: return
            PhonePowers.speak(to)?.use { it.write(pcm) }
            delay(pcm.size * 1000L / (2 * RATE) + 200)
        } finally { tts.close() }
    }

    /** @param contact who PA is calling, by first name ("Naman"), so PA can greet and talk to them by name. */
    suspend fun run(ctx: Context, hub: HubClient, number: String, brief: String, owner: String, language: String, contact: String = ""): Outcome =
        try { active = true; runCall(ctx, hub, number, brief, owner, language, contact) } finally { active = false }

    private suspend fun runCall(ctx: Context, hub: HubClient, number: String, brief: String, owner: String, language: String,
                                contact: String): Outcome =
        withContext(Dispatchers.IO) {
            val hindi = language == "hindi" || language == "hinglish"
            val vosk = VoskEngine(ctx)
            val model: Model = (if (hindi) vosk.loadHindiModel() else null) ?: vosk.loadModel()
                ?: return@withContext Outcome("The speech model isn't ready, so PAA didn't call.", false)
            val (id, opening) = hub.agentStart(brief, owner, language, contact).getOrElse {
                return@withContext Outcome("PAA couldn't reach your laptop's AI, so it didn't call.", false)
            }
            val tts = Tts(ctx, hindi)
            val am = ctx.getSystemService(AudioManager::class.java)
            // ready before dialing: the greeting plays the moment they say hello, and short fillers cover slow turns
            val openingPcm = tts.synth(opening)
            val fillers = (if (hindi) listOf("Acha.", "Haan.", "Theek hai.") else listOf("Okay.", "Mm-hmm.", "Right."))
                .mapNotNull { tts.synth(it) }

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
            var line: Line? = null
            try {
                line = Line(audio).also { it.start() }
                // 1) wait for them to answer and say something ("hello?"), then greet at once
                val greeting = line!!.utterance(WAIT_ANSWER_MS)
                if (greeting == null || !inCall(am)) return@withContext Outcome("Nobody answered.", false)
                if (openingPcm != null) play(openingPcm, line, voiceTo) else speak(tts, opening, line, voiceTo)
                // 2) conversation: PA never stops listening; whatever they say while PA talks is kept for the next turn
                val t0 = System.currentTimeMillis()
                var result: JSONObject? = null
                var turn = 0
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
                    val heard = streamed?.takeIf { it.isNotBlank() } ?: hear(ctx, model, pcm, hindi)
                    if (streamed != null) com.paa.assistant.services.DetectionLog.add("system", "AI call",
                        "turn: ${streamed.split(' ').size} words heard (live, android)")
                    if (heard.isBlank()) continue
                    // ask the laptop; if it's slow, a short filler so the line isn't dead
                    val ask = async { hub.agentHear(id, heard).getOrNull() }   // runs while PA decides whether a filler is needed
                    val r = withTimeoutOrNull(FILLER_AFTER_MS) { ask.await() } ?: run {
                        if (fillers.isNotEmpty()) play(fillers[turn++ % fillers.size], line, voiceTo)
                        ask.await()
                    } ?: break
                    result = r
                    r.optString("say").takeIf { it.isNotBlank() }?.let { speak(tts, it, line, voiceTo) }
                    if (r.optBoolean("done")) break
                }
                val outcome = result?.optString("outcome")?.takeIf { it.isNotBlank() && it != "null" }
                    ?: "The call ended before the task was finished."
                Outcome(outcome, result?.optBoolean("success") == true)
            } finally {
                runCatching { audio.close() }
                runCatching { line?.stop() }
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

    private suspend fun speak(tts: Tts, text: String, line: Line, to: PhonePowers.To = PhonePowers.To.BOTH) {
        val pcm = tts.synth(text) ?: return
        play(pcm, line, to)
    }

    /** Plays PCM into the call in 100 ms pieces; stops early if they start talking over PA (barge-in). */
    private suspend fun play(pcm: ByteArray, line: Line, to: PhonePowers.To) {
        val out = PhonePowers.speak(to) ?: return
        val chunk = RATE * 2 / 10
        val started = System.currentTimeMillis()
        out.use { o ->
            var i = 0
            while (i < pcm.size) {
                val n = minOf(chunk, pcm.size - i)
                o.write(pcm, i, n); i += n
                delay(n * 1000L / (2 * RATE))
                if (System.currentTimeMillis() - started > 600 && line.talkingFor() >= BARGE_IN_MS) {
                    com.paa.assistant.services.DetectionLog.add("system", "AI call", "they talked over PA: stopped to listen")
                    return
                }
            }
        }
        delay(120)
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

    /**
     * Reads the other side's audio all the time on its own thread (nothing is dropped while PA talks) and cuts it
     * into utterances (energy-based). [talkingFor] says how long they've been talking right now (for barge-in).
     */
    private class Line(private val inp: InputStream) {
        private val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        private val levels = ArrayDeque<Double>()
        @Volatile private var running = true
        @Volatile private var voicedSince = 0L
        private var thread: Thread? = null

        fun start() {
            thread = Thread {
                val frame = ByteArray(FRAME)
                while (running) {
                    var got = 0
                    while (got < FRAME) { val n = runCatching { inp.read(frame, got, FRAME - got) }.getOrDefault(-1); if (n < 0) { running = false; break }; got += n }
                    if (!running) break
                    val f = frame.copyOf()
                    val lv = rms(f)
                    synchronized(levels) { levels.addLast(lv); if (levels.size > 500) levels.removeFirst() }
                    val now = System.currentTimeMillis()
                    // barge-in uses the STRICT level, so PA doesn't stop talking over faint line noise or its own echo
                    if (voicedStrong(lv)) { if (voicedSince == 0L) voicedSince = now } else voicedSince = 0L
                    queue.put(f)
                }
                queue.put(ByteArray(0))   // end of the call audio
            }.apply { isDaemon = true; start() }
        }

        fun stop() { running = false }

        /** How long they've been talking without a pause, right now (0 = quiet). */
        fun talkingFor(): Long = voicedSince.let { if (it == 0L) 0 else System.currentTimeMillis() - it }

        private fun rms(f: ByteArray): Double {
            var sum = 0.0
            for (i in 0 until FRAME step 2) { val v = ((f[i + 1].toInt() shl 8) or (f[i].toInt() and 0xff)).toShort().toDouble(); sum += v * v }
            return sqrt(sum / (FRAME / 2))
        }

        private fun floor(): Double = synchronized(levels) { levels.sorted().let { if (it.isEmpty()) 50.0 else it[it.size / 5] } }
        // capture: loose, so soft/dim voices are still picked up (the recognizer discards anything that isn't speech)
        private fun voiced(lv: Double) = lv > maxOf(1.7 * floor(), 55.0)
        // barge-in: strict, only a clearly-talking voice makes PA stop and listen
        private fun voicedStrong(lv: Double) = lv > maxOf(2.5 * floor(), 115.0)

        /**
         * Next stretch of speech, or null if nothing within [waitMs] (or the call audio ended). [onStart] fires at the
         * first word (with ~0.3 s of lead-in), then [onFrame] for every frame while they talk, so speech-to-text runs
         * as they speak. Sensitive to soft voices: anything clearly above the line's own background counts.
         */
        fun utterance(waitMs: Long, onStart: (List<ByteArray>) -> Unit = {}, onFrame: (ByteArray) -> Unit = {}): ByteArray? {
            val buf = java.io.ByteArrayOutputStream()
            val lead = ArrayDeque<ByteArray>()
            val start = System.currentTimeMillis()
            var talking = false; var lastVoice = 0L
            while (true) {
                val f = queue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                val now = System.currentTimeMillis()
                if (f == null) {
                    if (!talking && now - start > waitMs) return null
                    if (talking && now - lastVoice >= SILENCE_END_MS) { val u = buf.toByteArray(); if (u.size > RATE * 2 * 3 / 10) return u; buf.reset(); talking = false }
                    continue
                }
                if (f.isEmpty()) return if (talking && buf.size() > RATE * 2 * 3 / 10) buf.toByteArray() else null
                val lv = rms(f)
                if (voiced(lv)) {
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
            tts.language = if (text.any { it in 'ऀ'..'ॿ' }) java.util.Locale("hi", "IN") else java.util.Locale("en", "IN")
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
