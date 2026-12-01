package com.paa.assistant.services

import org.junit.Assert.assertEquals
import org.junit.Test

class GuestFormatTest {
    @Test fun `robot first and group member's name`() {
        assertEquals("🤖 Sure, I'll tell him.", GuestChat.signed("Sure, I'll tell him.", null))
        assertEquals("🤖 Ravi, sure, I'll tell him.", GuestChat.signed("sure, I'll tell him.", "Ravi"))
        assertEquals("🤖 Already signed", GuestChat.signed("🤖 Already signed", null))
    }
}
