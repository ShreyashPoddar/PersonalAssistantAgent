package com.paa.assistant.core.srm

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.webkit.CookieManager
import android.webkit.WebSettings
import androidx.core.app.NotificationCompat
import com.paa.assistant.core.hub.HubClient
import com.paa.assistant.core.hub.HubSettings
import com.paa.assistant.data.db.DatabaseEncryption
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.data.repository.TaskRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * SRM Academia → the owner's timetable, attendance, marks and exams.
 *
 * The owner signs in themselves in [SrmLoginActivity] (PAA never sees or stores the password). The session lives in
 * this app's private WebView cookie store and never leaves the phone. Every hour the phone fetches four Academia pages
 * with that session, the laptop turns them into tidy data (hub/srm.py), and the result is kept here, encrypted with
 * the Keystore key. Exams become tasks with alarms; low attendance and new marks give one notification each.
 */
object Srm {
    const val ORIGIN = "https://academia.srmist.edu.in"
    const val SERVICE_URL = "$ORIGIN/portal/academia-academic-services"
    private const val EMBED = "$ORIGIN/srm_university/academia-academic-services/page-embed/"
    private const val FILE = "srm.enc"
    private const val PREFS = "paa_srm"
    private const val CHANNEL = "paa_srm"
    private const val MIN_GAP_MS = 10 * 60_000L      // never hit SRM more often than this, even with "Sync now"

    data class Class(val start: String, val end: String, val code: String, val title: String, val room: String,
                     val faculty: String, val lab: Boolean)
    /** [noClasses]: no classes that day whatever the day order says (holiday, or before/after the semester's classes); [why] says which. */
    data class Day(val dayOrder: Int?, val holiday: Boolean, val event: String, val noClasses: Boolean = false, val why: String = "")

    @EntryPoint @InstallIn(SingletonComponent::class)
    interface Deps { fun tasks(): TaskRepository }

    private val lock = Mutex()
    @Volatile private var cache: JSONObject? = null

    // ── what's stored ──
    fun data(ctx: Context): JSONObject? = cache ?: runCatching {
        val f = File(ctx.filesDir, FILE)
        if (!f.exists()) null else JSONObject(DatabaseEncryption.decrypt(f.readText())).also { cache = it }
    }.getOrNull()

    private fun save(ctx: Context, o: JSONObject) {
        File(ctx.filesDir, FILE).writeText(DatabaseEncryption.encrypt(o.toString()))
        cache = o
    }

    fun signedIn(): Boolean = CookieManager.getInstance().getCookie(ORIGIN).orEmpty().let { "_iamadt" in it || "JSESSIONID" in it || "_z_identity" in it }
    fun lastSync(ctx: Context): Long = prefs(ctx).getLong("synced_at", 0)
    fun lastError(ctx: Context): String? = prefs(ctx).getString("error", null)
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val iso = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    fun isoOf(t: Long): String = iso.format(Date(t))

    fun day(ctx: Context, date: String): Day? = data(ctx)?.optJSONObject("days")?.optJSONObject(date)?.let {
        Day(if (it.isNull("day_order")) null else it.optInt("day_order"), it.optBoolean("holiday"), it.optString("event"),
            it.optBoolean("no_classes", it.isNull("day_order")), it.optString("why"))
    }

    fun classes(ctx: Context, date: String): List<Class> {
        val a = data(ctx)?.optJSONObject("schedule")?.optJSONArray(date) ?: return emptyList()
        return (0 until a.length()).map { a.getJSONObject(it) }.map {
            Class(it.optString("start"), it.optString("end"), it.optString("code"), it.optString("title"), it.optString("room"),
                it.optString("faculty"), it.optBoolean("lab"))
        }
    }

    /** "13:25" on [date] → epoch ms. */
    fun at(date: String, hhmm: String): Long? = runCatching {
        val d = iso.parse(date)!!
        Calendar.getInstance().apply { time = d; set(Calendar.HOUR_OF_DAY, hhmm.take(2).toInt()); set(Calendar.MINUTE, hhmm.substring(3, 5).toInt()) }.timeInMillis
    }.getOrNull()

    /** A short plain-text picture for PA's answers ("next class", "marks in DSP", "can I skip"). Owner only. */
    fun summaryForPa(ctx: Context, now: Long = System.currentTimeMillis()): String {
        val o = data(ctx) ?: return ""
        val sb = StringBuilder()
        for (i in 0..6) {
            val d = isoOf(now + i * 86_400_000L)
            val day = day(ctx, d)
            val cl = classes(ctx, d)
            sb.append(d).append(": ")
            when {
                day == null -> sb.append("no planner entry")
                day.noClasses -> sb.append("no classes: ").append(day.why.ifBlank { day.event.ifBlank { "holiday" } })
                else -> sb.append("day order ${day.dayOrder}").append(if (day.event.isNotBlank()) ", ${day.event}" else "").append(": ")
                    .append(cl.joinToString("; ") { "${it.start}-${it.end} ${it.title} (${it.code}) in ${it.room}" })
            }
            sb.append('\n')
        }
        o.optJSONArray("attendance")?.let { a ->
            sb.append("Attendance:\n")
            for (i in 0 until a.length()) a.getJSONObject(i).let {
                sb.append("- ${it.optString("title")} (${it.optString("code")}, ${it.optString("category")}): ${it.optDouble("percent")}%, " +
                    "absent ${it.optInt("absent")} of ${it.optInt("held")} hours; can miss ${it.optInt("can_miss")} more, " +
                    "must attend ${it.optInt("must_attend")} to reach 75%\n")
            }
        }
        o.optJSONArray("marks")?.let { m ->
            sb.append("Internal marks:\n")
            for (i in 0 until m.length()) m.getJSONObject(i).let { c ->
                val t = c.optJSONArray("tests") ?: JSONArray()
                sb.append("- ${c.optString("code")} ${c.optString("type")}: " + (0 until t.length()).joinToString(", ") { j ->
                    t.getJSONObject(j).let { x -> "${x.optString("test")} " + (if (x.isNull("got")) "absent" else x.optDouble("got").toString()) + "/${x.optDouble("max")}" }
                } + "\n")
            }
        }
        o.optJSONObject("term")?.let { tm ->
            val from = tm.optString("classes_from").takeIf { it.isNotBlank() && it != "null" } ?: "unknown"
            val until = tm.optString("classes_until").takeIf { it.isNotBlank() && it != "null" } ?: "unknown"
            sb.append("This semester's classes: from $from until $until" +
                (tm.optString("end_event").takeIf { it.isNotBlank() }?.let { " (calendar says: \"$it\")" } ?: "") +
                ". Outside that there are no classes, whatever day order the calendar prints.\n")
        }
        o.optJSONArray("events")?.let { e ->
            sb.append("Academic calendar, every event from today on (exams, holidays, deadlines):\n")
            val today = isoOf(now)
            for (i in 0 until e.length()) e.getJSONObject(i).let { if (it.optString("date") >= today) sb.append("- ${it.optString("date")}: ${it.optString("what")}\n") }
        }
        return sb.toString().take(9000)
    }

    // ── sync ──
    sealed class Result { object Ok : Result(); object SignedOut : Result(); data class Failed(val why: String) : Result() }

    suspend fun sync(ctx: Context, force: Boolean = false): Result = lock.withLock {
        withContext(Dispatchers.IO) {
            val p = prefs(ctx)
            if (!force && System.currentTimeMillis() - p.getLong("tried_at", 0) < MIN_GAP_MS) return@withContext Result.Ok
            p.edit().putLong("tried_at", System.currentTimeMillis()).apply()
            if (!signedIn()) { if (data(ctx) != null) notifySignedOut(ctx); return@withContext Result.SignedOut }
            val s = HubSettings(ctx)
            val hub = s.pairing?.takeIf { s.enabled }?.let { HubClient(it) } ?: return@withContext fail(ctx, "Laptop not paired")
            val ua = runCatching { WebSettings.getDefaultUserAgent(ctx) }.getOrDefault("Mozilla/5.0 (Linux; Android)")
            val pages = JSONObject()
            val tt = get("My_Time_Table_2023_24", ua) ?: return@withContext fail(ctx, "Academia didn't answer")
            if (!tt.contains("Registration Number") && !tt.contains("Registration\\x20Number") && tt.contains("signin", ignoreCase = true)) {
                notifySignedOut(ctx); return@withContext Result.SignedOut
            }
            pages.put("My_Time_Table_2023_24", tt)
            // attendance + marks: the page name differs between years, so read the names the portal itself links to
            val portal = get("", ua, full = SERVICE_URL).orEmpty()
            val named = Regex("(?:page(?:-embed)?/|#Page:|\")((?:My_)?[A-Za-z0-9_]*Attendance[A-Za-z0-9_]*)").findAll(portal)
                .map { it.groupValues[1] }.filter { it.length in 6..60 }.distinct().toList()
            // page names only (no content) so a renamed page can be found from the log
            android.util.Log.i("PAA_Srm", "portal ${portal.length} chars; pages linked: " +
                Regex("(?:page(?:-embed)?/|#Page:)([A-Za-z0-9_]{4,60})").findAll(portal).map { it.groupValues[1] }.distinct().joinToString(","))
            for (name in (named + listOf("My_Attendance", "My_Time_Table_Attendance")).distinct().take(5)) {
                val page = get(name, ua) ?: get(name, ua, full = "$ORIGIN/srm_university/academia-academic-services/page/$name")
                android.util.Log.i("PAA_Srm", "attendance try $name: ${page?.length ?: -1} chars, conducted=${page?.contains("Conducted", true)}")
                if (page != null && (page.contains("Conducted", true) || page.contains("Hours", true))) { pages.put("Attendance_$name", page); break }
            }
            val now = Calendar.getInstance()
            val y = now.get(Calendar.YEAR)
            val planner = if (now.get(Calendar.MONTH) >= 5) "Academic_Planner_${y}_${"%02d".format((y + 1) % 100)}_ODD"
                          else "Academic_Planner_${y - 1}_${"%02d".format(y % 100)}_EVEN"
            (get(planner, ua) ?: get(planner.replace(Regex("\\d{4}_\\d{2}")) { m ->
                val a = m.value.take(4).toInt() - 1; "${a}_${"%02d".format((a + 1) % 100)}" }, ua))?.let { pages.put(planner, it) }
            // the unified grid's page name changes with the batch year: try this year's, then last year's
            for (yy in listOf(y, y - 1)) {
                var found = false
                for (b in listOf("Batch_1", "batch_2")) {   // SRM's own spelling of the two page names
                    val name = "Unified_Time_Table_${yy}_$b"
                    get(name, ua)?.takeIf { "Day" in it }?.let { pages.put(name, it); found = true }
                }
                if (found) break
            }
            val out = hub.srmParse(pages, isoOf(System.currentTimeMillis())).getOrElse { return@withContext fail(ctx, "Laptop not reachable") }
            val before = data(ctx)
            out.put("synced_at", System.currentTimeMillis())
            save(ctx, out)
            p.edit().putLong("synced_at", System.currentTimeMillis()).remove("error").apply()
            runCatching { afterSync(ctx, before, out) }
            Result.Ok
        }
    }

    private fun fail(ctx: Context, why: String): Result {
        prefs(ctx).edit().putString("error", why).apply()
        return Result.Failed(why)
    }

    /** One Academia page with the owner's session; null if it isn't there. Cookies it sets go back into the store. */
    private fun get(page: String, ua: String, full: String? = null): String? = runCatching {
        val cm = CookieManager.getInstance()
        val c = URL(full ?: (EMBED + page)).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("Cookie", cm.getCookie(ORIGIN).orEmpty())
        c.setRequestProperty("Referer", SERVICE_URL)
        c.setRequestProperty("User-Agent", ua)
        c.setRequestProperty("Accept", "*/*")
        try {
            c.headerFields["Set-Cookie"]?.forEach { cm.setCookie(ORIGIN, it) }
            if (c.responseCode != 200) return@runCatching null
            c.inputStream.bufferedReader().use { it.readText() }.takeIf { it.length > 200 }
        } finally { c.disconnect(); cm.flush() }
    }.getOrNull()

    fun signOut(ctx: Context) {
        val cm = CookieManager.getInstance()
        for (path in listOf("/", "/accounts", "/portal", "/srm_university")) {
            cm.getCookie(ORIGIN + path).orEmpty().split(';').map { it.substringBefore('=').trim() }.filter { it.isNotEmpty() }.forEach {
                cm.setCookie(ORIGIN, "$it=; Max-Age=0; Path=$path")
                cm.setCookie(ORIGIN, "$it=; Max-Age=0; Path=$path; Domain=.srmist.edu.in")
            }
        }
        cm.flush()
        File(ctx.filesDir, FILE).delete(); cache = null
        prefs(ctx).edit().clear().apply()
    }

    // ── after a sync: exams → tasks, attendance warnings, new marks ──
    private suspend fun afterSync(ctx: Context, before: JSONObject?, now: JSONObject) {
        val p = prefs(ctx)
        val first = before == null
        // exams from the planner become tasks with alarms (heads-up the evening before)
        val tasks = EntryPointAccessors.fromApplication(ctx.applicationContext, Deps::class.java).tasks()
        val added = p.getStringSet("exam_keys", emptySet())!!.toMutableSet()
        val today = isoOf(System.currentTimeMillis())
        val exams = now.optJSONArray("exams") ?: JSONArray()
        var newExams = 0
        for (i in 0 until exams.length()) {
            val e = exams.getJSONObject(i)
            val date = e.optString("date"); val what = e.optString("what")
            val key = "$date|$what"
            if (date < today || key in added) continue
            val first9 = classes(ctx, date).firstOrNull()?.start ?: "09:00"
            val due = at(date, first9) ?: continue
            tasks.createTask(TaskEntity(title = what, description = "From the SRM academic planner", category = "work", priority = 2,
                dueTimestamp = due, reminderMinutesBefore = 13 * 60, tags = "#srm,#exam", sourceApp = "srm"))
            added.add(key); newExams++
        }
        p.edit().putStringSet("exam_keys", added).apply()

        // marks: anything new since last time
        val seen = p.getStringSet("marks_seen", emptySet())!!.toMutableSet()
        val fresh = ArrayList<String>()
        val marks = now.optJSONArray("marks") ?: JSONArray()
        val titles = HashMap<String, String>()
        now.optJSONArray("courses")?.let { c -> for (i in 0 until c.length()) c.getJSONObject(i).let { titles[it.optString("code")] = it.optString("title") } }
        for (i in 0 until marks.length()) {
            val m = marks.getJSONObject(i); val t = m.optJSONArray("tests") ?: continue
            for (j in 0 until t.length()) {
                val x = t.getJSONObject(j)
                val key = m.optString("code") + "|" + m.optString("type") + "|" + x.optString("test") + "|" + x.opt("got")
                if (seen.add(key) && !first) fresh.add("${titles[m.optString("code")] ?: m.optString("code")} ${x.optString("test")}: " +
                    (if (x.isNull("got")) "absent" else trim(x.optDouble("got"))) + "/" + trim(x.optDouble("max")))
            }
        }
        p.edit().putStringSet("marks_seen", seen).apply()
        if (fresh.isNotEmpty()) notify(ctx, 7101, "New marks", fresh.joinToString("\n"))

        // attendance: below 75%, or no more classes you can miss — tell once per change
        val warn = ArrayList<String>()
        val att = now.optJSONArray("attendance") ?: JSONArray()
        for (i in 0 until att.length()) att.getJSONObject(i).let {
            val name = it.optString("title").ifBlank { it.optString("code") }
            val pct = it.optDouble("percent", 100.0)
            if (pct < 75) warn.add("$name: ${trim(pct)}%. Attend the next ${it.optInt("must_attend")} classes to reach 75%")
            else if (it.optInt("can_miss") == 0 && it.optInt("held") > 0) warn.add("$name: ${trim(pct)}%. You can't miss any more")
        }
        val sig = warn.joinToString("|").hashCode()
        if (warn.isNotEmpty() && sig != p.getInt("att_sig", 0)) notify(ctx, 7102, "Attendance", warn.joinToString("\n"))
        p.edit().putInt("att_sig", sig).apply()

        if (first) {
            val n = now.optJSONArray("courses")?.length() ?: 0
            notify(ctx, 7100, "SRM connected",
                "$n courses, your daily classes are on Today" + (if (newExams > 0) ", and $newExams exam dates added as tasks" else "") + ".")
        }
    }

    private fun trim(d: Double) = if (d % 1.0 == 0.0) d.toInt().toString() else "%.1f".format(d)

    private fun notifySignedOut(ctx: Context) {
        if (prefs(ctx).getBoolean("told_signed_out", false)) return
        prefs(ctx).edit().putBoolean("told_signed_out", true).apply()
        notify(ctx, 7103, "Sign in to Academia again", "SRM ended the session. Tap to sign in, so PA keeps your timetable and marks up to date.",
            Intent(ctx, SrmLoginActivity::class.java))
    }

    fun clearSignedOutNotice(ctx: Context) = prefs(ctx).edit().putBoolean("told_signed_out", false).apply()

    private fun notify(ctx: Context, id: Int, title: String, text: String, open: Intent? = null) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "College (SRM)", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Attendance, new marks, exam dates"
        })
        val intent = open ?: ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
        val pi = intent?.let { PendingIntent.getActivity(ctx, id, it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        runCatching {
            nm.notify(id, NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(com.paa.assistant.R.drawable.ic_stat_paa).setColor(0xFFFF6A1F.toInt())
                .setContentTitle(title).setContentText(text.lineSequence().first())
                .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(pi).setAutoCancel(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build())
        }
    }
}
