package com.paa.assistant.ui.app

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.paa.assistant.core.hackathon.RegistrationProfile
import com.paa.assistant.core.profile.UserProfile
import com.paa.assistant.services.DetectionLog
import com.paa.assistant.services.FloatingPillService
import com.paa.assistant.services.GuestChat
import com.paa.assistant.services.WakeListenerService
import com.paa.assistant.ui.main.IndexedFilesDialog
import com.paa.assistant.ui.main.MainViewModel
import com.paa.assistant.ui.main.MemoryGraphDialog
import com.paa.assistant.ui.theme.Paa
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ── shared bits ───────────────────────────────────────────────────────────────

/**
 * Custom toggle: the thumb slides on a spring with a small overshoot, stretches while pressed
 * (like a finger squashing it), the track fills cream in ~150 ms, and it ticks.
 */
@Composable
fun PaaSwitch(on: Boolean, onChange: (Boolean) -> Unit) {
    val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val h = rememberHaptics()
    val pos by androidx.compose.animation.core.animateFloatAsState(if (on) 1f else 0f, Motion.snappy(), label = "thumb")
    val stretch by androidx.compose.animation.core.animateDpAsState(if (pressed) 6.dp else 0.dp, Motion.snappy(), label = "stretch")
    val track by androidx.compose.animation.animateColorAsState(if (on) Paa.Text else Paa.SwitchOff, androidx.compose.animation.core.tween(150), label = "track")
    val thumb by androidx.compose.animation.animateColorAsState(if (on) Paa.Bg else Paa.Text2, androidx.compose.animation.core.tween(150), label = "thumbC")
    androidx.compose.foundation.layout.Box(
        Modifier.size(width = 48.dp, height = 28.dp)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp)).background(track)
            .toggleable(value = on, interactionSource = src, indication = null, role = androidx.compose.ui.semantics.Role.Switch) { h.tick(false); onChange(it) }
    ) {
        val travel = 48.dp - 22.dp - 6.dp - stretch
        androidx.compose.foundation.layout.Box(
            Modifier.padding(3.dp)
                .offset(x = travel * pos)   // right edge stays put when stretching while on
                .size(width = 22.dp + stretch, height = 22.dp)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(11.dp)).background(thumb)
        )
    }
}

@Composable
private fun SwitchRow(title: String, sub: String? = null, on: Boolean, last: Boolean = false, onChange: (Boolean) -> Unit) {
    PaaRow(onClick = { onChange(!on) }, last = last) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Paa.T15)
            sub?.let { Text(it, style = Paa.T13) }
        }
        PaaSwitch(on, onChange)
    }
}

@Composable
private fun NavRow(title: String, sub: String? = null, value: String? = null, last: Boolean = false, onClick: () -> Unit) {
    PaaRow(onClick = onClick, last = last) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Paa.T15)
            sub?.let { Text(it, style = Paa.T13) }
        }
        value?.let { Text(it, style = Paa.T13) }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = Paa.Text3)
    }
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Paa.Text, unfocusedTextColor = Paa.Text, focusedBorderColor = Paa.Text, unfocusedBorderColor = Paa.ChipLine,
    focusedLabelColor = Paa.Text2, unfocusedLabelColor = Paa.Text3, cursorColor = Paa.Accent
)

@Composable
private fun PaaDialog(title: String, onDismiss: () -> Unit, confirm: Pair<String, () -> Unit>?, dismissLabel: String = "Cancel", body: @Composable () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Paa.Raised, titleContentColor = Paa.Text, textContentColor = Paa.Text,
        title = { Text(title, style = Paa.T21) },
        text = { Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) { body() } },
        confirmButton = { confirm?.let { (l, f) -> TextButton(onClick = f) { Text(l, style = Paa.T15.copy(color = Paa.Text)) } } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismissLabel, style = Paa.T15.copy(color = Paa.Text2)) } }
    )
}

@Composable
private fun Page(title: String, sub: String?, onBack: () -> Unit, body: @Composable () -> Unit) {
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

private fun granted(ctx: Context, p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

// ── Settings home ────────────────────────────────────────────────────────────

@Composable
fun SettingsScreen(nav: NavHostController, vm: MainViewModel = hiltViewModel()) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }

    var wake by remember { mutableStateOf(WakeListenerService.isEnabled(ctx)) }
    var pill by remember(tick) { mutableStateOf(FloatingPillService.isRunning) }
    var paTrigger by remember { mutableStateOf(GuestChat.trigger(ctx)) }
    var paaNum by remember { mutableStateOf(GuestChat.paaNumber(ctx)) }
    var ownerChat by remember { mutableStateOf(GuestChat.ownerChat(ctx)) }
    var gate by remember { mutableStateOf(vm.taskGateOn()) }
    var readScreen by remember { mutableStateOf(com.paa.assistant.services.ScreenText.enabled(ctx)) }
    val isAssistant = remember(tick) {
        Build.VERSION.SDK_INT >= 29 && ctx.getSystemService(android.app.role.RoleManager::class.java)?.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT) == true
    }
    var editMe by remember { mutableStateOf(false) }
    var editReg by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    val missing = remember(tick) { permissionStates(ctx).count { !it.ok } }

    Page("Settings", null, onBack = { nav.popBackStack() }) {
        SectionLabel("Talking to PA")
        val live = remember(tick) { WakeListenerService.listening }
        SwitchRow("Wake word “Oyee PA”",
            if (!wake) "Listens on this phone only, offline. Uses some battery."
            else if (live) "Listening now · offline, on this phone only" else "Not listening right now · turn it off and on to restart",
            wake) { on ->
            wake = on
            WakeListenerService.setEnabled(ctx, on)
            if (on) WakeListenerService.startIfEnabled(ctx) else WakeListenerService.stop(ctx)
        }
        SwitchRow("Floating button", "Tap to talk to PA from any app", pill) { on ->
            if (!Settings.canDrawOverlays(ctx)) {
                ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")))
            } else {
                val i = Intent(ctx, FloatingPillService::class.java)
                if (on) ContextCompat.startForegroundService(ctx, i) else ctx.stopService(i)
                pill = on
            }
        }
        NavRow("Voice lock", "Only your voice can give PA orders", value = if (vm.voiceLockOn()) "On" else "Off") { nav.navigate("set/voice") }
        SwitchRow("Hold power to read the screen", "Unlocked: PA finds the task on screen and schedules it. Locked: PA listens.", readScreen) {
            readScreen = it; com.paa.assistant.services.ScreenText.setEnabled(ctx, it)
        }
        NavRow("Power button opens PA", if (isAssistant) "PA is your digital assistant" else "Make PA the digital assistant app, with “Use text from screen” on",
            value = if (isAssistant) null else "Set up", last = true) {
            ctx.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        SectionLabel("Replies")
        SwitchRow("Answer messages that start with “PA”", "On WhatsApp. PA never shares anything about you, only whether you're busy.", paTrigger) {
            paTrigger = it; GuestChat.set(ctx, trigger = it)
        }
        SwitchRow("PA's own number", "WhatsApp Business on this phone belongs to PA and it answers every chat there", paaNum, last = !paaNum) {
            paaNum = it; GuestChat.set(ctx, paaNumber = it)
        }
        if (paaNum) OutlinedTextField(
            ownerChat, { ownerChat = it; GuestChat.set(ctx, ownerChat = it) }, singleLine = true, colors = fieldColors(),
            label = { Text("Your chat's name in PA's WhatsApp (full access)") }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
        )

        SectionLabel("About you")
        NavRow("About me", "Names, batch, groups, alarm hours, on-call auto-reply") { editMe = true }
        NavRow("Registration details", "Filled into hackathon forms you open yourself", last = true) { editReg = true }

        SectionLabel("Chats and tasks")
        SwitchRow("Skip the AI for messages with no task", "Saves battery: a lone “ok”, OTP or ad won't wake the AI", gate) { gate = it; vm.setTaskGate(it) }
        NavRow("Recent chat checks", "Why each message did or didn't become a task") { nav.navigate("set/checks") }
        NavRow("Screen reading", "What PA may read on screen") { nav.navigate("set/screen") }
        NavRow("Remove tasks PA found in chats", "Tasks you added yourself stay", last = true) { confirmClear = true }

        SectionLabel("College")
        NavRow("SRM Academia", "Timetable, attendance, marks, exam dates", last = true) { nav.navigate("set/college") }

        SectionLabel("Phone")
        NavRow("Alarms", "Ringing hours, alarm sound, all alarms off") { nav.navigate("set/alarms") }
        NavRow("Safety rules", "What PA may do without asking") { nav.navigate("set/safety") }
        NavRow("Permissions", if (missing == 0) "All set" else "$missing not allowed yet", value = if (missing == 0) null else "Fix") { nav.navigate("set/perms") }
        NavRow("AI on this phone", "The small model used when the laptop is off") { nav.navigate("set/ai") }
        NavRow("Diagnostics", "Test tools, sample data, memory and files", last = true) { nav.navigate("set/diag") }
    }

    if (editMe) AboutMeDialog { editMe = false }
    if (editReg) RegistrationDialog { editReg = false }
    if (confirmClear) PaaDialog("Remove chat tasks?", { confirmClear = false }, "Remove" to { vm.clearChatTasks(); confirmClear = false }) {
        Text("Deletes every pending task PA created from WhatsApp or Telegram messages. Tasks you added yourself stay.", style = Paa.T15)
    }
}

@Composable
private fun AboutMeDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val up = UserProfile
    var names by remember { mutableStateOf(up.names.joinToString(", ")) }
    var year by remember { mutableStateOf(up.GRADUATION_YEAR.toString()) }
    var groups by remember { mutableStateOf(up.hackathonGroups.joinToString(", ")) }
    var start by remember { mutableStateOf(up.ALARM_START_HOUR.toString()) }
    var end by remember { mutableStateOf(up.ALARM_END_HOUR.toString()) }
    var autoReply by remember { mutableStateOf(up.autoReplyContacts.joinToString(", ")) }
    PaaDialog("About me", onClose, "Save" to {
        up.save(ctx, names, year.toIntOrNull() ?: up.GRADUATION_YEAR, groups,
            start.toIntOrNull() ?: up.ALARM_START_HOUR, end.toIntOrNull() ?: up.ALARM_END_HOUR,
            up.GROUP_REQUEST_DEFAULT_MINUTES, autoReply)
        val rules = com.paa.assistant.data.db.AppDatabase.getInstance(ctx).contactRuleDao()
        CoroutineScope(Dispatchers.IO).launch { com.paa.assistant.core.agent.AutoReplyRules.sync(rules, up.autoReplyContacts) }
        onClose()
    }) {
        val c = fieldColors()
        OutlinedTextField(names, { names = it }, label = { Text("Names people call me (comma-separated)") }, colors = c)
        OutlinedTextField(year, { year = it }, label = { Text("Graduation year") }, singleLine = true, colors = c)
        OutlinedTextField(groups, { groups = it }, label = { Text("Groups where hackathon talk is for me") }, colors = c)
        OutlinedTextField(start, { start = it }, label = { Text("Alarms may ring from (hour, 0–23)") }, singleLine = true, colors = c)
        OutlinedTextField(end, { end = it }, label = { Text("…until (hour, 1–24)") }, singleLine = true, colors = c)
        OutlinedTextField(autoReply, { autoReply = it }, label = { Text("Auto-reply “on a call” to (chat names; empty = off)") }, colors = c)
    }
}

@Composable
private fun RegistrationDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val values = remember { mutableStateMapOf<String, String>().apply { putAll(RegistrationProfile.load(ctx)) } }
    PaaDialog("Registration details", onClose, "Save" to { RegistrationProfile.save(ctx, values.toMap()); onClose() }) {
        Text("Stored encrypted on this phone. PA fills these into forms you open and check yourself.", style = Paa.T13)
        RegistrationProfile.FIELDS.forEach { (key, label) ->
            OutlinedTextField(values[key] ?: "", { values[key] = it }, label = { Text(label) }, singleLine = true,
                colors = fieldColors(), modifier = Modifier.fillMaxWidth())
        }
    }
}

// ── sub-pages ────────────────────────────────────────────────────────────────

@Composable
fun VoiceLockPage(onBack: () -> Unit, vm: MainViewModel = hiltViewModel()) {
    var lockOn by remember { mutableStateOf(vm.voiceLockOn()) }
    val prompt by vm.enrolPrompt.collectAsStateWithLifecycle()
    LaunchedEffect(prompt) { if (prompt == null) lockOn = vm.voiceLockOn() }
    Page("Voice lock", "When it's on, “Oyee PA” only works for your voice. Only a voiceprint is kept, encrypted, never the recording.", onBack) {
        if (lockOn) SwitchRow("Voice lock", null, true) { vm.setVoiceLock(false); lockOn = false }
        Spacer(Modifier.height(12.dp))
        PrimaryButton(if (lockOn) "Teach PA your voice again" else "Teach PA your voice", { vm.startEnrolment() }, Modifier.fillMaxWidth())
        if (lockOn) {
            Spacer(Modifier.height(8.dp))
            SecondaryButton("Test a voice", { vm.startVoiceTest() }, Modifier.fillMaxWidth())
            Text("Try it yourself, then let someone else try.", style = Paa.T13, modifier = Modifier.padding(top = 6.dp))
        }
    }
    prompt?.let { pr ->
        AlertDialog(
            onDismissRequest = { vm.cancelEnrolment(); lockOn = vm.voiceLockOn() }, containerColor = Paa.Raised,
            title = { Text(pr.title, style = Paa.T21) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(pr.status, style = Paa.T15)
                    pr.sentence?.let { Text("“$it”", style = Paa.T21) }
                }
            },
            confirmButton = { pr.recordLabel?.let { TextButton(onClick = { vm.recordEnrolPhrase() }) { Text(it.removePrefix("🎙️ "), style = Paa.T15.copy(color = Paa.Accent)) } } },
            dismissButton = { TextButton(onClick = { vm.skipEnrolStep(); lockOn = vm.voiceLockOn() }) { Text(pr.skipLabel ?: "Close", style = Paa.T15.copy(color = Paa.Text2)) } }
        )
    }
}

@Composable
fun ChatChecksPage(onBack: () -> Unit) {
    val checks by DetectionLog.entries.collectAsStateWithLifecycle()
    val fmt = remember { SimpleDateFormat("h:mm a", Locale.ENGLISH) }
    Column(Modifier.fillMaxSize()) {
        BackRow(onBack)
        LazyColumn(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp)) {
            item {
                Text("Recent chat checks", style = Paa.H1)
                Text("Why each recent message did or didn't become a task.", style = Paa.T15.copy(color = Paa.Text2), modifier = Modifier.padding(top = 6.dp, bottom = 8.dp))
                if (checks.isEmpty()) Text("No chat messages checked since the app started.", style = Paa.T15.copy(color = Paa.Text2))
            }
            items(checks.take(100).size) { i ->
                val e = checks[i]
                PaaRow(last = i == minOf(checks.size, 100) - 1) {
                    Column(Modifier.weight(1f)) {
                        Text("${fmt.format(Date(e.time)).lowercase()} · ${e.source}", style = Paa.T13)
                        Text(e.snippet, style = Paa.T15, maxLines = 3)
                        Text(e.result, style = Paa.T13.copy(color = Paa.Text))
                    }
                }
            }
        }
    }
}

private data class PermState(val title: String, val why: String, val ok: Boolean, val key: String)

private fun permissionStates(ctx: Context): List<PermState> {
    val notifAccess = androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
    val access = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        ?.let { it.contains(ctx.packageName) && it.contains("ChatTaskAccessibilityService") } == true
    val exact = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true else true
    val audio = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
    return listOf(
        PermState("Notifications", "So PA can remind you and tell you what it did", androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled(), "notif"),
        PermState("Exact alarms", "Reminders ring on the minute", exact, "exact"),
        PermState("Notification access", "Read incoming messages to find tasks and reply", notifAccess, "listener"),
        PermState("Chat reading", "Accessibility: your sent messages and the open chat", access, "access"),
        PermState("Contacts", "Send WhatsApp messages you approve", granted(ctx, Manifest.permission.READ_CONTACTS), "contacts"),
        PermState("Music and audio", "Find tasks in call recordings", granted(ctx, audio), "audio"),
        PermState("Location", "Place-based reminders", granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION), "location"),
        PermState("Display over other apps", "The floating button and the listener", Settings.canDrawOverlays(ctx), "overlay"),
        PermState("Full-screen alerts", "Urgent messages and due alarms show over the lock screen",
            Build.VERSION.SDK_INT < 34 || ctx.getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent(), "fullscreen"),
    )
}

@Composable
fun PermissionsPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { tick++ }
    val states = remember(tick) { permissionStates(ctx) }
    fun fix(key: String) {
        val pkg = Uri.parse("package:${ctx.packageName}")
        when (key) {
            "notif" -> ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
            "exact" -> if (Build.VERSION.SDK_INT >= 31) ctx.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg))
            "listener" -> ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            "access" -> ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            "contacts" -> ask.launch(arrayOf(Manifest.permission.READ_CONTACTS))
            "audio" -> ask.launch(arrayOf(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE))
            "location" -> ask.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            "overlay" -> ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg))
            "fullscreen" -> if (Build.VERSION.SDK_INT >= 34) ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg))
        }
    }
    Page("Permissions", "What PA needs from Android, and why.", onBack) {
        states.forEachIndexed { i, s ->
            PaaRow(onClick = if (s.ok) null else ({ fix(s.key) }), last = i == states.lastIndex) {
                Column(Modifier.weight(1f)) {
                    Text(s.title, style = Paa.T15)
                    Text(s.why, style = Paa.T13)
                }
                if (s.ok) Text("Allowed", style = Paa.T13) else Chip("Allow", { fix(s.key) })
            }
        }
    }
}

@Composable
fun PhoneAiPage(onBack: () -> Unit, vm: MainViewModel = hiltViewModel()) {
    val installed by vm.localAiInstalled.collectAsStateWithLifecycle()
    val importing by vm.importingModel.collectAsStateWithLifecycle()
    val response by vm.aiResponse.collectAsStateWithLifecycle()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.importModel(it) } }
    Page("AI on this phone", "Used for chats when your laptop is off. Speech recognition is built in (English–India) and works offline.", onBack) {
        PaaCard(Modifier.padding(top = 8.dp)) {
            Text(if (installed) "Installed" else "Not installed", style = Paa.T17)
            Text(if (installed) "Chats are understood on this phone when the laptop is away."
                 else "Without it, incoming messages are skipped while the laptop is off. Pick gemma-3n-E2B-it-int4.task, or the Kaggle .tar.gz as it is.",
                style = Paa.T15.copy(color = Paa.Text2))
        }
        Spacer(Modifier.height(12.dp))
        if (!installed) PrimaryButton(if (importing) "Installing…" else "Install from a file", { if (!importing) pick.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth())
        else {
            SecondaryButton("Test it", { vm.testLocalAi() }, Modifier.fillMaxWidth())
            Text("Last run: ${vm.aiStats()} · ${vm.memoryMb()} MB used", style = Paa.T13, modifier = Modifier.padding(top = 10.dp))
            vm.aiBench()?.let { Text(it, style = Paa.T13) }
        }
        response?.let { Text(it, style = Paa.T15, modifier = Modifier.padding(top = 12.dp)) }
    }
}

@Composable
fun DiagnosticsPage(onBack: () -> Unit, vm: MainViewModel = hiltViewModel()) {
    val ctx = LocalContext.current
    val facts by vm.memoryFacts.collectAsStateWithLifecycle(initialValue = emptyList())
    val files by vm.indexedFiles.collectAsStateWithLifecycle(initialValue = emptyList())
    val response by vm.aiResponse.collectAsStateWithLifecycle()
    var showFacts by remember { mutableStateOf(false) }
    var showFiles by remember { mutableStateOf(false) }
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { runCatching { ctx.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }; vm.indexDirectory(it) }
    }
    Page("Diagnostics", "Tools for testing PA. Nothing here is needed day to day.", onBack) {
        NavRow("Test call audio", "Starts a probe; then make a call") { com.paa.assistant.services.CallAudioProbeService.start(ctx) }
        NavRow("Test the cloud AI connection") { vm.testGeminiConnection() }
        NavRow("Add sample tasks") { vm.addSampleTasks() }
        NavRow("Remembered facts", "${facts.size} facts you told PA to remember") { showFacts = true }
        NavRow("Indexed files", "${files.size} files PA can search") { showFiles = true }
        NavRow("Index a folder", "Pick a folder PA may search", last = true) { tree.launch(null) }
        response?.let { Text(it, style = Paa.T15, modifier = Modifier.padding(top = 12.dp)) }
    }
    if (showFacts) MemoryGraphDialog(onDismiss = { showFacts = false }, memoryFacts = facts,
        onAddFact = { t, c -> vm.addFact(t, c) }, onDeleteFact = { vm.deleteFact(it) }, onForgetAll = { vm.deleteAllFacts() })
    if (showFiles) IndexedFilesDialog(onDismiss = { showFiles = false }, indexedFiles = files, onIndexMore = { showFiles = false; tree.launch(null) })
}
