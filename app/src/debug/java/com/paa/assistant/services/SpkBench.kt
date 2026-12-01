package com.paa.assistant.services

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.paa.assistant.core.audio.SpeakerNet
import com.paa.assistant.core.audio.VoicePrint
import com.paa.assistant.core.audio.VoskEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Debug only: how well each voiceprint kind separates different (synthetic) voices on this phone. */
object SpkBench {
    private val SENTENCES = listOf(
        "Please remind me to send the project report to my professor before five o'clock tomorrow evening.",
        "Kal subah nau baje mujhe dentist ke paas jaana hai, yaad dila dena aur Rahul ko bhi bata dena.",
        "Order two packets of milk and one kilo of sugar from whichever app is the cheapest right now.",
    )

    suspend fun run(ctx: Context) {
        val tts = CompletableDeferred<TextToSpeech>()
        var engine: TextToSpeech? = null
        engine = TextToSpeech(ctx) { st -> if (st == TextToSpeech.SUCCESS) tts.complete(engine!!) else tts.completeExceptionally(IllegalStateException("tts")) }
        val t = withTimeout(20_000) { tts.await() }
        val voices = t.voices.filter { v -> v.locale.language in setOf("en", "hi") && !v.isNetworkConnectionRequired &&
                "notInstalled" !in v.features }.sortedBy { it.name }.take(12)
        val dir = File(ctx.cacheDir, "spk").apply { mkdirs() }
        val samples = ArrayList<Pair<String, ShortArray>>()
        for (v in voices) {
            t.voice = v
            for ((i, s) in SENTENCES.withIndex()) {
                val f = File(dir, "${v.name}-$i.wav")
                val done = CompletableDeferred<Unit>()
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { done.complete(Unit) }
                    @Deprecated("") override fun onError(id: String?) { done.complete(Unit) }
                })
                t.synthesizeToFile(s, null, f, "u$i")
                withTimeout(30_000) { done.await() }
                // a voice that silently fell back to another gives identical audio: keep each sound once
                readWav16k(f)?.let { pcm -> if (samples.none { it.second.contentEquals(pcm) }) samples += v.name to pcm }
                f.delete()
            }
        }
        t.shutdown()
        val model = VoskEngine(ctx).loadModel() ?: error("vosk model")
        val spk = VoicePrint.speakerModel(ctx) ?: error("vosk spk")
        val strong = samples.map { (n, pcm) -> n to SpeakerNet.embed(ctx, pcm) }
        val weak = samples.map { (n, pcm) -> n to VoicePrint.of(model, spk, pcm)?.first }
        fun stats(prints: List<Pair<String, FloatArray?>>): org.json.JSONObject {
            val same = ArrayList<Double>(); val diff = ArrayList<Double>()
            for (i in prints.indices) for (j in i + 1 until prints.size) {
                val a = prints[i].second ?: continue; val b = prints[j].second ?: continue
                (if (prints[i].first == prints[j].first) same else diff) += VoicePrint.similarity(a, b)
            }
            // equal error rate: the threshold where false-accepts ≈ false-rejects
            var eer = 1.0
            for (th in (0..100).map { it / 100.0 }) {
                val far = diff.count { it >= th }.toDouble() / diff.size.coerceAtLeast(1)
                val frr = same.count { it < th }.toDouble() / same.size.coerceAtLeast(1)
                eer = minOf(eer, maxOf(far, frr))
            }
            return org.json.JSONObject().put("same_min", same.minOrNull()).put("same_avg", same.average())
                .put("other_max", diff.maxOrNull()).put("other_avg", diff.average()).put("eer", eer)
                .put("pairs_same", same.size).put("pairs_other", diff.size)
        }
        val names = org.json.JSONArray(samples.map { it.first }.distinct())
        val probe = strong.firstOrNull()?.second?.take(6)?.joinToString(",")
        File(ctx.filesDir, "spk_test.json").writeText(org.json.JSONObject()
            .put("names", names).put("probe", probe)
            .put("voices", voices.size).put("samples", samples.size)
            .put("wespeaker", stats(strong)).put("vosk", stats(weak)).toString())
    }

    /** PCM16 mono WAV at any rate → 16 kHz (linear resampling). */
    private fun readWav16k(f: File): ShortArray? = runCatching {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val rate = b.getInt(24)
        var p = 12
        while (p + 8 <= b.limit()) {
            val id = String(ByteArray(4) { b.get(p + it) }); val len = b.getInt(p + 4)
            if (id == "data") {
                val n = minOf(len, b.limit() - p - 8) / 2
                val src = ShortArray(n) { b.getShort(p + 8 + 2 * it) }
                if (rate == 16000) return@runCatching src
                val out = ShortArray((n.toLong() * 16000 / rate).toInt())
                for (i in out.indices) {
                    val x = i * rate.toDouble() / 16000; val k = x.toInt().coerceAtMost(n - 2); val fr = x - k
                    out[i] = (src[k] * (1 - fr) + src[k + 1] * fr).toInt().toShort()
                }
                return@runCatching out
            }
            p += 8 + len + (len and 1)
        }
        null
    }.getOrNull()
}
