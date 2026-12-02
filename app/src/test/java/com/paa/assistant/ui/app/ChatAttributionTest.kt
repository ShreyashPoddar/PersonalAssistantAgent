package com.paa.assistant.ui.app

import com.paa.assistant.data.models.ChatLineEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatAttributionTest {
    private fun row(line: String, at: Long, group: Boolean = false) = ChatLineEntity(chatKey = "WHATSAPP|Hostel Gang", line = line, createdAt = at, isGroup = group)

    @Test fun whoSaidWhat() {
        val out = ChatsViewModel.attribute(listOf(
            row("Aman: notes bhej", 1_000),
            row("You: kal dunga", 2_000),
            row("You: 🤖 He's in a lab till 6", 3_000),
            row("PA: I'll let him know", 4_000),
            row("Hostel Gang: someone joined", 5_000, true),
            row("no prefix at all", 6_000, true),
        ), "Hostel Gang", group = true)
        assertEquals(listOf(Who.THEM, Who.YOU, Who.PA, Who.PA, Who.THEM, Who.THEM), out.map { it.who })
        assertEquals("Aman", out[0].name)
        assertEquals("He's in a lab till 6", out[2].text)
        assertEquals("Someone", out[4].name)
        assertEquals("Someone", out[5].name)
    }

    @Test fun sameMessageTwiceShownOnce() {
        val out = ChatsViewModel.attribute(listOf(row("Aman: hi", 1_000), row("Aman: hi", 60_000), row("Aman: hi", 10 * 60_000L)), "Aman", false)
        assertEquals(2, out.size)
    }
}
