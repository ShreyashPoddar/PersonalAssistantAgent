package com.paa.assistant.core.brain

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.paa.assistant.core.messaging.ChatMemory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Text that was on the owner's screen, as evidence for his "Me" profile (docs/ME_PROFILE.md). At most one snapshot per
 * app every [GAP_MS], deduplicated, encrypted on the phone, kept ≤ 2 days and deleted once the laptop has read it.
 * Never read: the owner's excluded apps (gallery / albums, Signal, Snapchat, notes, Tor browser), PAA itself,
 * keyboards, the lock screen, password fields. WhatsApp / Telegram come from the chat history instead.
 */
object ScreenNotes {
    private const val GAP_MS = 12_000L
    private const val KEEP_MS = 2 * 86_400_000L
    private const val BOX = "me:screen"
    const val PREF = "me_learn_screen"

    /** Package-name parts the owner excluded, plus ones that are never read. */
    private val EXCLUDED = listOf(
        // gallery / albums
        "gallery", "com.google.android.apps.photos", "album", ".photos",
        // Signal, Snapchat
        "org.thoughtcrime.securesms", "signal", "com.snapchat",
        // notes apps
        "notes", "com.google.android.keep", "onenote", "evernote", "notion", "obsidian", "memo", "notepad", "colornote",
        // Tor
        "torproject", "torbrowser",
        // never
        "com.paa.assistant", "inputmethod", "keyboard", "com.android.systemui", "launcher", "com.whatsapp",
        "org.telegram", "permissioncontroller", "packageinstaller", "password", "authenticator", "bitwarden", "1password",
    )
    fun excluded(pkg: String) = pkg.lowercase().let { p -> EXCLUDED.any { p.contains(it) } }

    private val lastAt = HashMap<String, Long>()
    private val hashes = ArrayDeque<Int>()
    private val buffer = ArrayList<JSONObject>()
    private val lock = Mutex()
    private val bg = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun enabled(ctx: Context) = ctx.getSharedPreferences("paa_me", Context.MODE_PRIVATE).getBoolean(PREF, true)
    fun setEnabled(ctx: Context, on: Boolean) = ctx.getSharedPreferences("paa_me", Context.MODE_PRIVATE).edit().putBoolean(PREF, on).apply()

    /** Called for every accessibility event (main thread): cheap unless a snapshot is due. */
    fun onEvent(svc: AccessibilityService, event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (excluded(pkg)) return
        val now = System.currentTimeMillis()
        if (now - (lastAt[pkg] ?: 0L) < GAP_MS) return
        lastAt[pkg] = now
        if (!enabled(svc)) return
        main.postDelayed({ snapshot(svc, pkg) }, 1_500)   // let the screen settle
    }

    private fun snapshot(svc: AccessibilityService, pkg: String) {
        runCatching {
            if (svc.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) return
            val root = svc.rootInActiveWindow ?: return
            if (root.packageName?.toString() != pkg) return
            val parts = LinkedHashSet<String>()
            val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            var seen = 0
            while (queue.isNotEmpty() && seen < 300) {
                val n = queue.removeFirst(); seen++
                if (n.isPassword) continue
                val t = (n.text ?: n.contentDescription)?.toString()?.trim()
                if (t != null && t.length in 2..300 && n.isVisibleToUser) parts.add(t.replace('\n', ' '))
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
            val text = parts.joinToString(" | ").take(1200)
            if (text.length < 20) return
            val h = text.hashCode()
            if (h in hashes) return
            hashes.addLast(h); while (hashes.size > 300) hashes.removeFirst()
            val label = runCatching { svc.packageManager.getApplicationLabel(svc.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
            val e = JSONObject().put("src", "screen: $label").put("text", text).put("at", System.currentTimeMillis())
            synchronized(buffer) { buffer.add(e) }
            if (buffer.size >= 15) bg.launch { flush(svc) }
        }
    }

    /** Buffered snapshots → the encrypted box (capped, ≤ 2 days). */
    suspend fun flush(ctx: Context) = lock.withLock {
        val add = synchronized(buffer) { ArrayList(buffer).also { buffer.clear() } }
        if (add.isEmpty()) return@withLock
        val a = stored(ctx)
        add.forEach { a.add(it) }
        save(ctx, a)
    }

    private fun stored(ctx: Context): MutableList<JSONObject> {
        val a = ChatMemory.readText(ctx, BOX)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: JSONArray()
        val cut = System.currentTimeMillis() - KEEP_MS
        return (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optLong("at") >= cut }.toMutableList()
    }

    private fun save(ctx: Context, list: List<JSONObject>) =
        ChatMemory.writeText(ctx, BOX, if (list.isEmpty()) null else JSONArray(list.takeLast(400)).toString())

    /** Everything waiting, removed from the store (put it back with [restore] if the laptop couldn't take it). */
    suspend fun drain(ctx: Context): List<JSONObject> {
        flush(ctx)
        return lock.withLock { stored(ctx).also { save(ctx, emptyList()) } }
    }

    suspend fun restore(ctx: Context, list: List<JSONObject>) = lock.withLock {
        if (list.isEmpty()) return@withLock
        save(ctx, list + stored(ctx))
    }

    suspend fun clear(ctx: Context) = lock.withLock { synchronized(buffer) { buffer.clear() }; save(ctx, emptyList()) }
}
