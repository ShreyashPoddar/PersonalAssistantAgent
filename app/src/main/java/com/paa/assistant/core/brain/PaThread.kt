package com.paa.assistant.core.brain

import android.content.Context
import com.paa.assistant.data.db.ChatHistoryDao
import com.paa.assistant.data.models.ChatLineEntity
import com.paa.assistant.data.repository.TaskRepository
import org.json.JSONArray
import org.json.JSONObject

/**
 * The owner's own conversation with PA — voice, the app's text box and "Message yourself" — kept as one chat in the
 * phone's chat_history ("PAA|PA"), shown like any other chat. Its recent turns are PA's context window: what the owner
 * said a few minutes ago ("make it 7", "and tomorrow?") is sent along with the next question.
 */
object PaThread {
    const val KEY = "PAA|PA"
    /** Turns older than this start a new conversation (not sent as context). */
    const val WINDOW_MS = 30 * 60_000L
    const val MAX_TURNS = 8

    suspend fun add(dao: ChatHistoryDao, mine: Boolean, text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        runCatching {
            dao.insert(ChatLineEntity(chatKey = KEY, line = (if (mine) "You: " else "PA: ") + t.take(4000)))
            dao.trim(KEY, 1000)
        }
    }

    /** (owner said, PA answered) pairs of the current conversation, oldest first — pure, unit-tested. */
    fun turns(rowsNewestFirst: List<ChatLineEntity>, now: Long, windowMs: Long = WINDOW_MS, max: Int = MAX_TURNS): List<Pair<String, String>> {
        val rows = rowsNewestFirst.filter { now - it.createdAt <= windowMs }.sortedBy { it.id }
        val out = ArrayList<Pair<String, String>>()
        var asked: String? = null
        var lastWasPa = false
        for (r in rows) {
            val mine = r.line.startsWith("You: ")
            val text = r.line.substringAfter(": ").trim()
            if (text.isEmpty()) continue
            if (mine) asked = if (asked == null) text else "$asked\n$text"   // a question sent in pieces stays whole
            else if (asked != null) { out += asked to text; asked = null }
            else if (lastWasPa && out.isNotEmpty()) out[out.size - 1] = out.last().let { it.first to "${it.second}\n$text" }   // PA's 2nd line
            lastWasPa = !mine
        }
        return out.takeLast(max)
    }

    suspend fun recentTurns(dao: ChatHistoryDao): List<Pair<String, String>> =
        runCatching { turns(dao.rows(KEY, 4 * MAX_TURNS), System.currentTimeMillis()) }.getOrDefault(emptyList())

    /** The laptop's history format ({who: owner|pa, text}). */
    fun json(turns: List<Pair<String, String>>): JSONArray = JSONArray().apply {
        turns.forEach { (q, a) ->
            put(JSONObject().put("who", "owner").put("text", q.take(500)))
            put(JSONObject().put("who", "pa").put("text", a.take(500)))
        }
    }

    /**
     * A question that isn't a command: the laptop's AI answers as PA, knowing the owner and this conversation
     * (laptop AI first). Null when the laptop can't be reached — the caller falls back.
     */
    suspend fun answer(ctx: Context, repository: TaskRepository, text: String, turns: List<Pair<String, String>>): String? {
        val s = com.paa.assistant.core.hub.HubSettings(ctx)
        val hub = s.pairing?.takeIf { s.enabled }?.let { com.paa.assistant.core.hub.HubClient(it) } ?: return null
        val owner = com.paa.assistant.core.profile.UserProfile.names.firstOrNull()?.replaceFirstChar { it.uppercase() } ?: "the owner"
        val about = runCatching { OwnerContext.build(ctx, repository) }.getOrDefault("")
        return hub.ownerChat(owner, text, about, json(turns)).getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }
}
