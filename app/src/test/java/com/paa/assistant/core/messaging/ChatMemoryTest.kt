package com.paa.assistant.core.messaging

import com.paa.assistant.core.messaging.ChatMemory.Mem
import com.paa.assistant.core.messaging.ChatMemory.Note
import com.paa.assistant.core.messaging.ChatMemory.Turn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMemoryTest {
    private val day = 86_400_000L
    private val now = 100 * day

    @Test fun oldNotesAndMessagesGoButTheLastFewStay() {
        val m = Mem()
        m.notes += Note("old talk", now - 5 * day)
        m.notes += Note("recent talk", now - 1 * day)
        repeat(10) { m.turns += Turn(if (it % 2 == 0) "them" else "paa", "msg $it", now - 10 * day + it) }
        m.folded = 10
        ChatMemory.prune(m, now)
        assertEquals(listOf("recent talk"), m.notes.map { it.text })
        assertEquals(ChatMemory.KEEP_LAST, m.turns.size)          // all 10 are old, the last 6 still stay
        assertEquals("msg 9", m.turns.last().text)
        assertEquals(6, m.folded)
    }

    @Test fun conversationEndsAfterQuietGap() {
        val m = Mem()
        m.turns += Turn("them", "hi", now - ChatMemory.END_GAP_MS - 1)
        assertTrue(ChatMemory.ended(m, now))
        m.folded = 1                                                // already in a note
        assertFalse(ChatMemory.ended(m, now))
        m.turns += Turn("them", "again", now - 1000)
        assertFalse(ChatMemory.ended(m, now))
    }

    @Test fun shrinksBeforeTheWindowFills() {
        val m = Mem()
        repeat(ChatMemory.MAX_TURNS) { m.turns += Turn("them", "x", now) }
        assertFalse(ChatMemory.overflowing(m))
        m.turns += Turn("paa", "y", now)
        assertTrue(ChatMemory.overflowing(m))
        val big = Mem(); big.turns += Turn("them", "z".repeat(ChatMemory.MAX_CHARS + 1), now)
        assertTrue(ChatMemory.overflowing(big))
    }

    @Test fun neverOverflowsWhenLaptopIsAway() {
        val m = Mem()
        repeat(100) { m.turns += Turn("them", "m$it", now) }
        ChatMemory.prune(m, now)
        assertEquals(40, m.turns.size)
        assertEquals("m99", m.turns.last().text)
    }

    @Test fun savedFormRoundTrips() {
        val m = Mem(); m.notes += Note("asked about dinner", now); m.turns += Turn("them", "ok", now); m.folded = 1
        val back = ChatMemory.fromJson(ChatMemory.toJson(m))
        assertEquals("asked about dinner", back.notes.single().text)
        assertEquals(1, back.folded)
        val h = ChatMemory.render(back)
        assertEquals("summary", h.getJSONObject(0).getString("who"))
        assertEquals("them", h.getJSONObject(1).getString("who"))
    }
}
