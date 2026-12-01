package com.paa.assistant.core.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Kaldi-style 80-band log mel filterbank, exactly as WeSpeaker feeds its ResNet34 speaker model (16 kHz, 25 ms
 * Hamming frames every 10 ms, pre-emphasis 0.97, DC removed, 512-point power spectrum, mel 20 Hz–8 kHz, then the
 * utterance mean subtracted). Checked against tools/spk_fbank_ref.py (FbankTest).
 */
object Fbank {
    private const val SR = 16000
    private const val WIN = 400
    private const val HOP = 160
    private const val NFFT = 512
    const val MELS = 80
    private const val PRE = 0.97
    private const val EPS = 1.1920929e-07

    private val window = DoubleArray(WIN) { 0.54 - 0.46 * cos(2 * PI * it / (WIN - 1)) }
    private val banks: Array<DoubleArray> by lazy { melBanks() }

    private fun mel(f: Double) = 1127.0 * ln(1.0 + f / 700.0)

    private fun melBanks(): Array<DoubleArray> {
        val bins = NFFT / 2
        val width = SR.toDouble() / NFFT
        val lo = mel(20.0); val hi = mel(SR / 2.0)
        val delta = (hi - lo) / (MELS + 1)
        return Array(MELS) { b ->
            val left = lo + b * delta; val center = lo + (b + 1) * delta; val right = lo + (b + 2) * delta
            DoubleArray(bins + 1) { k ->
                if (k == bins) 0.0 else {
                    val m = mel(width * k)
                    max(0.0, min((m - left) / (center - left), (right - m) / (right - center)))
                }
            }
        }
    }

    /** [pcm]: 16 kHz mono 16-bit samples → [frames][80], mean-normalised over the utterance. */
    fun compute(pcm: ShortArray): Array<FloatArray> {
        val n = if (pcm.size < WIN) 0 else 1 + (pcm.size - WIN) / HOP
        val out = Array(n) { DoubleArray(MELS) }
        val re = DoubleArray(NFFT); val im = DoubleArray(NFFT)
        val f = DoubleArray(WIN)
        for (i in 0 until n) {
            var mean = 0.0
            for (j in 0 until WIN) { f[j] = pcm[i * HOP + j].toDouble(); mean += f[j] }
            mean /= WIN
            for (j in 0 until WIN) f[j] -= mean
            for (j in WIN - 1 downTo 1) f[j] -= PRE * f[j - 1]
            f[0] -= PRE * f[0]
            java.util.Arrays.fill(re, 0.0); java.util.Arrays.fill(im, 0.0)
            for (j in 0 until WIN) re[j] = f[j] * window[j]
            fft(re, im)
            for (b in 0 until MELS) {
                val w = banks[b]
                var e = 0.0
                for (k in 0..NFFT / 2) if (w[k] != 0.0) e += w[k] * (re[k] * re[k] + im[k] * im[k])
                out[i][b] = ln(max(e, EPS))
            }
        }
        if (n > 0) for (b in 0 until MELS) {
            val m = out.sumOf { it[b] } / n
            for (i in 0 until n) out[i][b] -= m
        }
        return Array(n) { i -> FloatArray(MELS) { out[i][it].toFloat() } }
    }

    /** In-place radix-2 FFT (size a power of two). */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang); val wi = kotlin.math.sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]; val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val vi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k] = ur + vr; im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr; im[i + k + len / 2] = ui - vi
                    val ncr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
    }
}
