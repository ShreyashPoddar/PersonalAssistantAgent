package com.paa.assistant.core.srm

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebSettings
import com.paa.assistant.core.hub.HubSettings
import com.paa.assistant.data.db.DatabaseEncryption
import com.paa.assistant.data.models.TaskEntity
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * SRM Student Portal (sp.srmist.edu.in): exam schedule, results/grades, attendance and marks reports.
 *
 * The owner signs in on the portal's own page in [SrmLoginActivity] (they type the password and the captcha; PAA never
 * sees either). The portal ties the session to this phone's network, so the phone fetches the reports itself, right
 * after sign-in and then hourly while the session lasts. Which reports exist is read from the portal's own menu, so
 * new ones (exam schedule, hall ticket, results) are picked up without code changes. The laptop turns the pages into
 * tables and dated exams; the result is kept encrypted on the phone.
 */
object StudentPortal {
    const val BASE = "https://sp.srmist.edu.in/srmiststudentportal"
    const val LOGIN = "$BASE/students/loginManager/youLogin.jsp"
    const val HOME = "$BASE/students/template/HRDSystem.jsp"
    private const val FILE = "srm_sp.enc"
    private const val PREFS = "paa_srm_sp"
    private val WANT = Regex("exam|hall|time\\s*table|timetable|schedule|result|grade|gpa|mark|attendance|course|semester|fee|calendar", RegexOption.IGNORE_CASE)

    private val lock = Mutex()
    @Volatile private var cache: JSONObject? = null

    fun data(ctx: Context): JSONObject? = cache ?: runCatching {
        val f = File(ctx.filesDir, FILE)
        if (!f.exists()) null else JSONObject(DatabaseEncryption.decrypt(f.readText())).also { cache = it }
    }.getOrNull()

    fun lastSync(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("synced_at", 0)
    fun hasCookie() = CookieManager.getInstance().getCookie(BASE).orEmpty().isNotBlank()

    suspend fun sync(ctx: Context): Srm.Result = lock.withLock {
        withContext(Dispatchers.IO) {
            if (!hasCookie()) return@withContext Srm.Result.SignedOut
            val s = HubSettings(ctx)
            val hub = s.pairing?.takeIf { s.enabled }?.let { com.paa.assistant.core.hub.HubClient(it) }
                ?: return@withContext Srm.Result.Failed("Laptop not paired")
            val ua = runCatching { WebSettings.getDefaultUserAgent(ctx) }.getOrDefault("Mozilla/5.0 (Linux; Android)")
            val home = http("GET", HOME, ua, null) ?: return@withContext Srm.Result.SignedOut
            if (home.contains("youLogin", true) && !home.contains("logout", true)) return@withContext Srm.Result.SignedOut
            val items = menu(home).filter { WANT.containsMatchIn(it.label + " " + it.jsp) }.take(20).toMutableList()
            // the two reports known from other readers, in case the menu is built by a script we can't see
            if (items.none { it.jsp.endsWith("studentAttendanceDetails.jsp") }) items.add(Item("Attendance", "studentAttendanceDetails.jsp", "9"))
            if (items.none { it.jsp.endsWith("studentInternalMarkDetails.jsp") }) items.add(Item("Internal marks", "studentInternalMarkDetails.jsp", "13"))
            val pages = JSONArray()
            for (it in items) {
                val url = if (it.jsp.startsWith("http")) it.jsp else "$BASE/students/report/" + it.jsp.substringAfterLast("report/")
                val html = if (it.iden != null) http("POST", url, ua, "iden=${enc(it.iden)}&filter=") else http("GET", url, ua, null)
                if (html != null && html.length > 200) pages.put(JSONObject().put("label", it.label).put("name", it.jsp).put("html", html.take(400_000)))
            }
            if (pages.length() == 0) return@withContext Srm.Result.Failed("Portal gave no reports")
            val out = runCatching { hub.srmSp(JSONObject().put("pages", pages)) }.getOrNull()?.getOrNull()
                ?: return@withContext Srm.Result.Failed("Laptop not reachable")
            out.put("synced_at", System.currentTimeMillis())
            File(ctx.filesDir, FILE).writeText(DatabaseEncryption.encrypt(out.toString())); cache = out
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong("synced_at", System.currentTimeMillis()).apply()
            runCatching { examTasks(ctx, out) }
            Srm.Result.Ok
        }
    }

    /** Exams with a date (and time, when the portal gives one) become tasks with an alarm the evening before. */
    private suspend fun examTasks(ctx: Context, out: JSONObject) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val added = p.getStringSet("exam_keys", emptySet())!!.toMutableSet()
        val tasks = EntryPointAccessors.fromApplication(ctx.applicationContext, Srm.Deps::class.java).tasks()
        val today = Srm.isoOf(System.currentTimeMillis())
        val ex = out.optJSONArray("exams") ?: return
        for (i in 0 until ex.length()) {
            val e = ex.getJSONObject(i)
            val date = e.optString("date"); val key = date + "|" + e.optString("code") + "|" + e.optString("what")
            if (date < today || key in added) continue
            val t = e.optString("time")
            val hhmm = Regex("(\\d{1,2})[:.](\\d{2})\\s*(am|pm)?", RegexOption.IGNORE_CASE).find(t)?.let { m ->
                var h = m.groupValues[1].toInt(); val ap = m.groupValues[3].lowercase()
                if (ap == "pm" && h < 12) h += 12; if (ap.isEmpty() && h < 8) h += 12
                "%02d:%s".format(h, m.groupValues[2])
            } ?: if (Regex("\\b(AN|afternoon)\\b", RegexOption.IGNORE_CASE).containsMatchIn(t)) "14:00" else "09:30"
            val due = Srm.at(date, hhmm) ?: continue
            val title = listOf(e.optString("title"), e.optString("code")).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { e.optString("what") }
            tasks.createTask(TaskEntity(title = "Exam: $title", description = "From the SRM Student Portal (${e.optString("from")})" +
                (if (t.isNotBlank()) ", $t" else ""), category = "work", priority = 3, dueTimestamp = due, reminderMinutesBefore = 13 * 60,
                tags = "#srm,#exam", sourceApp = "srm"))
            added.add(key)
        }
        p.edit().putStringSet("exam_keys", added).apply()
    }

    data class Item(val label: String, val jsp: String, val iden: String?)

    /** Report entries from the portal's menu: onclick="...(9,'studentAttendanceDetails.jsp')" or links to *.jsp. */
    fun menu(html: String): List<Item> {
        val out = LinkedHashMap<String, Item>()
        Regex("<a[^>]*>[\\s\\S]*?</a>", RegexOption.IGNORE_CASE).findAll(html).forEach { a ->
            val tag = a.value
            val label = tag.replace(Regex("<[^>]+>"), " ").replace("&nbsp;", " ").replace(Regex("\\s+"), " ").trim()
            val call = Regex("(\\d{1,3})\\s*,\\s*['\"]([\\w./-]+\\.jsp)['\"]").find(tag)
                ?: Regex("['\"]([\\w./-]+\\.jsp)['\"]\\s*,\\s*['\"]?(\\d{1,3})").find(tag)?.let { m -> Regex("(\\d+),'(.+)'").find("${m.groupValues[2]},'${m.groupValues[1]}'") }
            if (call != null) out.getOrPut(call.groupValues[2]) { Item(label, call.groupValues[2], call.groupValues[1]) }
            else Regex("href=['\"]([^'\"]+\\.jsp[^'\"]*)['\"]", RegexOption.IGNORE_CASE).find(tag)?.let { m ->
                val u = m.groupValues[1]
                if (!u.contains("login", true) && !u.contains("logout", true)) out.getOrPut(u) { Item(label, u, null) }
            }
        }
        return out.values.toList()
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun http(method: String, url: String, ua: String, form: String?): String? = runCatching {
        val cm = CookieManager.getInstance()
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("Cookie", cm.getCookie(BASE).orEmpty())
        c.setRequestProperty("Referer", HOME)
        c.setRequestProperty("User-Agent", ua)
        if (form != null) {
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.setRequestProperty("X-Requested-With", "XMLHttpRequest")
            c.outputStream.use { it.write(form.toByteArray()) }
        } else c.requestMethod = method
        try {
            c.headerFields["Set-Cookie"]?.forEach { cm.setCookie(BASE, it) }
            if (c.responseCode != 200) return@runCatching null
            c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect(); cm.flush() }
    }.getOrNull()

    fun signOut(ctx: Context) {
        val cm = CookieManager.getInstance()
        cm.getCookie(BASE).orEmpty().split(';').map { it.substringBefore('=').trim() }.filter { it.isNotEmpty() }.forEach {
            cm.setCookie(BASE, "$it=; Max-Age=0; Path=/srmiststudentportal"); cm.setCookie(BASE, "$it=; Max-Age=0; Path=/")
        }
        cm.flush()
        File(ctx.filesDir, FILE).delete(); cache = null
    }

    /** For PA: dated exams and a compact view of every report (first rows of each table). */
    fun summaryForPa(ctx: Context, now: Long): String {
        val o = data(ctx) ?: return ""
        val sb = StringBuilder()
        val today = Srm.isoOf(now)
        o.optJSONArray("exams")?.let { e ->
            sb.append("Exam schedule (Student Portal):\n")
            for (i in 0 until e.length()) e.getJSONObject(i).let {
                if (it.optString("date") >= today) sb.append("- ${it.optString("date")} ${it.optString("time")}: ${it.optString("title")} ${it.optString("code")} (${it.optString("from")})\n")
            }
        }
        o.optJSONArray("reports")?.let { r ->
            for (i in 0 until r.length()) r.getJSONObject(i).let { rep ->
                sb.append("Report \"${rep.optString("label")}\":\n")
                val tabs = rep.optJSONArray("tables") ?: JSONArray()
                for (j in 0 until tabs.length()) tabs.getJSONObject(j).let { tb ->
                    val h = tb.optJSONArray("headers")
                    sb.append("  columns: ").append((0 until (h?.length() ?: 0)).joinToString(" | ") { h!!.getString(it) }).append('\n')
                    val rows = tb.optJSONArray("rows") ?: JSONArray()
                    for (k in 0 until minOf(rows.length(), 25)) rows.getJSONArray(k).let { row ->
                        sb.append("  ").append((0 until row.length()).joinToString(" | ") { row.getString(it) }).append('\n')
                    }
                }
            }
        }
        return sb.toString().take(8000)
    }
}
