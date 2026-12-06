package com.paa.assistant.services

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.paa.assistant.core.router.CommandBrain
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.data.repository.TaskRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * The owner's WhatsApp "Message yourself" chat is PAA's inbox (read from WhatsApp on the laptop, hub --wa): a command
 * ("kal 5 baje dentist yaad dilana", "Rahul ne kya bola?", "zepto se doodh mangao") is run like one typed into PAA;
 * anything else (a forwarded message) goes through the chat-task pipeline as if it were sent to the owner.
 * Replies come as a PAA notification (PAA never types into WhatsApp on the laptop).
 */
@Singleton
class SelfChatInbox @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val repository: TaskRepository,
    private val phoneAsk: com.paa.assistant.core.brain.PhoneAskRunner,
    private val processor: ChatMessageProcessor,
    private val chatHistory: com.paa.assistant.data.db.ChatHistoryDao,
) {
    private val recent = HashMap<String, Long>()
    private val spec = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /** [needMention]: the owner's "Message yourself" chat — PA answers there only when he mentions PA (owner's rule). */
    suspend fun handle(text: String, needMention: Boolean = false, respond: (String) -> Unit = ::notify) {
        var t = text.trim()
        if (t.isEmpty() || t.startsWith("🤖")) return
        // the phone's open chat and the laptop's WhatsApp both see it: handle it once
        val key = t.lowercase().filter { it.isLetterOrDigit() }
        synchronized(recent) {
            val now = System.currentTimeMillis()
            recent.entries.removeAll { now - it.value > 5 * 60_000L }
            if (recent.containsKey(key)) return
            recent[key] = now
        }
        if (needMention) {
            if (!GuestChat.MENTION.containsMatchIn(t)) {
                // not for PA: no answer; a forwarded message is still read for tasks, silently
                if (looksForwarded(t)) processor.process(ChatMessage(text = t, app = ChatApp.WHATSAPP, outgoing = false,
                    chatName = "Forwarded to PAA", sender = "Forwarded to PAA", isGroup = false))
                return
            }
            t = GuestChat.TRIGGER.replace(t, "").trim().ifEmpty { t }
        }
        DetectionLog.add("whatsapp", "Message yourself", "📨 message for PAA")
        val t0 = System.currentTimeMillis()
        val respondIn = respond
        val asked = t
        @Suppress("NAME_SHADOWING") val respond: (String) -> Unit = { r ->
            DetectionLog.add("system", "Message yourself", "answered in ${(System.currentTimeMillis() - t0) / 100 / 10.0} s")
            respondIn(r)
            // the app's PA chat shows "Message yourself" exchanges too (one conversation with PA)
            spec.launch {
                com.paa.assistant.core.brain.PaThread.add(chatHistory, mine = true, text = asked)
                com.paa.assistant.core.brain.PaThread.add(chatHistory, mine = false, text = r)
            }
        }
        // PA's one brain first (same as the app's PA chat: tools on the phone's data, this conversation as context).
        // Messages / calls / shopping come back as a plain command and go through the checks below.
        var brainFailed = false
        if (!looksForwarded(t)) {
            val out = runCatching { com.paa.assistant.core.brain.PaAgent.turn(ctx, repository,
                com.paa.assistant.data.db.AppDatabase.getInstance(ctx).moneyDao(), t,
                com.paa.assistant.core.brain.PaThread.recentTurns(chatHistory)) }.getOrNull()
            when (out) {
                is com.paa.assistant.core.brain.PaAgent.Out.Reply -> { respond(out.text); return }
                is com.paa.assistant.core.brain.PaAgent.Out.Handoff -> t = out.command
                null -> brainFailed = true
            }
        }
        // Not a forwarded message: start PA's chat answer now, alongside the command check (the laptop runs both at
        // once), and use it only if this isn't a command — the owner waits for the slower one, not both in a row
        val s = com.paa.assistant.core.hub.HubSettings(ctx)
        val hub = s.pairing?.takeIf { s.enabled }?.let { com.paa.assistant.core.hub.HubClient(it) }
        val owner = com.paa.assistant.core.profile.UserProfile.names.firstOrNull()?.replaceFirstChar { it.uppercase() } ?: "the owner"
        val mem = com.paa.assistant.core.messaging.ChatMemory
        val chatAnswer = if (looksForwarded(t) || hub == null) null else spec.async {
            val about = runCatching { com.paa.assistant.core.brain.OwnerContext.build(ctx, repository) }.getOrDefault("")
            // the owner's own context window: notes from earlier chats (≤ 4 days) + the last messages
            val hist = mem.history(ctx, "self", hub, "owner", owner)
            hub.ownerChat(owner, t, about, hist).getOrNull()
        }
        val a = try { CommandBrain.ask(ctx, t) } catch (e: Throwable) { chatAnswer?.cancel(); throw e }
        if (a != null && a.intent !in setOf("other", "web_question")) chatAnswer?.cancel()
        if (a == null) com.paa.assistant.core.skills.RingMe.parse(t)?.let { rest ->   // laptop unreachable: phone rule
            chatAnswer?.cancel(); respond(com.paa.assistant.core.skills.RingMe.schedule(ctx, repository, rest)); return
        }
        // PaAgent is the only owner edit path (RELIABILITY_PLAN 1): after a failed brain turn, /command may still add or
        // answer, but never forget a note or change the AI-call allow list by this second path
        if (brainFailed && a != null && a.intent in EDIT_INTENTS) {
            chatAnswer?.cancel(); respond(EDIT_REFUSAL); return
        }
        if (a != null && a.intent in setOf("ring_me", "remember", "forget", "recall", "ai_calls_allow")) {
            com.paa.assistant.core.router.BrainExtras.handle(ctx, a, repository) {
                com.paa.assistant.core.agent.ActionResult(false, "That needs your confirmation on the phone.") }?.let { respond(it); return }
        }
        val reply: String? = when {
            a == null -> null
            a.intent == "task_add" && a.title != null -> {
                repository.createTask(TaskEntity(title = a.title, dueTimestamp = a.whenMs, sourceApp = "WhatsApp (to PAA)"))
                "Added: ${a.title}" + (a.whenMs?.let { " — " + java.text.SimpleDateFormat("EEE d MMM, h:mm a", java.util.Locale.ENGLISH).format(java.util.Date(it)) } ?: "")
            }
            a.intent == "ask_phone" -> phoneAsk.ask(t)
            a.intent in setOf("shop_buy", "shop_compare") -> CommandBrain.toShop(a)?.let { req ->
                com.paa.assistant.core.shop.Shopper.start(ctx, req) { msg -> respond(msg) }
            }
            a.intent in setOf("task_add", "other", "web_question", "message", "call", "email") && looksForwarded(t) -> null
            a.intent in setOf("message", "call", "email", "shop_order_cod", "alarm") ->
                "I can't do that from WhatsApp — say it to PAA on the phone (it needs your confirmation there)."
            else -> null
        }
        if (reply != null) { chatAnswer?.cancel(); respond(reply); return }
        // Not a command and not a forwarded message: just talk — the laptop's AI answers as PA, knowing the owner
        if (!looksForwarded(t)) {
            val said = (if (chatAnswer?.isCancelled == false) runCatching { chatAnswer.await() }.getOrNull() else null)
                ?: "I'm here, but I can't reach your laptop's AI right now to answer that."
            respond(said)   // answer first; remembering it never delays the reply
            mem.add(ctx, "self", "owner", t, hub, "owner", owner)
            if (hub != null) mem.add(ctx, "self", "pa", said, hub, "owner", owner)
            return
        }
        chatAnswer?.cancel()
        // A forwarded message (or the brain is unreachable): find tasks in it as if it were sent to the owner
        // (read with the chat's burst a few seconds later; tasks it finds show up as usual)
        processor.process(ChatMessage(text = t, app = ChatApp.WHATSAPP, outgoing = false,
            chatName = "Forwarded to PAA", sender = "Forwarded to PAA", isGroup = false))
    }

    /** Forwarded text reads like someone else's message, not an order to PAA. */
    private fun looksForwarded(t: String) = t.length > 120 || t.lines().size > 2

    companion object {
        /** /command intents that change existing data: only PaAgent may run these. */
        val EDIT_INTENTS = setOf("forget", "ai_calls_allow")
        const val EDIT_REFUSAL = "I only change things through your laptop's AI, and it didn't take this one. Ask me again in a bit."
    }

    fun notifyOwner(text: String) = notify(text)

    private fun notify(text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("paa_inbox", "PAA replies", NotificationManager.IMPORTANCE_DEFAULT))
        nm.notify(7400 + (System.currentTimeMillis() % 50).toInt(), NotificationCompat.Builder(ctx, "paa_inbox")
            .setSmallIcon(com.paa.assistant.R.drawable.ic_stat_paa).setColor(0xFFFF6A1F.toInt()).setContentTitle("PAA")
            .setContentText(text.take(120)).setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true).build())
    }
}
