package com.paa.assistant.core.router

/**
 * What the phone's own rules (regex parser, on-device model) may do when the laptop AI didn't take a command
 * (docs/build/RELIABILITY_PLAN.md §5): add a task, set an alarm, list or answer. They never move, finish or delete an
 * existing task: a rule once read "change 7500 to 1250" as "move the task to 12:50". Edits come from the laptop AI only.
 */
object OfflineRules {
    val EDITS = setOf(LocalIntent.COMPLETE_TASK, LocalIntent.DELETE_TASK, LocalIntent.RESCHEDULE_TASK)

    const val REPLY = "I only change existing tasks through your laptop's AI, and it didn't take this one. " +
        "Tap the task in Tasks to change it, or ask me again in a bit."

    /** The reply to show instead of running [r], or null when the rules may run it. */
    fun refusal(r: LocalParseResult): String? = if (r.intent in EDITS) REPLY else null
}
