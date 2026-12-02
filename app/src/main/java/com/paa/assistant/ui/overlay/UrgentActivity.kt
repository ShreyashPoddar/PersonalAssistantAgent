package com.paa.assistant.ui.overlay

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.paa.assistant.core.messaging.ContactResolver
import com.paa.assistant.ui.app.PrimaryButton
import com.paa.assistant.ui.app.QuietButton
import com.paa.assistant.ui.app.SecondaryButton
import com.paa.assistant.ui.theme.PAATheme
import com.paa.assistant.ui.theme.Paa
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Someone needs the owner right now (PA decided it's urgent). Shown over the lock screen, so it's the first thing
 * the owner sees when they pick up the phone; the owner decides: Call, Message or Later. PA never calls for them.
 */
class UrgentActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)      // over the lock screen; the screen isn't forced on
        val who = intent.getStringExtra(EXTRA_WHO).orEmpty()
        val chat = intent.getStringExtra(EXTRA_CHAT).orEmpty()
        val about = intent.getStringExtra(EXTRA_ABOUT).orEmpty()
        val said = intent.getStringExtra(EXTRA_SAID).orEmpty()
        val wants = intent.getStringExtra(EXTRA_WANTS) ?: "either"
        val at = intent.getLongExtra(EXTRA_AT, System.currentTimeMillis())
        val number = numberFor(this, who)
        setContent {
            PAATheme {
                Column(
                    Modifier.fillMaxSize().background(Paa.Deepest).statusBarsPadding().navigationBarsPadding().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Spacer(Modifier.height(32.dp))
                    Text("Urgent · " + SimpleDateFormat("h:mm a", Locale.ENGLISH).format(Date(at)).lowercase() +
                        (if (chat.isNotBlank() && chat != who) " · in $chat" else ""), style = Paa.T15.copy(color = Paa.Accent, fontWeight = FontWeight.SemiBold))
                    Text(ContactResolver.firstName(who).ifBlank { who }, style = Paa.hero(56))
                    Text(when (wants) { "call" -> "wants you to call"; "message" -> "wants you to message"; else -> "needs you now" },
                        style = Paa.T21.copy(color = Paa.Text2))
                    if (about.isNotBlank()) Text(about.removePrefix("Urgent:").trim(), style = Paa.T21.copy(fontWeight = FontWeight.Medium))
                    if (said.isNotBlank()) Text("“$said”", style = Paa.T15.copy(color = Paa.Text2))
                    Text("PA told them you'll see this as soon as you pick up your phone.", style = Paa.T13)
                    Spacer(Modifier.weight(1f))
                    val call = { dial(number); finishAndClear() }
                    val msg = { openChat(number); finishAndClear() }
                    if (wants == "message") {
                        PrimaryButton("Message ${ContactResolver.firstName(who)}", msg, Modifier.fillMaxWidth().height(56.dp))
                        if (number != null) SecondaryButton("Call", call, Modifier.fillMaxWidth().height(52.dp))
                    } else {
                        if (number != null) PrimaryButton("Call ${ContactResolver.firstName(who)}", call, Modifier.fillMaxWidth().height(56.dp))
                        SecondaryButton("Message", msg, Modifier.fillMaxWidth().height(52.dp))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) { QuietButton("Later", { finishAndClear() }) }
                }
            }
        }
    }

    private fun finishAndClear() {
        getSystemService(NotificationManager::class.java).cancel(intent.getIntExtra(EXTRA_ID, 0))
        finish()
    }

    private fun dial(number: String?) {
        if (number == null) return
        val canCall = ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        // the screen may still be locked: ask to unlock first, then the call starts
        val go = { startActivity(Intent(if (canCall) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:$number"))) }
        unlockThen(go)
    }

    private fun openChat(number: String?) {
        val i = number?.let { Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/" + it.filter(Char::isDigit))).setPackage("com.whatsapp") }
            ?: packageManager.getLaunchIntentForPackage("com.whatsapp")
        i?.let { intent -> unlockThen { runCatching { startActivity(intent) } } }
    }

    private fun unlockThen(go: () -> Unit) {
        val km = getSystemService(KeyguardManager::class.java)
        if (km.isKeyguardLocked) km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = go()
        }) else go()
    }

    companion object {
        private const val EXTRA_WHO = "who"; private const val EXTRA_CHAT = "chat"; private const val EXTRA_ABOUT = "about"
        private const val EXTRA_SAID = "said"; private const val EXTRA_WANTS = "wants"; private const val EXTRA_AT = "at"
        private const val EXTRA_ID = "id"
        private const val CHANNEL = "paa_urgent"

        private fun numberFor(ctx: Context, who: String): String? =
            ContactResolver.find(ctx, who).firstOrNull { it.name.equals(who, ignoreCase = true) }?.phoneE164
                ?: ContactResolver.find(ctx, who).singleOrNull()?.phoneE164

        /** Pops the urgent screen: a full-screen notification (works with the screen off), plus a direct start when the phone is in use. */
        fun show(ctx: Context, who: String, chat: String, about: String?, said: String, wants: String) {
            val id = 8800 + (who.hashCode() and 0x3ff)
            val open = Intent(ctx, UrgentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(EXTRA_WHO, who).putExtra(EXTRA_CHAT, chat).putExtra(EXTRA_ABOUT, about.orEmpty())
                .putExtra(EXTRA_SAID, said.take(300)).putExtra(EXTRA_WANTS, wants).putExtra(EXTRA_AT, System.currentTimeMillis()).putExtra(EXTRA_ID, id)
            val pi = PendingIntent.getActivity(ctx, id, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Urgent: someone needs you", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "When PA decides someone needs you right now"
            })
            val name = ContactResolver.firstName(who)
            nm.notify(id, NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(com.paa.assistant.R.drawable.ic_stat_chat).setColor(0xFFFF6A1F.toInt())
                .setContentTitle("Urgent: $name needs you")
                .setContentText(about?.removePrefix("Urgent:")?.trim()?.ifBlank { null } ?: said.take(120))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build())
            // phone in use (screen on, unlocked): a full-screen intent only shows a banner, so open the screen directly
            val interactive = ctx.getSystemService(PowerManager::class.java).isInteractive
            val locked = ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked
            if (interactive && !locked) runCatching { ctx.startActivity(open) }
        }
    }
}
