package com.paa.assistant.services

import org.junit.Assert.assertEquals
import org.junit.Test

class GuestFormatTest {
    @Test fun `robot first and group member's name`() {
        assertEquals("🤖 Sure, I'll tell him.", GuestChat.signed("Sure, I'll tell him.", null))
        assertEquals("🤖 Ravi, sure, I'll tell him.", GuestChat.signed("sure, I'll tell him.", "Ravi"))
        assertEquals("🤖 Already signed", GuestChat.signed("🤖 Already signed", null))
        // the model's own greeting is dropped, so the name shows once
        assertEquals("🤖 Karthik, I'm Shreyash's assistant.", GuestChat.signed("Karthik, I'm Shreyash's assistant.", "Karthik SRM"))
        assertEquals("🤖 Karthik, I'm here.", GuestChat.signed("Hi Karthik! I'm here.", "Karthik SRM"))
        assertEquals("🤖 Naman, Naman is a nice name.", GuestChat.signed("Naman is a nice name.", "Naman ECE"))
    }
}
