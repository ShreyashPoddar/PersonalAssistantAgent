package com.paa.assistant.services

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AddressesOwnerTest {
    private val me = listOf("riya", "riyu")
    private fun yes(t: String) = assertTrue(t, GuestChat.addressesOwner(t, me))
    private fun no(t: String) = assertFalse(t, GuestChat.addressesOwner(t, me))

    @Test fun talkingToTheOwner() {
        yes("Riya, are you coming tonight?")
        yes("riya bhai notes bhej de")
        yes("hey Riya! call me")
        yes("hi riya kab free hai")
        yes("are you coming, Riya?")
        yes("@Riya see this")
        yes("Riyu: urgent")
    }

    @Test fun talkingAboutTheOwnerIsStillForPa() {
        no("is Riya coming tonight?")
        no("tell Riya to call me")
        no("when will riya be free")
        no("ok thanks")
        no("PA, where is Riya")
    }
}
