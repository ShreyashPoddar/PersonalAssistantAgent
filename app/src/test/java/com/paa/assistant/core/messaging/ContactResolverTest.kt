package com.paa.assistant.core.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactResolverTest {
    private fun c(name: String, n: Int) = Contact(name, "+9198765432%02d".format(n))

    @Test fun toE164_indianNumbers() {
        assertEquals("+919876543210", ContactResolver.toE164("98765 43210"))
        assertEquals("+919876543210", ContactResolver.toE164("098765 43210"))
        assertEquals("+919876543210", ContactResolver.toE164("+91 98765-43210"))
        assertEquals("+919876543210", ContactResolver.toE164("919876543210"))
        assertEquals("+919876543210", ContactResolver.toE164("0091 98765 43210"))
        assertEquals("+14155550100", ContactResolver.toE164("+1 (415) 555-0100"))
    }

    @Test fun toE164_rejectsShortCodes() {
        assertNull(ContactResolver.toE164("121"))
        assertNull(ContactResolver.toE164("57575"))
        assertNull(ContactResolver.toE164(""))
    }

    @Test fun rank_exactBeatsPrefixBeatsWordBeatsContains() {
        val all = listOf(c("Test Aman", 1), c("Aman", 2), c("Amandeep X", 3), c("Saman", 4))
        assertEquals(listOf("Aman"), ContactResolver.rank(all, "aman").map { it.name })
        assertEquals(listOf("Amandeep X"), ContactResolver.rank(all - all[1], "aman").map { it.name })
        assertEquals(listOf("Test Aman"), ContactResolver.rank(listOf(all[0], all[3]), "aman").map { it.name })
        assertEquals(listOf("Saman"), ContactResolver.rank(listOf(all[3]), "aman").map { it.name })
    }

    @Test fun rank_returnsOnlyTheTopTierShortestFirst() {
        val all = listOf(c("Kavi Test Long", 1), c("Kavi T", 2), c("Other", 3))
        assertEquals(listOf("Kavi T", "Kavi Test Long"), ContactResolver.rank(all, "kavi").map { it.name })
    }

    @Test fun rank_blankOrNoMatchIsEmpty() {
        val all = listOf(c("Aman", 1))
        assertTrue(ContactResolver.rank(all, "  ").isEmpty())
        assertTrue(ContactResolver.rank(all, "zed").isEmpty())
    }

    @Test fun whichOne_listsOptions() {
        val two = ContactResolver.Pick.Many("aman", listOf(c("Aman A", 1), c("Aman B", 2)))
        assertEquals("Which Aman do you mean: Aman A or Aman B?", ContactResolver.whichOne(two))
        val three = ContactResolver.Pick.Many("aman", listOf(c("Aman A", 1), c("Aman B", 2), c("Aman C", 3)))
        assertEquals("Which Aman do you mean: Aman A, Aman B or Aman C?", ContactResolver.whichOne(three))
    }

    @Test fun whichOne_capsAtFive() {
        val many = ContactResolver.Pick.Many("aman", (1..7).map { c("Aman $it", it) })
        assertTrue(ContactResolver.whichOne(many).endsWith("Aman 4 or Aman 5?"))
    }
}
