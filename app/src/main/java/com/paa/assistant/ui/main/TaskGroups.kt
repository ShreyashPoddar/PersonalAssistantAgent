package com.paa.assistant.ui.main

import com.paa.assistant.data.models.TaskEntity
import java.util.Calendar

/** Tasks tab sections: Overdue, Today, Tomorrow, Later, No date (empty ones left out; order kept inside each). */
object TaskGroups {
    fun of(tasks: List<TaskEntity>, now: Long = System.currentTimeMillis()): List<Pair<String, List<TaskEntity>>> {
        val cal = Calendar.getInstance().apply {
            timeInMillis = now; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val endToday = cal.apply { add(Calendar.DAY_OF_YEAR, 1) }.timeInMillis
        val endTomorrow = cal.apply { add(Calendar.DAY_OF_YEAR, 1) }.timeInMillis
        val groups = linkedMapOf<String, MutableList<TaskEntity>>(
            "Overdue" to mutableListOf(), "Today" to mutableListOf(), "Tomorrow" to mutableListOf(),
            "Later" to mutableListOf(), "No date" to mutableListOf()
        )
        for (t in tasks.sortedBy { it.dueTimestamp ?: Long.MAX_VALUE }) {
            val due = t.dueTimestamp
            val key = when {
                due == null -> "No date"
                due < now -> "Overdue"
                due < endToday -> "Today"
                due < endTomorrow -> "Tomorrow"
                else -> "Later"
            }
            groups.getValue(key) += t
        }
        return groups.filterValues { it.isNotEmpty() }.toList()
    }
}
