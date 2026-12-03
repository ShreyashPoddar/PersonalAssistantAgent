package com.paa.assistant.services

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Owner's rule (2026-12-03): PA answers only when spoken TO, never when people talk about it; "stop" mutes it. */
class PaAddressTest {
    @Test fun spokenTo() {
        listOf("PA, what is SRM about", "PA u know who is ahana", "Hi PA tell me panchayat date", "hey PA whats 2+2",
            "@PA call me", "PA call me", "what do you think, PA?", "kya hua PA?", "PAA, call me immediately", "oye PA sun")
            .forEach { assertTrue(it, GuestChat.addressed(it)) }
    }

    @Test fun talkedAbout() {
        listOf("Aaj toh PAA ka kaam mat kro", "If i see another PA msg, I'm gonna explode", "Baba bolche baba needs PAA",
            "Har baar apna naam sunke bakega kya ye", "Why tf is PA talking", "my PA set that reminder", "hihihi",
            "🤖 PA: Hi everyone")
            .forEach { assertFalse(it, GuestChat.addressed(it)) }
    }

    @Test fun stop() {
        listOf("PA stop", "PA STFU", "Isko chup karao bhai", "Bruh... Shut up", "Why tf is PA talking", "Pissing me off",
            "wth,, PA stop").forEach { assertTrue(it, GuestChat.stopsPa(it)) }
        listOf("PA what's 2+2", "PA call me", "Hello").forEach { assertFalse(it, GuestChat.stopsPa(it)) }
    }
}
