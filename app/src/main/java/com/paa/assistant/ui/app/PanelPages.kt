package com.paa.assistant.ui.app

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.paa.assistant.core.agent.AgentSettings
import com.paa.assistant.core.agent.Lockdown
import com.paa.assistant.core.brain.MeProfile
import com.paa.assistant.core.brain.ScreenNotes
import com.paa.assistant.core.hub.HubClient
import com.paa.assistant.core.hub.HubPairing
import com.paa.assistant.core.hub.HubSettings
import com.paa.assistant.core.messaging.ContactResolver
import com.paa.assistant.core.money.PaymentHandoff
import com.paa.assistant.core.reminders.AlarmSwitch
import com.paa.assistant.core.reminders.ReminderScheduler
import com.paa.assistant.core.shield.A11yToggle
import com.paa.assistant.core.shield.DevOptionsReminder
import com.paa.assistant.core.sos.SosContact
import com.paa.assistant.core.sos.SosSettings
import com.paa.assistant.ui.main.ActivityViewModel
import com.paa.assistant.ui.main.SosViewModel
import com.paa.assistant.ui.theme.Paa
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ── shared ──
@Composable
private fun Screen(title: String, sub: String?, onBack: () -> Unit, body: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        BackRow(onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Text(title, style = Paa.H1)
            sub?.let { Text(it, style = Paa.T15.copy(color = Paa.Text2), modifier = Modifier.padding(top = 6.dp)) }
            Spacer(Modifier.height(8.dp))
            body()
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Toggle(title: String, sub: String?, on: Boolean, last: Boolean = false, onChange: (Boolean) -> Unit) {
    PaaRow(onClick = { onChange(!on) }, last = last) {
        Column(Modifier.weight(1f)) { Text(title, style = Paa.T15); sub?.let { Text(it, style = Paa.T13) } }
        PaaSwitch(on, onChange)
    }
}

@Composable
private fun Link(title: String, sub: String? = null, last: Boolean = false, onClick: () -> Unit) {
    PaaRow(onClick = onClick, last = last) {
        Column(Modifier.weight(1f)) { Text(title, style = Paa.T15); sub?.let { Text(it, style = Paa.T13) } }
    }
}

@Composable
private fun fields() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Paa.Text, unfocusedTextColor = Paa.Text, focusedBorderColor = Paa.Text, unfocusedBorderColor = Paa.ChipLine,
    focusedLabelColor = Paa.Text2, unfocusedLabelColor = Paa.Text3, cursorColor = Paa.Accent
)

@Composable
private fun Dialog(title: String, onDismiss: () -> Unit, confirm: Pair<String, () -> Unit>?, dismiss: String = "Cancel", body: @Composable () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Paa.Raised,
        title = { Text(title, style = Paa.T21) },
        text = { Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) { body() } },
        confirmButton = { confirm?.let { (l, f) -> TextButton(onClick = f) { Text(l, style = Paa.T15.copy(color = Paa.Text)) } } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismiss, style = Paa.T15.copy(color = Paa.Text2)) } }
    )
}

// ── Alarms ──
private fun hourLabel(h: Int): String = when (h % 24) {
    0 -> "12 am"; 12 -> "12 pm"; in 1..11 -> "$h am"; else -> "${h - 12} pm"
}.let { if (h == 24) "midnight" else it }

@Composable
fun AlarmsPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    var off by remember { mutableStateOf(ReminderScheduler.alarmsOff(ctx)) }
    var start by remember { mutableIntStateOf(com.paa.assistant.core.profile.UserProfile.ALARM_START_HOUR) }
    var end by remember { mutableIntStateOf(com.paa.assistant.core.profile.UserProfile.ALARM_END_HOUR) }
    var picking by remember { mutableStateOf<String?>(null) }
    fun save(s: Int, e: Int) { start = s; end = e; com.paa.assistant.core.profile.UserProfile.setAlarmHours(ctx, s, e) }

    val exact = remember(tick) { Build.VERSION.SDK_INT < 31 || ctx.getSystemService(android.app.AlarmManager::class.java).canScheduleExactAlarms() }
    val fullScreen = remember(tick) { Build.VERSION.SDK_INT < 34 || ctx.getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent() }
    val notifs = remember(tick) { androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled() }
    val volume = remember(tick) { ctx.getSystemService(android.media.AudioManager::class.java).getStreamVolume(android.media.AudioManager.STREAM_ALARM) }
    val pkg = android.net.Uri.parse("package:${ctx.packageName}")

    Screen("Alarms", "When a task is due PA rings like an alarm clock until you tap Done or Snooze. Early heads-ups come first.", onBack) {
        Toggle("Alarms", if (off) "Off. Nothing rings or calls until you turn this back on. Your tasks are kept." else "On", !off, last = true) { on ->
            off = !on; scope.launch { AlarmSwitch.set(ctx, off = !on) }
        }

        SectionLabel("Ringing hours")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            SecondaryButton("From ${hourLabel(start)}", { picking = "start" })
            Text("to", style = Paa.T15.copy(color = Paa.Text2))
            SecondaryButton("Until ${hourLabel(end)}", { picking = "end" })
        }
        if (start > end % 24 && end % 24 != start) Text("Overnight: ${hourLabel(start)} today until ${hourLabel(end)} the next morning.",
            style = Paa.T15, modifier = Modifier.padding(top = 8.dp))
        Text("Outside these hours nothing rings. A task due later (say 9 pm) rings at the last ringing time before it, and its due-time alert arrives silently.",
            style = Paa.T13, modifier = Modifier.padding(top = 8.dp))
        if (start < end && end < 22) Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Tasks after ${hourLabel(end)} won't ring at their time.", style = Paa.T15.copy(color = Paa.Accent))
            SecondaryButton("Ring from 7 am to 11 pm", { save(7, 23) })
        }

        SectionLabel("Can PA ring on time?")
        val checks = listOf(
            Triple("Exact alarms", "Rings on the minute, not a few minutes late", exact) to {
                if (Build.VERSION.SDK_INT >= 31) ctx.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg)) },
            Triple("Full-screen alarms", "Shows over the lock screen like an alarm clock", fullScreen) to {
                if (Build.VERSION.SDK_INT >= 34) ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg)) },
            Triple("Notifications", "Heads-ups and alarms need them", notifs) to {
                ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)) },
        )
        checks.forEachIndexed { i, (c, fix) ->
            PaaRow(onClick = if (c.third) null else fix) {
                Column(Modifier.weight(1f)) { Text(c.first, style = Paa.T15); Text(c.second, style = Paa.T13) }
                if (c.third) Text("Allowed", style = Paa.T13) else Chip("Allow", fix)
            }
        }
        PaaRow(last = true) {
            Column(Modifier.weight(1f)) {
                Text("Alarm volume", style = Paa.T15)
                Text(if (volume == 0) "It's at zero: alarms will be silent" else "Uses your phone's alarm volume", style = Paa.T13.copy(color = if (volume == 0) Paa.Accent else Paa.Text2))
            }
        }

        Spacer(Modifier.height(16.dp))
        SecondaryButton("Test alarm", {
            com.paa.assistant.core.reminders.ReminderNotifier.showReminder(ctx, 999_001L, "Test alarm from PA",
                ReminderScheduler.KIND_DUE, System.currentTimeMillis())
        }, Modifier.fillMaxWidth().height(48.dp))
        Text(if (ReminderScheduler.isRingTime()) "Rings now; tap Done or Snooze on it to stop." else "It's outside ringing hours, so the test arrives silently.",
            style = Paa.T13, modifier = Modifier.padding(top = 6.dp))
        Text("By voice: \u201calarms off\u201d, \u201csab alarm band karo\u201d, \u201calarms on\u201d.", style = Paa.T13, modifier = Modifier.padding(top = 12.dp))
    }

    picking?.let { which ->
        AlertDialog(
            onDismissRequest = { picking = null }, containerColor = Paa.Raised,
            title = { Text(if (which == "start") "Ring from" else "Ring until", style = Paa.T21) },
            text = {
                val hours = if (which == "start") (0..23).toList() else (1..24).toList()
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    hours.chunked(4).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(vertical = 3.dp)) {
                            row.forEach { h ->
                                val sel = h == (if (which == "start") start else end)
                                Text(hourLabel(h), style = Paa.T15.copy(color = if (sel) Paa.OnAccent else Paa.Text),
                                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (sel) Paa.Text else Paa.Surface)
                                        .clickable {
                                            // any window, also across midnight (6 pm → 8 am); same start and end = all day
                                            if (which == "start") save(h, end) else save(start, h)
                                            picking = null
                                        }.padding(vertical = 10.dp),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            }
                        }
                    }
                }
            },
            confirmButton = {}, dismissButton = { TextButton(onClick = { picking = null }) { Text("Cancel", style = Paa.T15.copy(color = Paa.Text2)) } }
        )
    }
}

// ── Safety rules ──
@Composable
fun SafetyPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val s = remember { AgentSettings(ctx) }
    var paused by remember { mutableStateOf(s.paused) }
    var lockdown by remember { mutableStateOf(s.lockdown) }
    var cap by remember { mutableStateOf((s.orderCapPaise / 100).toString()) }
    var saved by remember { mutableStateOf(true) }
    val parsed = PaymentHandoff.parseCapRupees(cap)
    Screen("Safety rules", "What PA may do on its own. SOS always works.", onBack) {
        Toggle("Pause PA", "PA does nothing for you: no messages, calls or opening apps.", paused) { s.paused = it; paused = it }
        Toggle("Lockdown", "Only alarms, reminders and SOS. Screen reading and “Oyee PA” turn off and come back after. Also a Quick Settings tile.", lockdown, last = true) {
            Lockdown.set(ctx, it); lockdown = it
        }
        SectionLabel("Order limit")
        Text("Orders above this show a warning and need a second Confirm before the fingerprint. ₹100 to ₹1,00,000.", style = Paa.T13)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            OutlinedTextField(cap, { cap = it; saved = false }, singleLine = true, prefix = { Text("₹", style = Paa.T15) },
                isError = cap.isNotBlank() && parsed == null, colors = fields(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
            SecondaryButton(if (saved) "Saved" else "Save", {
                parsed?.let { s.orderCapPaise = it; cap = (it / 100).toString(); saved = true }
            })
        }
    }
}

// ── Screen reading ──
@Composable
fun ScreenPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    val on = remember(tick) { A11yToggle.isEnabled(ctx) }
    val oneTap = remember(tick) { A11yToggle.canToggle(ctx) }
    var guide by remember { mutableStateOf(false) }
    var remind by remember { mutableStateOf(!DevOptionsReminder.muted(ctx)) }
    val open = { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    Screen("Screen reading", "Turn it off while you use banking or UPI apps. Banks don't allow assistants to read their screens, and PA respects that.", onBack) {
        Toggle("Screen reading", if (oneTap) "Also a Quick Settings tile, or say “banking mode”" else "Opens Accessibility settings", on) { want ->
            if (A11yToggle.setEnabled(ctx, want)) tick++ else open()
        }
        Toggle("Warn me when Developer options are on", "Many bank apps refuse to open then", remind) { remind = it; DevOptionsReminder.setMuted(ctx, !it) }
        Link("How to keep banking separate") { guide = true }
        Link("Open Accessibility settings", last = true) { open() }
    }
    if (guide) Dialog("Banking and PA", { guide = false }, null, dismiss = "OK") {
        Text("Best: keep banking and UPI apps in a second user profile (Settings › Users › Add user) where PA isn't installed, and switch to it to bank. Accessibility is per profile, so PA never touches it.", style = Paa.T15)
        Text("Or: before banking, tap the “PAA screen reading” tile or say “banking mode”; afterwards “screen reading on”. PA never watches which app is open and never hides itself.", style = Paa.T15)
        Text("UPI PINs are only ever typed by you.", style = Paa.T15)
    }
}

// ── Laptop link ──
@Composable
fun LaptopPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val s = remember { HubSettings(ctx) }
    val scope = rememberCoroutineScope()
    var paired by remember { mutableStateOf(s.pairing) }
    var use by remember { mutableStateOf(s.enabled) }
    var line by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var ok by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(paired) { paired?.let { p -> HubClient(p).health().onSuccess { ok = true }.onFailure { ok = false } } }
    Screen("Laptop link", "Your laptop does PA's thinking. Messages and calls stay between your phone and laptop.", onBack) {
        val p = paired
        Column(
            Modifier.padding(top = 12.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Paa.Surface).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(when { p == null -> Paa.Text3; ok == true -> Paa.Text; ok == false -> Paa.Accent; else -> Paa.Text3 }))
                Text(when { p == null -> "Not connected"; ok == true -> "Connected"; ok == false -> "Can't reach the laptop"; else -> "Checking…" }, style = Paa.T21)
            }
            Text(p?.let { "${it.host}:${it.port}" } ?: "Run hub\\start_laptop.ps1 on your laptop (Tailscale on) and paste the pairing line it prints.", style = Paa.T13)
            if (p == null) {
                OutlinedTextField(line, { line = it }, label = { Text("Pairing line") }, maxLines = 3, colors = fields(), modifier = Modifier.fillMaxWidth())
                PrimaryButton("Connect", {
                    val np = HubPairing.parse(line)
                    if (np == null) status = "That doesn't look like the laptop's pairing line."
                    else scope.launch {
                        HubClient(np).pair(Build.MODEL).onSuccess { s.pairing = np; s.enabled = true; use = true; paired = np; status = "" }
                            .onFailure { status = "Couldn't reach the laptop: ${it.message ?: it.javaClass.simpleName}" }
                    }
                }, Modifier.fillMaxWidth())
            } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryButton("Test connection", {
                    scope.launch { HubClient(p).health().onSuccess { ok = true; status = it }.onFailure { ok = false; status = "Not reachable: ${it.message ?: it.javaClass.simpleName}" } }
                })
                QuietButton("Disconnect", { s.pairing = null; s.enabled = false; paired = null; ok = null; status = "Disconnected." })
            }
            if (status.isNotBlank()) Text(status, style = Paa.T13)
        }
        if (p != null) {
            SectionLabel("Use")
            Toggle("Use the laptop", "Off: the phone's own small AI is used instead", use, last = true) { use = it; s.enabled = it }
        }
    }
}

// ── Emergency SOS ──
@Composable
fun SosPage(onBack: () -> Unit, vm: SosViewModel = hiltViewModel()) {
    val ctx = LocalContext.current
    val s = remember { SosSettings(ctx) }
    var contacts by remember { mutableStateOf(s.contacts) }
    var editing by remember { mutableStateOf(false) }
    var confirmReal by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val ask = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.values.any { !it }) status = "Some permissions were refused. SOS needs SMS, location and phone to work fully."
    }
    Screen("Emergency SOS", "Say “SOS” or “bachao”. PA sends your live location, then calls. You get ${s.countdownSeconds} s to cancel.", onBack) {
        SectionLabel("Who PA alerts, in order")
        if (contacts.isEmpty()) Text("Nobody yet. Add the people to alert.", style = Paa.T15.copy(color = Paa.Text2))
        contacts.forEachIndexed { i, c ->
            PaaRow(last = i == contacts.lastIndex) {
                Text("${i + 1}", style = Paa.hero(21).copy(color = if (i == 0) Paa.Accent else Paa.Text3), modifier = Modifier.width(20.dp))
                Avatar(c.name.take(1))
                Column(Modifier.weight(1f)) {
                    Text(c.name, style = Paa.T15)
                    Text("SMS with location" + if (s.callNumber() == c.number) ", then a call" else "", style = Paa.T13)
                }
            }
        }
        QuietButton(if (contacts.isEmpty()) "Set up SOS" else "Change contacts and options", { editing = true })
        s.callTarget.takeIf { it.isNotBlank() && it != contacts.firstOrNull()?.number }?.let { Text("Calls $it", style = Paa.T13) }
        Spacer(Modifier.height(16.dp))
        SecondaryButton("Practice SOS", { vm.trigger(true) { status = it } }, Modifier.fillMaxWidth().height(48.dp))
        Text("Practice sends only to your own number.", style = Paa.T13, modifier = Modifier.padding(top = 6.dp))
        Spacer(Modifier.height(12.dp))
        Button(onClick = { confirmReal = true }, modifier = Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Paa.Danger, contentColor = androidx.compose.ui.graphics.Color.White)) {
            Text("Send SOS now", style = Paa.T17.copy(color = androidx.compose.ui.graphics.Color.White))
        }
        if (status.isNotBlank()) Text(status, style = Paa.T13, modifier = Modifier.padding(top = 8.dp))
        Text("Also set up your phone's own Emergency SOS (Settings › Safety & emergency) as a backup.", style = Paa.T13, modifier = Modifier.padding(top = 12.dp))
    }
    if (confirmReal) Dialog("Send SOS now?", { confirmReal = false }, "Send SOS" to { confirmReal = false; vm.trigger(false) { status = it } }) {
        Text("This alerts ${contacts.joinToString { it.name }.ifBlank { "nobody yet" }} with your location and starts a call.", style = Paa.T15)
    }
    if (editing) {
        var text by remember { mutableStateOf(s.contacts.joinToString("\n") { "${it.name}: ${it.number}" }) }
        var call by remember { mutableStateOf(s.callTarget) }
        var own by remember { mutableStateOf(s.ownNumber) }
        var siren by remember { mutableStateOf(s.siren) }
        Dialog("SOS setup", { editing = false }, "Save" to {
            s.contacts = text.lines().mapNotNull { l ->
                val name = l.substringBefore(":").trim(); val num = l.substringAfter(":", "").filter { it.isDigit() || it == '+' }
                if (name.isNotEmpty() && num.length >= 3) SosContact(name, num) else null
            }
            s.callTarget = call.trim(); s.ownNumber = own.trim(); s.siren = siren
            contacts = s.contacts; editing = false
            ask.launch(arrayOf(android.Manifest.permission.SEND_SMS, android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.CALL_PHONE))
        }) {
            OutlinedTextField(text, { text = it }, label = { Text("People to alert, one per line: Name: number") }, minLines = 3, colors = fields())
            OutlinedTextField(call, { call = it }, label = { Text("Call (112, or blank = first person)") }, singleLine = true, colors = fields())
            OutlinedTextField(own, { own = it }, label = { Text("Your own number (practice goes only here)") }, singleLine = true, colors = fields())
            Row(verticalAlignment = Alignment.CenterVertically) { Text("Loud siren", style = Paa.T15, modifier = Modifier.weight(1f)); PaaSwitch(siren) { siren = it } }
        }
    }
}

// ── What PA did + who it may message ──
private val MODE_LABEL = mapOf("AUTO" to "Sends on its own", "PREVIEW" to "Shows you first", "ALWAYS_ASK" to "Needs fingerprint")
private val MODES = listOf("AUTO", "PREVIEW", "ALWAYS_ASK")

@Composable
fun ActivityPage(onBack: () -> Unit, vm: ActivityViewModel = hiltViewModel()) {
    val ctx = LocalContext.current
    val entries by vm.recent.collectAsStateWithLifecycle(initialValue = emptyList())
    val rules by vm.contactRules.collectAsStateWithLifecycle(initialValue = emptyList())
    val trustAll by vm.trustAll.collectAsStateWithLifecycle()
    var newName by remember { mutableStateOf("") }
    val fmt = remember { SimpleDateFormat("d MMM, h:mm a", Locale.ENGLISH) }
    Screen("What PA did", "Every action PA took or refused, and who it may message on its own.", onBack) {
        SectionLabel("Messaging people")
        Toggle("Trust all my contacts", "No fingerprint for the first message to someone: you check the popup and tap Send", trustAll, last = rules.isEmpty()) { vm.setTrustAll(it) }
        rules.forEachIndexed { i, r ->
            PaaRow(onClick = { vm.setMode(r, MODES[(MODES.indexOf(r.outward) + 1) % MODES.size]) }, last = i == rules.lastIndex) {
                Avatar(r.contactKey.take(1))
                Column(Modifier.weight(1f)) {
                    Text(r.contactKey.replaceFirstChar { it.uppercase() }, style = Paa.T15)
                    if (r.autoReplyDuringCall) Text("Gets the on-call auto-reply", style = Paa.T13)
                }
                Text(MODE_LABEL[r.outward] ?: r.outward, style = Paa.T13.copy(color = Paa.Text))
            }
        }
        if (rules.isNotEmpty()) Text("Tap a person to change how PA messages them. The first message to anyone needs a fingerprint.", style = Paa.T13, modifier = Modifier.padding(top = 6.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            OutlinedTextField(newName, { newName = it }, singleLine = true, label = { Text("Add a person") }, colors = fields(), modifier = Modifier.weight(1f))
            SecondaryButton("Add", {
                if (newName.isNotBlank()) { vm.add(ContactResolver.find(ctx, newName).firstOrNull()?.name ?: newName); newName = "" }
            })
        }
        SectionLabel("Last actions")
        if (entries.isEmpty()) Text("Nothing yet.", style = Paa.T15.copy(color = Paa.Text2))
        entries.forEachIndexed { i, e ->
            PaaRow(last = i == entries.lastIndex) {
                Column(Modifier.weight(1f)) {
                    Text(fmt.format(Date(e.at)).replace("AM", "am").replace("PM", "pm") + if (e.ok) "" else " · refused", style = Paa.T13.copy(color = if (e.ok) Paa.Text2 else Paa.Accent))
                    Text(e.summary, style = Paa.T15)
                    if (!e.ok) Text(e.resultMessage, style = Paa.T13)
                }
            }
        }
    }
}

// ── What PA knows about you ──
@Composable
fun LearnedPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var facts by remember { mutableStateOf<List<MeProfile.Fact>>(emptyList()) }
    var screenOn by remember { mutableStateOf(ScreenNotes.enabled(ctx)) }
    var tab by remember { mutableStateOf(0) }
    var why by remember { mutableStateOf<Int?>(null) }
    var showPrivate by remember { mutableStateOf(false) }
    var wipe by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { facts = MeProfile.all(ctx) }
    fun set(f: MeProfile.Fact, st: String) = scope.launch { MeProfile.setStatus(ctx, f.id, st); facts = MeProfile.all(ctx) }

    val toCheck = facts.filter { it.status != MeProfile.CONFIRMED && it.status != MeProfile.REJECTED }
    val confirmed = facts.filter { it.status == MeProfile.CONFIRMED }
    val hidden = facts.filter { it.status == MeProfile.REJECTED }
    val shown = listOf(toCheck, confirmed, hidden)[tab]

    Screen("What PA knows", "Learned from your chats and screen on this phone and laptop. Never sent anywhere else.", onBack) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            listOf("To check · ${toCheck.size}", "Confirmed · ${confirmed.size}", "Hidden · ${hidden.size}").forEachIndexed { i, l ->
                val on = tab == i
                Text(l, style = Paa.T15.copy(color = if (on) Paa.OnAccent else Paa.Text2),
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(if (on) Paa.Text else Paa.Bg)
                        .border(1.dp, if (on) Paa.Text else Paa.ChipLine, RoundedCornerShape(10.dp)).clickable { tab = i }
                        .padding(horizontal = 12.dp, vertical = 8.dp))
            }
        }
        if (shown.isEmpty()) Text(if (facts.isEmpty()) "Nothing learned yet." else "Nothing here.", style = Paa.T15.copy(color = Paa.Text2), modifier = Modifier.padding(vertical = 16.dp))
        val (priv, open) = shown.partition { it.sensitive && it.status != MeProfile.CONFIRMED }
        open.sortedByDescending { it.confidence }.forEach { f ->
            Column(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${f.section} · seen ${if (f.evidence <= 1) "once" else if (f.evidence == 2) "twice" else "${f.evidence} times"}", style = Paa.T13)
                Text("${f.field}: ${f.value}", style = Paa.T17.copy(fontWeight = FontWeight.Normal))
                if (why == f.id) Text("Why: learned from ${f.source}, confidence ${(f.confidence * 100).toInt()}%.", style = Paa.T13,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Paa.Surface).padding(horizontal = 10.dp, vertical = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (f.status != MeProfile.CONFIRMED) Chip("Right", { set(f, MeProfile.CONFIRMED) })
                    if (f.status != MeProfile.REJECTED) Chip("Wrong", { set(f, MeProfile.REJECTED) })
                    QuietButton("Why?", { why = if (why == f.id) null else f.id })
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Paa.Line))
        }
        if (priv.isNotEmpty()) Column(Modifier.padding(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Private · only you see this", style = Paa.T13)
            if (!showPrivate) {
                Text("${priv.size} sensitive ${if (priv.size == 1) "fact" else "facts"}, hidden until you open ${if (priv.size == 1) "it" else "them"}", style = Paa.T15.copy(color = Paa.Text2))
                Chip("Show", { showPrivate = true })
            } else priv.forEach { f ->
                Text("${f.field}: ${f.value}", style = Paa.T15)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Chip("Right", { set(f, MeProfile.CONFIRMED) }); Chip("Wrong", { set(f, MeProfile.REJECTED) }) }
            }
        }
        SectionLabel("Learning")
        Toggle("Learn from what's on my screen", "Never read: gallery, Signal, Snapchat, notes apps, Tor browser, password fields", screenOn) { screenOn = it; ScreenNotes.setEnabled(ctx, it) }
        Link("Learn now", note ?: "Runs on your laptop; check back in a few minutes") {
            androidx.work.WorkManager.getInstance(ctx).enqueue(androidx.work.OneTimeWorkRequestBuilder<com.paa.assistant.workers.MeProfileWorker>().build())
            note = "Learning on your laptop now. Check back in a few minutes."
        }
        Link(if (wipe) "Tap again to delete everything learned" else "Forget everything learned", last = true) {
            if (!wipe) wipe = true else scope.launch { MeProfile.clear(ctx); ScreenNotes.clear(ctx); wipe = false; facts = MeProfile.all(ctx) }
        }
    }
}
