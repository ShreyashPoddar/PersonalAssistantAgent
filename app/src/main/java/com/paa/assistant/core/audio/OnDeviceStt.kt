package com.paa.assistant.core.audio

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Speech-to-text for recorded audio with Android's own ON-DEVICE recognizer (Google's models on this phone: en-IN,
 * en-US, hi-IN installed) — much better than the small Vosk model on phone-call audio. The audio is handed over
 * through a pipe (Android 13+), stays on the phone, and nothing is stored. Returns null if it isn't available.
 */
object OnDeviceStt {
    /** Last failure (SpeechRecognizer error code / "timeout"), for diagnostics. */
    @Volatile var lastError: String? = null
    @Volatile var lastMs = 0L

    fun available(ctx: Context): Boolean = Build.VERSION.SDK_INT >= 33 &&
        runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) }.getOrDefault(false)

    /** [pcm16k]: 16 kHz mono 16-bit samples of one utterance. [lang]: "en-IN" / "hi-IN". */
    suspend fun transcribe(ctx: Context, pcm16k: ShortArray, lang: String): String? {
        if (!available(ctx)) { lastError = "not available"; return null }
        lastError = null
        val done = CompletableDeferred<String?>()
        var partial: String? = null
        val pipe = ParcelFileDescriptor.createPipe()
        val sr = withContext(Dispatchers.Main) {
            runCatching {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onResults(b: Bundle?) {
                            val best = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull { it.isNotBlank() }
                            if (best == null) lastError = "empty result, keys=" + (b?.keySet()?.joinToString(",") ?: "none") +
                                " partial=" + (partial?.length ?: 0)
                            done.complete(best ?: partial)
                        }
                        override fun onPartialResults(b: Bundle?) {
                            b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull { it.isNotBlank() }?.let { partial = it }
                        }
                        override fun onError(error: Int) { lastError = "error $error"; done.complete(null) }
                        override fun onReadyForSpeech(p: Bundle?) {}
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(v: Float) {}
                        override fun onBufferReceived(b: ByteArray?) {}
                        override fun onEndOfSpeech() {}
                        override fun onEvent(t: Int, b: Bundle?) {}
                    })
                    startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                    })
                }
            }.getOrNull()
        } ?: run { pipe.forEach { runCatching { it.close() } }; return null }
        try {
            val t0 = System.currentTimeMillis()
            // the recognizer reads the pipe in real time: write in the background, wait for the result meanwhile
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                runCatching { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                    val bytes = ByteBuffer.allocate((pcm16k.size + 8000) * 2).order(ByteOrder.LITTLE_ENDIAN)
                    pcm16k.forEach { bytes.putShort(it) }
                    repeat(8000) { bytes.putShort(0) }          // 0.5 s of silence: "they stopped talking"
                    out.write(bytes.array())
                } }
            }
            val audioMs = (pcm16k.size + 8000) * 1000L / 16000
            val r = withTimeoutOrNull(audioMs + 8_000) { done.await() }
            if (r == null && lastError == null) lastError = "timeout"
            lastMs = System.currentTimeMillis() - t0
            return r?.trim()?.takeIf { it.isNotEmpty() }
        } finally {
            runCatching { pipe[0].close() }
            withContext(Dispatchers.Main) { runCatching { sr.destroy() } }
        }
    }

    /**
     * Streaming: start at the first word, feed audio as it arrives, and the text is ready right when they stop
     * (no extra wait for the whole sentence). [write] takes 16 kHz samples; [finish] returns the text or null.
     */
    class Session internal constructor(private val sr: SpeechRecognizer, private val pipe: Array<ParcelFileDescriptor>,
                                       private val done: CompletableDeferred<String?>, private val partial: () -> String?) {
        private val out = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
        private var open = true

        fun write(pcm16k: ShortArray) {
            if (!open) return
            val b = ByteBuffer.allocate(pcm16k.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            pcm16k.forEach { b.putShort(it) }
            runCatching { out.write(b.array()) }.onFailure { open = false }
        }

        suspend fun finish(): String? {
            if (open) withContext(Dispatchers.IO) {
                runCatching { out.write(ByteArray(16000 * 2 * 15 / 100)) }   // 0.15 s of silence: they stopped (less lag)
                runCatching { out.close() }
            }
            open = false
            // the words are already in from streaming; wait only briefly for the final, else use the live partial
            val r = withTimeoutOrNull(1_600) { done.await() } ?: partial()
            runCatching { pipe[0].close() }
            withContext(Dispatchers.Main) { runCatching { sr.destroy() } }
            return r?.trim()?.takeIf { it.isNotEmpty() }
        }

        fun cancel() {
            open = false
            runCatching { out.close() }; runCatching { pipe[0].close() }
            android.os.Handler(android.os.Looper.getMainLooper()).post { runCatching { sr.destroy() } }
        }
    }

    suspend fun start(ctx: Context, lang: String): Session? {
        if (!available(ctx)) return null
        val done = CompletableDeferred<String?>()
        var partial: String? = null
        val pipe = ParcelFileDescriptor.createPipe()
        val sr = withContext(Dispatchers.Main) {
            runCatching {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onResults(b: Bundle?) {
                            done.complete(b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull { it.isNotBlank() } ?: partial)
                        }
                        override fun onPartialResults(b: Bundle?) {
                            b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull { it.isNotBlank() }?.let { partial = it }
                        }
                        override fun onError(error: Int) { lastError = "error $error"; done.complete(partial) }
                        override fun onReadyForSpeech(p: Bundle?) {}
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(v: Float) {}
                        override fun onBufferReceived(b: ByteArray?) {}
                        override fun onEndOfSpeech() {}
                        override fun onEvent(t: Int, b: Bundle?) {}
                    })
                    startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                    })
                }
            }.getOrNull()
        } ?: run { pipe.forEach { runCatching { it.close() } }; return null }
        return Session(sr, pipe, done) { partial }
    }
}
