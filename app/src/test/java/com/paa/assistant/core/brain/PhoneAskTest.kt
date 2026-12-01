package com.paa.assistant.core.brain

import com.paa.assistant.core.brain.PhoneAsk.Doc
import com.paa.assistant.core.brain.PhoneAsk.Plan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneAskTest {
    private val day = 86_400_000L
    private val now = 100 * day
    private val docs = listOf(
        Doc("chats", now - 2 * day, "Rahul", "Rahul: bhai goa trip ke tickets book kar liye, 12 Dec ko nikalna hai"),
        Doc("chats", now - 1 * day, "Hackstreet Boys", "Amit: kal 5 baje meeting hai lab mein"),
        Doc("chats", now - 40 * day, "Rahul", "Rahul: trip cancel"),
        Doc("money", now - day, "RAHUL K", "paid ₹1500.0 via UPI"),
        Doc("sms", now - 3 * day, "from AX-ZOMATO", "Your order is out for delivery"),
        Doc("chats", now - day, "मम्मी", "मम्मी: शाम को दूध ले आना"),
    )

    @Test
    fun picksTheMatchingRecordsInTheWindow() {
        val p = Plan(listOf("trip", "ticket", "goa", "ट्रिप"), listOf("rahul"), setOf("chats"), 30)
        val got = PhoneAsk.pick(docs, p, now)
        assertEquals("Rahul", got.first().title)
        assertTrue(got.first().text.contains("goa"))
        assertTrue(got.none { it.text.contains("trip cancel") })   // 40 days ago: outside the window
        assertTrue(got.none { it.src == "money" })                 // not an asked source
    }

    @Test
    fun devanagariAndPeopleMatch() {
        val got = PhoneAsk.pick(docs, Plan(listOf("दूध"), listOf("मम्मी"), emptySet(), 7), now)
        assertEquals("मम्मी", got.single().title)
    }

    @Test
    fun personalQuestionsAreRecognised() {
        assertTrue(PhoneAsk.looksPersonal("Rahul ne kya bola trip ke baare mein?"))
        assertTrue(PhoneAsk.looksPersonal("who called me yesterday"))
        assertTrue(PhoneAsk.looksPersonal("मम्मी ने क्या कहा था"))
        assertFalse(PhoneAsk.looksPersonal("what is the capital of france"))
        assertTrue(PhoneAsk.offlineAnswer("x?", emptyList()) { "" }.startsWith("I couldn't find"))
    }
}
