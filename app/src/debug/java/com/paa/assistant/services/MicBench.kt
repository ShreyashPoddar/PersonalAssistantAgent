package com.paa.assistant.services

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.speech.tts.TextToSpeech
import com.paa.assistant.core.audio.VoiceCalibration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Debug only: how loud each microphone source hears the same sentence from the phone's own speaker (levels only). */
object MicBench {
    private val SOURCES = listOf(
        "MIC" to MediaRecorder.AudioSource.MIC,
        "VOICE_RECOGNITION" to MediaRecorder.AudioSource.VOICE_RECOGNITION,
        "VOICE_COMMUNICATION" to MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        "CAMCORDER" to MediaRecorder.AudioSource.CAMCORDER,
        "UNPROCESSED" to MediaRecorder.AudioSource.UNPROCESSED,
    )

    @SuppressLint("MissingPermission")
    suspend fun run(ctx: Context) {
        val ready = CompletableDeferred<TextToSpeech>()
        var tts: TextToSpeech? = null
        tts = TextToSpeech(ctx) { if (it == TextToSpeech.SUCCESS) ready.complete(tts!!) else ready.completeExceptionally(IllegalStateException()) }
        val t = withTimeout(20_000) { ready.await() }
        val out = JSONArray()
        for ((name, src) in SOURCES) {
            val rate = 16000
            val pcm = ShortArray(rate * 5)
            val rec = runCatching {
                AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, rate).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            }.getOrNull()
            if (rec == null) { out.put(JSONObject().put("source", name).put("error", "unavailable")); continue }
            var got = 0
            rec.startRecording()
            t.speak("Testing the microphone. Remind me to call the dentist tomorrow at nine.", TextToSpeech.QUEUE_FLUSH, null, name)
            while (got < pcm.size) { val n = rec.read(pcm, got, minOf(1600, pcm.size - got)); if (n <= 0) break; got += n }
            rec.stop(); rec.release()
            val a = pcm.copyOf(got)
            out.put(JSONObject().put("source", name).put("speech", VoiceCalibration.speechLevel(a).toInt())
                .put("noise", VoiceCalibration.noiseLevel(a).toInt()))
            java.util.Arrays.fill(pcm, 0)
            delay(800)
        }
        t.shutdown()
        File(ctx.filesDir, "mic_test.json").writeText(JSONObject().put("results", out).toString())
    }
}
