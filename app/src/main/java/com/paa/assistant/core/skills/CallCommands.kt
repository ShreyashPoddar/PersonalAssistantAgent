package com.paa.assistant.core.skills

import android.content.Context
import com.paa.assistant.core.agent.Action
import com.paa.assistant.core.agent.ActionResult

/** Chat/voice entry for calls: the AI-call allow list, AI calls and plain calls (all through the Executor + Guard). */
object CallCommands {
    /** "allow AI calls to X" or "call X and tell him …" (rules, before the brain); null = not one of these. */
    suspend fun handle(ctx: Context, text: String, submit: suspend (Action) -> ActionResult): String? {
        GuestCalls.parseRedirect(text)?.let { (who, to) ->
            GuestCalls.setRedirect(ctx, who, to)
            return "Okay: when $who asks PAA to call, PAA will call $to instead."
        }
        CallRequests.parseAllowAll(text)?.let { on ->
            CallRequests.setAllowAll(ctx, on)
            return if (on) "Okay: PAA may make AI calls to any of your contacts (each one still needs your fingerprint)." else "Okay: AI calls only to the contacts you allowed one by one."
        }
        CallRequests.parseAllow(text)?.let { (on, who) ->
            CallRequests.setAllowed(ctx, who, on)
            return if (on) "Okay: PAA may make AI calls to $who (each one still needs your fingerprint)." else "Okay: no AI calls to $who."
        }
        val ai = CallRequests.parseAiCall(text) ?: return null
        return aiCall(ctx, ai.who, ai.brief, submit)
    }

    /** An AI call to [who] with [brief] (from the laptop's AI or the phone's rules). */
    suspend fun aiCall(ctx: Context, whoIn: String, briefIn: String, submit: suspend (Action) -> ActionResult): String {
        val ai = CallRequests.AiCall(whoIn.trim().removePrefix("my ").trim(), briefIn.trim())
        if (!CallRequests.mayAiCall(ctx, ai.who))
            return "${ai.who} isn't on your AI-call list yet. Say \"allow AI calls to ${ai.who}\" first, or give me the number."
        val (name, number) = when (val p = com.paa.assistant.core.messaging.ContactResolver.resolve(ctx, ai.who)) {
            is com.paa.assistant.core.messaging.ContactResolver.Pick.One -> p.contact.name to p.contact.phoneE164
            is com.paa.assistant.core.messaging.ContactResolver.Pick.Many -> return com.paa.assistant.core.messaging.ContactResolver.whichOne(p) + " Say it again with something that tells them apart, like \"call ${p.options.first().name}\"."
            else -> CallRequests.findContact(ctx, ai.who) ?: return "I couldn't find ${ai.who} in your contacts (or contacts permission is off)."
        }
        // First understand the request (laptop model), then confirm what PAA will actually do on the call
        val s = com.paa.assistant.core.hub.HubSettings(ctx)
        val hub = s.pairing?.takeIf { s.enabled }?.let { com.paa.assistant.core.hub.HubClient(it) }
            ?: return "AI calls run on the laptop, which isn't paired. Nothing was dialled."
        val owner = com.paa.assistant.core.profile.UserProfile.names.firstOrNull()?.replaceFirstChar { it.uppercase() } ?: "the owner"
        val plan = hub.callPlan(ai.brief, com.paa.assistant.core.messaging.ContactResolver.firstName(name), owner).getOrElse {
            return "I can't reach your laptop to prepare the call (it does the talking). Nothing was dialled."
        }
        if (!plan.optBoolean("ok")) return "I won't make that call: " + plan.optString("problem").ifBlank { "the request isn't clear." } +
            " Tell me what PAA should say or ask."
        val summary = plan.optString("summary").ifBlank { ai.brief }.replace(Regex("^(?i)introduce yourself"), "introduce itself")
        return submit(Action.AiCall(number, name, plan.optString("goal").ifBlank { ai.brief }, summary,
            plan.optString("language").ifBlank { "english" })).message
    }

    /** The brain's "call X": a normal phone call. */
    suspend fun plainCall(ctx: Context, who: String, submit: suspend (Action) -> ActionResult): String {
        // "call me now" / "mujhe call karo": "me" is the owner, never a contact (it once matched "Meena", "MIT Admission")
        if (com.paa.assistant.core.messaging.ContactResolver.isSelf(who)) {
            val repo = dagger.hilt.android.EntryPointAccessors.fromApplication(ctx.applicationContext, com.paa.assistant.core.srm.Srm.Deps::class.java).tasks()
            val rest = who.trim().replace(Regex("^\\S+(\\s+ko)?\\s*", RegexOption.IGNORE_CASE), "").ifBlank { "now" }
            return RingMe.schedule(ctx, repo, rest)
        }
        val (name, number) = when (val p = com.paa.assistant.core.messaging.ContactResolver.resolve(ctx, who)) {
            is com.paa.assistant.core.messaging.ContactResolver.Pick.One -> p.contact.name to p.contact.phoneE164
            is com.paa.assistant.core.messaging.ContactResolver.Pick.Many -> return com.paa.assistant.core.messaging.ContactResolver.whichOne(p) + " Say it again with something that tells them apart, like \"call ${p.options.first().name}\"."
            else -> CallRequests.findContact(ctx, who) ?: return "I couldn't find $who in your contacts."
        }
        return submit(Action.PlaceCall(number, name)).message
    }
}
