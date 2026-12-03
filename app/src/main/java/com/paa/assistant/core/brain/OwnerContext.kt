package com.paa.assistant.core.brain

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.provider.CalendarContract
import com.paa.assistant.core.profile.UserProfile
import com.paa.assistant.data.repository.TaskRepository
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Everything PAA knows about the owner, in one place ("context window of me"): who they are (profile), what they told
 * PAA to remember (memory, secrets left out), what's coming up (tasks + calendar, next 24 h) and right now.
 * Used only when PAA helps the OWNER (sent only to the owner's own laptop). Never given to other people's replies:
 * those only ever get [status] — a busy/free category with no details.
 */
object OwnerContext {
    private val EXAM = Regex("\\b(exam|test|viva|quiz|mid ?sem|end ?sem|paper|practical|lab exam|interview)\\b", RegexOption.IGNORE_CASE)

    suspend fun build(ctx: Context, repo: TaskRepository, maxChars: Int = 5000): String {
        val now = System.currentTimeMillis()
        val fmt = SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH)
        val b = StringBuilder()
        b.append("About the owner\n")
        b.append("- Names: ").append(UserProfile.names.joinToString(", ")).append('\n')
        b.append("- Graduating: ").append(UserProfile.GRADUATION_YEAR).append('\n')
        if (UserProfile.hackathonGroups.isNotEmpty()) b.append("- Team groups: ").append(UserProfile.hackathonGroups.joinToString(", ")).append('\n')
        val facts = runCatching { repo.safeFactTexts() }.getOrDefault(emptyList())
        if (facts.isNotEmpty()) {
            b.append("\nRemembered (told to PAA)\n")
            facts.forEach { b.append("- ").append(it).append('\n') }
        }
        val me = runCatching { MeProfile.context(ctx, 1500) }.getOrDefault("")
        if (me.isNotBlank()) b.append("\nLearned about the owner (from his chats and screen)\n").append(me)
        val soon = runCatching { repo.upcomingForContext(now, now + 24 * 3_600_000L) }.getOrDefault(emptyList())
        if (soon.isNotEmpty()) {
            b.append("\nNext 24 hours (tasks)\n")
            soon.take(15).forEach { (title, at) -> b.append("- ").append(at?.let { fmt.format(Date(it)) + ": " } ?: "").append(title).append('\n') }
        }
        val events = calendar(ctx, now - 3_600_000L, now + 24 * 3_600_000L)
        if (events.isNotEmpty()) {
            b.append("\nCalendar\n")
            events.take(10).forEach { e -> b.append("- ").append(fmt.format(Date(e.begin))).append(": ").append(e.title).append('\n') }
        }
        b.append("\nRight now: ").append(status(ctx, repo)?.phrase ?: "no known commitment").append('\n')
        // college (SRM Academia): next 7 days of classes, attendance, marks, exam dates; the owner's own context only
        val srm = runCatching { com.paa.assistant.core.srm.Srm.summaryForPa(ctx, now) }.getOrDefault("") +
            runCatching { com.paa.assistant.core.srm.StudentPortal.summaryForPa(ctx, now) }.getOrDefault("")
        return b.toString().take(maxChars) +
            (if (srm.isNotBlank()) "\nCollege (SRM Academia; today is ${com.paa.assistant.core.srm.Srm.isoOf(now)})\n$srm" else "")
    }

    /** A calendar event or task title that means an exam (others are then told only "he has an exam"). */
    internal fun isExam(title: String): Boolean = EXAM.containsMatchIn(title)

    /** What other people may be told: a category only (never what, where or with whom). */
    data class Status(val kind: String, val phrase: String)

    suspend fun status(ctx: Context, repo: TaskRepository): Status? {
        val now = System.currentTimeMillis()
        val am = ctx.getSystemService(AudioManager::class.java)
        if (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION) return Status("call", "he's on a call right now")
        val events = calendar(ctx, now - 6 * 3_600_000L, now + 60_000L).filter { it.begin <= now && it.end > now && !it.allDay }
        val tasks = runCatching { repo.upcomingForContext(now - 30 * 60_000L, now + 90 * 60_000L) }.getOrDefault(emptyList())
        if (events.any { isExam(it.title) } || tasks.any { isExam(it.first) })
            return Status("exam", "he has an exam, so he's busy")
        if (events.isNotEmpty()) return Status("busy", "he's busy right now")
        val d = com.paa.assistant.core.srm.Srm.isoOf(now)
        if (com.paa.assistant.core.srm.Srm.classes(ctx, d).any { c ->
                val s = com.paa.assistant.core.srm.Srm.at(d, c.start); val e = com.paa.assistant.core.srm.Srm.at(d, c.end)
                s != null && e != null && now in s until e })
            return Status("class", "he's in class right now")
        if (tasks.any { it.third }) return Status("important", "he's busy with some important work")
        val dnd = ctx.getSystemService(NotificationManager::class.java).currentInterruptionFilter
        if (dnd != NotificationManager.INTERRUPTION_FILTER_ALL && dnd != NotificationManager.INTERRUPTION_FILTER_UNKNOWN)
            return Status("busy", "he's busy right now")
        return null
    }

    private data class Event(val title: String, val begin: Long, val end: Long, val allDay: Boolean)

    private fun calendar(ctx: Context, from: Long, to: Long): List<Event> {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return emptyList()
        return runCatching {
            val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
                android.content.ContentUris.appendId(it, from); android.content.ContentUris.appendId(it, to)
            }.build()
            ctx.contentResolver.query(uri, arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY), null, null, CalendarContract.Instances.BEGIN)?.use { c ->
                val out = ArrayList<Event>()
                while (c.moveToNext()) out += Event(c.getString(0) ?: "", c.getLong(1), c.getLong(2), c.getInt(3) == 1)
                out
            } ?: emptyList()
        }.getOrDefault(emptyList())
    }
}
