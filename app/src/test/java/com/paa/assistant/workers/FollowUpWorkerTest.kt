package com.paa.assistant.workers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Chat name parsing for follow-up nudges: groups must never be treated as a person (no "Open chat" DM). */
class FollowUpWorkerTest {
    private fun chat(s: String) = FollowUpWorker.chatOf(s)

    @Test fun personalChat() {
        assertEquals(FollowUpWorker.Chat("Rahul", false), chat("WhatsApp (Rahul)"))
    }

    @Test fun ownMessage() {
        assertEquals(FollowUpWorker.Chat("Rahul", false), chat("WhatsApp (your message to Rahul)"))
        assertNull(chat("WhatsApp (your message)"))
        assertNull(chat("WhatsApp (your message to )"))
    }

    @Test fun groupIsMarkedGroup() {
        assertEquals(FollowUpWorker.Chat("GOA", true), chat("WhatsApp (Praveen in GOA)"))
        assertEquals(FollowUpWorker.Chat("ECE 3rd yr", true), chat("WhatsApp (Ravi in ECE 3rd yr)"))
    }

    @Test fun groupNameWithInKeepsWholeName() {
        assertEquals(FollowUpWorker.Chat("Friends in Chennai", true), chat("WhatsApp (Asha in Friends in Chennai)"))
    }

    @Test fun nothingToName() {
        assertNull(chat("WhatsApp"))
        assertNull(chat("WhatsApp (a group)"))
        assertNull(chat(""))
    }
}
