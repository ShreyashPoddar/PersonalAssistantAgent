package com.paa.assistant.services

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import javax.inject.Inject

/**
 * ChatTaskAccessibilityService — covers what notifications can't:
 *
 *  1. Messages the user SENDS (WhatsApp / Telegram): processed once, when sent — not while typing.
 *  2. Messages RECEIVED while that WhatsApp chat is open (WhatsApp posts no notification then):
 *     read from the chat screen, only if timestamped within the last few minutes.
 *
 * Everything goes to [ChatMessageProcessor] and stays on the phone. Only these WhatsApp views are
 * read: the chat header name, message text, message time, sender name in groups, and the
 * sent-tick marker. The service is limited to WhatsApp/Telegram in accessibility_service_config.xml.
 */
@AndroidEntryPoint
class ChatTaskAccessibilityService : AccessibilityService() {

    @Inject lateinit var processor: ChatMessageProcessor
    @Inject lateinit var guestChat: GuestChat
    @Inject lateinit var selfChatInbox: SelfChatInbox

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Outgoing: the text currently in the message box
    private var draft = ""
    private var draftPackage = ""

    // Incoming (open chat): what has been seen already
    private val seen = object : LinkedHashMap<String, Boolean>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 500
    }
    private var openChat: String? = null
    private var lastScan = 0L
    private var trailingScan = false
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onDestroy() {
        running = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onServiceConnected() {
        super.onServiceConnected()
        running = this
        DetectionLog.init(this)
        DetectionLog.add("system", "Accessibility", "✅ connected — sent messages & open chats will be read")
        // Bring the "Oyee PA" listener back if it was on (best effort; Android may require opening the app)
        com.paa.assistant.services.WakeListenerService.startIfEnabled(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString() ?: return
        // the owner's "Me" profile: text on screen in any app except the excluded ones (ScreenNotes)
        com.paa.assistant.core.brain.ScreenNotes.onEvent(this, event)
        val app = when (pkg) {
            "com.whatsapp", "com.whatsapp.w4b" -> ChatApp.WHATSAPP
            "org.telegram.messenger" -> ChatApp.TELEGRAM
            else -> return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val text = event.text?.joinToString(" ")?.trim().orEmpty()
                // Box cleared in one go after holding text → the message was sent
                // (deleting with backspace shrinks it one character at a time instead)
                // …but only if the text then shows up as a bubble (select-all + delete also clears it)
                if (text.isEmpty() && draft.length >= 3 && event.beforeText?.length?.let { it >= 2 } != false) {
                    val sent = draft
                    val sentPkg = pkg
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        if (visibleMessages(sentPkg).takeLast(3).any { it == sent.trim() }) onSent(sent, app)
                    }, 1_500)
                }
                draft = text
                draftPackage = pkg
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val id = event.source?.viewIdResourceName.orEmpty()
                val desc = event.contentDescription?.toString().orEmpty()
                if ((id.endsWith(":id/send") || id.endsWith(":id/conversation_entry_action_button") || id.endsWith(":id/send_container") || desc.equals("Send", ignoreCase = true)) && draft.length >= 3 && draftPackage == pkg) {
                    onSent(draft, app)
                    draft = ""
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (app == ChatApp.WHATSAPP) { tapSendIfApproved(pkg); scanOpenChat(pkg) }
            }
        }
    }

    /** A message the owner approved in PAA is open in its chat, text filled in: tap Send once. */
    private fun tapSendIfApproved(pkg: String) {
        val p = pendingSend ?: return
        if (System.currentTimeMillis() > p.until) { pendingSend = null; return }
        val root = try { rootInActiveWindow } catch (e: Exception) { null } ?: return
        if (root.packageName?.toString() != pkg) return  // never tap anything unless WhatsApp itself is in front (P1-T11)
        val chat = findText(root, "$pkg:id/conversation_contact_name") ?: return
        if (!chat.equals(p.chat, ignoreCase = true) && !chat.contains(p.chat, ignoreCase = true) && !p.chat.contains(chat, ignoreCase = true)) return
        val box = root.findAccessibilityNodeInfosByViewId("$pkg:id/entry")?.firstOrNull()
        if (box?.text?.toString()?.trim() != p.text.trim()) return
        // Newer WhatsApp: the mic button turns into Send (conversation_entry_action_button) once text is typed
        val send = SEND_IDS.firstNotNullOfOrNull { root.findAccessibilityNodeInfosByViewId("$pkg:id/$it")?.firstOrNull() } ?: return
        pendingSend = null
        send.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun onSent(text: String, app: ChatApp) {
        val chat = currentChatName()
        val key = "${chat}|${text.trim()}"
        if (seen.put(key, true) != null) return
        val context = visibleMessages(draftPackage).filter { it != text.trim() }.takeLast(4)
        val msg = ChatMessage(text, app, outgoing = true, chatName = chat, sender = null, isGroup = currentChatIsGroup(), recentMessages = context)
        scope.launch { processor.process(msg) }
    }

    /** Texts of the message bubbles currently on screen, oldest first (context for "it"/"that"). */
    private fun visibleMessages(pkg: String): List<String> = try {
        rootInActiveWindow?.findAccessibilityNodeInfosByViewId("$pkg:id/message_text")
            ?.filter { real(it, pkg) }
            ?.mapNotNull { it.text?.toString()?.trim()?.takeIf { t -> t.isNotEmpty() } }
            .orEmpty()
    } catch (e: Exception) {
        emptyList()
    }

    /** Reads new incoming messages from the open WhatsApp chat (no notification is posted for them). */
    private fun scanOpenChat(pkg: String) {
        val now = System.currentTimeMillis()
        if (now - lastScan < 800) {
            // Throttled: still look once more when the burst settles, or its last message is missed
            if (!trailingScan) { trailingScan = true; handler.postDelayed({ trailingScan = false; scanOpenChat(pkg) }, 900) }
            return
        }
        lastScan = now

        val root = appRoot(pkg) ?: return
        // Left the chat: coming back must count as opening it again (messages that came meanwhile are new)
        val chat = findText(root, "$pkg:id/conversation_contact_name") ?: run { if (root.packageName == pkg) openChat = null; return }
        // Hidden, password, tiny or other-app nodes never reach PAA (P1-T11)
        val bubbles = root.findAccessibilityNodeInfosByViewId("$pkg:id/message_text")?.filter { real(it, pkg) } ?: return
        val firstLook = chat != openChat
        openChat = chat
        // On opening a chat, messages that arrived since it was last open are new to PAA — e.g. a
        // locked chat, whose notifications hide the text. Older ones are history.
        val prefs = getSharedPreferences("chat_last_open", MODE_PRIVATE)
        val since = if (firstLook) maxOf(prefs.getLong(chat, 0L), now - 12 * 3_600_000L) else now - 3 * 60_000L
        prefs.edit().putLong(chat, now).apply()
        val isGroup = root.findAccessibilityNodeInfosByViewId("$pkg:id/name_in_group_tv")?.isNotEmpty() == true

        val allTexts = bubbles.mapNotNull { it.text?.toString()?.trim() }
        for (node in if (firstLook) bubbles else bubbles.takeLast(8)) {
            val text = node.text?.toString()?.trim() ?: continue
            val bubble = rowOf(node) ?: continue
            val stamp = findText(bubble, "$pkg:id/date")
            // the time is part of the key: the same words sent again later are a new message
            val key = "$chat|$text|${stamp.orEmpty()}"
            if (seen.containsKey(key)) continue
            seen[key] = true
            val selfChat = isSelfChat(root, pkg, chat)
            // in "Message yourself" every message is the owner's (PAA's own replies start with 🤖)
            val mine = selfChat || isMine(bubble, pkg, node)
            // the owner's "Message yourself" chat is PAA's inbox: what they send there is for PAA; PAA answers in it
            if (selfChat) {
                DetectionLog.add("system", "Message yourself", "open chat: message for PAA")
                // only what's sent while it's open (or in the last 2 minutes), never older history
                val sentAt = stamp?.let(::parseClockTime)
                // a readable time decides it: an old bubble scrolled into view ("8:43 PM" yesterday reads as a
                // future time today) is not new; only an unreadable time falls back to "appeared while open"
                val justSent = if (sentAt != null) now - sentAt in -60_000L..2 * 60_000L else !firstLook
                if (justSent && !text.trimStart().startsWith("🤖")) {
                    scope.launch(Dispatchers.IO) {
                        runCatching {
                            selfChatInbox.handle(text, needMention = true) { reply ->
                                scope.launch {
                                    if (!replyInOpenChat(pkg, chat, "🤖 " + reply.trim())) selfChatInbox.notifyOwner(reply)
                                }
                            }
                        }
                    }
                }
                continue
            }
            val forPa = !mine && guestChat.wants(pkg, isGroup, text, chat)
            // Only messages that just arrived (or that came while the chat was closed). A bubble that appears while
            // the chat is already open is new even if its time can't be read.
            val time = stamp?.let(::parseClockTime)
            val fresh = if (time != null) time >= since - 60_000L && time - now <= 60_000L else !firstLook
            // opening a chat: "PA" messages from before were answered from their notification already — only reply
            // to ones from the last 2 minutes (or that arrive while it's open)
            val paFresh = !firstLook || (time != null && now - time < 2 * 60_000L)
            // the owner wrote here just now: PA steps back. Their older messages still on screen when the chat is
            // opened don't count — opening a chat alone never stops PA
            if (mine && paFresh) guestChat.ownerActive(chat, text)
            if (forPa && !paFresh) { DetectionLog.add("system", "PA reply", "open chat: older PA message, already handled"); continue }
            if (forPa) DetectionLog.add("system", "PA reply", "open chat: PA message seen (${if (fresh) "new" else "old"}, time ${if (time != null) "read" else "unreadable"})")
            if (!fresh || time == null && !forPa) continue
            val context = allTexts.takeWhile { it != text }.takeLast(4)
            if (mine) {
                // "PA, summarize this for her": the owner asking PA inside this chat (the laptop tells talk-about-PA apart)
                // only when just sent (reopening a chat must not re-run old requests), and never PA's own replies
                if (GuestChat.MENTION.containsMatchIn(text) && !GuestChat.isPaWords(text) && paFresh) {
                    val recent = bubbles.mapNotNull { b ->
                        val bt = b.text?.toString()?.trim() ?: return@mapNotNull null
                        val bb = rowOf(b) ?: return@mapNotNull null
                        isMine(bb, pkg, b) to bt
                    }
                    scope.launch(Dispatchers.IO) { runCatching { guestChat.ownerSaid(pkg, chat, text, recent) } }
                }
                // Sent-tick marker = the owner's message: read from the bubble, however it was sent
                val msg = ChatMessage(text, ChatApp.WHATSAPP, outgoing = true, chatName = chat, sender = null, isGroup = isGroup, recentMessages = context)
                scope.launch { processor.process(msg) }
                continue
            }

            val sender = if (isGroup) findText(bubble, "$pkg:id/name_in_group_tv") else chat
            // "PA …" in the chat the owner has open (WhatsApp posts no notification then): PAA answers here
            if (forPa) {
                val who = sender ?: chat
                scope.launch(Dispatchers.IO) { runCatching { guestChat.handle(pkg, chat, who, text) } }
                if (guestChat.isPaaOnly(pkg)) continue
            }
            val msg = ChatMessage(text, ChatApp.WHATSAPP, outgoing = false, chatName = chat, sender = sender, isGroup = isGroup, recentMessages = context)
            scope.launch { processor.process(msg) }
        }
    }

    /**
     * The owner's own bubble: WhatsApp's tick marker, or — newer versions don't expose it — a bubble that sits on the
     * right side of the screen (theirs hug the left edge).
     */
    private fun isMine(row: AccessibilityNodeInfo, pkg: String, textNode: AccessibilityNodeInfo? = null): Boolean {
        // measured on the owner's phone: their own rows carry the tick icon (id/status); others' don't
        if (row.findAccessibilityNodeInfosByViewId("$pkg:id/status")?.isNotEmpty() == true) return true
        // and their text starts right of the middle-ish (others' start at the left edge, ~5% of the width)
        val r = android.graphics.Rect().also { (textNode ?: row).getBoundsInScreen(it) }
        val w = resources.displayMetrics.widthPixels
        return textNode != null && r.left > w * 0.12 && r.right > w * 0.85
    }

    /** The message's own row (conversation_row_*), measured: message_text → its parent row; never the whole list. */
    private fun rowOf(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var n: AccessibilityNodeInfo? = node.parent
        repeat(3) {
            val id = n?.viewIdResourceName.orEmpty()
            if (id.contains("conversation_row") || id.endsWith("main_layout")) return n
            n = n?.parent
        }
        return node.parent
    }

    /** WhatsApp's "Message yourself" chat: "<Name> (You)" in the header, or "Message yourself" under it. */
    fun isSelfChat(root: AccessibilityNodeInfo, pkg: String, chat: String): Boolean =
        SELF_CHAT.containsMatchIn(chat) || chat.equals("You", ignoreCase = true) ||
            com.paa.assistant.core.messaging.SelfIdentity.isSelf(this, chat) ||
            findText(root, "$pkg:id/conversation_contact_status")?.contains("message yourself", ignoreCase = true) == true

    /** WhatsApp's own window (the active window is often the keyboard while typing). */
    fun appRoot(pkg: String): AccessibilityNodeInfo? {
        // WhatsApp can have several windows (chat list, the open chat, pop-ups): prefer the one showing an open chat
        val roots = runCatching {
            windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                .mapNotNull { w -> w.root?.takeIf { it.packageName?.toString() == pkg } }
        }.getOrDefault(emptyList()) + listOfNotNull(try { rootInActiveWindow?.takeIf { it.packageName?.toString() == pkg } } catch (e: Exception) { null })
        return roots.firstOrNull { r -> r.findAccessibilityNodeInfosByViewId("$pkg:id/conversation_contact_name")?.isNotEmpty() == true }
            ?: roots.firstOrNull()
    }

    private fun real(node: AccessibilityNodeInfo, pkg: String): Boolean {
        val r = android.graphics.Rect().also { node.getBoundsInScreen(it) }
        return com.paa.assistant.core.security.NodeFilter.keep(
            com.paa.assistant.core.security.NodeLite(
                node.text?.toString(), node.isVisibleToUser, node.isPassword, r.width(), r.height(), node.packageName?.toString()
            ), pkg
        )
    }

    private fun findText(node: AccessibilityNodeInfo, id: String): String? = try {
        node.findAccessibilityNodeInfosByViewId(id)?.firstOrNull()?.text?.toString()?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }

    /** Name of the open chat, read ONLY from the conversation header view. */
    private fun currentChatName(): String? = try {
        rootInActiveWindow?.let { root ->
            CHAT_HEADER_IDS.firstNotNullOfOrNull { id -> findText(root, id) }
        }
    } catch (e: Exception) {
        null
    }

    private fun currentChatIsGroup(): Boolean = try {
        rootInActiveWindow?.let { root ->
            GROUP_SENDER_IDS.any { root.findAccessibilityNodeInfosByViewId(it)?.isNotEmpty() == true }
        } ?: false
    } catch (e: Exception) {
        false
    }

    /** "10:32 pm" / "22:32" (today) → timestamp. */
    private fun parseClockTime(s: String): Long? {
        // WhatsApp writes "9:41 pm" with U+202F (narrow no-break space); SimpleDateFormat wants a plain space
        val clean = s.replace(Regex("[\\s\u00A0\u202F\u2007]+"), " ").trim()
        for (pattern in listOf("h:mm a", "hh:mm a", "HH:mm")) {
            try {
                val parsed = SimpleDateFormat(pattern, Locale.ENGLISH).parse(clean) ?: continue
                val t = Calendar.getInstance().apply { time = parsed }
                val at = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, t.get(Calendar.HOUR_OF_DAY))
                    set(Calendar.MINUTE, t.get(Calendar.MINUTE))
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                // "11:58 pm" read just after midnight was yesterday
                return if (at - System.currentTimeMillis() > 60 * 60_000L) at - 24 * 3_600_000L else at
            } catch (_: Exception) {}
        }
        return null
    }

    companion object {
        private data class PendingSend(val chat: String, val text: String, val until: Long)
        @Volatile private var pendingSend: PendingSend? = null
        @Volatile private var running: ChatTaskAccessibilityService? = null

        fun isRunning() = running != null

        /**
         * Debug: WhatsApp's screen STRUCTURE (windows, view ids, classes, bounds, text LENGTH only — never text) so
         * reading/typing can be fixed against the real layout. Returns null if the service isn't running.
         */
        fun structure(pkg: String): String? {
            val svc = running ?: return null
            val sb = StringBuilder()
            val ws = runCatching { svc.windows }.getOrDefault(emptyList())
            sb.append("windows=${ws.size} active=${runCatching { svc.rootInActiveWindow?.packageName }.getOrNull()}\n")
            ws.forEach { w ->
                val r = w.root
                sb.append("W type=${w.type} pkg=${r?.packageName} layer=${w.layer} focused=${w.isFocused}\n")
                if (r?.packageName?.toString() == pkg) dump(r, 0, sb)
            }
            return sb.toString()
        }

        private fun dump(n: AccessibilityNodeInfo, depth: Int, sb: StringBuilder) {
            if (depth > 30 || sb.length > 60_000) return
            val b = android.graphics.Rect().also { n.getBoundsInScreen(it) }
            val id = n.viewIdResourceName?.substringAfter(":id/") ?: "-"
            val cls = n.className?.toString()?.substringAfterLast('.') ?: "-"
            val t = n.text?.length ?: 0
            val cd = n.contentDescription?.toString()?.let { if (n.isClickable) it.take(20) else "len${it.length}" } ?: ""
            if (id != "-" || t > 0 || n.isEditable || n.isClickable)
                sb.append("  ".repeat(depth.coerceAtMost(12))).append("$cls id=$id [${b.left},${b.top},${b.right},${b.bottom}] text=$t")
                    .append(if (n.isEditable) " EDIT" else "").append(if (n.isClickable) " click cd=$cd" else "").append('\n')
            for (i in 0 until n.childCount) n.getChild(i)?.let { dump(it, depth + 1, sb) }
        }

        /**
         * Type [text] into the chat that is open on screen and send it — only when WhatsApp itself is in front, the
         * open chat is [chat], and the owner's message box is empty (never touches their draft). Main thread.
         */
        fun replyInOpenChat(pkg: String, chat: String, text: String): Boolean {
            val why = typeInOpenChat(pkg, chat, text) ?: return true
            DetectionLog.add("system", "PA reply", "open chat: couldn't type ($why)")
            return false
        }

        /** Type into the owner's "Message yourself" chat if that's the chat open on the phone right now. */
        fun replyInOpenSelfChat(pkg: String, text: String): Boolean {
            val svc = running ?: return false
            val root = svc.appRoot(pkg) ?: return false
            val open = svc.findText(root, "$pkg:id/conversation_contact_name") ?: return false
            if (!svc.isSelfChat(root, pkg, open)) return false
            return typeInOpenChat(pkg, open, text) == null
        }

        /** Debug dry run of [typeInOpenChat]: every lookup, nothing typed or sent. */
        fun typeCheck(pkg: String): String {
            val svc = running ?: return "accessibility off"
            val roots = runCatching { svc.windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                .mapNotNull { it.root } }.getOrDefault(emptyList())
            val root = svc.appRoot(pkg) ?: return "app windows=${roots.size} pkgs=${roots.map { it.packageName }} → no WhatsApp root"
            val open = svc.findText(root, "$pkg:id/conversation_contact_name")
            val box = root.findAccessibilityNodeInfosByViewId("$pkg:id/entry")?.firstOrNull()
            val shown = box?.text?.toString().orEmpty()
            return "app windows=${roots.size}, header=${open != null} (len ${open?.length ?: 0}), box=${box != null}, " +
                "boxTextLen=${shown.length} hint=${box?.isShowingHintText} hintText=${box?.hintText?.length} placeholderMatch=" +
                Regex("^(type a )?message$", RegexOption.IGNORE_CASE).matches(shown.trim())
        }

        /** null = sent; otherwise which step failed (logged, no message text). */
        private fun typeInOpenChat(pkg: String, chat: String, text: String): String? {
            val svc = running ?: return "accessibility off"
            val root = svc.appRoot(pkg) ?: return "WhatsApp not on screen"
            val open = svc.findText(root, "$pkg:id/conversation_contact_name") ?: return "no chat open"
            val a = open.lowercase().filter { it.isLetterOrDigit() }; val b = chat.lowercase().filter { it.isLetterOrDigit() }
            if (a.isEmpty() || !(a == b || a.contains(b) || b.contains(a))) return "a different chat is open"
            val box = root.findAccessibilityNodeInfosByViewId("$pkg:id/entry")?.firstOrNull()
                ?: findFirst(root) { it.className?.toString() == "android.widget.EditText" && it.isEditable }
                ?: return "no message box"
            val shown = box.text?.toString().orEmpty()
            val empty = shown.isBlank() || box.isShowingHintText || shown == box.hintText?.toString() ||
                Regex("^(type a )?message$", RegexOption.IGNORE_CASE).matches(shown.trim())
            if (!empty) return "your message box isn't empty"
            val args = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
            if (!box.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return "couldn't fill the box"
            Thread.sleep(250)   // the Send button appears once there's text
            val fresh = svc.appRoot(pkg) ?: root
            val send = SEND_IDS.firstNotNullOfOrNull { fresh.findAccessibilityNodeInfosByViewId("$pkg:id/$it")?.firstOrNull() }
                ?: findFirst(fresh) { n -> n.isClickable && n.contentDescription?.toString()?.equals("Send", ignoreCase = true) == true }
                ?: return "no send button"
            return if (send.performAction(AccessibilityNodeInfo.ACTION_CLICK)) null else "send tap refused"
        }

        private fun findFirst(n: AccessibilityNodeInfo, depth: Int = 0, ok: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
            if (depth > 40) return null
            if (ok(n)) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { c -> findFirst(c, depth + 1, ok)?.let { return it } }
            return null
        }

        /**
         * P3-T2 screen flows driven through this service, one at a time on a background thread. Refuses flows for
         * apps the service can't see (its packageNames list) and when the service is off.
         */
        val flows: com.paa.assistant.core.flows.FlowRunner by lazy {
            com.paa.assistant.core.flows.FlowRunner(
                driver = { running?.let { AccessibilityScreenDriver(it) } },
                visiblePackages = { running?.serviceInfo?.packageNames?.toSet() },
                executor = java.util.concurrent.Executors.newSingleThreadExecutor(),
            )
        }

        private val shopBusy = java.util.concurrent.atomic.AtomicBoolean(false)
        private val shopExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

        /**
         * "get red chilli powder 100g on zepto": search, pick the cheapest per 100 g that keeps the size/brand, add it,
         * open the cart and stop (the owner pays). [onDone] gets a line safe to show and speak.
         */
        /** True when the service is on and can see [app]'s package (so [shop] can run there). */
        fun canShop(app: com.paa.assistant.core.shop.ShopApp): Boolean {
            val profile = app.profile ?: return false
            val svc = running ?: return false
            val visible = svc.serviceInfo?.packageNames?.toSet()
            return visible == null || profile.pkg in visible
        }

        /** Each item of [req] in turn in the shop's own app (one search → cheapest fitting → cart), one reply line each. */
        fun shop(req: com.paa.assistant.core.shop.ShopRequest, onDone: (String) -> Unit) {
            val profile = req.app.profile ?: return onDone("The phone can't shop on ${req.app.label} by itself — it needs the laptop.")
            val svc = running ?: return onDone("Turn on PAA's accessibility service first.")
            val visible = svc.serviceInfo?.packageNames?.toSet()
            if (visible != null && profile.pkg !in visible) return onDone("PAA can't see ${req.app.label} yet.")
            if (!shopBusy.compareAndSet(false, true)) return onDone("I'm already shopping — wait for that to finish.")
            com.paa.assistant.core.shop.ProductPicker.loadBrands(svc)
            shopExecutor.execute {
                val lines = mutableListOf<String>()
                try {
                    for (w in req.items) {
                        val one = req.copy(items = listOf(w))
                        val r = try {
                            com.paa.assistant.core.shop.ShopRunner(AccessibilityScreenDriver(svc), profile, { android.util.Log.i("PAA-Shop", it) }).run(w)
                        } catch (e: Exception) {
                            com.paa.assistant.core.shop.ShopResult.Stopped("it failed (${e.javaClass.simpleName})")
                        }
                        lines += com.paa.assistant.core.shop.ShopText.of(r, one)
                        if (r is com.paa.assistant.core.shop.ShopResult.Stopped) break   // a stop (screen locked, guard) ends the list
                    }
                } finally { shopBusy.set(false) }
                onDone(lines.joinToString(" "))
            }
        }

        /** WhatsAppSender: the owner approved [text] for [chat]; tap Send when that chat opens (within 20 s). */
        fun autoSend(chat: String, text: String) {
            pendingSend = PendingSend(chat, text, System.currentTimeMillis() + 20_000)
        }

        private val SELF_CHAT = Regex("\\(\\s*you\\s*\\)\\s*$", RegexOption.IGNORE_CASE)
        private val SEND_IDS = listOf("send", "conversation_entry_action_button", "send_container")
        private val CHAT_HEADER_IDS = listOf(
            "com.whatsapp:id/conversation_contact_name",
            "com.whatsapp.w4b:id/conversation_contact_name"
        )
        private val GROUP_SENDER_IDS = listOf(
            "com.whatsapp:id/name_in_group_tv",
            "com.whatsapp.w4b:id/name_in_group_tv"
        )
    }
}
