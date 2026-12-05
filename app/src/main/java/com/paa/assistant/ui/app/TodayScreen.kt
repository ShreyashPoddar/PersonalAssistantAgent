package com.paa.assistant.ui.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.paa.assistant.core.agent.PaLive
import com.paa.assistant.data.db.AuditDao
import com.paa.assistant.data.models.AuditEntryEntity
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.data.repository.TaskRepository
import com.paa.assistant.ui.theme.Paa
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
class TodayViewModel @Inject constructor(
    private val repository: TaskRepository,
    audit: AuditDao,
) : ViewModel() {
    val tasks = repository.observePendingTasks()
    val actions = audit.recent(40)

    fun done(id: Long) = viewModelScope.launch { repository.completeTask(id) }
    fun delete(id: Long) = viewModelScope.launch { repository.deleteTask(id) }
    fun save(t: TaskEntity) = viewModelScope.launch { if (t.id == 0L) repository.createTask(t) else repository.updateTask(t) }

    /** Later = one hour after now (or after its time, if that's later). */
    fun later(t: TaskEntity) = viewModelScope.launch {
        val base = maxOf(System.currentTimeMillis(), t.dueTimestamp ?: 0L)
        repository.updateTask(t.copy(dueTimestamp = base + 60 * 60_000L, updatedAt = System.currentTimeMillis()))
    }
}

private val hm = SimpleDateFormat("h:mm", Locale.ENGLISH)
private val hma = SimpleDateFormat("h:mm a", Locale.ENGLISH)
private val dayLine = SimpleDateFormat("EEEE d MMMM", Locale.ENGLISH)
private val dayShort = SimpleDateFormat("EEE d MMM", Locale.ENGLISH)

private fun startOfDay(now: Long, plusDays: Int = 0): Long = Calendar.getInstance().apply {
    timeInMillis = now; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    add(Calendar.DAY_OF_YEAR, plusDays)
}.timeInMillis

private fun partOfDay(now: Long): String = when (Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.HOUR_OF_DAY)) {
    in 4..11 -> "Morning"; in 12..16 -> "Afternoon"; in 17..21 -> "Evening"; else -> "Night"
}

private fun inMinutes(ms: Long): String {
    val m = (ms / 60_000).coerceAtLeast(0)
    return when { m < 1 -> "now"; m < 60 -> "in $m min"; m < 24 * 60 -> "in ${m / 60} h" + (if (m % 60 >= 10) " ${m % 60} min" else ""); else -> "in ${m / (24 * 60)} days" }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun TodayScreen(onTalk: () -> Unit, onType: () -> Unit, onOpenTask: (TaskEntity) -> Unit, vm: TodayViewModel = hiltViewModel()) {
    val tasks by vm.tasks.collectAsStateWithLifecycle(initialValue = emptyList())
    val actions by vm.actions.collectAsStateWithLifecycle(initialValue = emptyList())
    val live by PaLive.job.collectAsStateWithLifecycle()
    var lastLive by remember { mutableStateOf<PaLive.Job?>(null) }
    if (live != null) lastLive = live
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(30_000); now = System.currentTimeMillis() } }

    val today0 = startOfDay(now); val tomorrow0 = startOfDay(now, 1)
    val missed = tasks.filter { (it.dueTimestamp ?: Long.MAX_VALUE) < now }.sortedBy { it.dueTimestamp }
    val ahead = tasks.filter { it.dueTimestamp != null && it.dueTimestamp >= now && it.dueTimestamp < tomorrow0 }.sortedBy { it.dueTimestamp }
    val anyTime = tasks.filter { it.dueTimestamp == null }
    val later = tasks.filter { (it.dueTimestamp ?: 0) >= tomorrow0 }.sortedBy { it.dueTimestamp }
    val done = actions.filter { it.at in today0..now && it.ok }.sortedBy { it.at }
    var showAllPast by remember { mutableStateOf(false) }
    var newTask by remember { mutableStateOf<TaskEntity?>(null) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val todayIso = remember(today0) { com.paa.assistant.core.srm.Srm.isoOf(now) }
    val srmDay = remember(todayIso, now) { com.paa.assistant.core.srm.Srm.day(ctx, todayIso) }
    val classes = remember(todayIso, now) { com.paa.assistant.core.srm.Srm.classes(ctx, todayIso)
        .mapNotNull { c -> com.paa.assistant.core.srm.Srm.at(todayIso, c.start)?.let { s -> Triple(c, s, com.paa.assistant.core.srm.Srm.at(todayIso, c.end) ?: s) } } }
    val classesLeft = classes.filter { it.third > now }
    // tasks and classes still to come, in time order
    val upcoming: List<Pair<Long, Any>> = (ahead.map { it.dueTimestamp!! to (it as Any) } + classesLeft.map { it.second to (it as Any) }).sortedBy { it.first }
    val left = ahead.size + anyTime.size + missed.size

    Box(Modifier.fillMaxSize().background(Paa.Bg)) {
        LazyColumn(contentPadding = PaddingValues(bottom = 112.dp)) {
            item {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 12.dp), verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f)) {
                        Text(dayLine.format(Date(now)) + when {
                            srmDay == null -> ""
                            srmDay.noClasses && srmDay.why.startsWith("classes are over") -> " · Classes over for the semester"
                            srmDay.noClasses && srmDay.why.startsWith("classes haven't") -> " · Classes not started yet"
                            srmDay.noClasses -> " · No classes" + (srmDay.event.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
                            srmDay.dayOrder != null -> " · Day order ${srmDay.dayOrder}"
                            else -> ""
                        }, style = Paa.T13)
                        Text(buildAnnotatedString {
                            append(partOfDay(now))
                            withStyle(SpanStyle(color = Paa.Dim)) { append(if (left == 0) ", all clear" else ", $left left") }
                        }, style = Paa.hero(44))
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("PA is", style = Paa.T13)
                        Text(if (live != null) "working" else "free", style = Paa.T17.copy(color = if (live != null) Paa.Accent else Paa.Text))
                    }
                }
            }
            item(key = "live") {
                androidx.compose.animation.AnimatedVisibility(
                    visible = live != null,
                    enter = androidx.compose.animation.expandVertically(Motion.settle()) + androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(180)),
                    exit = androidx.compose.animation.shrinkVertically(Motion.settle()) + androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120))
                ) { lastLive?.let { LiveCard(it, now) } }
            }

            // the rail
            item { Spacer(Modifier.height(12.dp)) }
            val past = if (showAllPast || done.size <= 2) done else done.takeLast(2)
            if (done.size > 2 && !showAllPast) item {
                RailRow(time = "", dot = Dot.None) {
                    Text("Earlier: ${done.size - 2} more things PA did", style = Paa.T13.copy(color = Paa.Text3),
                        modifier = Modifier.clickable { showAllPast = true }.padding(vertical = 4.dp))
                }
            }
            past.forEach { a -> item(key = "a${a.id}") { RailRow(mod = Modifier.animateItem(), time = hm.format(Date(a.at)), dot = Dot.Past) { PastLine(a) } } }
            missed.forEach { t ->
                item(key = "m${t.id}") {
                    RailRow(mod = Modifier.animateItem(), time = hm.format(Date(t.dueTimestamp!!)), dot = Dot.Missed) {
                        TaskCard(t, sub = "Missed · " + whenText(t.dueTimestamp, now), needsYou = true,
                            onDone = { vm.done(t.id) }, onLater = { vm.later(t) }, onOpen = { onOpenTask(t) })
                    }
                }
            }
            item { NowLine(hma.format(Date(now)).lowercase()) }
            upcoming.forEach { (at, x) ->
                if (x is TaskEntity) item(key = "t${x.id}") {
                    RailRow(mod = Modifier.animateItem(), time = hm.format(Date(at)), dot = Dot.Future) {
                        TaskCard(x, sub = inMinutes(at - now), needsYou = false,
                            onDone = { vm.done(x.id) }, onLater = { vm.later(x) }, onOpen = { onOpenTask(x) })
                    }
                } else (x as? Triple<*, *, *>)?.let { tr ->
                    val c = tr.first as com.paa.assistant.core.srm.Srm.Class
                    val on = at <= now
                    item(key = "c${c.code}${c.start}") {
                        RailRow(mod = Modifier.animateItem(), time = hm.format(Date(at)), dot = Dot.Future, dimTime = true) {
                            Column {
                                Text(c.title + if (c.lab) " (lab)" else "", style = Paa.T15.copy(color = if (on) Paa.Accent else Paa.Text))
                                Text((if (on) "Now, until ${c.end}" else "${c.start}–${c.end}") +
                                    listOf(c.room, c.faculty).filter { it.isNotBlank() }.joinToString(" · ", prefix = " · "), style = Paa.T13)
                            }
                        }
                    }
                }
            }
            anyTime.forEach { t ->
                item(key = "y${t.id}") {
                    RailRow(mod = Modifier.animateItem(), time = "Any", dot = Dot.Future, dimTime = true) {
                        PaaCard(Modifier.clickable { onOpenTask(t) }, dashed = true) {
                            Text(t.title, style = Paa.T15.copy(fontSize = 17.sp))
                            sourceLine(t)?.let { Text(it, style = Paa.T13) }
                        }
                    }
                }
            }
            if (tasks.isEmpty() && done.isEmpty() && classesLeft.isEmpty()) item {
                RailRow("", Dot.None) { Text("Nothing planned. Tap the mic and tell PA what's coming up.", style = Paa.T15.copy(color = Paa.Text2)) }
            }
            item {
                RailRow("", Dot.None) { QuietButton("Add a task", { newTask = TaskEntity(title = "") }) }
            }
            if (later.isNotEmpty()) {
                item { Text("Coming days", style = Paa.T13, modifier = Modifier.padding(start = 20.dp, top = 24.dp, bottom = 4.dp)) }
                later.take(8).forEach { t ->
                    item(key = "l${t.id}") {
                        Column(Modifier.padding(horizontal = 20.dp)) {
                            PaaRow(onClick = { onOpenTask(t) }) {
                                Text(dayShort.format(Date(t.dueTimestamp!!)) + "\n" + hma.format(Date(t.dueTimestamp)).lowercase(),
                                    style = Paa.T13, modifier = Modifier.width(72.dp))
                                Text(t.title, style = Paa.T15, modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }

        // talk to PA
        val fabSrc = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
        val fabIn = remember { androidx.compose.animation.core.Animatable(0.6f) }
        LaunchedEffect(Unit) { fabIn.animateTo(1f, Motion.snappy()) }
        // "Message PA…" box + mic: either one opens the PA chat (the mic also starts listening)
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Paa.Bg).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
        Box(
            Modifier.weight(1f).height(56.dp).clip(RoundedCornerShape(28.dp)).background(Paa.Raised).clickable(onClick = onType)
                .padding(horizontal = 20.dp).semantics { contentDescription = "Message PA" },
            contentAlignment = Alignment.CenterStart
        ) { Text("Message PA…", style = Paa.T15.copy(color = Paa.Text3)) }
        Box(
            Modifier.graphicsLayer { scaleX = fabIn.value; scaleY = fabIn.value; alpha = ((fabIn.value - 0.6f) / 0.4f).coerceIn(0f, 1f) }
                .pressSqueeze(fabSrc, 0.92f).size(56.dp).clip(RoundedCornerShape(18.dp))
                .background(Paa.Accent).combinedClickable(interactionSource = fabSrc, indication = null, onClick = onTalk, onLongClick = { newTask = TaskEntity(title = "") })
                .semantics { contentDescription = "Talk to PA. Long-press to add a task" },
            contentAlignment = Alignment.Center
        ) { Icon(Icons.Outlined.Mic, null, tint = Paa.OnAccent, modifier = Modifier.size(26.dp)) }
        }
    }
    newTask?.let { t -> com.paa.assistant.ui.main.TaskEditDialog(task = t, onDismiss = { newTask = null }, onSave = { vm.save(it); newTask = null }) }
}

private fun whenText(t: Long, now: Long): String {
    val d = now - t
    return when { d < 60 * 60_000 -> "${d / 60_000} min ago"; d < 24 * 60 * 60_000 -> "${d / (60 * 60_000)} h ago"; else -> dayShort.format(Date(t)) }
}

private fun sourceLine(t: TaskEntity): String? = when {
    !t.aiReason.isNullOrBlank() -> t.aiReason
    t.sourceApp == "whatsapp" -> "From a WhatsApp chat"
    t.sourceApp == "calendar" -> "From your calendar"
    !t.description.isNullOrBlank() -> t.description
    else -> null
}

private enum class Dot { None, Past, Missed, Future }

/** One step on the rail: time on the left, line + dot, then content. */
@Composable
private fun RailRow(time: String, dot: Dot, dimTime: Boolean = false, mod: Modifier = Modifier, content: @Composable () -> Unit) {
    Row(mod.fillMaxWidth().height(IntrinsicSize.Min).padding(end = 20.dp)) {
        Text(time, style = Paa.T13.copy(color = if (dot == Dot.Future && !dimTime) Paa.Text else Paa.Text3),
            textAlign = TextAlign.End, modifier = Modifier.width(56.dp).padding(top = 2.dp))
        Box(Modifier.width(28.dp).fillMaxHeight()) {
            Canvas(Modifier.fillMaxSize()) {
                val x = size.width / 2
                drawLine(Paa.Line, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
                val c = Offset(x, 10.dp.toPx()); val r = 4.dp.toPx()
                when (dot) {
                    Dot.Past -> { drawCircle(Paa.Bg, r, c); drawCircle(Paa.Dim, r, c, style = Stroke(1.5.dp.toPx())) }
                    Dot.Missed -> drawCircle(Paa.Warn, r, c)
                    Dot.Future -> { drawCircle(Paa.Bg, r, c); drawCircle(Paa.Text2, r, c, style = Stroke(1.5.dp.toPx())) }
                    Dot.None -> {}
                }
            }
        }
        Box(Modifier.weight(1f).padding(bottom = 14.dp)) { content() }
    }
}

@Composable
private fun PastLine(a: AuditEntryEntity) {
    Text(a.summary.ifBlank { a.resultMessage }, style = Paa.T15.copy(color = Paa.Text2), maxLines = 2)
}

@Composable
private fun NowLine(label: String) {
    Row(Modifier.fillMaxWidth().padding(bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = Paa.T13.copy(color = Paa.Accent, fontWeight = FontWeight.SemiBold), textAlign = TextAlign.End, modifier = Modifier.width(56.dp))
        Box(Modifier.width(28.dp), contentAlignment = Alignment.Center) { Box(Modifier.size(12.dp).clip(CircleShape).background(Paa.Accent)) }
        Box(Modifier.weight(1f).height(2.dp).background(Paa.Accent))
    }
}

@Composable
private fun TaskCard(t: TaskEntity, sub: String, needsYou: Boolean, onDone: () -> Unit, onLater: () -> Unit, onOpen: () -> Unit) {
    PaaCard(Modifier.clickable(onClick = onOpen).let { if (needsYou) it.border(1.dp, Paa.Warn.copy(alpha = 0.5f), RoundedCornerShape(14.dp)) else it }) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(t.title, style = Paa.T17, modifier = Modifier.weight(1f))
            Text(sub, style = Paa.T13.copy(color = if (needsYou) Paa.Warn else Paa.Text2))
        }
        sourceLine(t)?.let { Text(it, style = Paa.T13, maxLines = 2) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 2.dp)) {
            Chip("Done", onDone); Chip("Later", onLater)
        }
    }
}

@Composable
private fun LiveCard(job: PaLive.Job, now: Long) {
    val secs = ((now - job.startedAt) / 1000).coerceAtLeast(0)
    Column(
        Modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Paa.Surface)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(Modifier.fillMaxWidth().height(2.dp).background(Paa.Accent))
        Row {
            Text(job.label, style = Paa.T13.copy(color = Paa.Accent, fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
            Text("%d:%02d".format(secs / 60, secs % 60), style = Paa.T13)
        }
        Text(job.title, style = Paa.T21, maxLines = 2)
        job.lastLine?.let { Text(it, style = Paa.T15, maxLines = 2) }
        VoiceLine(Modifier.fillMaxWidth().height(22.dp))
    }
}

/** Static voice line; the live version will follow the call's audio level. */
@Composable
fun VoiceLine(modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width; val mid = size.height / 2; val u = size.height / 2.2f
        val pts = listOf(0f to 0f, 0.29f to 0f, 0.30f to -0.5f, 0.31f to 0.6f, 0.32f to -0.9f, 0.33f to 1f, 0.34f to -0.5f, 0.35f to 0.3f, 0.36f to -0.2f, 0.38f to 0.1f, 0.39f to -0.4f, 0.40f to 0.5f, 0.41f to -0.2f, 0.42f to 0f, 1f to 0f)
        val p = Path().apply { pts.forEachIndexed { i, (fx, fy) -> if (i == 0) moveTo(fx * w, mid + fy * u) else lineTo(fx * w, mid + fy * u) } }
        drawPath(p, Paa.Accent, style = Stroke(1.75.dp.toPx()))
    }
}
