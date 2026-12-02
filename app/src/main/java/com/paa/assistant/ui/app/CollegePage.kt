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
import com.paa.assistant.core.srm.Srm
import com.paa.assistant.core.srm.SrmLoginActivity
import com.paa.assistant.ui.theme.Paa
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** College: SRM Academia sign-in, and what PA knows from it (today's classes, attendance, marks, exams). */
@Composable
fun CollegePage(onBack: () -> Unit) {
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

    Column(Modifier.fillMaxSize()) {
        BackRow(onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Text("College", style = Paa.H1)
            Text("SRM Academia: your timetable, attendance, marks and exam dates. You sign in on SRM's own page; PA keeps only the session, on this phone, and never your password.",
                style = Paa.T15.copy(color = Paa.Text2), modifier = Modifier.padding(top = 6.dp))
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
                            note = when (val r = Srm.sync(ctx.applicationContext)) {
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
                    Text("Couldn't read: " + (0 until mi.length()).joinToString { mi.getString(it) } + ". SRM may have renamed that page.",
                        style = Paa.T13, modifier = Modifier.padding(top = 12.dp))
                }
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

private fun nice(iso: String) = runCatching {
    SimpleDateFormat("EEE d MMM", Locale.ENGLISH).format(SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(iso)!!)
}.getOrDefault(iso)

private fun fmt(d: Double) = if (d % 1.0 == 0.0) d.toInt().toString() else "%.1f".format(d)
