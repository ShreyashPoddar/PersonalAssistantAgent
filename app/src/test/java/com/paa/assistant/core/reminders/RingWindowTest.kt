package com.paa.assistant.core.reminders

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RingWindowTest {
    @Test fun dayWindow() {
        assertTrue(ReminderScheduler.inWindow(7, 7, 19)); assertTrue(ReminderScheduler.inWindow(18, 7, 19))
        assertFalse(ReminderScheduler.inWindow(19, 7, 19)); assertFalse(ReminderScheduler.inWindow(3, 7, 19))
    }
    @Test fun overnightWindow6pmTo8am() {
        for (h in listOf(18, 21, 23, 0, 3, 7)) assertTrue("$h", ReminderScheduler.inWindow(h, 18, 8))
        for (h in listOf(8, 12, 17)) assertFalse("$h", ReminderScheduler.inWindow(h, 18, 8))
    }
    @Test fun untilMidnightAndAllDay() {
        assertTrue(ReminderScheduler.inWindow(23, 7, 24)); assertFalse(ReminderScheduler.inWindow(2, 7, 24))
        assertTrue(ReminderScheduler.inWindow(3, 9, 9))
    }
}
