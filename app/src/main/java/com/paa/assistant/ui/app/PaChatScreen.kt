package com.paa.assistant.ui.app

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.paa.assistant.core.brain.PaThread
import com.paa.assistant.data.db.ChatHistoryDao
import com.paa.assistant.ui.main.MainViewModel
import com.paa.assistant.ui.overlay.VoiceOverlayActivity
import com.paa.assistant.ui.theme.Paa
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/** The owner's chat with PA: every typed and spoken exchange, newest at the bottom, like any other chat. */
@HiltViewModel
class PaChatViewModel @Inject constructor(private val dao: ChatHistoryDao) : ViewModel() {
    data class Line(val id: Long, val mine: Boolean, val text: String, val at: Long)

    val lines = dao.watch(PaThread.KEY, 300)
        .map { rows -> rows.reversed().map { r -> Line(r.id, r.line.startsWith("You: "), r.line.substringAfter(": "), r.createdAt) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun add(mine: Boolean, text: String) = viewModelScope.launch { PaThread.add(dao, mine, text) }
}

private val hm = SimpleDateFormat("h:mm a", Locale.ENGLISH)
private val dayHm = SimpleDateFormat("d MMM, h:mm a", Locale.ENGLISH)

@Composable
fun PaChatScreen(startVoice: Boolean, onBack: () -> Unit, vm: PaChatViewModel = hiltViewModel(), brain: MainViewModel = hiltViewModel()) {
    val ctx = LocalContext.current
    val lines by vm.lines.collectAsStateWithLifecycle()
    var text by rememberSaveable { mutableStateOf("") }
    var waiting by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    val focus = remember { FocusRequester() }
    val talk = { ctx.startActivity(Intent(ctx, VoiceOverlayActivity::class.java)) }

    // the mic on the home screen opens this chat and starts listening; the text box opens it ready to type
    var started by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!started) { started = true; if (startVoice) talk() else runCatching { focus.requestFocus() } }
    }
    // PA's answers to what was typed here (progress notes ending in "…" are not kept)
    LaunchedEffect(Unit) {
        brain.aiResponse.collect { r ->
            if (r != null) {
                if (!r.trimEnd().endsWith("…")) { vm.add(false, r); waiting = false }
                brain.clearAiResponse()
            }
        }
    }
    LaunchedEffect(lines.size, waiting) { if (lines.isNotEmpty()) list.animateScrollToItem(lines.size - 1 + if (waiting) 1 else 0) }

    fun send() {
        val t = text.trim()
        if (t.isEmpty()) return
        text = ""
        vm.add(true, t)
        waiting = true
        brain.processCommand(t)
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", tint = Paa.Text) }
            Avatar("PA")
            Column(Modifier.weight(1f)) {
                Text("PA", style = Paa.T17)
                Text(if (waiting) "typing…" else "Your assistant · voice and text", style = Paa.T13)
            }
        }
        LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (lines.isEmpty()) item {
                Text("Ask PA anything, or tell it what to do: \"remind me to call mom at 7\", \"how much did I spend this week?\"",
                    style = Paa.T15.copy(color = Paa.Text2), modifier = Modifier.padding(vertical = 24.dp))
            }
            items(lines.size, key = { lines[it].id }) { i ->
                val l = lines[i]
                val gap = i == 0 || l.at - lines[i - 1].at > PaThread.WINDOW_MS
                if (gap) Text(dayHm.format(Date(l.at)), style = Paa.T13.copy(color = Paa.Text3),
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Box(Modifier.fillMaxWidth(), contentAlignment = if (l.mine) Alignment.CenterEnd else Alignment.CenterStart) {
                    Column(Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(14.dp))
                        .background(if (l.mine) Paa.Raised2 else Paa.Raised).padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Text(l.text, style = Paa.T15)
                        Text(hm.format(Date(l.at)).lowercase(), style = Paa.T13.copy(color = Paa.Text3), modifier = Modifier.align(Alignment.End))
                    }
                }
            }
            if (waiting) item { Text("PA is thinking…", style = Paa.T13, modifier = Modifier.padding(start = 4.dp, top = 4.dp)) }
        }
        PaInputBar(text = text, onText = { text = it }, onSend = ::send, onMic = talk, focus = focus)
    }
}

/** Text box + mic (send when there's text) — the same bar sits on the home screen, where tapping it opens this chat. */
@Composable
fun PaInputBar(text: String, onText: (String) -> Unit, onSend: () -> Unit, onMic: () -> Unit, focus: FocusRequester? = null,
               onBoxTap: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val box = Modifier.weight(1f).heightIn(min = 52.dp).clip(RoundedCornerShape(26.dp)).background(Paa.Raised)
        if (onBoxTap != null) {
            Box(box.clickable(onClick = onBoxTap).padding(horizontal = 18.dp).semantics { contentDescription = "Message PA" },
                contentAlignment = Alignment.CenterStart) { Text("Message PA…", style = Paa.T15.copy(color = Paa.Text3)) }
        } else {
            Box(box.padding(horizontal = 18.dp, vertical = 14.dp), contentAlignment = Alignment.CenterStart) {
                if (text.isEmpty()) Text("Message PA…", style = Paa.T15.copy(color = Paa.Text3))
                BasicTextField(text, onText, textStyle = Paa.T15, cursorBrush = SolidColor(Paa.Accent), maxLines = 5,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { onSend() }),
                    modifier = Modifier.fillMaxWidth().let { m -> focus?.let { m.focusRequester(it) } ?: m })
            }
        }
        val send = text.isNotBlank() && onBoxTap == null
        Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(Paa.Accent).clickable { if (send) onSend() else onMic() }
            .semantics { contentDescription = if (send) "Send" else "Talk to PA" }, contentAlignment = Alignment.Center) {
            Icon(if (send) Icons.AutoMirrored.Outlined.Send else Icons.Outlined.Mic, null, tint = Paa.OnAccent, modifier = Modifier.size(24.dp))
        }
    }
}
