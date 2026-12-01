package com.paa.assistant.core.skills

import com.paa.assistant.core.agent.Action
import com.paa.assistant.core.agent.CommandSource
import com.paa.assistant.core.agent.Guard
import com.paa.assistant.core.agent.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallRequestsTest {
    @Test
    fun parsesAiCallsButNotPlainCalls() {
        assertEquals(CallRequests.AiCall("Rahul", "tell him I'll be 10 minutes late"),
            CallRequests.parseAiCall("call Rahul and tell him I'll be 10 minutes late"))
        assertEquals(CallRequests.AiCall("papa", "bolo ki main 8 baje tak aaunga"),
            CallRequests.parseAiCall("papa ko call karke bolo ki main 8 baje tak aaunga"))
        assertEquals("ask if they're open till 11", CallRequests.parseAiCall("call the restaurant and ask if they're open till 11")!!.brief)
        assertNull(CallRequests.parseAiCall("call Rahul"))
        assertEquals(true to "rahul", CallRequests.parseAllow("allow AI calls to Rahul"))
        assertEquals(false to "rahul", CallRequests.parseAllow("stop AI calls to Rahul"))
        assertEquals("+919876543210", CallRequests.dictatedNumber("+91 98765 43210"))
    }

    @Test
    fun everyAiCallNeedsTheFingerprintAndTheOwner() {
        val a = Action.AiCall("123", "Rahul", "tell him I'm late")
        assertEquals(Verdict.Confirm(biometric = true), Guard.decide(a, CommandSource.OWNER_UI, true, false, false, true, null, true))
        assertTrue(Guard.decide(a, CommandSource.SYSTEM_EVENT, false, false, false, false, null) is Verdict.Deny)
        assertTrue(Guard.decide(a, CommandSource.OWNER_UI, false, true, false, false, null) is Verdict.Deny)   // lockdown
    }
}
