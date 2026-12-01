package com.paa.assistant.core.skills

import android.content.Context
import com.paa.assistant.core.agent.Action
import com.paa.assistant.core.agent.ActionResult

/** Chat/voice entry for calls: the AI-call allow list, AI calls and plain calls (all through the Executor + Guard). */
object CallCommands {
    /** "allow AI calls to X" or "call X and tell him …" (rules, before the brain); null = not one of these. */
    suspend fun handle(ctx: Context, text: String, submit: suspend (Action) -> ActionResult): String? {
        CallRequests.parseAllow(text)?.let { (on, who) ->
            CallRequests.setAllowed(ctx, who, on)
            return if (on) "Okay: PAA may make AI calls to $who (each one still needs your fingerprint)." else "Okay: no AI calls to $who."
        }
        val ai = CallRequests.parseAiCall(text) ?: return null
        if (!CallRequests.mayAiCall(ctx, ai.who))
            return "${ai.who} isn't on your AI-call list yet. Say \"allow AI calls to ${ai.who}\" first, or give me the number."
        val (name, number) = CallRequests.findContact(ctx, ai.who)
            ?: return "I couldn't find ${ai.who} in your contacts (or contacts permission is off)."
        return submit(Action.AiCall(number, name, ai.brief)).message
    }

    /** The brain's "call X": a normal phone call. */
    suspend fun plainCall(ctx: Context, who: String, submit: suspend (Action) -> ActionResult): String {
        val (name, number) = CallRequests.findContact(ctx, who) ?: return "I couldn't find $who in your contacts."
        return submit(Action.PlaceCall(number, name)).message
    }
}
