package com.paa.assistant.services

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TellsThemTest {
    @Test fun ownerTellsThemToUsePa() {
        listOf("Suno, ask PA who are you to me", "PA se pooch le", "message PA if you need anything", "try PA").forEach {
            assertTrue(it, GuestChat.TELLS_THEM.containsMatchIn(it))
        }
    }
    @Test fun ownerTalksToPa() {
        listOf("PA, summarize this for her", "PA introduce yourself", "PA tell him the address", "@PA translate that").forEach {
            assertFalse(it, GuestChat.TELLS_THEM.containsMatchIn(it))
        }
    }
}
