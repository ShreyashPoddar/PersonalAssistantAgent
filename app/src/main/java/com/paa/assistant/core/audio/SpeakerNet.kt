package com.paa.assistant.core.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.nio.FloatBuffer
import kotlin.math.sqrt

/**
 * The strong voiceprint: WeSpeaker ResNet34 (trained on VoxCeleb, 256-number embedding; ~0.7 % equal error rate on
 * VoxCeleb1-O as published) running on the phone with ONNX Runtime. Audio stays on the phone and is never kept.
 * Missing asset (tools/fetch_spk_model.py not run) → null, and the voice lock falls back to Vosk's model.
 */
object SpeakerNet {
    private const val TAG = "SpeakerNet"
    const val DIM = 256
    /** Under ~1 s of audio the embedding isn't reliable. */
    private const val MIN_FRAMES = 100

    @Volatile private var session: OrtSession? = null
    @Volatile private var failed = false

    fun available(ctx: Context): Boolean = load(ctx) != null

    @Synchronized
    private fun load(ctx: Context): OrtSession? {
        session?.let { return it }
        if (failed) return null
        return runCatching {
            val bytes = ctx.assets.open("spk/wespeaker_resnet34.onnx").use { it.readBytes() }
            OrtEnvironment.getEnvironment().createSession(bytes, OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) })
        }.onFailure { failed = true; Log.w(TAG, "Speaker model unavailable: ${it.javaClass.simpleName}") }.getOrNull()?.also { session = it }
    }

    /** Unit-length voiceprint of [pcm] (16 kHz mono), or null (no model / too little audio). */
    fun embed(ctx: Context, pcm: ShortArray): FloatArray? {
        val s = load(ctx) ?: return null
        val fb = Fbank.compute(pcm)
        if (fb.size < MIN_FRAMES) return null
        val flat = FloatBuffer.allocate(fb.size * Fbank.MELS)
        fb.forEach { flat.put(it) }
        flat.rewind()
        val env = OrtEnvironment.getEnvironment()
        return runCatching {
            OnnxTensor.createTensor(env, flat, longArrayOf(1, fb.size.toLong(), Fbank.MELS.toLong())).use { t ->
                s.run(mapOf(s.inputNames.first() to t)).use { out ->
                    @Suppress("UNCHECKED_CAST")
                    val v = (out[0].value as Array<FloatArray>)[0]
                    val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat().takeIf { it > 0 } ?: return@runCatching null
                    FloatArray(v.size) { v[it] / n }
                }
            }
        }.onFailure { Log.w(TAG, "embed failed: ${it.javaClass.simpleName}") }.getOrNull()
    }
}
