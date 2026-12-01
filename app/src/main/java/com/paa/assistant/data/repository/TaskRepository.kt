package com.paa.assistant.data.repository

import kotlinx.coroutines.sync.withLock

import android.content.Context
import androidx.glance.appwidget.GlanceAppWidgetManager
import com.paa.assistant.core.location.GeofenceManager
import com.paa.assistant.core.reminders.ReminderNotifier
import com.paa.assistant.core.reminders.ReminderScheduler
import com.paa.assistant.core.reminders.Recurrence
import com.paa.assistant.data.db.AppDatabase
import com.paa.assistant.data.models.MemoryFactEntity
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.services.ReminderReceiver
import com.paa.assistant.widget.TaskGlanceWidget
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Singleton

/**
 * TaskRepository — single source of truth for all task operations.
 *
 * Handles:
 *  - CRUD operations against Room DB
 *  - AlarmManager reminder scheduling
 *  - GeofenceManager hardware perimeter triggers
 *  - Glance widget invalidation after every state change
 *  - Memory fact management
 */
@Singleton
class TaskRepository @Inject constructor(
    @ApplicationContext val context: Context,
    private val db: AppDatabase,
    private val geofenceManager: GeofenceManager
) {
    private val taskDao = db.taskDao()
    private val memoryDao = db.memoryDao()

    // ── TASK CRUD ─────────────────────────────────────────────────────────────

    /** Once: pending tasks made before origins existed get their "where it was found" line. */
    suspend fun backfillOrigins() {
        val p = context.getSharedPreferences("paa_migrations", android.content.Context.MODE_PRIVATE)
        if (p.getBoolean("origins_v1", false)) return
        taskDao.getAllPending().filter { it.description.isNullOrBlank() }
            .forEach { taskDao.updateTask(com.paa.assistant.data.models.TaskOrigin.withOrigin(it)) }
        p.edit().putBoolean("origins_v1", true).apply()
    }

    private val dedupeLock = kotlinx.coroutines.sync.Mutex()

    /**
     * Owner's rule (2026-12-02): the same task said 2-3 times in a chat, or by different people, is ONE task. Applies to
     * everything PAA adds by itself (chats, calls, WhatsApp notes, Message yourself) — not to tasks the owner types into
     * PAA. Quick word match first; otherwise the laptop's AI compares with recent open tasks. A match keeps the
     * existing task (with the earlier real deadline) and returns its id.
     */
    private suspend fun findDuplicate(t: TaskEntity): TaskEntity? {
        val since = System.currentTimeMillis() - 14L * 86_400_000L
        val open = taskDao.getAllPending().filter { it.createdAt > since }.sortedByDescending { it.createdAt }.take(40)
        if (open.isEmpty()) return null
        // Owner's choice: the laptop's AI decides (word matching only if the laptop can't be reached)
        val s = com.paa.assistant.core.hub.HubSettings(context)
        val hub = s.pairing?.takeIf { s.enabled }?.let { com.paa.assistant.core.hub.HubClient(it) }
        val fmt = java.text.SimpleDateFormat("EEE d MMM h:mm a", java.util.Locale.ENGLISH)
        val i = hub?.sameTask(t.title, t.dueTimestamp?.let { fmt.format(java.util.Date(it)) },
            open.take(30).map { it.title to it.dueTimestamp?.let { d -> fmt.format(java.util.Date(d)) } })?.getOrNull()
        if (i != null) return open.getOrNull(i)
        return open.firstOrNull { com.paa.assistant.services.ChatTaskScheduler.isSameTask(norm(it.title), norm(t.title)) }
    }

    /** "500rs" / "Rs 500" / "₹500" → "500"; "send money" ≈ "pay". */
    private fun norm(title: String) = title.lowercase()
        .replace(Regex("(₹|rs\\.?|rupees?)\\s*(\\d+)"), "$2").replace(Regex("(\\d+)\\s*(rs|rupees?|/-)"), "$1")
        .replace(Regex("\\bsend (money|amount)\\b"), "pay")

    suspend fun createTask(newTask: TaskEntity): Long {
        val auto = newTask.sourceApp.isNotBlank() && !newTask.sourceApp.equals("paa", ignoreCase = true)
        if (auto) dedupeLock.withLock {
            val dup = runCatching { findDuplicate(newTask) }.getOrNull()
            if (dup != null) {
                val due = newTask.dueTimestamp?.takeIf { it > System.currentTimeMillis() }
                if (due != null && (dup.dueTimestamp == null || due < dup.dueTimestamp)) updateTask(dup.copy(dueTimestamp = due))
                com.paa.assistant.services.DetectionLog.add("system", "Tasks", "🔁 same task already listed — not added again")
                return dup.id
            }
            return insertNew(newTask)
        }
        return insertNew(newTask)
    }

    private suspend fun insertNew(newTask: TaskEntity): Long {
        val task = com.paa.assistant.data.models.TaskOrigin.withOrigin(newTask)   // every task says where it was found
        val id = taskDao.insertTask(task)
        val createdTask = task.copy(id = id)
        // Schedule alarm if due time is set
        if (task.dueTimestamp != null) {
            scheduleReminder(
                taskId = id,
                title = task.title,
                dueTimestamp = task.dueTimestamp,
                reminderMinutesBefore = task.reminderMinutesBefore
            )
        }
        // Register hardware geofence if location is set
        if (task.latitude != null && task.longitude != null) {
            geofenceManager.addGeofence(createdTask)
        }
        refreshWidget()
        return id
    }

    /**
     * Done. A repeating task moves to its next occurrence instead of closing.
     * @return true if it was a repeating task that moved on.
     */
    suspend fun completeTask(taskId: Long): Boolean {
        val task = taskDao.getById(taskId)
        val rule = task?.recurrenceRule?.takeIf { it.isNotBlank() }
        val next = rule?.let { Recurrence.next(it, task.dueTimestamp ?: System.currentTimeMillis()) }
        if (task != null && next != null) {
            updateTask(task.copy(dueTimestamp = next))
            return true
        }
        taskDao.updateStatus(taskId, "COMPLETED")
        cancelReminder(taskId)
        geofenceManager.removeGeofence(taskId)
        refreshWidget()
        return false
    }

    /** Repeating tasks whose deadline passed long ago (never ticked off) move to their next occurrence. */
    suspend fun advanceMissedRecurring(graceMs: Long = 12 * 3_600_000L) {
        val now = System.currentTimeMillis()
        taskDao.getOverdueTasks(now - graceMs).filter { !it.recurrenceRule.isNullOrBlank() }.forEach { t ->
            Recurrence.next(t.recurrenceRule!!, t.dueTimestamp!!, now)?.let { updateTask(t.copy(dueTimestamp = it)) }
        }
    }

    /** Moves a task to [due]: the one matching [titleHint], else the last one created/changed. */
    suspend fun rescheduleTask(titleHint: String?, due: Long): TaskEntity? {
        // Name given: exact substring first, else the pending task sharing the most words ("github repo" ~ "GitHub repository")
        val named = titleHint?.let { hint ->
            taskDao.searchByTitle(hint).firstOrNull() ?: run {
                val words = hint.lowercase().split(Regex("\\W+")).filter { it.length >= 3 }
                taskDao.getUpcomingTasks(100).maxByOrNull { t ->
                    val title = t.title.lowercase()
                    words.count { w -> title.contains(w) || title.split(Regex("\\W+")).any { it.startsWith(w) } }
                }?.takeIf { t -> words.any { w -> t.title.lowercase().contains(w) } }
            }
        }
        val task = named ?: taskDao.getLastTouchedPending() ?: return null
        val moved = task.copy(dueTimestamp = due)
        updateTask(moved)
        return moved
    }

    suspend fun completeTaskByTitleFuzzy(titleQuery: String): Boolean {
        val matches = taskDao.searchByTitle(titleQuery)
        return if (matches.isNotEmpty()) {
            completeTask(matches.first().id)
            true
        } else false
    }

    suspend fun deleteTask(taskId: Long) {
        taskDao.deleteById(taskId)
        cancelReminder(taskId)
        geofenceManager.removeGeofence(taskId)
        refreshWidget()
    }

    suspend fun deleteTaskByTitleFuzzy(titleQuery: String): Boolean {
        val matches = taskDao.searchByTitle(titleQuery)
        return if (matches.isNotEmpty()) {
            deleteTask(matches.first().id)
            true
        } else false
    }

    suspend fun updateTask(task: TaskEntity) {
        taskDao.updateTask(task.copy(updatedAt = System.currentTimeMillis()))
        if (task.dueTimestamp != null) {
            cancelReminder(task.id)
            scheduleReminder(task.id, task.title, task.dueTimestamp, task.reminderMinutesBefore)
        }
        if (task.latitude != null && task.longitude != null) {
            geofenceManager.removeGeofence(task.id)
            geofenceManager.addGeofence(task)
        }
        refreshWidget()
    }

    suspend fun getTaskById(taskId: Long): TaskEntity? = taskDao.getById(taskId)

    /** Deletes every pending task auto-detected from chats (and its alarms). Returns how many. */
    /** Every pending task that came from a chat, with or without a deadline. */
    suspend fun pendingChatTasks() = taskDao.getPendingChatTasks()

    suspend fun deleteAllChatTasks(): Int {
        val tasks = taskDao.getPendingChatTasks()
        tasks.forEach { deleteTask(it.id) }
        return tasks.size
    }

    /** The tasks a bulk command would touch. */
    suspend fun bulkTargets(chatOnly: Boolean) = if (chatOnly) taskDao.getPendingChatTasks() else taskDao.getAllPending()

    /** Deletes or completes every pending task (or only chat ones). Returns how many. */
    suspend fun applyBulk(bulk: com.paa.assistant.core.router.BulkTasks): Int {
        val tasks = bulkTargets(bulk.chatOnly)
        tasks.forEach { if (bulk.delete) deleteTask(it.id) else completeTask(it.id) }
        return tasks.size
    }

    suspend fun recreateAllGeofences() {
        geofenceManager.recreateAllGeofences()
    }

    // ── QUERIES ───────────────────────────────────────────────────────────────

    fun observePendingTasks(): Flow<List<TaskEntity>> = taskDao.observePendingTasks()

    fun observeTodayTasks(): Flow<List<TaskEntity>> {
        val dayStart = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
        }.timeInMillis
        val dayEnd = dayStart + 86_400_000L
        return taskDao.observeTodayTasks(dayStart, dayEnd)
    }

    suspend fun getUpcomingTasks(limit: Int = 5) = taskDao.getUpcomingTasks(limit)
    suspend fun getOverdueTasks() = taskDao.getOverdueTasks()

    // ── ALARMS ────────────────────────────────────────────────────────────────

    private fun scheduleReminder(
        taskId: Long,
        title: String,
        dueTimestamp: Long,
        reminderMinutesBefore: Int
    ) {
        val early = if (reminderMinutesBefore > 0) reminderMinutesBefore else ReminderScheduler.DEFAULT_EARLY_MINUTES
        ReminderScheduler.schedule(context, taskId, title, dueTimestamp, early)
    }

    private fun cancelReminder(taskId: Long) {
        ReminderScheduler.cancel(context, taskId)
        context.getSystemService(android.app.NotificationManager::class.java)
            .cancel(ReminderNotifier.notificationId(taskId))
    }

    // ── WIDGET REFRESH ────────────────────────────────────────────────────────

    private suspend fun refreshWidget() {
        try {
            val manager = GlanceAppWidgetManager(context)
            val ids = manager.getGlanceIds(TaskGlanceWidget::class.java)
            ids.forEach { id -> TaskGlanceWidget().update(context, id) }
        } catch (e: Exception) {
            // Widget may not be placed on homescreen yet — ignore
        }
    }

    // ── MEMORY FACTS ──────────────────────────────────────────────────────────

    suspend fun saveFact(topic: String, content: String) {
        memoryDao.insertFact(MemoryFactEntity(keyTopic = topic, factContent = content))
    }

    suspend fun deleteFact(id: Long) {
        memoryDao.deleteFact(id)
    }

    suspend fun getRecentFacts(limit: Int = 20): List<String> =
        memoryDao.getRecentFacts(limit).map { it.factContent }

    private suspend fun facts() = memoryDao.allFacts().map { com.paa.assistant.core.brain.PersonalMemory.Fact(it.id, it.keyTopic, it.factContent) }

    /** Facts to send with a cloud question: relevant first, never secrets (P5-T6). */
    suspend fun factsForCloud(query: String, k: Int = 8): List<String> =
        com.paa.assistant.core.brain.PersonalMemory.forCloud(facts(), query, k)

    /** Every remembered fact except secrets — for the owner's own "Me" context (OwnerContext). */
    suspend fun safeFactTexts(): List<String> =
        com.paa.assistant.core.brain.PersonalMemory.cloudSafe(facts()).map { "${it.topic}: ${it.content}" }

    /** Pending tasks due in [from, to]: (title, due, important) — for OwnerContext (schedule / busy status). */
    suspend fun upcomingForContext(from: Long, to: Long): List<Triple<String, Long?, Boolean>> =
        taskDao.getAllPending().filter { t -> t.dueTimestamp?.let { it in from..to } == true }
            .sortedBy { it.dueTimestamp }.map { Triple(it.title, it.dueTimestamp, it.priority >= 2) }

    /** "Forget all" in the memory card: really deletes every fact. */
    suspend fun deleteAllFacts() = memoryDao.deleteAllFacts()

    /** "remember that …" / "what do you remember about …" / "forget …", handled on the phone; null = not one. */
    suspend fun memoryCommand(text: String, revealSecrets: Boolean = true): String? {
        val pm = com.paa.assistant.core.brain.PersonalMemory
        return when (val c = pm.parse(text) ?: return null) {
            is com.paa.assistant.core.brain.PersonalMemory.Command.Remember -> {
                saveFact(c.topic, c.content)
                "Okay, I'll remember that." + if (c.topic == "Secrets") " It stays on this phone and is never sent to the cloud." else ""
            }
            is com.paa.assistant.core.brain.PersonalMemory.Command.Recall ->   // secrets aren't read out to whoever is near a locked phone
                pm.recallText(if (revealSecrets) facts() else pm.cloudSafe(facts()), c.about)
            is com.paa.assistant.core.brain.PersonalMemory.Command.Forget -> {
                val f = pm.relevant(facts(), c.about, 1).firstOrNull() ?: return "I don't remember anything about ${c.about}."
                memoryDao.deleteFact(f.id)
                "Forgotten: ${f.content}"
            }
            com.paa.assistant.core.brain.PersonalMemory.Command.ForgetAll ->
                "To forget everything, tap \"Forget all\" in the memory card — I ask there so it can't happen by mistake."
        }
    }

    fun observeAllFacts(): Flow<List<MemoryFactEntity>> = memoryDao.observeAllFacts()

    fun observeAllFiles(): Flow<List<com.paa.assistant.data.models.FileIndexEntity>> =
        db.fileIndexDao().observeAllFiles()
}
