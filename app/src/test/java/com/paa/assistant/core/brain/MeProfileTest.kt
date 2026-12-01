package com.paa.assistant.core.brain

import com.paa.assistant.core.brain.MeProfile.Found
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeProfileTest {
    private fun f(field: String, value: String, c: Double = 0.7, sens: Boolean = false, rep: Int? = null) =
        Found("Interests", field, value, c, sens, rep)

    @Test fun seenAgainGetsSurerAndRejectedStaysRejected() {
        val l = mutableListOf<MeProfile.Fact>()
        MeProfile.mergeInto(l, listOf(f("sport", "Cricket")), "chat", 1)
        MeProfile.mergeInto(l, listOf(f("sport", "cricket", 0.6)), "chat", 2)
        assertEquals(1, l.size); assertEquals(2, l[0].evidence); assertEquals(0.75, l[0].confidence, 1e-9)
        l[0] = l[0].copy(status = MeProfile.REJECTED)
        MeProfile.mergeInto(l, listOf(f("sport", "Cricket", 0.95)), "chat", 3)
        assertEquals(1, l.size); assertEquals(MeProfile.REJECTED, l[0].status)
    }

    @Test fun replacesOnlyGuessesNeverConfirmed() {
        val l = mutableListOf<MeProfile.Fact>()
        MeProfile.mergeInto(l, listOf(f("game", "Chess"), f("show", "A")), "chat", 1)
        l[1] = l[1].copy(status = MeProfile.CONFIRMED)
        MeProfile.mergeInto(l, listOf(f("game", "Go", rep = 1), f("show", "B", rep = 2)), "chat", 2)
        assertEquals("Go", l.first { it.id == 1 }.value)
        assertEquals("A", l.first { it.id == 2 }.value)           // confirmed kept…
        assertTrue(l.any { it.value == "B" && it.status == MeProfile.INFERRED })   // …the new guess waits for him
    }

    @Test fun sensitiveAndUnsureAreNotUsedUntilConfirmed() {
        val l = mutableListOf<MeProfile.Fact>()
        MeProfile.mergeInto(l, listOf(f("a", "x", 0.9, sens = true), f("b", "y", 0.4), f("c", "z", 0.9)), "chat", 1)
        val ctx = MeProfile.render(l, 500)
        assertFalse(ctx.contains("x")); assertFalse(ctx.contains("= y")); assertTrue(ctx.contains("c = z"))
        l[0] = l[0].copy(status = MeProfile.CONFIRMED)
        assertTrue(MeProfile.render(l, 500).contains("a = x"))
    }

    @Test fun roundTrip() {
        val l = mutableListOf<MeProfile.Fact>()
        MeProfile.mergeInto(l, listOf(f("sport", "Cricket")), "chat", 5)
        assertEquals(l, MeProfile.fromJson(MeProfile.toJson(l)))
    }
}
