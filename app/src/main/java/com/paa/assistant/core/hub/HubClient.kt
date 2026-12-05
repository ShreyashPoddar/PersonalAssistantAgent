package com.paa.assistant.core.hub

import android.content.Context
import com.paa.assistant.data.db.DatabaseEncryption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** What the hub prints on first run (hub/server.py). */
data class HubPairing(val host: String, val port: Int, val token: String, val certSha256: String) {
    companion object {
        /** Parses the payload JSON; null if anything is missing or malformed. */
        fun parse(json: String): HubPairing? = runCatching {
            val o = JSONObject(json.trim())
            val fp = o.getString("cert_sha256").lowercase()
            require(fp.length == 64 && fp.all { it in '0'..'9' || it in 'a'..'f' })
            val token = o.getString("token")
            require(token.length >= 16)
            HubPairing(o.getString("host"), o.getInt("port").also { require(it in 1..65535) }, token, fp)
        }.getOrNull()
    }
}

/** Stores the pairing (token encrypted with the Keystore key); "hub enabled" switch. */
class HubSettings(ctx: Context) {
    private val p = ctx.getSharedPreferences("paa_hub", Context.MODE_PRIVATE)

    var pairing: HubPairing?
        get() = p.getString("pairing", null)?.let { runCatching { HubPairing.parse(DatabaseEncryption.decrypt(it)) }.getOrNull() }
        set(v) = p.edit().apply { if (v == null) remove("pairing") else putString("pairing", DatabaseEncryption.encrypt(
            JSONObject().put("host", v.host).put("port", v.port).put("token", v.token).put("cert_sha256", v.certSha256).toString()
        )) }.apply()
    var enabled: Boolean
        get() = p.getBoolean("enabled", false)
        set(v) = p.edit().putBoolean("enabled", v).apply()
}

/**
 * Talks to the owner's hub over HTTPS (P4-T1). The hub's self-signed certificate is accepted only if its SHA-256
 * matches the one from pairing (pinning) — no other certificate, CA or host is trusted.
 */
class HubClient(private val pairing: HubPairing) {

    /** Pure: does this certificate (DER) match the pinned fingerprint? */
    companion object {
        fun pinMatches(der: ByteArray, pinnedSha256: String): Boolean =
            MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) } == pinnedSha256.lowercase()
    }

    private val pinning = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("client")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("no certificate")
            if (!pinMatches(leaf.encoded, pairing.certSha256)) throw CertificateException("certificate doesn't match the paired hub")
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(pinning), null) }

    private suspend fun call(path: String, body: JSONObject? = null, readTimeoutMs: Int = 8_000): JSONObject = withContext(Dispatchers.IO) {
        val c = URL("https://${pairing.host}:${pairing.port}$path").openConnection() as HttpsURLConnection
        c.sslSocketFactory = ssl.socketFactory
        c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }  // identity = the pinned cert, not the name
        c.connectTimeout = 3_000; c.readTimeout = readTimeoutMs
        c.setRequestProperty("Authorization", "Bearer ${pairing.token}")
        if (body != null) {
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        try {
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("hub answered $code")
            JSONObject(text)
        } finally { c.disconnect() }
    }

    /** SRM Academia pages (fetched by the phone with its own sign-in) → timetable, schedule, attendance, marks, exams. */
    suspend fun srmParse(pages: JSONObject, today: String): Result<JSONObject> = runCatching {
        call("/srm/parse", JSONObject().put("pages", pages).put("today", today), readTimeoutMs = 60_000)
    }

    /** Student Portal report pages → tables + dated exams. */
    suspend fun srmSp(body: JSONObject): Result<JSONObject> = runCatching { call("/srm/sp", body, readTimeoutMs = 60_000) }

    suspend fun health(): Result<String> = runCatching {
        val o = call("/health")
        "Hub OK (v${o.optString("version")}, up ${o.optLong("uptime_s") / 60} min) · laptop AI " +
            (if (o.optBoolean("extract")) "on" else "off") + " · WhatsApp Desktop " + (if (o.optBoolean("whatsapp")) "on" else "off")
    }

    suspend fun pair(device: String): Result<Boolean> = runCatching { call("/pair", JSONObject().put("device", device)).optBoolean("paired") }

    /** One WhatsApp Desktop chat-list change the laptop saw (a preview: never the full chat; the laptop never opens chats). */
    /** [self]: the owner's own "Message yourself" chat — PAA's WhatsApp inbox. */
    data class LaptopMessage(val seq: Long, val chat: String, val sender: String?, val text: String, val group: Boolean, val self: Boolean = false,
                             val outgoing: Boolean = false)

    /** Laptop WhatsApp messages after [after] → (messages, last seq). */
    suspend fun messages(after: Long): Result<Pair<List<LaptopMessage>, Long>> = runCatching {
        val o = call("/messages?after=$after")
        val arr = o.getJSONArray("items")
        val items = (0 until arr.length()).map { arr.getJSONObject(it) }.map {
            LaptopMessage(it.getLong("seq"), it.getString("chat"), it.optString("sender").takeIf { s -> s.isNotBlank() && s != "null" },
                it.getString("text"), it.optBoolean("group"), it.optBoolean("self"), it.optBoolean("outgoing"))
        }
        items to o.optLong("last", after)
    }

    /** The laptop's model reads one task prompt (already sanitised: OTPs masked, banking apps never get here). */
    /** One item to buy: query, optional pack size (amount, "g"|"ml"|"pc") and brand. */
    data class ShopItem(val query: String, val size: Pair<Double, String>?, val brand: String?, val restaurant: String? = null, val count: Int = 1)

    /** Laptop shopping (PAA Shopper in Chrome): the line to show/speak. app = a shop, or "all" to compare every shop. */
    /** Shopping result: the line to say, and the shop whose cart now has the items (null when nothing was added). */
    /** [phone]: the winner is a shop whose app cart isn't its website's (Zepto) — the phone's app runner adds the items. */
    data class ShopReply(val text: String, val shop: String?, val added: Boolean, val phone: Boolean = false)

    suspend fun shop(app: String, items: List<ShopItem>, here: Pair<Double, Double>? = null, compareOnly: Boolean = false,
                     phoneApps: List<String> = emptyList()): Result<ShopReply> = runCatching {
        val arr = org.json.JSONArray()
        items.forEach { i ->
            arr.put(JSONObject().put("query", i.query)
                .put("size", i.size?.let { org.json.JSONArray().put(it.first).put(it.second) } ?: JSONObject.NULL)
                .put("brand", i.brand ?: JSONObject.NULL)
                .put("restaurant", i.restaurant ?: JSONObject.NULL)
                .put("count", i.count))
        }
        val body = JSONObject().put("app", app).put("query", items.first().query).put("items", arr)
        // the phone's location (owner's own laptop only): each shop is switched to the nearest saved address
        here?.let { body.put("here", org.json.JSONArray().put(it.first).put(it.second)) }
        if (compareOnly) body.put("dry", true).put("compare", true)   // report prices, add nothing
        if (phoneApps.isNotEmpty()) body.put("phone_apps", org.json.JSONArray(phoneApps))
        // comparing a list across shops takes a few minutes; Zomato (laptop emulator, may need to boot) more; both food apps most
        val o = call("/shop", body, readTimeoutMs = when (app) { "food" -> 720_000; "zomato" -> 480_000; else -> 300_000 })
        ShopReply(o.getString("text"), o.optString("shop").takeIf { it.isNotBlank() && it != "null" },
            o.optString("status") in setOf("added", "already"), o.optString("status") == "phone")
    }

    /** P4-T3/T6: ask the laptop's AI agent to make a call with [brief]. The hub answers why not when it can't. */
    /** Prepares the laptop's call bridge; (call id, message). A 503 means the bridge can't reach the phone's call audio. */
    suspend fun callStart(number: String, contact: String, brief: String, owner: String, language: String = "english"): Result<Pair<String, String>> = runCatching {
        val o = call("/call/start", JSONObject().put("number", number).put("contact", contact).put("brief", brief).put("owner", owner)
            .put("language", language),
            readTimeoutMs = 30_000)
        o.getString("id") to o.optString("text")
    }

    /** PAA's reply to someone else on WhatsApp (no personal data is sent or used) and an optional note for the owner. */
    /** PA chatting with its owner (anything that isn't a command), with the owner's "Me" context. */
    suspend fun ownerChat(owner: String, text: String, about: String, history: org.json.JSONArray): Result<String> = runCatching {
        call("/owner_chat", JSONObject().put("owner", owner).put("text", text).put("about", about).put("history", history),
            readTimeoutMs = 45_000).getString("reply")
    }

    /** PA's owner brain, one step: chat so far + tool results so far → {calls, reply} (laptop AI only). */
    suspend fun paTurn(owner: String, now: String, text: String, snapshot: JSONObject, about: String, history: org.json.JSONArray,
                       steps: org.json.JSONArray): Result<JSONObject> = runCatching {
        call("/pa/turn", JSONObject().put("owner", owner).put("now", now).put("text", text).put("snapshot", snapshot)
            .put("about", about).put("history", history).put("steps", steps), readTimeoutMs = 60_000)
    }

    /** PA edits the owner's app: blueprint + chat so far → {reply, ops} (laptop AI only). */
    suspend fun appDo(owner: String, text: String, now: String, blueprint: JSONObject, about: String, history: org.json.JSONArray): Result<JSONObject> = runCatching {
        call("/app_do", JSONObject().put("owner", owner).put("text", text).put("now", now).put("blueprint", blueprint)
            .put("about", about).put("history", history), readTimeoutMs = 60_000)
    }

    /** One person's finished chat (or older notes) shrunk into a short note for their context window (laptop AI). */
    suspend fun compact(kind: String, name: String, notes: List<String>, turns: org.json.JSONArray): Result<String> = runCatching {
        call("/compact", JSONObject().put("kind", kind).put("name", name).put("notes", org.json.JSONArray(notes)).put("turns", turns),
            readTimeoutMs = 45_000).getString("summary")
    }

    /** The owner's "Me" profile: new / changed facts from a chunk of his chats + screen text (laptop AI only). */
    suspend fun meInfer(owner: String, profile: org.json.JSONArray, evidence: org.json.JSONArray): Result<org.json.JSONArray> = runCatching {
        call("/me/infer", JSONObject().put("owner", owner).put("profile", profile).put("evidence", evidence),
            readTimeoutMs = 180_000).getJSONArray("facts")
    }

    /** Index of the existing task that's the same work as [title] (laptop AI), or -1. */
    suspend fun sameTask(title: String, due: String?, existing: List<Pair<String, String?>>): Result<Int> = runCatching {
        val arr = org.json.JSONArray().apply { existing.forEach { (t, d) -> put(JSONObject().put("title", t).put("due", d ?: "")) } }
        call("/task_same", JSONObject().put("title", title).put("due", due ?: "").put("existing", arr), readTimeoutMs = 30_000).getInt("same")
    }

    /** PAA's answer for the owner's "Message yourself" chat open in WhatsApp Desktop → typed there by the laptop. */
    suspend fun selfReply(text: String): Result<Boolean> = runCatching {
        call("/self_reply", JSONObject().put("text", text), readTimeoutMs = 30_000).optBoolean("typed")
    }

    /** The owner wrote "PA, …" in a chat: was PA really asked, and what PA posts there. */
    suspend fun ownerPa(owner: String, chat: String, text: String, recent: org.json.JSONArray): Result<String?> = runCatching {
        val o = call("/owner_pa", JSONObject().put("owner", owner).put("chat", chat).put("text", text).put("recent", recent), readTimeoutMs = 45_000)
        if (o.optBoolean("addressed")) o.optString("message").takeIf { it.isNotBlank() && it != "null" } else null
    }

    data class GuestReply(val reply: String, val forOwner: String?, val wantsCall: Boolean, val forPa: Boolean = true, val toOwner: Boolean = false,
                           val urgent: Boolean = false, val urgentWants: String = "either")

    suspend fun guest(owner: String, guest: String, text: String, history: org.json.JSONArray, status: String? = null,
                      continuing: Boolean = false, privateNotes: String = "", groupNotes: String = "",
                      group: String? = null, chatRecent: List<String> = emptyList(), savedAs: String = "", named: Boolean = false): Result<GuestReply> = runCatching {
        val o = call("/guest", JSONObject().put("owner", owner).put("guest", guest).put("text", text).put("history", history)
            .put("status", status ?: "").put("continuing", continuing).put("private_notes", privateNotes)
            .put("group_notes", groupNotes).put("group", group ?: "").put("chat_recent", org.json.JSONArray(chatRecent)).put("saved_as", savedAs).put("named", named), readTimeoutMs = 45_000)
        GuestReply(o.optString("reply"), o.optString("for_owner").takeIf { it.isNotBlank() && it != "null" }, o.optBoolean("wants_call"),
            o.optBoolean("for_pa", true), o.optBoolean("to_owner", false),
            o.optBoolean("urgent", false), o.optString("urgent_wants", "either"))
    }

    /** The laptop works out what the owner wants from an AI call: {goal, summary, language, ok, problem}. */
    suspend fun callPlan(request: String, contact: String, owner: String): Result<JSONObject> = runCatching {
        call("/call/plan", JSONObject().put("request", request).put("contact", contact).put("owner", owner), readTimeoutMs = 45_000)
    }

    /** "Oyee PA" during the owner's own call: the recent transcript + request → {say, task?}. Owner's laptop only. */
    suspend fun callAssist(command: String, transcript: org.json.JSONArray, owner: String, now: String, asker: String = "owner",
                           about: String = "", status: String? = null): Result<JSONObject> = runCatching {
        call("/call/assist", JSONObject().put("command", command).put("transcript", transcript).put("owner", owner).put("now", now)
            .put("asker", asker).put("about", about).put("status", status ?: ""),
            readTimeoutMs = 45_000)
    }

    /** Phone-carried AI call (phone powers): the laptop's agent for one call → (id, opening line). */
    suspend fun agentStart(brief: String, owner: String, language: String, contact: String = ""): Result<Pair<String, String>> = runCatching {
        val o = call("/call/agent/start", JSONObject().put("brief", brief).put("owner", owner).put("language", language)
            .put("contact", contact), readTimeoutMs = 40_000)
        o.getString("id") to o.getString("say")
    }

    /** What the other person said → {say, done, outcome, success}. */
    suspend fun agentHear(id: String, text: String): Result<JSONObject> = runCatching {
        call("/call/agent/hear", JSONObject().put("id", id).put("text", text), readTimeoutMs = 45_000)
    }

    /** An AI call's state ("waiting", "talking", "done") and, when done, its result {outcome, success, transcript}. */
    suspend fun callStatus(id: String): Result<JSONObject> = runCatching { call("/call/$id") }

    /** Bank statement PDFs the laptop fetched from the owner's Gmail: ids (newest last). */
    suspend fun statements(): Result<List<String>> = runCatching {
        val a = call("/statements").getJSONArray("items")
        (0 until a.length()).map { a.getJSONObject(it).getString("id") }
    }

    /** One statement PDF's bytes (still password-protected). */
    suspend fun statement(id: String): Result<ByteArray> = runCatching {
        android.util.Base64.decode(call("/statements/" + java.net.URLEncoder.encode(id, "UTF-8"), readTimeoutMs = 60_000).getString("pdf"), android.util.Base64.DEFAULT)
    }

    /** Ask-my-phone step 1: the laptop model's search plan for [question] (keywords in every script, sources, days). */
    suspend fun askPlan(question: String, now: String): Result<JSONObject> = runCatching {
        call("/ask/plan", JSONObject().put("question", question).put("now", now), readTimeoutMs = 40_000)
    }

    /** Ask-my-phone step 2: the answer, from the records the phone found (sent only to the owner's own laptop). */
    suspend fun askAnswer(question: String, now: String, snippets: org.json.JSONArray): Result<String> = runCatching {
        call("/ask/answer", JSONObject().put("question", question).put("now", now).put("snippets", snippets), readTimeoutMs = 90_000)
            .getString("text")
    }

    /** The command brain: one action for [text] from the laptop model (any phrasing / Hindi). */
    suspend fun command(text: String, now: String): Result<JSONObject> = runCatching {
        call("/command", JSONObject().put("text", text).put("now", now), readTimeoutMs = 12_000)
    }

    /** The laptop model's reading of a shopping request in any phrasing (Hindi too); null when it isn't shopping. */
    suspend fun parseShop(text: String): Result<org.json.JSONObject?> = runCatching {
        val o = call("/shop/parse", JSONObject().put("text", text), readTimeoutMs = 45_000)
        if (o.optBoolean("shopping")) o else null
    }

    /** What ordering the shop's cart now would place (its whole cart): the line to say and the total to confirm. */
    suspend fun previewOrder(app: String): Result<Pair<String, Double?>> = runCatching {
        val o = call("/shop/order/preview", JSONObject().put("app", app), readTimeoutMs = 90_000)
        o.getString("text") to (if (o.optString("status") == "ok" && !o.isNull("total")) o.getDouble("total") else null)
    }

    /** Place it with cash on delivery — only after the owner said yes to exactly [total]. */
    suspend fun placeOrder(app: String, total: Double): Result<String> = runCatching {
        call("/shop/order", JSONObject().put("app", app).put("total", total), readTimeoutMs = 200_000).getString("text")
    }

    /** Power-button hold with the phone unlocked: the laptop finds the task(s) in the screen text. */
    suspend fun screenTask(screen: String, app: String, now: String, owner: String): Result<JSONObject> = runCatching {
        call("/screen_task", JSONObject().put("screen", screen.take(7000)).put("app", app).put("now", now).put("owner", owner), readTimeoutMs = 70_000)
    }

    suspend fun extract(prompt: String): Result<String> = runCatching {
        call("/extract", JSONObject().put("prompt", prompt), readTimeoutMs = 30_000).getString("output")
    }
}
