package com.paa.assistant.core.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BulkTasksTest {
    @Test fun bulkCommands() {
        assertEquals(BulkTasks(delete = true, chatOnly = false), BulkTasks.parse("Remove all tasks"))
        assertEquals(BulkTasks(delete = true, chatOnly = false), BulkTasks.parse("saare tasks hata do"))
        assertEquals(BulkTasks(delete = true, chatOnly = true), BulkTasks.parse("delete all WhatsApp tasks"))
        assertEquals(BulkTasks(delete = false, chatOnly = false), BulkTasks.parse("mark all tasks done"))
        assertEquals(BulkTasks(delete = false, chatOnly = false), BulkTasks.parse("sab kaam ho gaye"))
    }

    @Test fun singleTaskCommandsAreNotBulk() {
        assertNull(BulkTasks.parse("remove the dentist task"))
        assertNull(BulkTasks.parse("delete call mom reminder"))
        assertNull(BulkTasks.parse("list all tasks"))
        assertNull(BulkTasks.parse("remind me to call all friends"))
    }

    @Test fun confirmation() {
        assertTrue(BulkTasks.isYes("Yes"))
        assertTrue(BulkTasks.isYes("haan kar do"))
        assertFalse(BulkTasks.isYes("no"))
        listOf("ok wait no", "haan nahi", "yes but don't", "ok cancel it", "ha mat karo", "okay stop").forEach {
            assertFalse(it, BulkTasks.isYes(it))
        }
        assertTrue(BulkTasks.isYes("okay do it"))
        assertNull(BulkTasks(delete = true, chatOnly = false).question(0))
        assertEquals("Deleted 3 pending tasks.", BulkTasks(delete = true, chatOnly = false).done(3))
    }
}
