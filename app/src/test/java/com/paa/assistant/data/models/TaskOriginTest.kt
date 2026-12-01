package com.paa.assistant.data.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskOriginTest {
    @Test fun `chat task names the person and quotes the message`() {
        val d = TaskOrigin.describe(TaskEntity(title = "Send notes", sourceApp = "WhatsApp (Rahul)", sourceMessage = "bhai notes bhej dena kal tak"))
        assertTrue(d, d.startsWith("Found in a WhatsApp/chat message from Rahul"))
        assertTrue(d, d.contains("“bhai notes bhej dena kal tak”"))
    }

    @Test fun `own tasks and kept descriptions`() {
        assertTrue(TaskOrigin.describe(TaskEntity(title = "x")).startsWith("Added by you in PAA"))
        assertEquals("mine", TaskOrigin.withOrigin(TaskEntity(title = "x", description = "mine")).description)
        assertTrue(TaskOrigin.describe(TaskEntity(title = "x", sourceApp = "WhatsApp (via PAA)")).startsWith("Message someone left"))
    }
}
