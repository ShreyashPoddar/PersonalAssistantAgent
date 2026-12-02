package com.paa.assistant.core.messaging

import org.junit.Assert.assertEquals
import org.junit.Test

class FirstNameTest {
    @Test fun labelsAfterTheNameAreDropped() {
        assertEquals("Naman", ContactResolver.firstName("Naman ECE"))
        assertEquals("Sarthak", ContactResolver.firstName("Sarthak SRM"))
        assertEquals("Riya", ContactResolver.firstName("Dr. Riya Sharma"))
        assertEquals("Aman", ContactResolver.firstName("Aman 🎸"))
        assertEquals("Kabir", ContactResolver.firstName("Kabir (Hostel)"))
    }
}
