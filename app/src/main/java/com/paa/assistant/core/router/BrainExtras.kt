package com.paa.assistant.core.router

import android.content.Context
import com.paa.assistant.core.agent.Action
import com.paa.assistant.core.agent.ActionResult
import com.paa.assistant.core.skills.CallCommands
import com.paa.assistant.core.skills.CallRequests
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.data.repository.TaskRepository
import com.paa.assistant.services.PaaCallService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Commands the laptop's AI understood that used to be caught by phone rules first (owner's rule 2026-12-02: the
 * laptop's AI decides first; the rules are only the offline fallback): AI calls, "call me at …", remember / forget /
 * recall, and the AI-call allow list. Returns the reply, or null if [a] isn't one of these.
 */
object BrainExtras {
    suspend fun handle(ctx: Context, a: CommandBrain.Act, repo: TaskRepository, submit: suspend (Action) -> ActionResult): String? =
        when (a.intent) {
            "ai_call" -> {
                val who = a.contact?.takeIf { it.isNotBlank() }
                val brief = a.body?.takeIf { it.isNotBlank() }
                if (who == null || brief == null) "Who should PAA call, and what should it say?"
                else CallCommands.aiCall(ctx, who, brief, submit)
            }
            "ring_me" -> {
                val at = a.whenMs
                when {
                    at == null -> "When should I call you? Say it like \"call me at 7 to study\"."
                    at <= System.currentTimeMillis() -> "That time has already passed — tell me a later time."
                    else -> {
                        val title = a.title?.takeIf { it.isNotBlank() } ?: "Call from PAA"
                        repo.createTask(TaskEntity(title = title, dueTimestamp = at, tags = PaaCallService.TAG_CALL_ME, sourceApp = "paa"))
                        "Okay, I'll call you at " + SimpleDateFormat("h:mm a, EEE d MMM", Locale.ENGLISH).format(Date(at)) + " about: $title."
                    }
                }
            }
            "remember" -> a.body?.takeIf { it.isNotBlank() }?.let { repo.memoryCommand("remember that $it") }
            "forget" -> a.body?.takeIf { it.isNotBlank() }?.let { repo.memoryCommand("forget $it") }
            "recall" -> repo.memoryCommand("what do you remember about " + (a.body?.takeIf { it.isNotBlank() } ?: "me"))
            "ai_calls_allow" -> {
                val stop = a.body?.contains("stop", ignoreCase = true) == true
                val who = a.contact?.trim().orEmpty()
                if (who.isEmpty() || who.equals("everyone", true) || who.equals("all", true)) {
                    CallRequests.setAllowAll(ctx, !stop)
                    if (stop) "Okay: AI calls only to the contacts you allowed one by one." else "Okay: PAA may make AI calls to any of your contacts."
                } else {
                    CallRequests.setAllowed(ctx, who, !stop)
                    if (stop) "Okay: no AI calls to $who." else "Okay: PAA may make AI calls to $who."
                }
            }
            else -> null
        }
}
