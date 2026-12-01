package com.paa.assistant.core.brain

import android.content.Context
import com.paa.assistant.core.messaging.ChatMemory
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * The owner's "Me" profile (docs/ME_PROFILE.md): facts learned from his chats and screen by the laptop's model, plus
 * what he confirmed or rejected. Phone only, encrypted. Kept apart from the "remember that…" facts on purpose: those
 * can go with cloud questions, these never do — they're only used in the owner's own context on his own laptop.
 */
object MeProfile {
    data class Fact(
        val id: Int, val section: String, val field: String, val value: String, val source: String,
        val confidence: Double, val evidence: Int, val sensitive: Boolean, val status: String,
        val firstSeen: Long, val updatedAt: Long,
    )
    /** What the laptop's model returned for one fact. */
    data class Found(val section: String, val field: String, val value: String, val confidence: Double,
                     val sensitive: Boolean, val replaces: Int?)

    const val INFERRED = "inferred"; const val CONFIRMED = "confirmed"; const val REJECTED = "rejected"
    private const val BOX = "me:profile"
    private const val MAX = 400
    private val lock = Mutex()

    private fun key(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /** Used for PA's replies to the owner: confirmed, or inferred with enough confidence and not sensitive. */
    fun usable(f: Fact) = f.status == CONFIRMED || (f.status == INFERRED && f.confidence >= 0.6 && !f.sensitive)

    // ── pure merge (unit-tested) ──
    fun mergeInto(list: MutableList<Fact>, found: List<Found>, source: String, now: Long) {
        for (n in found) {
            val same = list.firstOrNull { key(it.section) == key(n.section) && key(it.field) == key(n.field) && key(it.value) == key(n.value) }
            when {
                same?.status == REJECTED -> {}                                         // he said no: don't guess it again
                same != null -> list[list.indexOf(same)] = same.copy(                  // seen again: more sure
                    evidence = same.evidence + 1, updatedAt = now,
                    confidence = if (same.status == INFERRED) minOf(0.95, maxOf(same.confidence, n.confidence) + 0.05) else same.confidence)
                else -> {
                    val old = n.replaces?.let { r -> list.firstOrNull { it.id == r && it.status == INFERRED } }
                    if (old != null) list[list.indexOf(old)] = old.copy(value = n.value, confidence = n.confidence,
                        sensitive = n.sensitive || old.sensitive, evidence = 1, source = source, updatedAt = now)
                    else list.add(Fact((list.maxOfOrNull { it.id } ?: 0) + 1, n.section, n.field, n.value, source,
                        n.confidence, 1, n.sensitive, INFERRED, now, now))
                }
            }
        }
        // too many: drop the least sure guesses first (confirmed / rejected stay)
        while (list.size > MAX) list.filter { it.status == INFERRED }.minByOrNull { it.confidence * it.evidence }?.let { list.remove(it) } ?: break
    }

    fun render(list: List<Fact>, maxChars: Int): String {
        val b = StringBuilder()
        list.filter(::usable).groupBy { it.section }.forEach { (sec, fs) ->
            b.append("- ").append(sec).append(": ")
            b.append(fs.sortedByDescending { it.confidence }.joinToString("; ") {
                it.field + " = " + it.value + if (it.status == INFERRED && it.confidence < 0.85) " (probably)" else "" })
            b.append('\n')
        }
        return b.toString().take(maxChars)
    }

    // ── storage ──
    fun toJson(list: List<Fact>) = JSONArray().apply {
        list.forEach { f -> put(JSONObject().put("id", f.id).put("s", f.section).put("f", f.field).put("v", f.value).put("src", f.source)
            .put("c", f.confidence).put("e", f.evidence).put("x", f.sensitive).put("st", f.status).put("fs", f.firstSeen).put("u", f.updatedAt)) }
    }.toString()

    fun fromJson(s: String): MutableList<Fact> {
        val a = JSONArray(s)
        return MutableList(a.length()) { i -> a.getJSONObject(i).let { o ->
            Fact(o.getInt("id"), o.getString("s"), o.getString("f"), o.getString("v"), o.optString("src"), o.optDouble("c", 0.5),
                o.optInt("e", 1), o.optBoolean("x"), o.optString("st", INFERRED), o.optLong("fs"), o.optLong("u"))
        } }
    }

    private fun loadNow(ctx: Context) = ChatMemory.readText(ctx, BOX)?.let { runCatching { fromJson(it) }.getOrNull() } ?: mutableListOf()

    suspend fun all(ctx: Context): List<Fact> = lock.withLock { loadNow(ctx) }

    suspend fun merge(ctx: Context, found: List<Found>, source: String) = lock.withLock {
        val list = loadNow(ctx)
        mergeInto(list, found, source, System.currentTimeMillis())
        ChatMemory.writeText(ctx, BOX, toJson(list))
    }

    /** The owner confirmed / rejected a fact (rejected ones stay as a "no", so the guess isn't made again). */
    suspend fun setStatus(ctx: Context, id: Int, status: String) = lock.withLock {
        val list = loadNow(ctx)
        val i = list.indexOfFirst { it.id == id }
        if (i >= 0) list[i] = list[i].copy(status = status, confidence = if (status == CONFIRMED) 1.0 else list[i].confidence,
            updatedAt = System.currentTimeMillis())
        ChatMemory.writeText(ctx, BOX, toJson(list))
    }

    /** "Forget everything learned": deletes the whole profile. */
    suspend fun clear(ctx: Context) = lock.withLock { ChatMemory.writeText(ctx, BOX, null) }

    suspend fun context(ctx: Context, maxChars: Int = 1500) = render(all(ctx), maxChars)

    /** The profile as sent to the laptop with new evidence (so it returns only what's new or changed). */
    fun forLaptop(list: List<Fact>) = JSONArray().apply {
        list.sortedByDescending { it.updatedAt }.take(250).forEach { f ->
            put(JSONObject().put("id", f.id).put("section", f.section).put("field", f.field).put("value", f.value).put("status", f.status))
        }
    }
}
