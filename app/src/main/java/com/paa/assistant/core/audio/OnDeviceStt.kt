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
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Speech-to-text for recorded audio with Android's own ON-DEVICE recognizer (Google's models on this phone: en-IN,
 * en-US, hi-IN installed) — much better than the small Vosk model on phone-call audio. The audio is handed over
 * through a pipe (Android 13+), stays on the phone, and nothing is stored. Returns null if it isn't available.
 */
object OnDeviceStt {
    fun available(ctx: Context): Boolean = Build.VERSION.SDK_INT >= 33 &&
        runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) }.getOrDefault(false)

    /** [pcm16k]: 16 kHz mono 16-bit samples of one utterance. [lang]: "en-IN" / "hi-IN". */
    suspend fun transcribe(ctx: Context, pcm16k: ShortArray, lang: String): String? {
        if (!available(ctx)) return null
        val done = CompletableDeferred<String?>()
        val pipe = ParcelFileDescriptor.createPipe()
        val sr = withContext(Dispatchers.Main) {
            runCatching {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onResults(b: Bundle?) {
                            done.complete(b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
                        }
                        override fun onError(error: Int) { done.complete(null) }
                        override fun onReadyForSpeech(p: Bundle?) {}
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(v: Float) {}
                        override fun onBufferReceived(b: ByteArray?) {}
                        override fun onEndOfSpeech() {}
                        override fun onPartialResults(b: Bundle?) {}
                        override fun onEvent(t: Int, b: Bundle?) {}
                    })
                    startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                    })
                }
            }.getOrNull()
        } ?: run { pipe.forEach { runCatching { it.close() } }; return null }
        try {
            withContext(Dispatchers.IO) {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                    val bytes = ByteBuffer.allocate((pcm16k.size + 8000) * 2).order(ByteOrder.LITTLE_ENDIAN)
                    pcm16k.forEach { bytes.putShort(it) }
                    repeat(8000) { bytes.putShort(0) }          // 0.5 s of silence: "they stopped talking"
                    out.write(bytes.array())
                }
            }
            return withTimeoutOrNull(12_000) { done.await() }?.trim()?.takeIf { it.isNotEmpty() }
        } finally {
            runCatching { pipe[0].close() }
            withContext(Dispatchers.Main) { runCatching { sr.destroy() } }
        }
    }
}
