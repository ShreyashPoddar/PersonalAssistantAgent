package com.paa.assistant.core.brain

import com.paa.assistant.data.models.ChatLineEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class PaThreadTest {
    private fun row(id: Long, line: String, at: Long) = ChatLineEntity(id = id, chatKey = PaThread.KEY, line = line, createdAt = at)

    @Test fun pairsRecentTurnsOldestFirst() {
        val now = 10_000_000L
        val rows = listOf(   // newest first, like the DAO
            row(6, "PA: Done, 7 pm.", now - 1_000),
            row(5, "You: make it 7", now - 2_000),
            row(4, "PA: Reminder set for 6 pm.", now - 60_000),
            row(3, "You: remind me to call mom at 6", now - 61_000),
            row(2, "PA: Hi!", now - 2 * 3_600_000L),     // older than the window: a past conversation
            row(1, "You: hi", now - 2 * 3_600_000L - 1),
        )
        assertEquals(listOf("remind me to call mom at 6" to "Reminder set for 6 pm.", "make it 7" to "Done, 7 pm."),
            PaThread.turns(rows, now))
    }

    @Test fun unansweredQuestionIsNotATurn() {
        val now = 1_000_000L
        assertEquals(emptyList<Pair<String, String>>(), PaThread.turns(listOf(row(1, "You: hello?", now)), now))
    }

    @Test fun piecesAndTwoLineRepliesStayInOneTurn() {
        val now = 1_000_000L
        val rows = listOf(   // newest first
            row(5, "PA: Want a reminder too?", now - 1_000),
            row(4, "PA: Added: call mom at 6 pm.", now - 2_000),
            row(3, "You: at 6", now - 3_000),
            row(2, "You: to call mom", now - 4_000),
            row(1, "You: add a task", now - 5_000),
        )
        assertEquals(listOf("add a task\nto call mom\nat 6" to "Added: call mom at 6 pm.\nWant a reminder too?"),
            PaThread.turns(rows, now))
    }

    @Test fun keepsOnlyTheLastTurns() {
        val now = 1_000_000L
        val rows = (1..20).flatMap { i -> listOf(row(2L * i, "PA: a$i", now - 100 + i), row(2L * i - 1, "You: q$i", now - 100 + i)) }.reversed()
        assertEquals(3, PaThread.turns(rows, now, max = 3).size)
        assertEquals("q20" to "a20", PaThread.turns(rows, now, max = 3).last())
    }
}
