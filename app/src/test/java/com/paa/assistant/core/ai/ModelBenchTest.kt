package com.paa.assistant.core.ai

import com.paa.assistant.core.ai.ModelBench.Run
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelBenchTest {
    @Test
    fun summaryAndBattery() {
        val m = 60_000L
        // 10 runs 5 min apart on battery, 1% per run; one charging run (null) is left out of the battery estimate
        val runs = (0 until 10).map { Run(it * 5 * m, 10_000L + it * 1000, 900 + it, 90 - it) } + Run(60 * m, 50_000, 1200, null)
        val s = ModelBench.summarize(runs)!!
        assertEquals(11, s.runs)
        assertEquals(15_000L, s.medianMs)
        assertEquals(19_000L, s.p90Ms)
        assertEquals(1200, s.peakMb)
        assertEquals(100.0, s.batteryPer100!!, 0.01)
        assertEquals(runs[3], ModelBench.decode(ModelBench.encode(runs[3])))
        assertEquals(runs[10], ModelBench.decode(ModelBench.encode(runs[10])))
        assertNull(ModelBench.summarize(emptyList()))
        assertNull(ModelBench.summarize(runs.take(3))!!.batteryPer100)   // too few pairs to say
    }
}
