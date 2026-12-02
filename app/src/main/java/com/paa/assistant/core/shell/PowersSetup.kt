package com.paa.assistant.core.shell

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * One-time pairing of PAA with the phone's Wireless debugging (same flow as Shizuku): PAA opens Developer options,
 * the owner taps "Wireless debugging → Pair device with pairing code", and types the 6-digit code into PAA's
 * notification (a notification reply, so the pairing dialog stays open). PAA finds the pairing port itself.
 */
object PowersSetup {
    private const val CHANNEL = "paa_powers"
    private const val NOTE = 7700
    private const val KEY_CODE = "code"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var pairingPort: Int? = null

    fun start(ctx: Context) {
        notify(ctx, "Pair PAA with Wireless debugging",
            "1) Developer options → turn on Wireless debugging → tap it → \"Pair device with pairing code\".\n" +
                "2) Type the 6-digit code here (Reply).", withReply = true)
        ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        scope.launch { pairingPort = PhonePowers.findPairingPort(ctx, 180_000) }
    }

    internal fun onCode(ctx: Context, code: String) {
        notify(ctx, "Pairing PAA…", "One moment.", withReply = false)
        scope.launch {
            val port = pairingPort ?: PhonePowers.findPairingPort(ctx, 20_000)
            if (port == null) {
                notify(ctx, "Pairing screen not found", "Keep the \"Pair device with pairing code\" box open, then reply with the code again.", true)
                return@launch
            }
            PhonePowers.pair(ctx, port, code).fold(
                onSuccess = {
                    val status = PhonePowers.bringUp(ctx)
                    notify(ctx, "PA powers are set up", "$status\nAfter a restart, tap the \"PAA powers\" tile (or open PAA on Wi‑Fi).", false)
                },
                onFailure = { notify(ctx, "Pairing failed", "${it.message ?: it.javaClass.simpleName}\nKeep the pairing-code box open and reply with the code again.", true) }
            )
        }
    }

    private fun notify(ctx: Context, title: String, text: String, withReply: Boolean) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "PAA powers", NotificationManager.IMPORTANCE_HIGH))
        val b = NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(com.paa.assistant.R.drawable.ic_stat_alert).setColor(0xFFFF6A1F.toInt())
            .setContentTitle(title).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
        if (withReply) {
            val pi = PendingIntent.getBroadcast(ctx, 0, Intent(ctx, PairCodeReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            val input = androidx.core.app.RemoteInput.Builder(KEY_CODE).setLabel("6-digit pairing code").build()
            b.addAction(NotificationCompat.Action.Builder(android.R.drawable.ic_lock_lock, "Enter code", pi).addRemoteInput(input).build())
        }
        nm.notify(NOTE, b.build())
    }

    class PairCodeReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_CODE)?.toString()?.filter { it.isDigit() }
            if (code.isNullOrEmpty()) return
            onCode(context.applicationContext, code)
        }
    }
}
