package com.paa.assistant.core.skills

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestCallsOthersTest {
    @Test fun someoneElse() {
        assertTrue(GuestCalls.callsSomeoneElse("PA call karthik"))
        assertTrue(GuestCalls.callsSomeoneElse("PA call Naman"))
        assertTrue(GuestCalls.callsSomeoneElse("PA, Naman ko call karo"))
        assertTrue(GuestCalls.callsSomeoneElse("can you call him"))
    }

    @Test fun themselves() {
        assertFalse(GuestCalls.callsSomeoneElse("PA call me"))
        assertFalse(GuestCalls.callsSomeoneElse("PA, mujhe call karo"))
        assertFalse(GuestCalls.callsSomeoneElse("can you call me back please"))
        assertFalse(GuestCalls.callsSomeoneElse("PA call kab karega?"))
        assertFalse(GuestCalls.callsSomeoneElse("PA what's his phone number"))
        assertFalse(GuestCalls.callsSomeoneElse("PA whats 2+2"))
    }
}
