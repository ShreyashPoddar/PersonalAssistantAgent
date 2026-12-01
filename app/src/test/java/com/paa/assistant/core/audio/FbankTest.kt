package com.paa.assistant.core.audio

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/** Same chirp as tools/spk_fbank_ref.py; values must match its numpy Kaldi fbank. */
class FbankTest {
    @Test
    fun matchesNumpyReference() {
        val ref = JSONObject(File("src/test/resources/fbank_ref.json").readText())
        val sr = 16000
        val pcm = ShortArray(sr / 2) { i ->
            val t = i.toDouble() / sr
            val v = 0.3 * sin(2 * PI * (200 + 1500 * t) * t) + 0.05 * sin(2 * PI * 3100 * t)
            Math.round(v * 32768).toInt().coerceIn(-32768, 32767).toShort()
        }
        val fb = Fbank.compute(pcm)
        assertEquals(ref.getInt("frames"), fb.size)
        val rows = ref.getJSONObject("rows")
        for (r in rows.keys()) {
            val want = rows.getJSONArray(r)
            for (b in 0 until Fbank.MELS) assertEquals("row $r band $b", want.getDouble(b), fb[r.toInt()][b].toDouble(), 0.02)
        }
    }
}
