package com.paa.assistant.core.messaging

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.paa.assistant.core.hub.HubClient
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * One context window per person PA chats with (and one for the owner's own chat), kept on the phone only, encrypted
 * with an Android Keystore key.
 *  - When a conversation ends (20 min quiet, or the owner writes in that chat) the laptop's AI shrinks it into one short
 *    dated note; a long conversation is shrunk while it runs, before the window fills up.
 *  - Notes and messages older than [KEEP_DAYS] are dropped — except the last [KEEP_LAST] messages, which always stay.
 *  - The messages PA already answered are remembered across app restarts, so the same message isn't answered twice.
 * If the laptop can't be reached, nothing is summarised (it is retried next time); the window is still capped.
 */
object ChatMemory {
    const val KEEP_DAYS = 4
    const val KEEP_LAST = 6
    const val MAX_TURNS = 16
    const val MAX_CHARS = 4_000
    const val MAX_NOTES_CHARS = 1_500
    const val END_GAP_MS = 20 * 60_000L
    private const val DAY = 86_400_000L
    private const val HARD_CAP = 40

    data class Turn(val who: String, val text: String, val at: Long)
    data class Note(val text: String, val at: Long)   // one shrunk conversation, dated by its last message
    /** [folded]: how many of the first [turns] are already inside a note (the kept last few of an ended conversation). */
    class Mem(val notes: MutableList<Note> = mutableListOf(), val turns: MutableList<Turn> = mutableListOf(), var folded: Int = 0)

    private val locks = HashMap<String, Mutex>()
    private fun lock(id: String) = synchronized(locks) { locks.getOrPut(id) { Mutex() } }
    fun id(kind: String, chat: String) = kind + ":" + chat.lowercase().filter { it.isLetterOrDigit() }
    private fun norm(t: String) = t.lowercase().filter { it.isLetterOrDigit() }

    // ── pure rules (unit-tested) ──
    /** Drops what's older than [KEEP_DAYS], keeping the last [KEEP_LAST] messages whatever their age. */
    fun prune(m: Mem, now: Long) {
        val cut = now - KEEP_DAYS * DAY
        m.notes.removeAll { it.at < cut }
        var removed = 0
        while (m.turns.size > KEEP_LAST && m.turns.first().at < cut) { m.turns.removeAt(0); removed++ }
        while (m.turns.size > HARD_CAP) { m.turns.removeAt(0); removed++ }   // laptop away for long: never overflow
        m.folded = (m.folded - removed).coerceAtLeast(0)
    }
    fun open(m: Mem) = m.turns.drop(m.folded)
    fun ended(m: Mem, now: Long) = open(m).isNotEmpty() && now - m.turns.last().at > END_GAP_MS
    fun overflowing(m: Mem) = open(m).size > MAX_TURNS || open(m).sumOf { it.text.length } > MAX_CHARS

    fun render(m: Mem): JSONArray {
        val fmt = java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.ENGLISH)
        return JSONArray().apply {
            m.notes.forEach { put(JSONObject().put("who", "summary").put("text", "(${fmt.format(java.util.Date(it.at))}) ${it.text}")) }
            m.turns.forEach { put(JSONObject().put("who", it.who).put("text", it.text)) }
        }
    }

    // ── shrinking (laptop AI) ──
    private fun turnsJson(t: List<Turn>) = JSONArray().apply { t.forEach { put(JSONObject().put("who", it.who).put("text", it.text)) } }

    /** The conversation ended: all of it becomes one note; its last few messages stay as they are. */
    private suspend fun compactAll(m: Mem, hub: HubClient, kind: String, name: String): Boolean {
        val o = open(m)
        if (o.isEmpty()) return true
        val s = hub.compact(kind, name, emptyList(), turnsJson(o)).getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        m.notes.add(Note(s.take(600), o.last().at))
        while (m.turns.size > KEEP_LAST) m.turns.removeAt(0)
        m.folded = m.turns.size
        mergeNotes(m, hub, kind, name)
        return true
    }

    /** Still talking but the window is full: shrink all but the last few messages now. */
    private suspend fun compactOverflow(m: Mem, hub: HubClient, kind: String, name: String) {
        val o = open(m)
        val old = o.dropLast(KEEP_LAST)
        if (old.isEmpty()) return
        val s = hub.compact(kind, name, emptyList(), turnsJson(old)).getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return
        m.notes.add(Note(s.take(600), old.last().at))
        val keep = o.takeLast(KEEP_LAST)
        m.turns.clear(); m.turns.addAll(keep); m.folded = 0
        mergeNotes(m, hub, kind, name)
    }

    /** Too many notes: the two oldest become one (or, if that fails, the oldest goes). */
    private suspend fun mergeNotes(m: Mem, hub: HubClient, kind: String, name: String) {
        var guard = 0
        while (m.notes.sumOf { it.text.length } > MAX_NOTES_CHARS && m.notes.size >= 2 && guard++ < 4) {
            val (a, b) = m.notes[0] to m.notes[1]
            val s = hub.compact(kind, name, listOf(a.text, b.text), JSONArray()).getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            m.notes.removeAt(0); m.notes.removeAt(0)
            m.notes.add(0, if (s != null) Note(s.take(600), b.at) else b)
        }
        while (m.notes.sumOf { it.text.length } > MAX_NOTES_CHARS * 2 && m.notes.size > 1) m.notes.removeAt(0)
    }

    // ── what the chat code calls ──
    // Owner's ask (2026-12-03, "PAA is slow"): a reply never waits for the laptop to summarise. Shrinking runs
    // afterwards in the background; until it's done the window just carries the plain messages (it's capped anyway).
    private val bg = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /** The ended talk (messages up to [cut]) becomes one note; its last few messages stay as they are. */
    private suspend fun compactUpTo(m: Mem, hub: HubClient, kind: String, name: String, cut: Long) {
        val idx = m.turns.indexOfLast { it.at <= cut }
        if (idx < m.folded) return
        val o = m.turns.subList(m.folded, idx + 1).toList()
        val s = hub.compact(kind, name, emptyList(), turnsJson(o)).getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return
        m.notes.add(Note(s.take(600), o.last().at))
        val drop = (idx + 1 - KEEP_LAST).coerceAtLeast(0)
        repeat(drop) { m.turns.removeAt(0) }
        m.folded = idx + 1 - drop
        mergeNotes(m, hub, kind, name)
    }

    private fun shrinkLater(ctx: Context, id: String, hub: HubClient, kind: String, name: String, endedAt: Long?) {
        bg.launch {
            runCatching {
                lock(id).withLock {
                    val m = load(ctx, id)
                    prune(m, System.currentTimeMillis())
                    if (endedAt != null) compactUpTo(m, hub, kind, name, endedAt)
                    if (overflowing(m)) compactOverflow(m, hub, kind, name)
                    save(ctx, id, m)
                }
            }
        }
    }

    /** The window to send with a reply request: notes (oldest first) + recent messages. Never waits on the laptop. */
    suspend fun history(ctx: Context, id: String, hub: HubClient?, kind: String, name: String): JSONArray {
        val l = lock(id)
        if (!l.tryLock()) return load(ctx, id).also { prune(it, System.currentTimeMillis()) }.let(::render)   // being shrunk: read as is
        try {
            val m = load(ctx, id)
            val now = System.currentTimeMillis()
            prune(m, now)
            save(ctx, id, m)
            if (hub != null && ended(m, now)) shrinkLater(ctx, id, hub, kind, name, m.turns.last().at)
            return render(m)
        } finally { l.unlock() }
    }

    suspend fun add(ctx: Context, id: String, who: String, text: String, hub: HubClient?, kind: String, name: String) {
        var endedAt: Long? = null
        var over = false
        lock(id).withLock {
            val m = load(ctx, id)
            val now = System.currentTimeMillis()
            prune(m, now)
            if (ended(m, now)) endedAt = m.turns.last().at   // a new conversation starts: the old one is shrunk after
            m.turns.add(Turn(who, text.take(500), now))
            over = overflowing(m)
            prune(m, now)
            save(ctx, id, m)
        }
        if (hub != null && (endedAt != null || over)) shrinkLater(ctx, id, hub, kind, name, endedAt)
    }

    /** The conversation is over (the owner wrote, or it went quiet): shrink it now. */
    suspend fun end(ctx: Context, id: String, hub: HubClient?, kind: String, name: String) {
        if (hub == null || !file(ctx, id).exists()) return
        lock(id).withLock {
            val m = load(ctx, id)
            prune(m, System.currentTimeMillis())
            if (open(m).isNotEmpty()) compactAll(m, hub, kind, name)
            save(ctx, id, m)
        }
    }

    /** The same words from them were already handled within [withinMs] (also after an app restart). */
    suspend fun seen(ctx: Context, id: String, text: String, withinMs: Long, mine: Set<String>): Boolean {
        if (!file(ctx, id).exists()) return false
        val n = norm(text).takeIf { it.isNotEmpty() } ?: return false
        return lock(id).withLock {
            val now = System.currentTimeMillis()
            load(ctx, id).turns.any { it.who !in mine && now - it.at < withinMs && norm(it.text).let { t -> t == n || t.endsWith(n) } }
        }
    }

    // ── groups ↔ personal chats ──
    // A group's window is shared by everyone in it. Who is in which group is learned from who writes there (kept 30 days).
    // Privacy wall: a person's personal window is only ever used for THAT person (when they write in a group), and a
    // group's window only for its own members — never one member's private chat for another.
    private const val MEMBERS = "members"
    private val membersLock = Mutex()

    /** personKey → (group title → last seen). Pure, unit-tested. */
    fun addMember(map: JSONObject, group: String, person: String, now: Long): JSONObject {
        val k = person.lowercase().filter { it.isLetterOrDigit() }
        if (k.isEmpty() || group.isBlank()) return map
        val g = map.optJSONObject(k) ?: JSONObject().also { map.put(k, it) }
        g.put(group, now)
        val cut = now - 30 * DAY
        map.keys().asSequence().toList().forEach { p ->
            val o = map.getJSONObject(p)
            o.keys().asSequence().toList().forEach { if (o.getLong(it) < cut) o.remove(it) }
            if (o.length() == 0) map.remove(p)
        }
        return map
    }
    fun groupsIn(map: JSONObject, person: String): List<String> {
        val o = map.optJSONObject(person.lowercase().filter { it.isLetterOrDigit() }) ?: return emptyList()
        return o.keys().asSequence().sortedByDescending { o.getLong(it) }.toList()
    }

    suspend fun noteMember(ctx: Context, group: String, person: String) = membersLock.withLock {
        val m = runCatching { JSONObject(readText(ctx, MEMBERS) ?: "{}") }.getOrElse { JSONObject() }
        writeText(ctx, MEMBERS, addMember(m, group, person, System.currentTimeMillis()).toString())
    }
    suspend fun groupsOf(ctx: Context, person: String): List<String> = membersLock.withLock {
        groupsIn(runCatching { JSONObject(readText(ctx, MEMBERS) ?: "{}") }.getOrElse { JSONObject() }, person)
    }

    /** A window as plain text (notes + its last [lastTurns] messages), read-only — for linking another window in. */
    suspend fun brief(ctx: Context, id: String, lastTurns: Int): String {
        if (!file(ctx, id).exists()) return ""
        return lock(id).withLock {
            val m = load(ctx, id)
            prune(m, System.currentTimeMillis())
            val fmt = java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.ENGLISH)
            (m.notes.map { "(${fmt.format(java.util.Date(it.at))}) ${it.text}" } +
                m.turns.takeLast(lastTurns).map { (if (it.who == "paa") "PA" else "They") + ": " + it.text.take(200) })
                .joinToString("\n").take(1200)
        }
    }

    // ── storage: app-private, no backup, AES-GCM with a Keystore key ──
    private fun file(ctx: Context, id: String): File {
        val h = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
        return File(File(ctx.noBackupFilesDir, "chatmem").apply { mkdirs() }, "$h.bin")
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("paa_chat_memory", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("paa_chat_memory", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    fun toJson(m: Mem): String = JSONObject()
        .put("n", JSONArray().apply { m.notes.forEach { put(JSONObject().put("t", it.text).put("a", it.at)) } })
        .put("u", JSONArray().apply { m.turns.forEach { put(JSONObject().put("w", it.who).put("t", it.text).put("a", it.at)) } })
        .put("f", m.folded).toString()

    fun fromJson(s: String): Mem {
        val o = JSONObject(s)
        val m = Mem()
        o.optJSONArray("n")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { m.notes.add(Note(it.getString("t"), it.getLong("a"))) } }
        o.optJSONArray("u")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { m.turns.add(Turn(it.getString("w"), it.getString("t"), it.getLong("a"))) } }
        m.folded = o.optInt("f").coerceIn(0, m.turns.size)
        return m
    }

    /** An encrypted text box on the phone (also used by the Me profile). */
    fun readText(ctx: Context, id: String): String? = runCatching {
        val f = file(ctx, id)
        if (!f.exists()) return null
        val blob = f.readBytes()
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob, 0, 12)) }
        String(c.doFinal(blob, 12, blob.size - 12), Charsets.UTF_8)
    }.getOrNull()

    fun writeText(ctx: Context, id: String, text: String?) {
        runCatching {
            val f = file(ctx, id)
            if (text == null) { f.delete(); return }
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeBytes(c.iv + c.doFinal(text.toByteArray(Charsets.UTF_8)))
            tmp.renameTo(f)
        }
    }

    private fun load(ctx: Context, id: String): Mem = readText(ctx, id)?.let { runCatching { fromJson(it) }.getOrNull() } ?: Mem()

    private fun save(ctx: Context, id: String, m: Mem) =
        writeText(ctx, id, if (m.notes.isEmpty() && m.turns.isEmpty()) null else toJson(m))
}
