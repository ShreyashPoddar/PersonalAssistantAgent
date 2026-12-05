package com.paa.assistant.core.router

/**
 * "remove all tasks", "mark all chat tasks done", "saare tasks delete karo" → one bulk action.
 * Bulk changes always ask first ("Say yes to confirm"); the caller keeps the pending one.
 */
data class BulkTasks(val delete: Boolean, val chatOnly: Boolean) {
    fun question(count: Int) = when {
        count == 0 -> null
        delete -> "Delete all $count ${scope()}? This can't be undone. Say yes to confirm."
        else -> "Mark all $count ${scope()} as done? Say yes to confirm."
    }
    fun done(count: Int) = if (delete) "Deleted $count ${scope()}." else "Marked $count ${scope()} as done."
    fun scope() = if (chatOnly) "chat tasks" else "pending tasks"

    companion object {
        private val ALL = Regex("\\b(all|every|everything|sab|saare|sare|saari|sari|sabhi|poore|pure)\\b")
        private val TASKS = Regex("\\b(tasks?|reminders?|todos?|to-dos?|kaam)\\b")
        private val DELETE = Regex("\\b(delete|remove|clear|cancel|erase|wipe|hata|hatao|hata do|mita|mitao|mita do)\\b")
        private val COMPLETE = Regex("\\b(complete|completed|done|finish|finished|mark|tick|ho gaye|ho gya|ho gaya|khatam)\\b")
        private val CHAT = Regex("\\b(chat|whatsapp|message|messages|detected|auto)\\b")
        private val YES = Regex("^(yes|yeah|yep|haan|ha|han|ok|okay|confirm|do it|kar do|karo)\\b")

        fun parse(input: String): BulkTasks? {
            val s = input.lowercase().trim()
            if (!ALL.containsMatchIn(s) || !(TASKS.containsMatchIn(s) || Regex("\\bclear (it )?all\\b").containsMatchIn(s))) return null
            val delete = DELETE.containsMatchIn(s)
            if (!delete && !COMPLETE.containsMatchIn(s)) return null
            return BulkTasks(delete = delete, chatOnly = CHAT.containsMatchIn(s))
        }

        // "ok wait, no", "haan nahi", "yes but don't" must not confirm a delete-all or an order
        private val NO = Regex("\\b(no|nope|nah|not|don'?t|dont|nahi|nahin|nhi|mat|cancel|stop|wait|ruk|ruko|leave it|rehne do)\\b")

        fun isYes(input: String): Boolean {
            val s = input.lowercase().trim()
            return YES.containsMatchIn(s) && !NO.containsMatchIn(s)
        }
    }
}
