package com.paa.assistant.core.skills

import android.content.Context
import com.paa.assistant.core.router.CommandBrain
import com.paa.assistant.core.router.LocalTaskParser
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.data.repository.TaskRepository
import com.paa.assistant.services.PaaCallService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "PA, call me at 7 and remind me to study" / "call me in 20 minutes to drink water" / "wake me up at 6 by calling" /
 * "mujhe 7 baje call karke yaad dilana ki padhna hai" → a reminder tagged #callme: at that time PAA rings the owner like
 * an incoming call (PaaCallService), and on answering talks with them (PaaCallActivity).
 */
object RingMe {
    private const val LEAD = "^(?:(?:hey |ok |oye+ |oyee )?pa+[,!.]? +)?(?:please |pls |can you |could you )?"
    private val EN = Regex(LEAD + "(?:call|ring|phone) me(?: up)?(?: back)? (.{2,200})$", RegexOption.IGNORE_CASE)
    private val WAKE = Regex(LEAD + "wake me(?: up)? (.{2,120}?)(?: by (?:calling|a call|ringing)(?: me)?)$", RegexOption.IGNORE_CASE)
    private val HI = Regex(LEAD + "(?:mujhe|muje) (.{2,200}?) (?:call|phone|ring) (?:karke|kar ke|karna|kar dena|karo)(.{0,200})$", RegexOption.IGNORE_CASE)

    /** The reminder part ("at 7 and remind me to study") of a ring-me request, or null if it isn't one. */
    fun parse(text: String): String? {
        val t = text.trim().trimEnd('.', '!')
        EN.matchEntire(t)?.let { m ->
            val rest = m.groupValues[1].trim()
            // "call me back later" with no time isn't a request PAA can schedule; it must say when
            return rest.takeIf { LocalTaskParser().resolveWhen(it) != null || Regex("\\d|baje|tomorrow|tonight|morning|evening|kal|now|abhi|turant|minute", RegexOption.IGNORE_CASE).containsMatchIn(it) }
        }
        WAKE.matchEntire(t)?.let { return "wake up " + it.groupValues[1].trim() }
        HI.matchEntire(t)?.let { return (it.groupValues[1] + " " + it.groupValues[2]).trim() }
        return null
    }

    /** "call me now" arrives as this very minute (already begun): ring in a few seconds instead of refusing it. */
    fun soonest(at: Long?): Long? {
        val now = System.currentTimeMillis()
        return when {
            at == null -> null
            at in (now - 3 * 60_000L)..(now + 5_000L) -> now + 5_000L
            else -> at
        }
    }

    fun said(at: Long, title: String): String {
        val inMs = at - System.currentTimeMillis()
        val about = if (title == "Call from PA") "" else " about: $title"
        val mins = (inMs + 30_000) / 60_000
        return when {
            inMs <= 15_000 -> "Calling you now$about."
            inMs <= 90 * 60_000L -> "Okay, I'll call you in $mins minute" + (if (mins == 1L) "" else "s") + "$about."
            else -> "Okay, I'll call you at " + SimpleDateFormat("h:mm a, EEE d MMM", Locale.ENGLISH).format(Date(at)) + "$about."
        }
    }

    /** Creates the #callme reminder; returns what to tell the owner. */
    suspend fun schedule(ctx: Context, repo: TaskRepository, rest: String): String {
        val phrase = "remind me " + rest.replace(Regex("^(and|to|,)\\s+", RegexOption.IGNORE_CASE), "")
        val nowWord = Regex("^(now|right now|abhi|turant|immediately)\\b", RegexOption.IGNORE_CASE).containsMatchIn(rest.trim())
        val bare = rest.trim().matches(Regex("(now|right now|abhi|turant|immediately)", RegexOption.IGNORE_CASE))
        val act = if (bare) null else CommandBrain.ask(ctx, phrase)
        val whenMs = soonest(if (nowWord) System.currentTimeMillis() else act?.whenMs ?: LocalTaskParser().resolveWhen(rest))
            ?: return "When should I call you? Say it like \"call me at 7 to study\", or \"call me now\"."
        if (whenMs <= System.currentTimeMillis()) return "That time has already passed — tell me a later time."
        val title = act?.title?.takeIf { it.isNotBlank() }
            ?: rest.replace(Regex("^(at|in|by)\\s+\\S+(\\s+(am|pm|minutes?|mins?|hours?))?\\s*(and|to)?\\s*", RegexOption.IGNORE_CASE), "")
                .replace(Regex("^(now|right now|abhi)\\b\\s*(and|to)?\\s*", RegexOption.IGNORE_CASE), "").ifBlank { "Call from PA" }
        repo.createTask(TaskEntity(title = title.replaceFirstChar { it.uppercase() }, dueTimestamp = whenMs,
            tags = PaaCallService.TAG_CALL_ME, sourceApp = "paa"))
        return said(whenMs, title.replaceFirstChar { it.uppercase() })
    }
}
