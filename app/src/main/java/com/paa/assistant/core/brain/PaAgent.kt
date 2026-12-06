package com.paa.assistant.core.brain

import android.content.Context
import com.paa.assistant.data.db.MoneyDao
import com.paa.assistant.data.repository.TaskRepository
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * PA's one brain for the owner (laptop AI, hub /pa/turn). Each step the model calls tools or replies; this runs the
 * tools on the phone's own data — writes through [AppBlueprint.one], so every change is checked and can be undone —
 * and sends the results back, up to [MAX_STEPS]. The final reply is checked: it may not claim a change that didn't
 * happen. Things the phone does itself (messages, calls, shopping, alarms, phone search) come back as [Out.Handoff].
 */
object PaAgent {
    sealed class Out {
        data class Reply(val text: String) : Out()
        data class Handoff(val command: String) : Out()
    }

    const val MAX_STEPS = 4
    private val ymdHm = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ENGLISH)

    private const val CHANGED = "updated|changed|saved|remembered|deleted|removed|moved|turned|set|added|noted|marked|settled|undone|cancelled"

    /** Claims of a change: "Done", "I've updated …", a bare "Deleted it." / "Moved it to 5", "… has been deleted". */
    private val CLAIM = Regex("^\\W*(?:done|ok,? done)\\b|\\bI(?:'ve| have)? (?:now |also )?(?:$CHANGED)\\b|" +
        "(?:^|[.!]\\s+)(?:$CHANGED) (?:it|that|this|the|your|them)\\b|\\b(?:has|have|'s) been (?:$CHANGED)\\b", RegexOption.IGNORE_CASE)

    fun claimsChange(reply: String) = CLAIM.containsMatchIn(reply)

    /** Null = the laptop can't be reached (the caller uses the phone's offline rules). */
    suspend fun turn(ctx: Context, repo: TaskRepository, money: MoneyDao, text: String, turns: List<Pair<String, String>>): Out? {
        val s = com.paa.assistant.core.hub.HubSettings(ctx)
        val hub = s.pairing?.takeIf { s.enabled }?.let { com.paa.assistant.core.hub.HubClient(it) } ?: return null
        val owner = com.paa.assistant.core.profile.UserProfile.names.firstOrNull()?.replaceFirstChar { it.uppercase() } ?: "the owner"
        val about = runCatching { OwnerContext.build(ctx, repo) }.getOrDefault("")
        val now = SimpleDateFormat("EEEE yyyy-MM-dd HH:mm", Locale.ENGLISH).format(Date())
        val names = runCatching { com.paa.assistant.core.messaging.ContactResolver.byNumber(ctx) }.getOrDefault(emptyMap())
        val snapshot = runCatching { snapshot(repo, money, names) }.getOrDefault(JSONObject())
        val history = PaThread.json(turns)
        val steps = JSONArray()
        val batch = ArrayList<suspend () -> Unit>()
        var wrote = false
        val failed = ArrayList<String>()
        try {
            repeat(MAX_STEPS) {
                val o = hub.paTurn(owner, now, text, snapshot, about, history, steps).getOrNull() ?: return null
                val calls = o.optJSONArray("calls") ?: JSONArray()
                if (calls.length() == 0) {
                    return Out.Reply(finish(o.optString("reply"), wrote, batch.isNotEmpty(), failed))
                }
                val results = JSONArray()
                for (i in 0 until calls.length()) {
                    val c = calls.optJSONObject(i) ?: continue
                    val tool = c.optString("tool")
                    val args = c.optJSONObject("args") ?: JSONObject()
                    if (tool == "do") {
                        AppBlueprint.saveUndo(batch)
                        val cmd = args.optString("command").trim()
                        return if (cmd.isNotEmpty()) Out.Handoff(cmd) else Out.Reply("Sorry, I didn't get what to do.")
                    }
                    val r = runCatching { run(ctx, repo, money, tool, args, batch, names) }
                        .getOrElse { JSONObject().put("ok", false).put("error", it.javaClass.simpleName) }
                    if (r.optBoolean("ok") && tool in WRITES) wrote = true
                    if (!r.optBoolean("ok") && tool in WRITES) failed += r.optString("error")
                    results.put(r)
                }
                steps.put(JSONObject().put("calls", calls).put("results", results))
            }
        } finally {
            AppBlueprint.saveUndo(batch)
        }
        return Out.Reply(if (wrote) finish("", true, batch.isNotEmpty(), failed) else "Sorry, I couldn't work that out. Can you say it more simply?")
    }

    /** The checked final reply: no claimed change without a write; the undo hint only when something undoable
     *  really changed (not for 'X was already off' or after an undo itself). */
    internal fun finish(raw: String, wrote: Boolean, changed: Boolean, failed: List<String>): String {
        var reply = raw.trim()
        if (!wrote && claimsChange(reply)) {
            reply = if (failed.isNotEmpty()) "I couldn't make that change: ${failed.joinToString("; ")}."
                else "I haven't changed anything yet. Tell me which one (amount, name or date) and I'll do it."
        }
        if (reply.isEmpty()) reply = if (wrote) "Done." else "Sorry, I didn't get that. Can you say it another way?"
        if (changed && !reply.contains("undo", true)) reply += " Say \"undo\" to put it back."
        return reply
    }

    private val WRITES = setOf("edit_payment", "delete_payment", "add_task", "edit_task", "complete_task", "delete_task",
        "add_iou", "settle_iou", "remember", "forget", "set_setting", "undo")

    private val PICKS = setOf("edit_payment", "delete_payment", "edit_task", "complete_task", "delete_task", "settle_iou", "forget")

    private fun words(t: String?) = Regex("[\\p{L}\\p{N}]{3,}").findAll(t?.lowercase() ?: "").map { it.value }.toList()

    private fun matches(hay: String, text: String?): Boolean {
        val w = words(text); if (w.isEmpty()) return true
        val h = hay.lowercase(); return w.any { h.contains(it) }
    }

    /** Word find over a short list; when no word matches, return the whole list so PA can pick by meaning
     *  ("my college" → the note about SRM) instead of saying there is nothing. */
    internal fun <T> byMeaning(ok: JSONObject, key: String, all: List<T>, max: Int, hit: (T) -> Boolean, json: (T) -> JSONObject): JSONObject {
        val r = all.filter(hit)
        if (r.isEmpty() && all.isNotEmpty()) ok.put("no_word_match", true)
            .put("hint", "nothing matched those words; these are all of them: pick by meaning, or ask him")
        return ok.put(key, JSONArray().apply { (r.ifEmpty { all }).take(max).forEach { put(json(it)) } })
    }

    private fun rupees(p: Long) = if (p % 100 == 0L) p / 100 else p / 100.0

    suspend fun snapshot(repo: TaskRepository, money: MoneyDao, names: Map<String, String> = emptyMap()): JSONObject = JSONObject()
        .put("recent_payments", JSONArray().apply { money.since(System.currentTimeMillis() - 30L * 86_400_000L).take(15).forEach { put(pay(it, names)) } })
        .put("tasks", JSONArray().apply { repo.observePendingTasks().first().sortedBy { it.dueTimestamp ?: Long.MAX_VALUE }.take(15).forEach { put(task(it)) } })

    private fun pay(t: com.paa.assistant.data.models.TransactionEntity, names: Map<String, String> = emptyMap()) = JSONObject()
        .put("id", t.id).put("date", ymdHm.format(Date(t.at)))
        .put("amount", rupees(t.amountPaise)).put("direction", t.direction).put("who", t.counterparty ?: "").put("category", t.category ?: "")
        .put("note", t.note ?: "").put("bank", t.bank)
        .apply { contactFor(t.counterparty, names)?.let { put("contact", it) } }

    /** A 10-digit Indian mobile inside a payee ("919800000001 Axis Bank", "98000 00001@ybl", "+91-9800000001"). */
    internal fun upiDigits(who: String?): String? =
        Regex("(?<!\\d)(?:\\+?91[\\s-]?)?([6-9]\\d{4}[\\s-]?\\d{5})(?!\\d)").find(who ?: "")?.groupValues?.get(1)?.filter { it.isDigit() }

    /** The saved contact behind a payee's phone number, so "the payment to Praveen" finds it. */
    internal fun contactFor(who: String?, names: Map<String, String>): String? = upiDigits(who)?.let { names[it] }

    private fun task(t: com.paa.assistant.data.models.TaskEntity) = JSONObject().put("id", t.id.toString()).put("title", t.title.take(120))
        .put("due", t.dueTimestamp?.let { ymdHm.format(Date(it)) } ?: "")

    /** One tool call → its result (as the model sees it). */
    private suspend fun run(ctx: Context, repo: TaskRepository, money: MoneyDao, tool: String, a: JSONObject,
                            batch: MutableList<suspend () -> Unit>, names: Map<String, String> = emptyMap()): JSONObject {
        fun s(k: String) = a.optString(k).takeIf { it.isNotBlank() && it != "null" }
        val ok = JSONObject().put("ok", true)
        when (tool) {
            "find_payments" -> {
                val days = s("days")?.toDoubleOrNull()?.toLong()?.coerceIn(1, 400) ?: 120
                var r = money.since(System.currentTimeMillis() - days * 86_400_000L)
                    .filter { matches("${it.counterparty} ${contactFor(it.counterparty, names) ?: ""} ${it.category} ${it.note} ${it.bank} ${it.channel} ${it.smsText ?: ""}", s("text")) }
                AppBlueprint.paise(s("amount"))?.let { p -> r = r.filter { kotlin.math.abs(it.amountPaise - p) < 100 } }
                s("date")?.let { d -> r = r.filter { ymdHm.format(Date(it.at)).startsWith(d) } }
                return ok.put("count", r.size)
                    .put("total_paid", rupees(r.filter { it.direction == "DEBIT" }.sumOf { it.amountPaise }))
                    .put("total_received", rupees(r.filter { it.direction == "CREDIT" }.sumOf { it.amountPaise }))
                    .put("payments", JSONArray().apply { r.take(12).forEach { put(pay(it, names)) } })
            }
            "find_tasks" -> return byMeaning(ok, "tasks", repo.observePendingTasks().first(), 15, { matches(it.title, s("text")) }) { task(it) }
            "find_ious" -> return byMeaning(ok, "ious", money.openIous(), 15, { matches(it.person, s("person")) }) { e ->
                JSONObject().put("id", e.id.toString()).put("person", e.person).put("amount", rupees(e.amountPaise))
                    .put("direction", e.direction).put("note", e.reason ?: "") }
            "find_notes" -> return byMeaning(ok, "notes", runCatching { repo.observeAllFacts().first() }.getOrDefault(emptyList()), 20,
                { matches(it.factContent, s("text")) }) { JSONObject().put("id", it.id.toString()).put("text", it.factContent.take(200)) }
            "get_settings" -> return ok.put("settings", JSONArray().apply {
                AppBlueprint.SETTINGS.forEach { st -> put(JSONObject().put("key", st.key).put("title", st.title).put("on", runCatching { st.get(ctx) }.getOrDefault(false))) } })
            "undo" -> return AppBlueprint.undoLast()?.let { ok.put("result", it) } ?: JSONObject().put("ok", false).put("error", "nothing to undo")
        }
        // a change to an existing item needs exactly one item to fit what he said; otherwise PA must ask which
        if (tool in PICKS && (s("fits") ?: "1").toDoubleOrNull() != 1.0)
            return JSONObject().put("ok", false).put("error", "${s("fits")} items fit: ask him which one, with numbered options")
        // writes → AppBlueprint edits (checked there against ids and allowed fields)
        val ops: List<JSONObject> = when (tool) {
            "edit_payment" -> listOf("amount", "note", "category", "who", "direction").mapNotNull { f -> s(f)?.let { op("set", "txn", s("id")).put("field", f).put("value", it) } }
            "delete_payment" -> listOf(op("delete", "txn", s("id")))
            "add_task" -> listOf(op("add", "task", null).put("value", s("title") ?: "").put("when", s("when") ?: ""))
            "edit_task" -> listOfNotNull(s("title")?.let { op("set", "task", s("id")).put("field", "title").put("value", it) },
                if (a.has("when")) op("set", "task", s("id")).put("field", "due").put("value", s("when") ?: "") else null)
            "complete_task" -> listOf(op("done", "task", s("id")))
            "delete_task" -> listOf(op("delete", "task", s("id")))
            "add_iou" -> listOf(op("add", "iou", null).put("value", s("person") ?: "").put("amount", s("amount") ?: "")
                .put("direction", s("direction") ?: "OWED_TO_ME").put("note", s("note") ?: ""))
            "settle_iou" -> listOf(op("settle", "iou", s("id")).apply { s("amount")?.let { put("amount", it) } })
            "remember" -> listOf(op("add", "fact", null).put("value", s("text") ?: ""))
            "forget" -> listOf(op("delete", "fact", s("id")))
            "set_setting" -> listOf(op("set", "setting", s("key")).put("value", if (a.optBoolean("on") || s("on") in setOf("on", "true", "yes")) "on" else "off"))
            else -> return JSONObject().put("ok", false).put("error", "no tool called $tool")
        }
        if (ops.isEmpty()) return JSONObject().put("ok", false).put("error", "nothing to change was given")
        val lines = ops.map { AppBlueprint.one(ctx, repo, money, it, batch) ?: "couldn't do that" }
        val bad = lines.filter { l -> AppBlueprint.REFUSED.any { l.startsWith(it) } }
        return if (bad.isEmpty()) ok.put("result", lines.joinToString("; ")) else JSONObject().put("ok", false).put("error", bad.joinToString("; "))
    }

    private fun op(op: String, kind: String, id: String?) = JSONObject().put("op", op).put("kind", kind).apply { id?.let { put("id", it) } }
}
