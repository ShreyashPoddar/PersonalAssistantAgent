package com.paa.assistant.data.models

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** "Where this task came from", written into every new task's description (owner request 2026-12-01). */
object TaskOrigin {
    fun describe(t: TaskEntity, now: Long = t.createdAt): String {
        val src = t.sourceApp.trim()
        val chat = Regex("^WhatsApp \\((.+)\\)$").find(src)?.groupValues?.get(1)
        val where = when {
            src == "WhatsApp (via PAA)" -> "Message someone left with PAA on WhatsApp"
            src == "WhatsApp (to PAA)" -> "You sent it to PAA on WhatsApp"
            chat != null && chat.equals("typed message", true) -> "From a message you typed into PAA"
            chat != null -> "Found in a WhatsApp/chat message from $chat"
            src.isBlank() || src.equals("paa", true) -> "Added by you in PAA"
            src.startsWith("shop", true) -> "From a shopping order"
            else -> "Found in $src"
        }
        val whenTxt = SimpleDateFormat("d MMM, h:mm a", Locale.ENGLISH).format(Date(now))
        val quote = t.sourceMessage?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }
            ?.let { " — “" + (if (it.length > 160) it.take(157) + "…" else it) + "”" } ?: ""
        val why = t.aiReason?.trim()?.takeIf { it.isNotEmpty() }?.let { "\nWhy: " + it.take(160) } ?: ""
        return "$where ($whenTxt)$quote$why"
    }

    /** Fill the description with the origin when the task has none. */
    fun withOrigin(t: TaskEntity): TaskEntity = if (t.description.isNullOrBlank()) t.copy(description = describe(t)) else t
}
