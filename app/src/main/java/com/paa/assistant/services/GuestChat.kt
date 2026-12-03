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
    private val history: com.paa.assistant.data.db.ChatHistoryDao,
) {
    private val recent = HashMap<String, Long>()
    private val sentTexts = ArrayDeque<String>()
    private val seenMsgs = ArrayList<Triple<String, String, Long>>()   // (chat, message, when) — normalised

    /** Letters and digits only, lower case: "PA, hi!" / "pa hi" / "PA hi…" compare equal. */
    private fun norm(t: String) = t.lowercase().filter { it.isLetterOrDigit() }
    private val bg = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    fun wants(pkg: String, isGroup: Boolean, text: String, chat: String? = null): Boolean = when {
        isPaWords(text) -> false                                                       // PA's own words
        isGroup && !groupsOn(ctx) -> false                                             // owner (2026-12-03): 1:1 only for now
        pkg == PAA_PKG && paaNumber(ctx) && !isGroup -> true
        // owner's rule (2026-12-03): PA answers only when it is spoken TO ("PA, …", "hey PA …", "…, PA?"), never when
        // people talk ABOUT it ("PAA ka kaam", "another PA msg"); a "PA stop" also comes in, to mute it
        pkg == "com.whatsapp" && trigger(ctx) && (addressed(text) || MENTION.containsMatchIn(text) && stopsPa(text)) -> true
        pkg == "com.whatsapp" && trigger(ctx) && !isGroup && chat != null && inConversation(chat) -> true
        else -> false
    }

    // ── an ongoing chat with PA (1:1): after they spoke TO PA, their follow-ups for 5 min go to PA without "PA",
    //    until the owner writes or they tell PA to stop ──
    private val conversations = HashMap<String, Long>()
    private fun convKey(chat: String) = chat.lowercase().filter { it.isLetterOrDigit() }
    fun inConversation(chat: String): Boolean = synchronized(conversations) {
        (conversations[convKey(chat)] ?: 0L) > System.currentTimeMillis() - 5 * 60_000L
    }

    // ── "PA stop": PA goes quiet in that chat (1:1 for 6 h, a group for 1 h) ──
    private fun mutedUntil(chat: String) = prefs().getLong("mute_" + convKey(chat), 0L)
    fun muted(chat: String) = mutedUntil(chat) > System.currentTimeMillis()
    private fun mute(chat: String, isGroup: Boolean) {
        prefs().edit().putLong("mute_" + convKey(chat), System.currentTimeMillis() + (if (isGroup) 1 else 6) * 3_600_000L).apply()
        synchronized(conversations) { conversations.remove(convKey(chat)) }
    }
    /** The owner turns PA back on in a chat ("PA, …" from the owner there). */
    fun unmute(chat: String) = prefs().edit().remove("mute_" + convKey(chat)).apply()
    private fun converse(chat: String) = synchronized(conversations) { conversations[convKey(chat)] = System.currentTimeMillis() }

    private fun stepBack(chat: String, why: String) {
        DetectionLog.add("system", "PA reply", "PA steps back: $why")
        ownerActive(chat, "")
    }

    /** The owner wrote in [chat] (not PA's own 🤖 message): PA steps back until it's asked again. */
    fun ownerActive(chat: String?, text: String) {
        if (chat == null || text.trimStart().startsWith("🤖")) return
        synchronized(conversations) { conversations.remove(convKey(chat)) }
        // the owner took over: PA's conversation with them is over → shrink it into their context window now
        bg.launch {
            val s = HubSettings(ctx)
            val h = s.pairing?.takeIf { s.enabled }?.let { HubClient(it) }
            val title = WhatsAppSender.cleanTitle(chat)
            com.paa.assistant.core.messaging.ChatMemory.end(ctx, com.paa.assistant.core.messaging.ChatMemory.id("g", title), h, "guest", title)
            com.paa.assistant.core.messaging.ChatMemory.end(ctx, com.paa.assistant.core.messaging.ChatMemory.id("grp", title), h, "group", title)
        }
    }

    /** Messages to PAA's own number are PAA's, not the owner's chats: they skip chat-task detection. */
    fun isPaaOnly(pkg: String) = pkg == PAA_PKG && paaNumber(ctx)

    suspend fun handle(pkg: String, chat: String, sender: String, text: String, action: android.app.Notification.Action? = null) {
        // the owner's own "Message yourself" chat is never a guest conversation (SelfChatInbox handles it)
        if (com.paa.assistant.core.messaging.SelfIdentity.isSelf(ctx, chat) ||
            Regex("\\(\\s*you\\s*\\)\\s*$", RegexOption.IGNORE_CASE).containsMatchIn(chat)) return
        val inGroup = sender != chat
        if (inGroup && !groupsOn(ctx)) { DetectionLog.add("system", "PA reply", "group replies are off (1:1 only for now)"); return }
        if (stopsPa(text) && (MENTION.containsMatchIn(text) || inConversation(chat))) {
            mute(chat, inGroup)
            DetectionLog.add("system", "PA reply", "told to stop: PA stays quiet here for ${if (inGroup) "1 h" else "6 h"}")
            return
        }
        if (muted(chat)) { DetectionLog.add("system", "PA reply", "muted in this chat (they said stop)"); return }
        // WhatsApp shows the same message to PAA more than once (notification re-posts): answer it once
        // The same message reaches PAA more than once (notification re-posts, the open-chat reader, a cut-off preview):
        // answer it once. Different messages are always answered. Never react to PAA's own words.
        val path = if (action != null) "notif" else "screen"
        val n = norm(text)
        val chatN = norm(WhatsAppSender.cleanTitle(chat))
        synchronized(recent) {
            val now = System.currentTimeMillis()
            seenMsgs.removeAll { now - it.third > 10 * 60_000L }
            val why = when {
                n.isEmpty() -> "empty"
                sentTexts.any { norm(it) == n } -> "PAA's own reply"
                // WhatsApp re-posts the notification after PAA's reply, sometimes under a different title: the same
                // words within 2 min count as the same message whatever the chat name says
                seenMsgs.any { (c, m, t) ->
                    // same words = same message for 15 min, whatever the chat name reads as (notification vs screen)
                    (m == n && (c == chatN || now - t < 15 * 60_000L)) ||
                        (now - t < 30_000L && (m.startsWith(n) || n.startsWith(m)))
                } -> "same message"
                else -> null
            }
            if (why != null) { DetectionLog.add("system", "PA reply", "skipped duplicate ($why, $path, #${n.hashCode() and 0xfff}, chat #${chatN.hashCode() and 0xfff})"); return }
            seenMsgs.add(Triple(chatN, n, now))
        }
        // their context window remembers what PA already answered — also after the app restarted
        // separate keys: a group never shares a window with a person who happens to have the same name
        val memId = com.paa.assistant.core.messaging.ChatMemory.id(if (sender != chat) "grp" else "g", WhatsAppSender.cleanTitle(chat))
        if (com.paa.assistant.core.messaging.ChatMemory.seen(ctx, memId, text.replace(TRIGGER, "").trim().ifEmpty { text },
                30 * 60_000L, setOf("paa"))) {
            DetectionLog.add("system", "PA reply", "skipped duplicate (already answered, $path)"); return
        }
        DetectionLog.add("system", "PA reply", "answering ($path, #${n.hashCode() and 0xfff}, chat #${chatN.hashCode() and 0xfff})")
        val t0 = System.currentTimeMillis()
        // The message's own Reply button (kept from its notification); else look for the chat's notification now
        suspend fun send(raw: String): Boolean {
            // owner's chat with PAA's own number gets plain replies; everyone else: 🤖 (+ the member's name in groups)
            val reply = if (pkg == PAA_PKG && chat.equals(ownerChat(ctx), ignoreCase = true)) raw else signed(raw, if (sender != chat) sender else null)
            val ok = (action != null && WhatsAppSender.sendWith(ctx, action, reply)) ||
                WhatsAppSender.replyInChat(ctx, chat, reply, "📤 PAA → $chat", pkg, counted = false) ||
                // the chat is open on screen (no notification): type it into that chat
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    ChatTaskAccessibilityService.replyInOpenChat(pkg, chat, reply)
                }
            DetectionLog.add("→ $chat", reply, if (ok) "📤 PAA replied in ${(System.currentTimeMillis() - t0) / 100 / 10.0} s" else "❌ PAA couldn't reply (no WhatsApp notification to reply from)")
            if (ok) synchronized(recent) { sentTexts.addLast(reply.trim()); while (sentTexts.size > 20) sentTexts.removeFirst() }
            // PA's reply belongs in the chat's history too (shown as PA in the app, and context for the next message)
            if (ok && pkg == "com.whatsapp") runCatching {
                history.insert(com.paa.assistant.data.models.ChatLineEntity(chatKey = "WHATSAPP|$chat", line = "PA: ${reply.removePrefix("🤖").trim().take(214)}", isGroup = sender != chat))
            }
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
        val s = HubSettings(ctx)
        val hub = s.pairing?.takeIf { s.enabled }?.let { HubClient(it) }
        val mem = com.paa.assistant.core.messaging.ChatMemory
        val isGroup = sender != chat
        val groupTitle = WhatsAppSender.cleanTitle(chat)
        // group: one shared window for everyone in it; 1:1: that person's own window
        val hist = mem.history(ctx, memId, hub, if (isGroup) "group" else "guest", if (isGroup) groupTitle else sender)
        // Linked windows — privacy wall: only the person who is writing, never another member's private chat
        val privateNotes: String
        val groupNotes: String
        if (isGroup) {
            mem.noteMember(ctx, groupTitle, sender)
            privateNotes = mem.brief(ctx, mem.id("g", sender), 4)          // the writer's own 1:1 chat with PA
            groupNotes = ""
        } else {
            privateNotes = ""
            groupNotes = mem.groupsOf(ctx, sender).take(3).mapNotNull { g ->   // groups they're in (shared with them anyway)
                mem.brief(ctx, mem.id("grp", g), 0).takeIf { it.isNotBlank() }?.let { "[$g]\n$it" }
            }.joinToString("\n").take(1500)
        }
        val said = if (sender != chat) "$sender: ${q.take(400)}" else q.take(400)
        // other people only ever get a busy/free category, never details (OwnerContext.status)
        val status = runCatching { com.paa.assistant.core.brain.OwnerContext.status(ctx, repository)?.phrase }.getOrNull()
        val continuing = inConversation(chat)
        // the real chat (the owner's own lines too), so the laptop can tell "talking to PA" from "talking to the owner"
        val chatRecent = runCatching { history.recent("WHATSAPP|$chat", 12).reversed() }.getOrDefault(emptyList())
        val fromHub = hub?.guest(ownerName, com.paa.assistant.core.messaging.ContactResolver.firstName(sender), q, hist, status, continuing, privateNotes, groupNotes, if (isGroup) groupTitle else null,
            chatRecent, savedAs = if (isGroup) "" else WhatsAppSender.cleanTitle(sender),
            named = addressed(text))?.getOrNull()   // spoken to PA ("PA" was stripped from q): the laptop must answer
        if (fromHub?.toOwner == true) { stepBack(chat, "they're talking to you, not PA"); return }
        // laptop away: only the plain name check ("Riya, …" to an owner called Riya) can tell
        if (fromHub == null && !isGroup && continuing && !MENTION.containsMatchIn(text) && addressesOwner(text)) {
            stepBack(chat, "they're talking to you by name"); return
        }
        val g = fromHub
            ?: HubClient.GuestReply("Hi, I'm PAA, $ownerName's AI assistant. I'll pass your message on.", "$sender: ${q.take(200)}", false)
        if (!g.forPa) { DetectionLog.add("system", "PA reply", "PA only mentioned in passing — no reply"); return }
        val kind = if (isGroup) "group" else "guest"
        val wname = if (isGroup) groupTitle else sender
        mem.add(ctx, memId, "them", said, hub, kind, wname)
        val (reply, note) = g.reply to g.forOwner
        // owner's rule (2026-12-03): PA calls only the person asking, never someone else they name ("PA call Karthik")
        if (com.paa.assistant.core.skills.GuestCalls.callsSomeoneElse(q)) {
            DetectionLog.add("system", "PA reply", "asked to call someone else — refused")
            if (send("I can only call you, not anyone else. If someone else wants a call, they can ask me themselves.")) countReply(chat)
            return
        }
        // "PA, call me": PAA calls them back on its own (owner's standing rule), within GuestCalls' limits
        if (g.wantsCall && hub != null) {
            // the person asking: in a group that's the member who wrote, never the group
            val why = com.paa.assistant.core.skills.GuestCalls.request(ctx, hub, sender, sender, ownerName)
            if (why != null) {   // not possible right now: say so instead of promising a call
                send("Sorry, I can't call right now ($why). I've told $ownerName.")
                notifyOwner("$sender asked PA to call", "Couldn't: $why")
                return
            }
        }
        if (send(reply)) {
            countReply(chat); if (sender == chat && (addressed(text) || inConversation(chat))) converse(chat)
            mem.add(ctx, memId, "paa", (if (isGroup) "(to $sender) " else "") + reply, hub, kind, wname)
            // quiet for 20 min = the conversation ended: shrink it then (also done the next time they write)
            bg.launch {
                kotlinx.coroutines.delay(mem.END_GAP_MS + 60_000L)
                if (!inConversation(chat)) mem.history(ctx, memId, HubSettings(ctx).let { x -> x.pairing?.takeIf { x.enabled }?.let { HubClient(it) } }, kind, wname)
            }
        }
        // they need the owner right now: a popup that's the first thing the owner sees (the owner decides what to do)
        if (g.urgent) {
            DetectionLog.add("system", "PA reply", "urgent: popup shown to you (${g.urgentWants})")
            com.paa.assistant.ui.overlay.UrgentActivity.show(ctx, sender, if (isGroup) groupTitle else sender, note, q, g.urgentWants)
        }
        if (note != null) {
            repository.createTask(TaskEntity(title = note.take(120), sourceApp = "WhatsApp (via PAA)", sourceMessage = q.take(500),
                priority = if (g.urgent) 3 else 1))
            if (!g.urgent) notifyOwner("$sender left you a message", note)
        }
    }

    /**
     * The owner sent "PA, …" in [chat] (seen in the open chat). If the laptop decides it's really an instruction to PA
     * (not just talk about PA), PA posts its answer in that chat — made only from the chat's own recent messages.
     */
    suspend fun ownerSaid(pkg: String, chat: String, text: String, recent: List<Pair<Boolean, String>>, isGroup: Boolean = false) {
        if (isGroup && !groupsOn(ctx)) return
        if (!addressed(text) || isPaWords(text)) return
        unmute(chat)
        // "ask PA who you are", "PA se pooch": the owner tells the OTHER person to use PA — they'll write to PA themselves
        if (TELLS_THEM.containsMatchIn(text)) { DetectionLog.add("system", "PA reply", "you told them to ask PA — waiting for them"); return }
        val key = "owner|$pkg|${chat.lowercase()}|${text.lowercase().filter { it.isLetterOrDigit() }}"
        val words = text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotBlank() }.toSet()
        synchronized(recentOwner) {
            val now = System.currentTimeMillis()
            recentOwner.entries.removeAll { now - it.value > 10 * 60_000L }
            if (recentOwner.containsKey(key)) return
            // an edited version of a request PA just handled (same chat, mostly the same words, within 3 min)
            val edited = recentOwner.entries.any { (k, at) ->
                now - at < 3 * 60_000L && k.startsWith("owner|$pkg|${chat.lowercase()}|") &&
                    (recentWords[k] ?: emptySet()).let { w -> w.isNotEmpty() && (w intersect words).size.toDouble() / (w union words).size >= 0.6 }
            }
            if (edited) { DetectionLog.add("system", "PA reply", "edited message — already handled"); return }
            recentOwner[key] = now
            recentWords[key] = words
        }
        val s = HubSettings(ctx)
        val hub = s.pairing?.takeIf { s.enabled }?.let { HubClient(it) } ?: return
        val ownerName = com.paa.assistant.core.profile.UserProfile.names.firstOrNull()?.replaceFirstChar { it.uppercase() } ?: "the owner"
        val arr = org.json.JSONArray().apply { recent.takeLast(25).forEach { (me, t) -> put(org.json.JSONObject().put("me", me).put("text", t)) } }
        val msg = hub.ownerPa(ownerName, chat, text, arr).getOrNull() ?: run {
            DetectionLog.add("system", "PA reply", "owner's PA mention: not an instruction, no reply"); return
        }
        // the owner is in this chat right now: type it there (their box is empty — they just sent); else the notification
        var ok = false
        repeat(3) {
            if (!ok) {
                ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { ChatTaskAccessibilityService.replyInOpenChat(pkg, chat, msg) }
                    || WhatsAppSender.replyInChat(ctx, chat, msg, "📤 PA (asked by you)", pkg, counted = false)
                if (!ok) kotlinx.coroutines.delay(1_500)
            }
        }
        DetectionLog.add("→ $chat", msg, if (ok) "📤 PA did what you asked" else "❌ PA couldn't post in the chat")
    }

    private val recentOwner = HashMap<String, Long>()
    private val recentWords = HashMap<String, Set<String>>()

    private fun prefs() = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun day() = java.text.SimpleDateFormat("yyyyMMdd", Locale.US).format(java.util.Date())
    private fun countKey(chat: String) = "n_${day()}_${chat.lowercase().hashCode()}"
    private fun underDailyLimit(chat: String) = prefs().getInt(countKey(chat), 0) < PER_CHAT_DAILY
    private fun countReply(chat: String) = prefs().edit().putInt(countKey(chat), prefs().getInt(countKey(chat), 0) + 1).apply()

    private fun notifyOwner(title: String, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("paa_inbox", "PAA replies", NotificationManager.IMPORTANCE_DEFAULT))
        nm.notify(7500 + (System.currentTimeMillis() % 50).toInt(), NotificationCompat.Builder(ctx, "paa_inbox")
            .setSmallIcon(com.paa.assistant.R.drawable.ic_stat_chat).setColor(0xFFFF6A1F.toInt()).setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true).build())
    }

    companion object {
        /**
         * Owner's rule (2026-12-02): every automatic reply starts with 🤖; in a group, it first names the person PAA is
         * answering ("🤖 Ravi, …").
         */
        fun signed(text: String, groupMember: String?): String {
            var t = text.trim().removePrefix("🤖").trim()
            if (groupMember.isNullOrBlank()) return "🤖 $t"
            val first = com.paa.assistant.core.messaging.ContactResolver.firstName(groupMember)
            // the model often greets them itself ("Karthik, …", "Hi Karthik! …"): drop that so the name shows once
            if (first.isNotBlank()) {
                val lead = Regex("^(?:(?:hi|hey|hello|haan|ok|okay)[\\s,!]+)?" + Regex.escape(first) + "\\s*[,!:.\\-–—]+\\s*", RegexOption.IGNORE_CASE)
                t = t.replace(lead, "").ifBlank { t }
            }
            return "🤖 " + (if (first.isNotBlank()) "$first, " else "") + t
        }

        const val PAA_PKG = "com.whatsapp.w4b"
        private const val PREFS = "paa_guest_chat"
        private const val PER_CHAT_DAILY = 40
        /** "PA, …", "@PA …", "oyee PA …", "PAA: …" at the start of a message. */
        /** PA's own words (its replies carry 🤖 / start with "PA:") — never a request to PA. */
        fun isPaWords(text: String): Boolean = text.contains("🤖") || Regex("^\\s*PA\\s*:").containsMatchIn(text)

        /**
         * The message speaks TO the owner by name (here the owner is "Riya"): "Riya, ...", "hi Riya", "..., Riya?" or "@Riya".
         * Talking ABOUT them ("is Riya coming?") is still for PA.
         */
        fun addressesOwner(text: String, owner: List<String> = com.paa.assistant.core.profile.UserProfile.names): Boolean {
            val names = owner.filter { it.isNotBlank() }
            if (names.isEmpty()) return false
            val n = names.joinToString("|") { Regex.escape(it) }
            val greet = """(?:hi|hii+|hey|hello|helo|oye+|oi|arre|are|bhai|bro|yo|sun|suno|listen)"""
            val tail = """(?:\s*(?:bhai|bro|yaar|ji))?"""
            val o = RegexOption.IGNORE_CASE
            return Regex("""@($n)\b""", o).containsMatchIn(text) ||                                   // @Riya
                Regex("""^\s*(?:$greet[\s,!]+)?($n)\b$tail\s*[,!:?.\-]""", o).containsMatchIn(text) ||  // "Riya, ..." / "hey Riya!"
                Regex("""^\s*$greet[\s,!]+($n)\b""", o).containsMatchIn(text) ||
                Regex("""^\s*($n)\s+(?:bhai|bro|yaar|ji)\b""", o).containsMatchIn(text) ||               // "Riya bhai notes bhej de"                     // "hi Riya kab aayega"
                Regex(""",\s*(?:$greet\s+)?($n)$tail\s*[?!.]*\s*$""", o).containsMatchIn(text)        // "..., Riya?"
        }

        /** "ask PA …", "message PA", "PA se pooch": the owner telling the OTHER person to talk to PA. */
        val TELLS_THEM = Regex("""\b(?:ask|tell|message|msg|ping|try|use|text|dm)\s+(?:the\s+|my\s+)?@?paa?\b|\bpaa?\s+(?:se|ko)\s+(?:pooch|puch|pooc|bol|bata|message|msg|keh|kah)""", RegexOption.IGNORE_CASE)

        /** "PA" anywhere in a message (whole word, or @PA); whether it's really for PA is the laptop's call. */
        val MENTION = Regex("(?:^|[^\\p{L}\\p{N}@])@?(?:pa|paa)(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
        /** Spoken TO PA: starts with it ("PA, …", "@PA", "hey PA", "oye PA") or ends with it as a call ("…, PA", "… PA?"). */
        private val ADDRESS_START = Regex("^\\W*(?:(?:hi|hii+|hey|hello|helo|oye+|arre|are|ok|okay|acha|achha|bhai|yo)[\\s,!]+)?@?paa?(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
        private val ADDRESS_END = Regex("(?:,\\s*@?paa?|\\s@?paa?\\s*\\?+)[\\s.!?]*$", RegexOption.IGNORE_CASE)
        fun addressed(text: String): Boolean = !isPaWords(text) && text.trim().let { ADDRESS_START.containsMatchIn(it) || ADDRESS_END.containsMatchIn(it) }
        /** "PA stop", "shut up", "chup", "stfu", "why is PA talking" — told to be quiet. */
        private val STOP = Regex("\\b(?:shut\\s*up|stfu|chup+|band\\s*kar\\w*|bas\\s*kar\\w*|be\\s*quiet|mat\\s*bol\\w*|don'?t\\s*talk|shush|go\\s*away|why\\s*(?:tf\\s*)?is\\s*(?:pa|paa|it|this)\\s*talking|pissing\\s*me\\s*off)\\b", RegexOption.IGNORE_CASE)
        /** Words that only mean "be quiet" as the whole point of the message: "PA stop", "stop it", "you're annoying" —
         *  not "PA, which bus stop?", "is the library quiet?", "my prof is annoying, remind me…" (those muted PA for 6 h). */
        private val STOP_WEAK = Regex("(?<!bus |pit |full |next |last |non[- ])\\b(?:stop|quiet|leave\\s*it|irritat\\w*|annoying|explode)\\b(?:\\s+(?:it|this|that|talking|replying|messaging|texting|now|pls|plz|please|bro|bhai|yaar|man|already|ffs))*[\\s.!]*$", RegexOption.IGNORE_CASE)
        fun stopsPa(text: String): Boolean = !isPaWords(text) &&
            (STOP.containsMatchIn(text) || !text.trim().endsWith("?") && STOP_WEAK.containsMatchIn(text.trim()))
        val TRIGGER = Regex("^\\s*(?:@|oye+ |oyee |hey )?paa?\\b[\\s,:!.-]*", RegexOption.IGNORE_CASE)

        /** PA in WhatsApp groups. Off (owner, 2026-12-03: "only message someone personally, not in group, until I make
         *  it properly"); turn on with prefs paa_guest_chat/groups = true once group replies are reworked. */
        fun groupsOn(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("groups", false)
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
