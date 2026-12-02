package com.paa.assistant.core.messaging

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.core.app.NotificationCompat
import com.paa.assistant.services.ChatTaskAccessibilityService
import com.paa.assistant.services.DetectionLog
import com.paa.assistant.services.NotificationListener

/**
 * Sends a WhatsApp message the owner approved. Tries, in order:
 *  1. Reply through WhatsApp's own notification for that chat (works with the screen off).
 *  2. Open the chat with the text filled in and tap Send via the accessibility service (phone unlocked).
 *  3. Phone locked: a notification "Send to Riya" — one tap opens the chat ready to send.
 * Every send is logged; [DAILY_LIMIT] caps automated messages.
 */
object WhatsAppSender {
    private const val PREFS = "paa_sent_messages"
    const val DAILY_LIMIT = 20

    enum class Result { SENT, OPENED_FOR_TAP, LIMIT_REACHED, FAILED }

    fun send(context: Context, contact: Contact, text: String): Result {
        if (sentToday(context) >= DAILY_LIMIT) return Result.LIMIT_REACHED
        val result = when {
            replyViaNotification(context, contact.name, text) -> Result.SENT
            !isLocked(context) && ChatTaskAccessibilityService.isRunning() -> {
                ChatTaskAccessibilityService.autoSend(contact.name, text)
                openChat(context, contact, text)
                Result.SENT
            }
            else -> { notifyToSend(context, contact, text); Result.OPENED_FOR_TAP }
        }
        if (result == Result.SENT) countSent(context)
        DetectionLog.add("→ ${contact.name}", text, when (result) {
            Result.SENT -> "📤 sent by PAA"
            Result.OPENED_FOR_TAP -> "📤 ready — tap the notification to send"
            else -> "❌ not sent"
        })
        return result
    }

    const val AUTO_REPLY_TEXT = "🤖 I'm on a call right now, will call you back soon. (auto-reply)"

    /**
     * Auto-reply while the owner is on a call: once per contact per hour, counted against [DAILY_LIMIT].
     * Which contacts get it is the Guard's call (contact rule `autoReplyDuringCall`).
     */
    fun autoReplyDue(context: Context, chatName: String): Boolean {
        if (sentToday(context) >= DAILY_LIMIT) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return System.currentTimeMillis() - prefs.getLong(autoKey(chatName), 0) >= 3_600_000L
    }

    fun markAutoReplied(context: Context, chatName: String) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(autoKey(chatName), System.currentTimeMillis()).apply()

    private fun autoKey(chatName: String) = "auto_" + chatName.lowercase().hashCode()

    /** Reply in a chat through its notification only (no phone number, no screen needed). */
    fun replyInChat(context: Context, chatName: String, text: String, logResult: String = "📤 sent by PAA",
                    pkg: String? = null, counted: Boolean = true): Boolean {
        if ((counted && sentToday(context) >= DAILY_LIMIT) || !replyViaNotification(context, chatName, text, pkg)) return false
        if (counted) countSent(context)
        DetectionLog.add("→ $chatName", text, logResult)
        return true
    }

    /** Way 1: WhatsApp's notification for this chat has a "Reply" action we can fill in. */
    private fun replyViaNotification(context: Context, chatName: String, text: String, pkg: String? = null): Boolean {
        val listener = NotificationListener.instance ?: return false
        val sbn = runCatching { listener.activeNotifications }.getOrNull()?.firstOrNull { n ->
            (if (pkg != null) n.packageName == pkg else n.packageName.startsWith("com.whatsapp")) &&
                (n.notification.extras.getCharSequence(android.app.Notification.EXTRA_CONVERSATION_TITLE)
                    ?: n.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE))
                    ?.toString()?.let(::cleanTitle)?.equals(chatName, ignoreCase = true) == true
        } ?: return false
        val action = replyAction(sbn.notification) ?: return false
        return sendWith(context, action, text)
    }

    /** "Stuti Di (2 messages)" / "Group: Rahul" → the chat's name, as the listener stores it. */
    fun cleanTitle(t: String) = t.replace(Regex("\\s*\\(\\d+ (?:new )?messages?\\)\\s*$"), "").substringBefore(": ").trim()

    /** The notification's "Reply" action (some WhatsApp versions only put it in the wearable actions). */
    fun replyAction(n: android.app.Notification): android.app.Notification.Action? =
        n.actions?.firstOrNull { a -> a.remoteInputs?.isNotEmpty() == true }
            ?: android.app.Notification.WearableExtender(n).actions.firstOrNull { a -> a.remoteInputs?.isNotEmpty() == true }

    /** Fill a saved reply action and fire it (works after the notification is gone too). */
    fun sendWith(context: Context, action: android.app.Notification.Action, text: String): Boolean {
        return runCatching {
            val fill = Intent()
            val results = Bundle().apply { action.remoteInputs.forEach { putCharSequence(it.resultKey, text) } }
            RemoteInput.addResultsToIntent(action.remoteInputs, fill, results)
            action.actionIntent.send(context, 0, fill)
            true
        }.getOrDefault(false)
    }

    private fun chatIntent(contact: Contact, text: String) =
        Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/${contact.phoneE164.removePrefix("+")}?text=${Uri.encode(text)}"))
            .setPackage("com.whatsapp")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun openChat(context: Context, contact: Contact, text: String) =
        context.startActivity(chatIntent(contact, text))

    /** Way 3: locked phone — one tap opens the chat with the text ready. */
    private fun notifyToSend(context: Context, contact: Contact, text: String) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("paa_send", "Messages ready to send", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(context, contact.phoneE164.hashCode(), chatIntent(contact, text), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(
            contact.phoneE164.hashCode(),
            NotificationCompat.Builder(context, "paa_send")
                .setSmallIcon(com.paa.assistant.R.drawable.ic_stat_chat).setColor(0xFFFF6A1F.toInt())
                .setContentTitle("Send to ${contact.name}")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
        )
    }

    private fun isLocked(context: Context) = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun today() = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
    private fun sentToday(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(today(), 0)
    private fun countSent(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).let {
        val n = sentToday(context) + 1
        // Keep only today's counter (and the auto-reply timestamps)
        it.edit().apply { it.all.keys.filter { k -> !k.startsWith("auto_") }.forEach { k -> remove(k) } }.putInt(today(), n).apply()
    }
}
