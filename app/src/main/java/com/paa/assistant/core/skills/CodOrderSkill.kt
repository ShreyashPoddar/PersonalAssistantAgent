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
 * Runs [Action.PlaceCodOrder] — reachable only through the Executor after Guard's MONEY verdict: the owner's command,
 * the confirm pop-up showing the exact total, and their fingerprint. The laptop's PAA Shopper then checks the cart
 * total is still that amount, chooses cash on delivery and presses the shop's order button once (never retried).
 */
@Singleton
class CodOrderSkill @Inject constructor(@ApplicationContext private val ctx: Context) : Skill<Action.PlaceCodOrder> {
    override suspend fun run(action: Action.PlaceCodOrder): ActionResult {
        val s = HubSettings(ctx)
        val pairing = s.pairing?.takeIf { s.enabled } ?: return ActionResult(false, "The laptop isn't reachable, so nothing was ordered.")
        return HubClient(pairing).placeOrder(action.appKey, action.totalPaise / 100.0).fold(
            { text -> ActionResult(text.startsWith("Order placed"), text) },
            { ActionResult(false, "I lost the connection to the laptop while ordering. Check the ${action.appLabel} app before trying again — I won't retry.") },
        )
    }
}
