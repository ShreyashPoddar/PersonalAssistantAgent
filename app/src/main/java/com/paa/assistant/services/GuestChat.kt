package com.paa.assistant.services

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.paa.assistant.core.hub.HubClient
import com.paa.assistant.core.hub.HubSettings
import com.paa.assistant.core.messaging.WhatsAppSender
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.data.repository.TaskRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * PAA on WhatsApp for other people, in the background: it answers through the chat's notification "Reply" action (the
 * same way a smartwatch replies), so WhatsApp is never opened and the phone stays usable. Two owner switches, both off
 * by default:
 *  - "PA" messages: on the owner's own WhatsApp, a message that starts with "PA"/"@PA"/"oyee PA" gets PAA's answer.
 *  - PAA's own number: every chat in WhatsApp Business on this phone (a second number) is PAA's. The owner's own chat
 *    there (named by the owner) gets full PAA, like typing into the app; everyone else gets the receptionist.
 * Guests get nothing personal: the laptop model sees only their words (hub/guest.py), and anything meant for the owner
 * becomes a task + notification here. Messages only reach PAA while their chat isn't open on screen (no notification).
 */
@Singleton
class GuestChat @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val repository: TaskRepository,
    private val selfChat: SelfChatInbox,
) {
    private val history = HashMap<String, ArrayDeque<Pair<String, String>>>()
    private val recent = HashMap<String, Long>()
    private val sentTexts = ArrayDeque<String>()
    private val bg = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    fun wants(pkg: String, isGroup: Boolean, text: String): Boolean = when {
        pkg == PAA_PKG && paaNumber(ctx) && !isGroup -> true
        pkg == "com.whatsapp" && trigger(ctx) && TRIGGER.containsMatchIn(text) -> true
        else -> false
    }

    /** Messages to PAA's own number are PAA's, not the owner's chats: they skip chat-task detection. */
    fun isPaaOnly(pkg: String) = pkg == PAA_PKG && paaNumber(ctx)

    suspend fun handle(pkg: String, chat: String, sender: String, text: String, action: android.app.Notification.Action? = null) {
        // WhatsApp shows the same message to PAA more than once (notification re-posts): answer it once
        // Also: at most one answer per chat every 10 s (WhatsApp re-posts the notification when PAA's reply lands, and
        // the open-chat reader sees the same message), and never react to PAA's own words.
        val dupKey = "$pkg|$chat|${text.trim()}"
        val chatKey = "chat|$pkg|${chat.lowercase()}"
        val path = if (action != null) "notif" else "screen"
        synchronized(recent) {
            val now = System.currentTimeMillis()
            recent.entries.removeAll { now - it.value > 10 * 60_000L }
            val t = text.trim()
            val why = when {
                recent.containsKey(dupKey) -> "same message"
                (recent[chatKey] ?: 0L) > now - 10_000L -> "answered <10 s ago"
                sentTexts.any { it == t } -> "PAA's own reply"
                else -> null
            }
            if (why != null) { DetectionLog.add("system", "PA reply", "skipped duplicate ($why, $path, #${t.hashCode() and 0xfff})"); return }
            recent[dupKey] = now; recent[chatKey] = now
        }
        DetectionLog.add("system", "PA reply", "answering ($path, #${text.trim().hashCode() and 0xfff})")
        // The message's own Reply button (kept from its notification); else look for the chat's notification now
        suspend fun send(reply: String): Boolean {
            val ok = (action != null && WhatsAppSender.sendWith(ctx, action, reply)) ||
                WhatsAppSender.replyInChat(ctx, chat, reply, "📤 PAA → $chat", pkg, counted = false) ||
                // the chat is open on screen (no notification): type it into that chat
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    ChatTaskAccessibilityService.replyInOpenChat(pkg, chat, reply)
                }
            DetectionLog.add("→ $chat", reply, if (ok) "📤 PAA replied" else "❌ PAA couldn't reply (no WhatsApp notification to reply from)")
            if (ok) synchronized(recent) { sentTexts.addLast(reply.trim()); while (sentTexts.size > 20) sentTexts.removeFirst() }
            return ok
        }
        val owner = ownerChat(ctx)
        if (pkg == PAA_PKG && owner.isNotBlank() && chat.equals(owner, ignoreCase = true)) {
            selfChat.handle(text) { reply -> bg.launch { send(reply) } }
            return
        }
        if (!underDailyLimit(chat)) return
        val ownerName = com.paa.assistant.core.profile.UserProfile.names.firstOrNull()?.replaceFirstChar { it.uppercase() } ?: "the owner"
        val q = text.replace(TRIGGER, "").trim().ifEmpty { text }
        val key = "$pkg|$chat"
        val past = history.getOrPut(key) { ArrayDeque() }
        val hist = org.json.JSONArray().apply { past.forEach { put(org.json.JSONObject().put("who", it.first).put("text", it.second)) } }
        val s = HubSettings(ctx)
        val hub = s.pairing?.takeIf { s.enabled }?.let { HubClient(it) }
        val (reply, note) = hub?.guest(ownerName, sender, q, hist)?.getOrNull()
            ?: ("Hi, I'm PAA, $ownerName's AI assistant. I'll pass your message on." to "$sender: ${q.take(200)}")
        if (send(reply)) countReply(chat)
        past.addLast("them" to q.take(300)); past.addLast("paa" to reply)
        while (past.size > 8) past.removeFirst()
        if (note != null) {
            repository.createTask(TaskEntity(title = note.take(120), sourceApp = "WhatsApp (via PAA)", sourceMessage = q.take(500)))
            notifyOwner("📨 $sender, via PAA", note)
        }
    }

    private fun prefs() = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun day() = java.text.SimpleDateFormat("yyyyMMdd", Locale.US).format(java.util.Date())
    private fun countKey(chat: String) = "n_${day()}_${chat.lowercase().hashCode()}"
    private fun underDailyLimit(chat: String) = prefs().getInt(countKey(chat), 0) < PER_CHAT_DAILY
    private fun countReply(chat: String) = prefs().edit().putInt(countKey(chat), prefs().getInt(countKey(chat), 0) + 1).apply()

    private fun notifyOwner(title: String, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("paa_inbox", "PAA replies", NotificationManager.IMPORTANCE_DEFAULT))
        nm.notify(7500 + (System.currentTimeMillis() % 50).toInt(), NotificationCompat.Builder(ctx, "paa_inbox")
            .setSmallIcon(android.R.drawable.ic_dialog_email).setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true).build())
    }

    companion object {
        const val PAA_PKG = "com.whatsapp.w4b"
        private const val PREFS = "paa_guest_chat"
        private const val PER_CHAT_DAILY = 40
        /** "PA, …", "@PA …", "oyee PA …", "PAA: …" at the start of a message. */
        val TRIGGER = Regex("^\\s*(?:@|oye+ |oyee |hey )?paa?\\b[\\s,:!.-]*", RegexOption.IGNORE_CASE)

        fun trigger(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("trigger", false)
        fun paaNumber(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("paa_number", false)
        fun ownerChat(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("owner_chat", "") ?: ""
        fun set(ctx: Context, trigger: Boolean? = null, paaNumber: Boolean? = null, ownerChat: String? = null) =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
                trigger?.let { putBoolean("trigger", it) }
                paaNumber?.let { putBoolean("paa_number", it) }
                ownerChat?.let { putString("owner_chat", it.trim()) }
            }.apply()
    }
}
