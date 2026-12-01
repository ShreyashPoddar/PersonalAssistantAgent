package com.paa.assistant.core.brain

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.paa.assistant.core.hub.HubClient
import com.paa.assistant.core.hub.HubSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "Rahul ne trip ke baare mein kya bola?", "kal maine kisko paise bheje", "who called me yesterday": the laptop plans
 * the search, the phone searches its own encrypted stores (chats, SMS, calls, tasks, money, memory, contacts) and sends
 * only the matching records to the owner's laptop, whose model answers in the question's language. Never the cloud.
 */
@Singleton
class PhoneAskRunner @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val history: com.paa.assistant.data.db.ChatHistoryDao,
    private val tasks: com.paa.assistant.data.db.TaskDao,
    private val money: com.paa.assistant.data.db.MoneyDao,
    private val memory: com.paa.assistant.data.db.MemoryDao,
    private val repo: com.paa.assistant.data.repository.TaskRepository,
) {
    private val fmt = SimpleDateFormat("EEE d MMM h:mm a", Locale.ENGLISH)
    private fun nowText() = SimpleDateFormat("EEEE yyyy-MM-dd HH:mm", Locale.ENGLISH).format(Date())

    suspend fun ask(question: String): String = withContext(Dispatchers.IO) {
        val s = HubSettings(ctx)
        val hub = s.pairing?.takeIf { s.enabled }?.let { HubClient(it) }
        val now = System.currentTimeMillis()
        val plan = hub?.askPlan(question, nowText())?.getOrNull()?.let { o ->
            PhoneAsk.Plan(
                keywords = o.optJSONArray("keywords")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
                people = o.optJSONArray("people")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
                sources = o.optJSONArray("sources")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet(),
                days = o.optInt("days", 30),
            )
        } ?: fallbackPlan(question)
        val found = PhoneAsk.pick(gather(plan, now), plan, now)
        if (hub == null) return@withContext PhoneAsk.offlineAnswer(question, found) { fmt.format(Date(it)) }
        val arr = org.json.JSONArray()
        found.forEach { d ->
            arr.put(org.json.JSONObject().put("src", d.src).put("when", fmt.format(Date(d.at))).put("title", d.title).put("text", d.text.take(600)))
        }
        // the owner's "Me" context (profile, remembered facts, next 24 h, right now) — owner's own laptop only
        runCatching { OwnerContext.build(ctx, repo) }.getOrNull()?.let {
            arr.put(org.json.JSONObject().put("src", "me").put("when", fmt.format(Date(now))).put("title", "about the owner").put("text", it))
        }
        hub.askAnswer(question, nowText(), arr).getOrElse { PhoneAsk.offlineAnswer(question, found) { t -> fmt.format(Date(t)) } }
    }

    /** No laptop: the question's own words, last 30 days, everywhere. */
    private fun fallbackPlan(q: String) = PhoneAsk.Plan(
        Regex("[\\p{L}\\p{N}]{3,}").findAll(q.lowercase()).map { it.value }
            .filter { it !in setOf("what", "when", "who", "did", "kya", "kab", "kaun", "kisne", "the", "about", "mera", "meri", "hai", "tha", "thi") }.toList(),
        emptyList(), emptySet(), 30)

    private fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

    private suspend fun gather(p: PhoneAsk.Plan, now: Long): List<PhoneAsk.Doc> {
        val from = now - p.days * 86_400_000L
        val want = { src: String -> p.sources.isEmpty() || src in p.sources }
        val docs = ArrayList<PhoneAsk.Doc>()
        if (want("chats")) history.since(from).forEach { l ->
            docs += PhoneAsk.Doc("chats", l.createdAt, l.chatKey.substringAfter("|"), l.line)
        }
        if (want("tasks")) tasks.forAsk(from).forEach { t ->
            val due = t.dueTimestamp?.let { " (due ${fmt.format(Date(it))})" } ?: ""
            docs += PhoneAsk.Doc("tasks", t.createdAt, "task from ${t.sourceApp}", "${t.title}$due, ${t.status.lowercase()}")
        }
        if (want("money")) {
            money.since(from).forEach { m ->
                val dir = if (m.direction == "DEBIT") "paid" else "received"
                docs += PhoneAsk.Doc("money", m.at, m.counterparty ?: m.channel,
                    "$dir ₹${m.amountPaise / 100.0} via ${m.channel}${m.category?.let { " ($it)" } ?: ""}")
            }
            money.openIous().forEach { i ->
                docs += PhoneAsk.Doc("money", now, i.person,
                    if (i.direction == "OWED_TO_ME") "${i.person} owes you ₹${i.amountPaise / 100}" else "you owe ${i.person} ₹${i.amountPaise / 100}")
            }
        }
        if (want("memory")) memory.allFacts().forEach { f -> docs += PhoneAsk.Doc("memory", now, f.keyTopic, f.factContent) }
        if (want("sms") && granted(Manifest.permission.READ_SMS)) runCatching {
            ctx.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE),
                "${Telephony.Sms.DATE} >= ?", arrayOf(from.toString()), "${Telephony.Sms.DATE} DESC LIMIT 1500")?.use { c ->
                while (c.moveToNext()) {
                    val sent = c.getInt(3) == Telephony.Sms.MESSAGE_TYPE_SENT
                    docs += PhoneAsk.Doc("sms", c.getLong(2), (if (sent) "to " else "from ") + (c.getString(0) ?: "?"), c.getString(1) ?: "")
                }
            }
        }
        if (want("calls") && granted(Manifest.permission.READ_CALL_LOG)) runCatching {
            ctx.contentResolver.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.CACHED_NAME, CallLog.Calls.NUMBER, CallLog.Calls.TYPE,
                CallLog.Calls.DATE, CallLog.Calls.DURATION), "${CallLog.Calls.DATE} >= ?", arrayOf(from.toString()),
                "${CallLog.Calls.DATE} DESC LIMIT 500")?.use { c ->
                while (c.moveToNext()) {
                    val kind = when (c.getInt(2)) { CallLog.Calls.INCOMING_TYPE -> "incoming call"; CallLog.Calls.OUTGOING_TYPE -> "outgoing call"
                        CallLog.Calls.MISSED_TYPE -> "missed call"; CallLog.Calls.REJECTED_TYPE -> "rejected call"; else -> "call" }
                    val who = c.getString(0)?.takeIf { it.isNotBlank() } ?: c.getString(1) ?: "unknown"
                    docs += PhoneAsk.Doc("calls", c.getLong(3), who, "$kind, ${c.getLong(4) / 60} min ${c.getLong(4) % 60} s")
                }
            }
        }
        if (want("contacts") && p.people.isNotEmpty() && granted(Manifest.permission.READ_CONTACTS)) runCatching {
            for (name in p.people.take(3)) ctx.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$name%"), null)?.use { c ->
                var n = 0
                while (c.moveToNext() && n++ < 3) docs += PhoneAsk.Doc("contacts", now, c.getString(0) ?: name, "contact number ${c.getString(1)}")
            }
        }
        return docs
    }
}
