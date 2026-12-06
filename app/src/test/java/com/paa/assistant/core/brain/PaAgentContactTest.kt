package com.paa.assistant.core.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PaAgentContactTest {
    @Test fun upiPayeeNumbers() {
        assertEquals("9800000001", PaAgent.upiDigits("919800000001 Axis Bank"))
        assertEquals("9800000001", PaAgent.upiDigits("9800000001@ybl"))
        assertEquals("9800000001", PaAgent.upiDigits("+91-98000 00001"))
        assertEquals("9800000001", PaAgent.upiDigits("VPA 919800000001@axl"))
        assertNull(PaAgent.upiDigits("SWIGGY"))
        assertNull(PaAgent.upiDigits("A/c XX4411 Ref 432112345678"))   // a UPI ref is not a phone number
        assertNull(PaAgent.upiDigits("1234567890"))                    // Indian mobiles start 6-9
        assertNull(PaAgent.upiDigits(null))
    }

    @Test fun contactNameForPayee() {
        val names = mapOf("9800000001" to "Ramesh Cook")
        assertEquals("Ramesh Cook", PaAgent.contactFor("919800000001 Axis Bank", names))
        assertNull(PaAgent.contactFor("919800000002 Axis Bank", names))
        assertNull(PaAgent.contactFor("RAPIDO", names))
    }
}
