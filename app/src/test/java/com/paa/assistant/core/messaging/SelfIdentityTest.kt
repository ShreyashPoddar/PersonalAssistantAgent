package com.paa.assistant.core.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfIdentityTest {
    @Test fun selfNameOnlyFromYouTitles() {
        assertEquals("Test Owner", SelfIdentity.selfName("Test Owner (You)"))
        assertEquals("Test Owner", SelfIdentity.selfName("  Test Owner ( you )  "))
        assertNull(SelfIdentity.selfName("(You)"))
        assertNull(SelfIdentity.selfName("You coming?"))
        assertNull(SelfIdentity.selfName("Youth Club"))
        assertNull(SelfIdentity.selfName("Test Owner (You) group"))
        assertNull(SelfIdentity.selfName(null))
    }

    @Test fun matchesByNameIgnoringCase() {
        assertTrue(SelfIdentity.matches(" test owner ", "Test Owner", null))
        assertFalse(SelfIdentity.matches("Test Owner 2", "Test Owner", null))
        assertFalse(SelfIdentity.matches("Test Owner", null, null))
    }

    @Test fun matchesByLastTenDigits() {
        val saved = SelfIdentity.digits("+91 98765 43210")
        assertEquals("9876543210", saved)
        assertTrue(SelfIdentity.matches("+91 98765 43210", null, saved))
        assertTrue(SelfIdentity.matches("098765-43210", null, saved))
        assertFalse(SelfIdentity.matches("+91 98765 43211", null, saved))
    }

    @Test fun shortNumbersNeverMatch() {
        assertFalse(SelfIdentity.matches("1234567", null, "1234567"))
        assertFalse(SelfIdentity.matches("Group 12", null, "9876543210"))
    }
}
