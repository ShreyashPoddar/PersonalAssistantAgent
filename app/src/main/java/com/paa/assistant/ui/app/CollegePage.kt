package com.paa.assistant.ui.app

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.paa.assistant.core.srm.LectureSilencer
import com.paa.assistant.core.srm.Srm
import com.paa.assistant.core.srm.SrmLoginActivity
import com.paa.assistant.ui.theme.Paa
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** College: SRM Academia sign-in, and what PA knows from it (today's classes, attendance, marks, exams). */
@Composable
fun CollegePage(onBack: (() -> Unit)? = null) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var confirmOut by remember { mutableStateOf(false) }
    val data = remember(tick) { Srm.data(ctx) }
    val signedIn = remember(tick) { Srm.signedIn() }
    val synced = remember(tick) { Srm.lastSync(ctx) }
    val err = remember(tick) { Srm.lastError(ctx) }
    val sp = remember(tick) { com.paa.assistant.core.srm.StudentPortal.data(ctx) }
    var spBusy by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize()) {
        if (onBack != null) BackRow(onBack) else Spacer(Modifier.height(16.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Text("College", style = Paa.H1)
            Text("From SRM Academia and the Student Portal. You sign in on SRM's own pages; PA keeps only the session, on this phone.",
                style = Paa.T13, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(12.dp))
            if (data != null || sp != null) Dashboard(ctx, data, sp)
            Spacer(Modifier.height(12.dp))

            PaaRow(last = true) {
                Column(Modifier.weight(1f)) {
                    Text(if (signedIn) "Signed in" else if (data != null) "Signed out" else "Not connected", style = Paa.T15)
                    Text(when {
                        busy -> "Getting the latest from SRM…"
                        note != null -> note!!
                        synced > 0 -> "Updated " + SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH).format(Date(synced)) + (err?.let { " · last try: $it" } ?: "")
                        err != null -> err
                        else -> "Updates every hour"
                    }, style = Paa.T13)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp)) {
                if (!signedIn) PrimaryButton(if (data == null) "Sign in to Academia" else "Sign in again",
                    { ctx.startActivity(Intent(ctx, SrmLoginActivity::class.java)) }, Modifier.weight(1f).height(48.dp))
                else {
                    SecondaryButton("Update now", {
                        busy = true; note = null
                        scope.launch {
                            note = when (val r = Srm.sync(ctx.applicationContext, force = System.currentTimeMillis() - Srm.lastSync(ctx) > 60_000)) {
                                Srm.Result.Ok -> null
                                Srm.Result.SignedOut -> "SRM ended the session: sign in again"
                                is Srm.Result.Failed -> r.why
                            }
                            busy = false; tick++
                        }
                    }, Modifier.weight(1f).height(48.dp))
                    QuietButton("Sign out", { confirmOut = true })
                }
            }

            if (data != null) {
                val today = Srm.isoOf(System.currentTimeMillis())
                val day = Srm.day(ctx, today)
                SectionLabel("Today" + (if (day?.noClasses == true) " · no classes" else day?.dayOrder?.let { " · day order $it" } ?: ""))
                val cl = Srm.classes(ctx, today)
                if (day?.event?.isNotBlank() == true) Text(day.event, style = Paa.T15.copy(color = Paa.Accent), modifier = Modifier.padding(bottom = 6.dp))
                if (cl.isEmpty()) Text(when {
                    day == null -> "Not in the academic planner."
                    day.noClasses && day.why.isNotBlank() -> day.why.replaceFirstChar { it.uppercase() } + "."
                    else -> "No classes."
                }, style = Paa.T15.copy(color = Paa.Text2))
                data.optJSONObject("term")?.let { tm ->
                    val until = tm.optString("classes_until").takeIf { it.isNotBlank() && it != "null" }
                    if (until != null) Text((if (until < today) "Classes ended on " else "Classes run until ") + nice(until) +
                        (tm.optString("end_event").takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""), style = Paa.T13, modifier = Modifier.padding(top = 6.dp))
                }
                cl.forEachIndexed { i, c ->
                    PaaRow(last = i == cl.lastIndex) {
                        Text("${c.start}\n${c.end}", style = Paa.T13, modifier = Modifier.width(56.dp))
                        Column(Modifier.weight(1f)) {
                            Text(c.title + if (c.lab) " (lab)" else "", style = Paa.T15)
                            Text(listOf(c.room, c.faculty).filter { it.isNotBlank() }.joinToString(" · "), style = Paa.T13)
                        }
                    }
                }

                data.optJSONArray("attendance")?.takeIf { it.length() > 0 }?.let { a ->
                    SectionLabel("Attendance")
                    for (i in 0 until a.length()) a.getJSONObject(i).let { o ->
                        val pct = o.optDouble("percent", 0.0)
                        PaaRow(last = i == a.length() - 1) {
                            Column(Modifier.weight(1f)) {
                                Text(o.optString("title").ifBlank { o.optString("code") } + (if (o.optString("category") == "Practical") " (lab)" else ""), style = Paa.T15)
                                Text(if (pct < 75) "Attend the next ${o.optInt("must_attend")} to reach 75%"
                                     else "Can miss ${o.optInt("can_miss")} more · absent ${o.optInt("absent")} of ${o.optInt("held")} h", style = Paa.T13)
                            }
                            Text("%.0f%%".format(pct), style = Paa.T17.copy(color = if (pct < 75 || o.optInt("can_miss") == 0) Paa.Accent else Paa.Text))
                        }
                    }
                }

                data.optJSONArray("marks")?.takeIf { it.length() > 0 }?.let { m ->
                    val titles = HashMap<String, String>()
                    data.optJSONArray("courses")?.let { c -> for (i in 0 until c.length()) c.getJSONObject(i).let { titles[it.optString("code")] = it.optString("title") } }
                    SectionLabel("Internal marks")
                    for (i in 0 until m.length()) m.getJSONObject(i).let { o ->
                        val t = o.optJSONArray("tests")
                        var got = 0.0; var max = 0.0
                        val parts = (0 until (t?.length() ?: 0)).map { j -> t!!.getJSONObject(j) }.map { x ->
                            max += x.optDouble("max"); if (!x.isNull("got")) got += x.optDouble("got")
                            "${x.optString("test")} " + (if (x.isNull("got")) "AB" else fmt(x.optDouble("got"))) + "/" + fmt(x.optDouble("max"))
                        }
                        PaaRow(last = i == m.length() - 1) {
                            Column(Modifier.weight(1f)) {
                                Text(titles[o.optString("code")] ?: o.optString("code"), style = Paa.T15)
                                Text(parts.joinToString(" · "), style = Paa.T13)
                            }
                            Text("${fmt(got)}/${fmt(max)}", style = Paa.T17)
                        }
                    }
                }

                data.optJSONArray("exams")?.let { e ->
                    val up = (0 until e.length()).map { e.getJSONObject(it) }.filter { it.optString("date") >= today }
                    if (up.isNotEmpty()) {
                        SectionLabel("Exam dates (added to your tasks)")
                        up.take(12).forEachIndexed { i, o ->
                            PaaRow(last = i == minOf(up.size, 12) - 1) {
                                Text(o.optString("date").let { d -> runCatching { SimpleDateFormat("EEE d MMM", Locale.ENGLISH).format(SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(d)!!) }.getOrDefault(d) },
                                    style = Paa.T13, modifier = Modifier.width(88.dp))
                                Text(o.optString("what"), style = Paa.T15, modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
                data.optJSONArray("events")?.let { e ->
                    val up = (0 until e.length()).map { e.getJSONObject(it) }.filter { it.optString("date") >= today }
                    if (up.isNotEmpty()) {
                        SectionLabel("Academic calendar")
                        up.take(40).forEachIndexed { i, o ->
                            PaaRow(last = i == minOf(up.size, 40) - 1) {
                                Text(nice(o.optString("date")), style = Paa.T13, modifier = Modifier.width(88.dp))
                                Text(o.optString("what"), style = Paa.T15, modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
                data.optJSONArray("missing")?.takeIf { it.length() > 0 }?.let { mi ->
                    val names = (0 until mi.length()).map { mi.getString(it) }
                    val attOnly = names.all { it == "attendance" }
                    Text(if (attOnly) "Attendance isn't showing right now — SRM usually takes that page down during the exam period. It'll come back after exams."
                         else "Couldn't read: " + names.joinToString() + ". SRM may have renamed or taken down that page.",
                        style = Paa.T13, modifier = Modifier.padding(top = 12.dp))
                }
            }
            // ── Student Portal ──
            SectionLabel("Student Portal")
            sp?.optJSONArray("exams")?.let { e ->
                val todayIso = Srm.isoOf(System.currentTimeMillis())
                val up = (0 until e.length()).map { e.getJSONObject(it) }.filter { it.optString("date") >= todayIso }
                if (up.isNotEmpty()) {
                    Text("Exam schedule", style = Paa.T15.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), modifier = Modifier.padding(bottom = 4.dp))
                    up.forEachIndexed { i, o ->
                        PaaRow(last = i == up.lastIndex) {
                            Text(nice(o.optString("date")) + "\n" + o.optString("time"), style = Paa.T13, modifier = Modifier.width(96.dp))
                            Column(Modifier.weight(1f)) {
                                Text(o.optString("title").ifBlank { o.optString("what") }, style = Paa.T15)
                                Text(o.optString("code"), style = Paa.T13)
                            }
                        }
                    }
                }
            }
            sp?.optJSONArray("reports")?.let { r ->
                for (i in 0 until r.length()) r.getJSONObject(i).let { rep ->
                    val label = rep.optString("label").ifBlank { rep.optString("name") }
                    val tabs = rep.optJSONArray("tables") ?: org.json.JSONArray()
                    val rows = (0 until tabs.length()).sumOf { tabs.getJSONObject(it).optJSONArray("rows")?.length() ?: 0 }
                    PaaRow(onClick = { open = if (open == label) null else label }, last = i == r.length() - 1) {
                        Text(label, style = Paa.T15, modifier = Modifier.weight(1f))
                        Text(if (open == label) "Hide" else "$rows rows", style = Paa.T13)
                    }
                    if (open == label) for (j in 0 until tabs.length()) tabs.getJSONObject(j).let { tb ->
                        val h = tb.optJSONArray("headers") ?: org.json.JSONArray()
                        val rs = tb.optJSONArray("rows") ?: org.json.JSONArray()
                        Column(Modifier.padding(vertical = 6.dp).horizontalScroll(rememberScrollState())) {
                            Text((0 until h.length()).joinToString("  ·  ") { h.getString(it) }, style = Paa.T13.copy(color = Paa.Accent))
                            for (k in 0 until minOf(rs.length(), 60)) rs.getJSONArray(k).let { row ->
                                Text((0 until row.length()).joinToString("  ·  ") { row.getString(it) }, style = Paa.T13.copy(color = Paa.Text), modifier = Modifier.padding(top = 4.dp))
                            }
                        }
                    }
                }
            }
            val spAt = com.paa.assistant.core.srm.StudentPortal.lastSync(ctx)
            Text(if (spAt > 0) "Updated " + SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH).format(Date(spAt)) + ". The portal ends its session quickly; sign in again when you want fresh results or a new exam schedule."
                 else "Exam schedule, results and the portal's reports. The portal asks for a captcha, so you sign in yourself.",
                style = Paa.T13, modifier = Modifier.padding(top = 8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp)) {
                PrimaryButton(if (sp == null) "Sign in to Student Portal" else "Refresh from Student Portal",
                    { ctx.startActivity(com.paa.assistant.core.srm.SrmLoginActivity.studentPortal(ctx)) }, Modifier.weight(1f).height(48.dp))
                if (com.paa.assistant.core.srm.StudentPortal.hasCookie() && sp != null) SecondaryButton(if (spBusy) "…" else "Try now", {
                    spBusy = true
                    scope.launch { com.paa.assistant.core.srm.StudentPortal.sync(ctx.applicationContext); spBusy = false; tick++ }
                }, Modifier.height(48.dp))
            }

            // ── Lecture auto-silent ──
            SectionLabel("During class")
            val dndOn = remember(tick) { LectureSilencer.isEnabled(ctx) }
            val dndAccess = remember(tick) { LectureSilencer.hasPolicyAccess(ctx) }
            PaaRow(onClick = { LectureSilencer.setEnabled(ctx, !dndOn); tick++ }) {
                Column(Modifier.weight(1f)) {
                    Text("Silence my phone in lectures", style = Paa.T15)
                    Text("PA turns on Do-Not-Disturb through your class hours and off the moment class ends. Alarms and repeat callers still ring.", style = Paa.T13)
                }
                PaaSwitch(dndOn) { LectureSilencer.setEnabled(ctx, it); tick++ }
            }
            if (dndOn && !dndAccess) {
                Text("One thing left: allow PA to change Do-Not-Disturb.", style = Paa.T13.copy(color = Paa.Accent), modifier = Modifier.padding(top = 8.dp))
                SecondaryButton("Grant Do-Not-Disturb access", {
                    ctx.startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }, Modifier.padding(top = 8.dp).height(48.dp))
            } else if (dndOn) {
                val blocks = remember(tick) { LectureSilencer.blocksToday(ctx) }
                val hm = SimpleDateFormat("h:mm a", Locale.ENGLISH)
                Text(if (blocks.isEmpty()) "No classes today — your phone rings normally."
                     else "Today's quiet times: " + blocks.joinToString(", ") { hm.format(Date(it.first)) + "–" + hm.format(Date(it.second)) },
                    style = Paa.T13, modifier = Modifier.padding(top = 8.dp))
            }

            Text("Ask PA: “next class?”, “marks in Signals”, “kitni classes skip kar sakta hu?”", style = Paa.T13, modifier = Modifier.padding(top = 16.dp))
            Spacer(Modifier.height(24.dp))
        }
    }

    if (confirmOut) AlertDialog(
        onDismissRequest = { confirmOut = false }, containerColor = Paa.Raised,
        title = { Text("Sign out of Academia?", style = Paa.T21) },
        text = { Text("PA forgets the session and the timetable, attendance and marks it kept. Exam tasks already added stay.", style = Paa.T15.copy(color = Paa.Text2)) },
        confirmButton = { TextButton(onClick = { Srm.signOut(ctx); confirmOut = false; tick++ }) { Text("Sign out", style = Paa.T15.copy(color = Paa.Accent)) } },
        dismissButton = { TextButton(onClick = { confirmOut = false }) { Text("Cancel", style = Paa.T15.copy(color = Paa.Text2)) } }
    )
}

/** Three tiles at a glance: next class, next exam, lowest attendance. */
@Composable
private fun Dashboard(ctx: android.content.Context, data: org.json.JSONObject?, sp: org.json.JSONObject?) {
    val now = System.currentTimeMillis()
    val today = Srm.isoOf(now)
    var next: Pair<String, String>? = null
    if (data != null) for (i in 0..14) {
        val d = Srm.isoOf(now + i * 86_400_000L)
        val c = Srm.classes(ctx, d).firstOrNull { i > 0 || (Srm.at(d, it.end) ?: 0) > now } ?: continue
        next = c.title to ((if (i == 0) "Today" else if (i == 1) "Tomorrow" else nice(d)) + ", " + c.start + " · " + c.room)
        break
    }
    val over = data?.optJSONObject("term")?.optString("classes_until")?.takeIf { it.isNotBlank() && it != "null" && it < today }
    val exams = buildList {
        sp?.optJSONArray("exams")?.let { e -> for (i in 0 until e.length()) e.getJSONObject(i).let { add(Triple(it.optString("date"), it.optString("title").ifBlank { it.optString("code") }, it.optString("time"))) } }
        data?.optJSONArray("exams")?.let { e -> for (i in 0 until e.length()) e.getJSONObject(i).let { add(Triple(it.optString("date"), it.optString("what"), "")) } }
    }.filter { it.first >= today }.sortedBy { it.first }
    val ex = exams.firstOrNull()
    val att = data?.optJSONArray("attendance")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) }.minByOrNull { it.optDouble("percent", 100.0) } }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Tile("Next class", next?.first ?: if (over != null) "Classes are over" else "None coming up",
            next?.second ?: over?.let { "Semester classes ended " + nice(it) } ?: "")
        Tile("Next exam", ex?.second ?: "None scheduled", ex?.let { nice(it.first) + (if (it.third.isNotBlank()) ", " + it.third else "") +
            (if (exams.size > 1) " · ${exams.size - 1} more" else "") } ?: "Sign in to the Student Portal for the exam schedule", accent = ex != null)
        if (att != null) Tile("Lowest attendance", att.optString("title").ifBlank { att.optString("code") } + " · " + "%.0f%%".format(att.optDouble("percent", 0.0)),
            if (att.optDouble("percent", 100.0) < 75) "Attend the next ${att.optInt("must_attend")} to reach 75%" else "Can miss ${att.optInt("can_miss")} more",
            accent = att.optDouble("percent", 100.0) < 75 || att.optInt("can_miss") == 0)
    }
}

@Composable
private fun Tile(label: String, value: String, sub: String, accent: Boolean = false) {
    PaaCard {
        Text(label, style = Paa.T13.copy(color = if (accent) Paa.Accent else Paa.Text3))
        Text(value, style = Paa.T21)
        if (sub.isNotBlank()) Text(sub, style = Paa.T13)
    }
}

private fun nice(iso: String) = runCatching {
    SimpleDateFormat("EEE d MMM", Locale.ENGLISH).format(SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(iso)!!)
}.getOrDefault(iso)

private fun fmt(d: Double) = if (d % 1.0 == 0.0) d.toInt().toString() else "%.1f".format(d)
