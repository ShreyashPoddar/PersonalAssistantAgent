package com.paa.assistant.ui.overlay

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.paa.assistant.core.ai.LocalLlm
import com.paa.assistant.core.hub.HubClient
import com.paa.assistant.core.hub.HubSettings
import com.paa.assistant.core.profile.UserProfile
import com.paa.assistant.core.reminders.TaskAlarm
import com.paa.assistant.core.router.LocalTaskParser
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.data.repository.TaskRepository
import com.paa.assistant.ui.app.Chip
import com.paa.assistant.ui.app.PrimaryButton
import com.paa.assistant.ui.app.QuietButton
import com.paa.assistant.ui.theme.PAATheme
import com.paa.assistant.ui.theme.Paa
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/** Found on screen and already scheduled; [alarm] can still be flipped, Undo removes it. */
data class ScreenTask(val id: Long, val title: String, val due: Long?, val urgency: String, val alarm: Boolean, val why: String?)

sealed interface ScreenState {
    data object Reading : ScreenState
    data class Added(val tasks: List<ScreenTask>) : ScreenState
    data class Nothing(val reason: String) : ScreenState
}

@HiltViewModel
class ScreenTaskViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val repository: TaskRepository,
    private val localLlm: LocalLlm,
    private val parser: LocalTaskParser,
) : ViewModel() {
    val state = MutableStateFlow<ScreenState>(ScreenState.Reading)
    private var started = false

    fun start(text: String, app: String) {
        if (started) return
        started = true
        viewModelScope.launch {
            val found = fromLaptop(text, app) ?: fromPhone(text, app)
            if (found == null) { state.value = ScreenState.Nothing("Couldn't reach the laptop or the phone's AI. Try again in a moment."); return@launch }
            val (tasks, reason) = found
            if (tasks.isEmpty()) { state.value = ScreenState.Nothing(reason ?: "Nothing to do on this screen."); return@launch }
            val saved = tasks.map { t ->
                val id = repository.createTask(TaskEntity(
                    title = t.title, dueTimestamp = t.due,
                    priority = when (t.urgency) { "high" -> 3; "low" -> 1; else -> 2 },
                    reminderMinutesBefore = when (t.urgency) { "high" -> 30; "normal" -> 10; else -> 0 },
                    sourceApp = "screen", aiReason = t.why, description = "From your $app screen"
                ))
                TaskAlarm.setNoAlarm(ctx, id, !t.alarm)
                t.copy(id = id)
            }
            state.value = ScreenState.Added(saved)
        }
    }

    /** Laptop first (owner's rule); null = not paired / not reachable. */
    private suspend fun fromLaptop(text: String, app: String): Pair<List<ScreenTask>, String?>? {
        val s = HubSettings(ctx)
        val hub = s.pairing?.takeIf { s.enabled }?.let { HubClient(it) } ?: return null
        val now = SimpleDateFormat("EEE d MMM yyyy, h:mm a", Locale.ENGLISH).format(Date())
        val owner = UserProfile.names.firstOrNull()?.replaceFirstChar { it.uppercase() } ?: ""
        val o = hub.screenTask(text, app, now, owner).getOrNull() ?: return null
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.ENGLISH)
        val arr = o.optJSONArray("tasks") ?: org.json.JSONArray()
        val list = (0 until arr.length()).map { i ->
            val t = arr.getJSONObject(i)
            ScreenTask(0, t.getString("title"), t.optString("due").takeIf { it.isNotBlank() && it != "null" }?.let { runCatching { iso.parse(it)?.time }.getOrNull() },
                t.optString("urgency", "normal"), t.optBoolean("alarm"), t.optString("why").ifBlank { null })
        }
        return list to o.optString("none_reason").takeIf { it.isNotBlank() && it != "null" }
    }

    /** Laptop away: the phone's own model, then the phone's date parser. */
    private suspend fun fromPhone(text: String, app: String): Pair<List<ScreenTask>, String?>? {
        val v = localLlm.extractTasks(text.take(1500), LocalLlm.ChatContext(outgoing = false, chatName = app, sender = null, isGroup = false)) ?: return null
        val list = v.tasks.map { t ->
            val due = t.whenPhrase?.let { parser.resolveWhen(it) }
            val urgency = when { t.priority >= 3 -> "high"; t.priority <= 1 && due == null -> "low"; else -> "normal" }
            ScreenTask(0, t.title, due, urgency, due != null && urgency != "low", t.reason)
        }
        return list to v.noTaskReason
    }

    fun setAlarm(t: ScreenTask, on: Boolean) {
        TaskAlarm.setNoAlarm(ctx, t.id, !on)
        (state.value as? ScreenState.Added)?.let { s -> state.value = s.copy(tasks = s.tasks.map { if (it.id == t.id) it.copy(alarm = on) else it }) }
    }

    fun undo(t: ScreenTask) = viewModelScope.launch {
        repository.deleteTask(t.id)
        (state.value as? ScreenState.Added)?.let { s ->
            val left = s.tasks.filter { it.id != t.id }
            state.value = if (left.isEmpty()) ScreenState.Nothing("Removed. Nothing was scheduled.") else s.copy(tasks = left)
        }
    }
}

/** Power-button hold with the phone unlocked: reads the screen, schedules the task, shows what it did. */
@AndroidEntryPoint
class ScreenTaskActivity : ComponentActivity() {
    private val vm: ScreenTaskViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
        val pkg = intent.getStringExtra(EXTRA_PKG)
        val app = pkg?.let { runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(it, 0)).toString() }.getOrNull() } ?: "this app"
        vm.start(text, app)
        setContent {
            PAATheme {
                ScreenTaskPlate(app, vm, onClose = { finish() }, onTalk = {
                    startActivity(Intent(this, VoiceOverlayActivity::class.java).putExtra("auto_listen", true)); finish()
                })
            }
        }
    }

    companion object {
        const val EXTRA_TEXT = "screen_text"
        const val EXTRA_PKG = "screen_pkg"
    }
}

private val whenFmt = SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH)

@Composable
private fun ScreenTaskPlate(app: String, vm: ScreenTaskViewModel, onClose: () -> Unit, onTalk: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val appear = remember { MutableTransitionState(false).apply { targetState = true } }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f))
            .clickable(remember { MutableInteractionSource() }, null) { onClose() },
        contentAlignment = Alignment.BottomCenter
    ) {
        androidx.compose.animation.AnimatedVisibility(
            visibleState = appear,
            enter = slideInVertically(spring(dampingRatio = 0.8f, stiffness = 700f)) { it / 3 } + fadeIn(tween(140)) +
                scaleIn(spring(dampingRatio = 0.8f, stiffness = 700f), initialScale = 0.96f)
        ) {
            Column(
                Modifier.navigationBarsPadding().padding(8.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Paa.Plate)
                    .clickable(remember { MutableInteractionSource() }, null) { }
                    .padding(start = 18.dp, end = 18.dp, top = 10.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(Modifier.align(Alignment.CenterHorizontally).width(36.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(Paa.SwitchOff))
                AnimatedContent(state, transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(100)) }, label = "screen") { s ->
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        when (s) {
                            ScreenState.Reading -> {
                                StatusRow("Reading your screen · in $app", busy = true)
                                Text("Looking for what you need to do here…", style = Paa.T21.copy(color = Paa.Text2, fontWeight = FontWeight.Medium))
                            }
                            is ScreenState.Added -> {
                                StatusRow(if (s.tasks.size == 1) "Added to Today" else "Added ${s.tasks.size} tasks to Today", busy = false)
                                s.tasks.forEach { t -> TaskLine(t, onAlarm = { vm.setAlarm(t, it) }, onUndo = { vm.undo(t) }) }
                                PrimaryButton("Done", onClose, Modifier.fillMaxWidth())
                            }
                            is ScreenState.Nothing -> {
                                StatusRow("No task found · in $app", busy = false)
                                Text(s.reason, style = Paa.T17.copy(fontWeight = FontWeight.Normal))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    PrimaryButton("Talk to PA instead", onTalk, Modifier.weight(1f))
                                    QuietButton("Close", onClose)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusRow(text: String, busy: Boolean) {
    val pulse by rememberInfiniteTransition(label = "dot").animateFloat(0.35f, 1f, infiniteRepeatable(tween(520), RepeatMode.Reverse), label = "a")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(10.dp).alpha(if (busy) pulse else 1f).clip(CircleShape).background(if (busy) Paa.Accent else Paa.Text))
        Text(text, style = Paa.T15.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
private fun TaskLine(t: ScreenTask, onAlarm: (Boolean) -> Unit, onUndo: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Paa.Raised).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(t.title, style = Paa.T21)
        Text(
            listOfNotNull(
                t.due?.let { whenFmt.format(Date(it)).replace("AM", "am").replace("PM", "pm") } ?: "No date",
                when (t.urgency) { "high" -> "Urgent"; "low" -> "Low priority"; else -> null },
                if (t.due == null) null else if (t.alarm) "Alarm on" else "Notification only"
            ).joinToString(" · "),
            style = Paa.T15.copy(color = if (t.urgency == "high") Paa.Accent else Paa.Text2)
        )
        t.why?.let { Text(it, style = Paa.T13) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 2.dp)) {
            if (t.due != null) Chip(if (t.alarm) "No alarm" else "Use an alarm", { onAlarm(!t.alarm) })
            Chip("Undo", onUndo)
        }
    }
}
