package com.paa.assistant.core.skills

import com.paa.assistant.core.agent.PaLive
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.telecom.TelecomManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.paa.assistant.core.agent.Action
import com.paa.assistant.core.agent.ActionResult
import com.paa.assistant.core.agent.Skill
import com.paa.assistant.core.hub.HubClient
import com.paa.assistant.core.hub.HubSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * P4-T6: a confirmed AI call. The laptop (hub/call_bridge.py) is this phone's Bluetooth hands-free device: it gets ready
 * to listen and speak, then this phone dials, so the call audio goes to the laptop, where the agent says it's an AI
 * calling for the owner, conveys only the brief and shares nothing personal. When it's done the phone hangs up (if the
 * owner allowed PAA to end calls) and the outcome comes as a notification. Only the brief, the owner's first name and
 * the contact's name go to the laptop.
 */
@Singleton
class AiCallSkill @Inject constructor(@ApplicationContext private val ctx: Context) : Skill<Action.AiCall> {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun run(action: Action.AiCall): ActionResult {
        if (!granted(Manifest.permission.CALL_PHONE))
            return ActionResult(false, "PAA needs the Phone permission to place AI calls. Nothing was dialled.")
        val s = HubSettings(ctx)
        val hub = s.pairing?.takeIf { s.enabled }?.let { HubClient(it) }
            ?: return ActionResult(false, "AI calls run on the laptop, which isn't paired. Nothing was dialled.")
        val owner = com.paa.assistant.core.profile.UserProfile.names.firstOrNull()?.replaceFirstChar { it.uppercase() } ?: "the owner"
        // Phone powers on: the phone carries the call itself — silent, from anywhere (the laptop only thinks)
        if (com.paa.assistant.core.shell.PhonePowers.helperAlive(ctx)) {
            scope.launch {
                PaLive.start("On a call for you", "${action.contactName}: ${action.brief}")
                val o = try { PhoneCallAgent.run(ctx, hub, action.number, action.brief, owner, action.language,
                    com.paa.assistant.core.messaging.ContactResolver.firstName(action.contactName)) } finally { PaLive.end() }
                notify("Call to ${action.contactName}" + if (o.success) " · done" else "", o.text)
            }
            return ActionResult(true, "Calling ${action.contactName} — PAA will talk silently (your mic is muted). I'll tell you what was agreed.")
        }
        val started = hub.callStart(action.number, com.paa.assistant.core.messaging.ContactResolver.firstName(action.contactName), action.brief, owner, action.language)
        val (id, msg) = started.getOrElse {
            return ActionResult(false, "The laptop isn't ready for AI calls: keep Bluetooth on and this phone connected to the " +
                "laptop, with the laptop awake. Nothing was dialled.")
        }
        ctx.startActivity(Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(action.number)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        PaLive.start("On a call for you", "${action.contactName}: ${action.brief}")
        scope.launch { try { follow(hub, id, action.contactName) } finally { PaLive.end() } }
        return ActionResult(true, msg.ifBlank { "Calling ${action.contactName} — I'll tell you what was agreed." })
    }

    private suspend fun follow(hub: HubClient, id: String, who: String) {
        val until = System.currentTimeMillis() + 7 * 60_000L
        var misses = 0
        while (System.currentTimeMillis() < until) {
            delay(4_000)
            val st = hub.callStatus(id).getOrNull()
            if (st == null) { if (++misses > 10) break else continue }
            misses = 0
            if (st.optString("state") != "done") continue
            val r = st.optJSONObject("result")
            hangUp()
            val outcome = r?.optString("outcome")?.takeIf { it.isNotBlank() && it != "null" } ?: "The call ended."
            notify("Call to $who" + if (r?.optBoolean("success") == true) " · done" else "", outcome)
            return
        }
        notify("AI call to $who", "I lost track of the call — check the phone.")
    }

    @Suppress("DEPRECATION")
    private fun hangUp() {
        if (!granted(Manifest.permission.ANSWER_PHONE_CALLS)) return
        runCatching { ctx.getSystemService(TelecomManager::class.java)?.endCall() }
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

    private fun notify(title: String, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("paa_calls", "PAA calls", NotificationManager.IMPORTANCE_DEFAULT))
        nm.notify(7460, NotificationCompat.Builder(ctx, "paa_calls").setSmallIcon(com.paa.assistant.R.drawable.ic_stat_call).setColor(0xFFFF6A1F.toInt())
            .setContentTitle(title).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true).build())
    }
}
