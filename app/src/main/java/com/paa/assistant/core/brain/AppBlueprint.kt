package com.paa.assistant.core.brain

import android.content.Context
import com.paa.assistant.core.agent.AgentSettings
import com.paa.assistant.core.agent.Lockdown
import com.paa.assistant.core.reminders.AlarmSwitch
import com.paa.assistant.core.reminders.ReminderScheduler
import com.paa.assistant.core.shield.DevOptionsReminder
import com.paa.assistant.data.db.MoneyDao
import com.paa.assistant.data.models.LedgerEntryEntity
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.data.repository.TaskRepository
import com.paa.assistant.services.GuestChat
import com.paa.assistant.services.ScreenText
import com.paa.assistant.services.WakeListenerService
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The app as PA sees it when the owner asks it to change something: what screens exist, his tasks, recent bank
 * transactions, IOUs, saved facts and the settings PA may switch — with their ids. The laptop AI returns edits; each
 * one is checked here against this list (kind, field, id) before it runs, so it can only touch what's listed.
 * The last batch of edits can be undone ("undo").
 */
object AppBlueprint {
    private val ymdHm = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ENGLISH)
    private val nice = SimpleDateFormat("d MMM, h:mm a", Locale.ENGLISH)

    const val SCREENS = "Today (tasks, reminders, 'Message PA' box and mic), Chats (WhatsApp chats PA reads, the PA chat), " +
        "Money (bank SMS transactions with categories and notes, who owes whom), College (SRM timetable, attendance, marks), " +
        "You (profile, settings: talking to PA, replies, chats and tasks, safety, laptop, alarms, screen reading, permissions)."

    /** A switch PA may flip by chat. */
    class Setting(val key: String, val title: String, val get: (Context) -> Boolean, val set: suspend (Context, Boolean) -> Unit)

    val SETTINGS = listOf(
        Setting("alarms", "Alarms ring and call", { !ReminderScheduler.alarmsOff(it) }, { c, on -> AlarmSwitch.set(c, off = !on) }),
        Setting("wake_word", "Wake word \"Oyee PA\"", { WakeListenerService.isEnabled(it) }, { c, on ->
            WakeListenerService.setEnabled(c, on); if (on) WakeListenerService.startIfEnabled(c) else WakeListenerService.stop(c) }),
        Setting("read_screen", "Hold power to read the screen", { ScreenText.enabled(it) }, { c, on -> ScreenText.setEnabled(c, on) }),
        Setting("learn_screen", "Learn from what's on my screen", { ScreenNotes.enabled(it) }, { c, on -> ScreenNotes.setEnabled(c, on) }),
        Setting("pa_replies", "Answer WhatsApp messages that start with \"PA\"", { GuestChat.trigger(it) }, { c, on -> GuestChat.set(c, trigger = on) }),
        Setting("group_replies", "PA replies in WhatsApp groups", { GuestChat.groupsOn(it) }, { c, on ->
            c.getSharedPreferences("paa_guest_chat", Context.MODE_PRIVATE).edit().putBoolean("groups", on).apply() }),
        Setting("call_companion", "PA listens and answers on my own calls", { com.paa.assistant.core.skills.CallCompanion.enabled(it) }, { c, on ->
            c.getSharedPreferences("paa_call_companion", Context.MODE_PRIVATE).edit().putBoolean("on", on).apply() }),
        Setting("task_gate", "Skip the AI for messages with no task", { it.getSharedPreferences("paa_agent", Context.MODE_PRIVATE).getBoolean("task_gate", false) },
            { c, on -> c.getSharedPreferences("paa_agent", Context.MODE_PRIVATE).edit().putBoolean("task_gate", on).apply() }),
        Setting("pause_pa", "Pause PA (no messages, calls or opening apps)", { AgentSettings(it).paused }, { c, on -> AgentSettings(c).paused = on }),
        Setting("lockdown", "Lockdown (only alarms, reminders, SOS)", { Lockdown.isOn(it) }, { c, on -> Lockdown.set(c, on) }),
        Setting("dev_options_warning", "Warn me when Developer options are on", { !DevOptionsReminder.muted(it) }, { c, on -> DevOptionsReminder.setMuted(c, !on) }),
        Setting("use_laptop", "Use the laptop AI", { com.paa.assistant.core.hub.HubSettings(it).enabled }, { c, on -> com.paa.assistant.core.hub.HubSettings(c).enabled = on }),
    )

    /** The blueprint sent to the owner's laptop (never the cloud). */
    suspend fun build(ctx: Context, repo: TaskRepository, money: MoneyDao, now: Long = System.currentTimeMillis()): JSONObject {
        val o = JSONObject().put("screens", SCREENS)
        o.put("tasks", JSONArray().apply {
            repo.observePendingTasks().first().sortedBy { it.dueTimestamp ?: Long.MAX_VALUE }.take(40).forEach { t ->
                put(JSONObject().put("id", t.id.toString()).put("title", t.title.take(120))
                    .put("due", t.dueTimestamp?.let { ymdHm.format(Date(it)) } ?: ""))
            }
        })
        o.put("transactions", JSONArray().apply {
            money.since(now - 60L * 86_400_000L).take(80).forEach { t ->
                put(JSONObject().put("id", t.id).put("date", ymdHm.format(Date(t.at))).put("amount", rupees(t.amountPaise))
                    .put("direction", t.direction).put("who", t.counterparty ?: "").put("category", t.category ?: "")
                    .put("note", t.note ?: ""))
            }
        })
        o.put("ious", JSONArray().apply {
            money.openIous().take(40).forEach { e ->
                put(JSONObject().put("id", e.id.toString()).put("person", e.person).put("amount", rupees(e.amountPaise))
                    .put("direction", e.direction).put("note", e.reason ?: ""))
            }
        })
        o.put("facts", JSONArray().apply {
            runCatching { repo.observeAllFacts().first() }.getOrDefault(emptyList()).take(40).forEach { f ->
                put(JSONObject().put("id", f.id.toString()).put("text", f.factContent.take(200)))
            }
        })
        o.put("settings", JSONArray().apply {
            SETTINGS.forEach { s -> put(JSONObject().put("key", s.key).put("title", s.title).put("on", runCatching { s.get(ctx) }.getOrDefault(false))) }
        })
        return o
    }

    private fun rupees(paise: Long) = if (paise % 100 == 0L) (paise / 100).toString() else "%.2f".format(paise / 100.0)

    /** "7,500" / "₹1250.50" / "1.2k" → paise, or null. */
    fun paise(s: String?): Long? {
        val t = s?.lowercase()?.replace(",", "")?.replace("₹", "")?.replace("rs", "")?.trim() ?: return null
        val k = t.endsWith("k")
        val n = t.removeSuffix("k").trim().toDoubleOrNull() ?: return null
        val v = if (k) n * 1000 else n
        return if (v <= 0 || v > 1e8) null else Math.round(v * 100)
    }

    private fun time(s: String?): Long? = s?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { ymdHm.parse(it)?.time }.getOrNull() }

    val REFUSED = listOf("couldn't", "can't", "that ", "there's", "direction")

    private val undo = ArrayList<suspend () -> Unit>()
    private var undoAt = 0L

    /** Runs the edits; returns one line per edit that ran or was refused. */
    suspend fun apply(ctx: Context, repo: TaskRepository, money: MoneyDao, ops: JSONArray): List<String> {
        val done = ArrayList<String>()
        val batch = ArrayList<suspend () -> Unit>()
        for (i in 0 until ops.length()) {
            for (o in expand(ops.optJSONObject(i) ?: continue)) {
                val line = runCatching { one(ctx, repo, money, o, batch) }.getOrElse { "couldn't do one change (${it.javaClass.simpleName})" }
                line?.let { done += it }
            }
        }
        saveUndo(batch)
        return done
    }

    private val EDIT = Regex("\\b(?:change|edit|correct|fix|update|rename|modify|actually|instead|wrong|galat|badal\\w*|" +
        "turn (?:on|off)|switch (?:on|off)|enable|disable|settle|undo|revert|set (?:it|that|the)\\b|make (?:it|that))\\b", RegexOption.IGNORE_CASE)

    /** Sounds like the owner wants something in the app changed, not a new task. */
    fun looksLikeEdit(text: String) = EDIT.containsMatchIn(text)

    private val FIELDS = listOf("amount", "category", "note", "who", "direction", "title", "due", "person")

    /** {"op":"set", "amount":"1250", "note":"…"} (no "field") → one edit per field given. */
    fun expand(o: JSONObject): List<JSONObject> {
        if (o.optString("op") != "set" || o.optString("kind") == "setting" || o.optString("field").let { it.isNotBlank() && it != "null" }) return listOf(o)
        return FIELDS.filter { o.has(it) && o.optString(it).isNotBlank() }.map { f ->
            JSONObject().put("op", "set").put("kind", o.optString("kind")).put("id", o.optString("id")).put("field", f).put("value", o.optString(f))
        }
    }

    /** The last batch of changes, so "undo" can put them back. */
    fun saveUndo(batch: List<suspend () -> Unit>) {
        if (batch.isNotEmpty()) synchronized(undo) { undo.clear(); undo.addAll(batch.asReversed()); undoAt = System.currentTimeMillis() }
    }

    fun isUndo(text: String) = Regex("^\\W*(undo|undo (it|that|this|the last change)|revert( it| that)?|wapas kar\\w*|pehle jaisa kar\\w*)\\W*$",
        RegexOption.IGNORE_CASE).matches(text.trim())

    /** "Done", "I've updated it", "I'll remember that" with no edit behind it (RELIABILITY_PLAN 2); same as hub app_do.CLAIM. */
    private const val EDITS = "updated|changed|saved|moved|deleted|removed|added|marked|renamed|edited|fixed|corrected"
    private val CLAIM = Regex("^\\W*(done|ok(ay)?,? done|updated|changed|saved|fixed)\\b" +
        "|\\bi('ve| have|\\s?ve) (now |just |also )?($EDITS|set|noted|recorded|logged)\\b" +
        "|\\bi (now |just |also )?($EDITS|noted|recorded|logged)\\b" +
        "|\\bi('ll| will) (remember|note|keep that in mind)" +
        "|\\b(has|have) been ($EDITS|set)\\b" +
        "|\\bis now (set|updated|changed|marked)\\b", RegexOption.IGNORE_CASE)
    const val NOT_DONE = "I haven't changed anything yet. Tell me which item and what it should be, and I'll do it."
    fun claimsChange(reply: String) = CLAIM.containsMatchIn(reply.replace('’', '\''))
    /** The model's reply when no edit ran: never a claim that something changed. */
    fun honest(reply: String) = if (claimsChange(reply)) NOT_DONE else reply

    /** Undo the last batch (within a day); null when there's nothing to undo. */
    suspend fun undoLast(): String? {
        val steps = synchronized(undo) { if (System.currentTimeMillis() - undoAt > 86_400_000L) undo.clear(); undo.toList().also { undo.clear() } }
        if (steps.isEmpty()) return null
        var ok = 0
        steps.forEach { if (runCatching { it() }.isSuccess) ok++ }
        return if (ok == steps.size) "Undone: put back the last change${if (ok > 1) "s ($ok)" else ""}." else "Undid $ok of ${steps.size} changes."
    }

    suspend fun one(ctx: Context, repo: TaskRepository, money: MoneyDao, o: JSONObject, batch: MutableList<suspend () -> Unit>): String? {
        fun s(k: String) = o.optString(k).takeIf { it.isNotBlank() && it != "null" }
        val op = s("op"); val kind = s("kind"); val id = s("id"); val field = s("field"); val value = s("value")
        when (kind) {
            "txn" -> {
                val t = id?.let { money.txn(it) } ?: return "couldn't find that transaction"
                val label = "₹${rupees(t.amountPaise)}${t.counterparty?.let { " ($it)" } ?: ""}"
                when (op) {
                    "delete" -> { money.deleteTxn(t.id); batch += { money.insert(t) }; return "removed $label" }
                    "set" -> {
                        val nt = when (field) {
                            "amount" -> t.copy(amountPaise = paise(value) ?: return "that amount didn't look right")
                            "category" -> t.copy(category = value?.take(40))
                            "note" -> t.copy(note = value?.take(300))
                            "who" -> t.copy(counterparty = value?.take(80))
                            "direction" -> t.copy(direction = value?.uppercase()?.takeIf { it == "DEBIT" || it == "CREDIT" } ?: return "direction must be paid or received")
                            else -> return "can't change a transaction's $field"
                        }
                        money.updateTxn(nt); batch += { money.updateTxn(t) }
                        return when (field) {
                            "amount" -> "changed $label to ₹${rupees(nt.amountPaise)}"
                            else -> "set $label $field to \"${value ?: ""}\""
                        }
                    }
                }
            }
            "task" -> {
                if (op == "add") {
                    val title = value?.take(200) ?: return null
                    val tid = repo.createTask(TaskEntity(title = title, dueTimestamp = time(s("when"))))
                    batch += { repo.deleteTask(tid) }
                    return "added \"$title\"" + (time(s("when"))?.let { " for ${nice.format(Date(it))}" } ?: "")
                }
                val t = id?.toLongOrNull()?.let { repo.getTaskById(it) } ?: return "couldn't find that task"
                when (op) {
                    "done" -> { repo.completeTask(t.id); batch += { repo.updateTask(t) }; return "marked \"${t.title}\" done" }
                    "delete" -> { repo.deleteTask(t.id); batch += { repo.createTask(t.copy(id = 0)) }; return "deleted \"${t.title}\"" }
                    "set" -> {
                        val nt = when (field) {
                            "title" -> t.copy(title = value?.take(200) ?: return null)
                            "due" -> t.copy(dueTimestamp = if (value.isNullOrBlank()) null else time(value) ?: return "that time didn't look right")
                            else -> return "can't change a task's $field"
                        }.copy(updatedAt = System.currentTimeMillis())
                        repo.updateTask(nt); batch += { repo.updateTask(t) }
                        return if (field == "due") "moved \"${t.title}\" to " + (nt.dueTimestamp?.let { nice.format(Date(it)) } ?: "no time")
                        else "renamed \"${t.title}\" to \"${nt.title}\""
                    }
                }
            }
            "iou" -> {
                if (op == "add") {
                    val person = value?.take(60) ?: return null
                    val p = paise(s("amount")) ?: return "that amount didn't look right"
                    val dir = if (s("direction") == "I_OWE") "I_OWE" else "OWED_TO_ME"
                    val nid = money.addIou(LedgerEntryEntity(person = person, amountPaise = p, direction = dir, reason = s("note"),
                        sourceChat = null, createdAt = System.currentTimeMillis()))
                    batch += { money.deleteIou(nid) }
                    return if (dir == "I_OWE") "noted you owe $person ₹${rupees(p)}" else "noted $person owes you ₹${rupees(p)}"
                }
                val e = id?.toLongOrNull()?.let { money.iou(it) } ?: return "couldn't find that entry"
                when (op) {
                    "settle" -> {
                        val part = s("amount")?.let { paise(it) }
                        if (part != null && part > 0 && part < e.amountPaise) {  // paid back in part: the rest stays owed
                            val ne = e.copy(amountPaise = e.amountPaise - part)
                            money.updateIou(ne); batch += { money.updateIou(e) }
                            return "${e.person} paid back ₹${rupees(part)}, ₹${rupees(ne.amountPaise)} still owed"
                        }
                        money.settle(e.id, System.currentTimeMillis()); batch += { money.updateIou(e) }; return "settled ${e.person}'s ₹${rupees(e.amountPaise)}" }
                    "delete" -> { money.deleteIou(e.id); batch += { money.addIou(e) }; return "removed ${e.person}'s ₹${rupees(e.amountPaise)}" }
                    "set" -> {
                        val ne = when (field) {
                            "amount" -> e.copy(amountPaise = paise(value) ?: return "that amount didn't look right")
                            "person" -> e.copy(person = value?.take(60) ?: return null)
                            "note" -> e.copy(reason = value?.take(200))
                            else -> return "can't change an IOU's $field"
                        }
                        money.updateIou(ne); batch += { money.updateIou(e) }
                        return "updated ${e.person}'s entry"
                    }
                }
            }
            "fact" -> when (op) {
                "add" -> { val v = value?.take(300) ?: return null; repo.saveFact("owner", v); return "remembered \"$v\"" }
                "delete" -> {
                    val f = runCatching { repo.observeAllFacts().first() }.getOrDefault(emptyList()).firstOrNull { it.id.toString() == id }
                        ?: return "couldn't find that note"
                    repo.deleteFact(f.id); batch += { repo.saveFact(f.keyTopic, f.factContent) }
                    return "forgot \"${f.factContent.take(60)}\""
                }
            }
            "setting" -> {
                val st = SETTINGS.firstOrNull { it.key == id } ?: return "there's no setting called \"$id\" I can change"
                val on = when (value?.lowercase()) { "on", "true", "yes", "1" -> true; "off", "false", "no", "0" -> false; else -> return null }
                val before = st.get(ctx)
                if (before == on) return "${st.title} was already ${if (on) "on" else "off"}"
                st.set(ctx, on); batch += { st.set(ctx, before) }
                return "turned ${if (on) "on" else "off"} ${st.title}"
            }
        }
        return null
    }

    /**
     * The owner's message → laptop AI with the blueprint and the chat so far → edits run here → reply.
     * The reply lists what actually changed (from the phone, not the model's claim). Null = laptop unreachable.
     */
    suspend fun handle(ctx: Context, repo: TaskRepository, money: MoneyDao, text: String, turns: List<Pair<String, String>>): String? {
        if (isUndo(text)) undoLast()?.let { return it }
        val s = com.paa.assistant.core.hub.HubSettings(ctx)
        val hub = s.pairing?.takeIf { s.enabled }?.let { com.paa.assistant.core.hub.HubClient(it) } ?: return null
        val owner = com.paa.assistant.core.profile.UserProfile.names.firstOrNull()?.replaceFirstChar { it.uppercase() } ?: "the owner"
        val about = runCatching { OwnerContext.build(ctx, repo) }.getOrDefault("")
        val now = SimpleDateFormat("EEEE yyyy-MM-dd HH:mm", Locale.ENGLISH).format(Date())
        val bp = runCatching { build(ctx, repo, money) }.getOrElse { JSONObject().put("screens", SCREENS) }
        val r = hub.appDo(owner, text, now, bp, about, PaThread.json(turns)).getOrNull() ?: return null
        val ops = r.optJSONArray("ops") ?: JSONArray()
        val reply = r.optString("reply").trim()
        if (ops.length() == 0) return honest(reply).ifEmpty { null }
        val (bad, good) = apply(ctx, repo, money, ops).partition { l -> REFUSED.any { l.startsWith(it) } }
        if (good.isEmpty()) return if (bad.isEmpty()) honest(reply).ifEmpty { "I couldn't make that change." }
            else "I couldn't do that: " + bad.joinToString("; ") + "."
        return "Done: " + good.joinToString("; ") + "." + (if (bad.isNotEmpty()) " But I " + bad.joinToString("; ") + "." else "") +
            " Say \"undo\" to put it back."
    }
}
