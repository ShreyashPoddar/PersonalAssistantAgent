package com.paa.assistant.core.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The asset trained by train/train_gate.py; scores must match the Python ones it printed. */
class TaskGateTest {
    private val gate = TaskGate.fromJson(File("src/main/assets/task_gate.json").readText())

    @Test
    fun matchesTrainingScores() {
        val g = assertNotNullGate()
        assertEquals(0.3626f, g.score("ok"), 0.002f)
        assertEquals(0.9996f, g.score("kal 5 baje tak notes bhej dena"), 0.002f)
        assertEquals(0.0087f, g.score("Your OTP is 123456"), 0.002f)
        assertEquals(0.9887f, g.score("bhai assignment submit kar dena kal tak"), 0.002f)
        assertTrue(g.pass("kal 5 baje tak notes bhej dena"))
        assertTrue(!g.pass("Your OTP is 123456"))
    }

    @Test
    fun hashMatchesPython() {
        assertEquals(0x811C9DC5.toInt(), TaskGate.fnv1a(""))
        assertEquals(0xE40C292C.toInt(), TaskGate.fnv1a("a"))   // FNV-1a 32-bit reference value
        assertNull(TaskGate.fromJson("{}"))
    }

    private fun assertNotNullGate(): TaskGate { assertNotNull(gate); return gate!! }
}
