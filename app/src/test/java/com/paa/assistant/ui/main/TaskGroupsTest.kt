package com.paa.assistant.ui.main

import com.paa.assistant.data.models.TaskEntity
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

class TaskGroupsTest {
    private val now = Calendar.getInstance().apply { set(2026, Calendar.NOVEMBER, 29, 10, 0, 0) }.timeInMillis
    private fun at(day: Int, hour: Int) = Calendar.getInstance().apply { set(2026, Calendar.NOVEMBER, day, hour, 0, 0) }.timeInMillis

    @Test fun sectionsInOrderAndEmptyOnesDropped() {
        val tasks = listOf(
            TaskEntity(id = 1, title = "later", dueTimestamp = at(30, 0) + 3 * 86_400_000L),
            TaskEntity(id = 2, title = "no date"),
            TaskEntity(id = 3, title = "overdue", dueTimestamp = at(28, 18)),
            TaskEntity(id = 4, title = "today", dueTimestamp = at(29, 18)),
            TaskEntity(id = 5, title = "tomorrow", dueTimestamp = at(30, 9)),
        )
        val g = TaskGroups.of(tasks, now)
        assertEquals(listOf("Overdue", "Today", "Tomorrow", "Later", "No date"), g.map { it.first })
        assertEquals(listOf("today"), g[1].second.map { it.title })
    }

    @Test fun onlyNoDate() {
        assertEquals(listOf("No date"), TaskGroups.of(listOf(TaskEntity(id = 1, title = "x")), now).map { it.first })
    }
}
