package com.paa.assistant.core.skills

import android.content.Context
import com.paa.assistant.core.agent.Action
import com.paa.assistant.core.agent.ActionResult
import com.paa.assistant.core.agent.Skill
import com.paa.assistant.core.hub.HubClient
import com.paa.assistant.core.hub.HubSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * P4-T6: hands a confirmed AI call to the laptop's agent (hub/voice_agent.py). Only the brief, the number, the contact's
 * name and the owner's first name (for "calling on behalf of …") are sent. Until a call route exists (Bluetooth bridge
 * or a cloud number) the hub says so and nothing is dialled.
 */
@Singleton
class AiCallSkill @Inject constructor(@ApplicationContext private val ctx: Context) : Skill<Action.AiCall> {
    override suspend fun run(action: Action.AiCall): ActionResult {
        val s = HubSettings(ctx)
        val hub = s.pairing?.takeIf { s.enabled }?.let { HubClient(it) }
            ?: return ActionResult(false, "AI calls run on the laptop, which isn't paired. Nothing was dialled.")
        val owner = com.paa.assistant.core.profile.UserProfile.names.firstOrNull()?.replaceFirstChar { it.uppercase() } ?: "the owner"
        return hub.callStart(action.number, action.contactName, action.brief, owner).fold(
            onSuccess = { ActionResult(true, it) },
            onFailure = {
                ActionResult(false, "AI calls aren't set up yet: the laptop needs a call route (a Bluetooth link to this phone, " +
                    "or a cloud phone number). Nothing was dialled.")
            }
        )
    }
}
