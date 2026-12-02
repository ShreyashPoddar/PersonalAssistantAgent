package com.paa.assistant.core.audio

import kotlin.math.sqrt

/**
 * Automatic gain for the always-on listener, so the owner can talk from across the room: this phone's recognition
 * microphone is very quiet. Speech peaks are pulled up to [target]; background hiss is never lifted above [maxNoise]
 * (so silence stays silence); the gain moves slowly (no pumping between words).
 */
class RoomGain(private val target: Double = 3400.0, private val maxGain: Double = 42.0, private val maxNoise: Double = 650.0) {
    var gain = 1.0; private set
    private var speech = 0.0       // recent loud level (decays slowly)
    private var noise = -1.0       // background level (follows the quiet chunks)

    /** Boosts [buf] (first [n] samples) in place. */
    fun apply(buf: ShortArray, n: Int) {
        if (n <= 0) return
        var sum = 0.0
        for (i in 0 until n) sum += buf[i].toDouble() * buf[i]
        val rms = sqrt(sum / n)
        noise = when {
            noise < 0 -> rms
            rms < noise -> 0.7 * noise + 0.3 * rms          // quiet chunk: follow down quickly
            else -> 0.995 * noise + 0.005 * rms             // loud chunk: creep up slowly
        }
        speech = if (rms > speech) rms else 0.998 * speech
        val wantBySpeech = if (speech > 1) target / speech else maxGain
        val wantByNoise = if (noise > 0.5) maxNoise / noise else maxGain
        val want = minOf(maxGain, wantBySpeech, wantByNoise).coerceAtLeast(1.0)
        gain = if (want < gain) want else 0.9 * gain + 0.1 * want   // drop at once (no clipping), rise gently
        if (gain <= 1.01) return
        for (i in 0 until n) buf[i] = (buf[i] * gain).toInt().coerceIn(-32767, 32767).toShort()
    }
}
