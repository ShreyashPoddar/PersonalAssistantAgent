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
    fun aiCallsOnlyOnTheOwnersCommand() {
        val a = Action.AiCall("123", "Rahul", "tell him I'm late")
        assertEquals(Verdict.Allow, Guard.decide(a, CommandSource.OWNER_UI, false, false, false, false, null))           // typed: no fingerprint
        assertEquals(Verdict.Allow, Guard.decide(a, CommandSource.OWNER_VOICE, false, false, false, true, null))        // owner's voice
        assertEquals(Verdict.Confirm(biometric = true), Guard.decide(a, CommandSource.OWNER_VOICE, false, false, false, false, null))  // unknown voice
        assertTrue(Guard.decide(a, CommandSource.SYSTEM_EVENT, false, false, false, false, null) is Verdict.Deny)
        assertTrue(Guard.decide(a, CommandSource.OWNER_UI, false, true, false, false, null) is Verdict.Deny)   // lockdown
    }

    @Test fun `more ways of asking for an AI call`() {
        assertEquals("Rahul", CallRequests.parseAiCall("PA, can you call Rahul and ask if he's free tomorrow")?.who)
        assertEquals("ask him if he's free", CallRequests.parseAiCall("Call Rahul, ask him if he's free")?.brief)
        assertEquals("ask whether the shop is open", CallRequests.parseAiCall("call the shop to ask whether the shop is open")?.brief)
        assertEquals("Mummy", CallRequests.parseAiCall("Mummy ko call karo aur pucho khana bana kya")?.who)
        assertNull(CallRequests.parseAiCall("call Rahul"))
        assertNull(CallRequests.parseAiCall("call me back later"))
        assertEquals("introduce yourself", CallRequests.parseAiCall("call stuti di and introduce yourself")?.brief)
        assertEquals("stuti di", CallRequests.parseAiCall("call stuti di and introduce yourself")?.who)
        assertNull(CallRequests.parseAiCall("call mom and dad"))
    }

    @Test fun `allow AI calls to everyone`() {
        assertEquals(true, CallRequests.parseAllowAll("allow AI calls to all my contacts"))
        assertEquals(true, CallRequests.parseAllowAll("Allow AI calls to everyone."))
        assertEquals(false, CallRequests.parseAllowAll("stop AI calls to everyone"))
        assertNull(CallRequests.parseAllowAll("allow AI calls to Rahul"))
    }

    @Test fun `call-back redirects`() {
        assertEquals("Asha Work" to "Asha Home", GuestCalls.parseRedirect("when Asha Work asks to call, call Asha Home"))
        assertEquals("Ravi" to "Ravi 2", GuestCalls.parseRedirect("If Ravi says call me, call Ravi 2 instead."))
        assertNull(GuestCalls.parseRedirect("call Ravi"))
    }
}
