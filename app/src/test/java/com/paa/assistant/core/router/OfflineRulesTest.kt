package com.paa.assistant.core.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** RELIABILITY_PLAN §5: the phone's rules add, alarm, list or answer; they never change an existing task. */
class OfflineRulesTest {
    private val parser = LocalTaskParser()

    @Test fun `rule reschedule is refused`() {
        val r = parser.parse("move the dbms assignment to 5 pm")
        assertEquals(LocalIntent.RESCHEDULE_TASK, r.intent)
        assertEquals(OfflineRules.REPLY, OfflineRules.refusal(r))
    }

    @Test fun `rule complete and delete are refused`() {
        listOf(LocalIntent.COMPLETE_TASK, LocalIntent.DELETE_TASK).forEach {
            assertNotNull(OfflineRules.refusal(LocalParseResult(it, "dbms assignment", rawInput = "x")))
        }
    }

    @Test fun `adding listing and alarms still run offline`() {
        val add = parser.parse("remind me to submit the dbms assignment at 5 pm")
        assertEquals(LocalIntent.CREATE_TASK, add.intent)
        assertNull(OfflineRules.refusal(add))
        listOf(LocalIntent.LIST_TASKS, LocalIntent.QUERY_AGENDA, LocalIntent.SET_TIMER, LocalIntent.PLAN_TASKS).forEach {
            assertNull(OfflineRules.refusal(LocalParseResult(it, rawInput = "x")))
        }
    }

    @Test fun `the reply never claims a change`() {
        val reply = OfflineRules.REPLY.lowercase()
        listOf("done", "moved", "deleted", "updated", "completed").forEach { assert(it !in reply) { it } }
    }
}
