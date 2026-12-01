package com.paa.assistant.core.audio

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class RoomGainTest {
    private fun chunk(amp: Double, seed: Int) = ShortArray(1600) { (amp * sin((it + seed) * 0.3)).toInt().toShort() }
    private fun rms(b: ShortArray) = kotlin.math.sqrt(b.sumOf { it.toDouble() * it } / b.size)

    @Test fun `quiet far speech is lifted to a normal level`() {
        val g = RoomGain()
        var last = 0.0
        repeat(80) { i ->
            val b = if (i % 4 == 0) chunk(3.0, i) else chunk(140.0, i)   // pauses with faint hiss, speech at ~100 RMS
            g.apply(b, b.size)
            if (i % 4 != 0) last = rms(b)
        }
        assertTrue("speech now $last", last > 1500)
    }

    @Test fun `loud speech is left alone and silence stays quiet`() {
        val g = RoomGain()
        repeat(40) { i -> val b = chunk(6000.0, i); g.apply(b, b.size) }
        assertTrue(g.gain < 1.2)
        val h = RoomGain()
        var noise = 0.0
        repeat(60) { i -> val b = chunk(40.0, i); h.apply(b, b.size); noise = rms(b) }
        assertTrue("hiss became $noise", noise < 400)
    }
}
