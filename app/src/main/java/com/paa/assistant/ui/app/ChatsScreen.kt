package com.paa.assistant.ui.app

import android.content.Context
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.paa.assistant.core.messaging.ChatMemory
import com.paa.assistant.core.messaging.WhatsAppSender
import com.paa.assistant.data.db.ChatHistoryDao
import com.paa.assistant.services.DetectionLog
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.paa.assistant.ui.theme.Paa
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/** One chat on the phone (from the encrypted chat_history table). */
data class ChatSummary(val key: String, val app: String, val name: String, val last: String, val at: Long, val group: Boolean, val paReply: String?, val paAt: Long?)

/** One line of what PA saw in a chat, already attributed. */
data class SeenLine(val who: Who, val name: String, val text: String, val at: Long)
enum class Who { THEM, YOU, PA }

@HiltViewModel
class ChatsViewModel @Inject constructor(private val history: ChatHistoryDao) : ViewModel() {
    val chats = MutableStateFlow<List<ChatSummary>>(emptyList())
    private var byChat: Map<String, List<SeenLine>> = emptyMap()

    fun refresh() = viewModelScope.launch {
        val from = System.currentTimeMillis() - 4 * 86_400_000L
        val rows = withContext(Dispatchers.IO) { runCatching { history.since(from, 4000) }.getOrDefault(emptyList()) }
        // one chat per app + cleaned name: "Rohan" and "Rohan (2 messages)" are the same chat
        val replies = DetectionLog.entries.value.filter { it.source.startsWith("→ ") && it.result.startsWith("📤") }
            .groupBy { norm(it.source.removePrefix("→ ")) }.mapValues { (_, v) -> v.maxBy { it.time } }
        val groups = rows.groupBy { r -> r.chatKey.substringBefore("|") + "|" + norm(r.chatKey.substringAfter("|")) }
        val lines = HashMap<String, List<SeenLine>>()
        chats.value = groups.map { (key, rs) ->
            val name = rs.maxBy { it.createdAt }.chatKey.substringAfter("|").let { WhatsAppSender.cleanTitle(it) }
            val group = rs.any { it.isGroup }
            val seen = attribute(rs.sortedBy { it.createdAt }, name, group)
            lines[key] = seen
            val last = seen.lastOrNull()
            // PA's replies from before they were saved in the history: from PA's reply log
            val logged = replies[norm(name)]
            val lastPa = seen.lastOrNull { it.who == Who.PA } ?: logged?.let { SeenLine(Who.PA, "PA", it.snippet.removePrefix("🤖").trim(), it.time) }
            ChatSummary(key, key.substringBefore("|").lowercase(), name, last?.let { (if (it.who == Who.THEM && !group) "" else it.name + ": ") + it.text } ?: "",
                last?.at ?: 0L, group, lastPa?.text, lastPa?.at)
        }.sortedByDescending { it.at }
        byChat = lines
    }

    fun thread(key: String): List<SeenLine> = byChat[key].orEmpty().takeLast(60)

    private fun memId(c: ChatSummary) = ChatMemory.id(if (c.group) "grp" else "g", WhatsAppSender.cleanTitle(c.name))
    suspend fun memory(ctx: Context, c: ChatSummary): String = ChatMemory.brief(ctx, memId(c), 0)
    fun forget(ctx: Context, c: ChatSummary) = ChatMemory.writeText(ctx, memId(c), null)

    companion object {
        fun norm(s: String) = WhatsAppSender.cleanTitle(s).lowercase().filter { it.isLetterOrDigit() }

        /**
         * "Name: text" lines → who said it. PA's replies go out from the owner's account, so "You: 🤖 …" is PA.
         * In a group, a line saved under the group's own name had no readable sender. The same message seen twice
         * (notification and screen) within 3 minutes is shown once.
         */
        fun attribute(rows: List<com.paa.assistant.data.models.ChatLineEntity>, chat: String, group: Boolean): List<SeenLine> {
            val out = ArrayList<SeenLine>()
            for (r in rows) {
                val l = r.line
                val rawWho = l.substringBefore(": ", "").trim()
                val text = (if (rawWho.isEmpty()) l else l.substringAfter(": ")).trim()
                if (text.isEmpty()) continue
                val pa = rawWho.equals("PA", true) || rawWho.equals("PAA", true) || text.startsWith("🤖")
                val who = when {
                    pa -> Who.PA
                    rawWho.equals("You", true) || rawWho.equals("Me", true) -> Who.YOU
                    else -> Who.THEM
                }
                val name = when (who) {
                    Who.PA -> "PA"; Who.YOU -> "You"
                    else -> when {
                        rawWho.isEmpty() -> if (group) "Someone" else chat
                        group && norm(rawWho) == norm(chat) -> "Someone"
                        else -> WhatsAppSender.cleanTitle(rawWho)
                    }
                }
                val clean = text.removePrefix("🤖").trim().removePrefix("PA:").trim()
                val dup = out.any { it.who == who && it.text == clean && kotlin.math.abs(it.at - r.createdAt) < 3 * 60_000L }
                if (!dup) out += SeenLine(who, name, clean, r.createdAt)
            }
            return out
        }
    }
}

private val hma = SimpleDateFormat("h:mm a", Locale.ENGLISH)
private val dm = SimpleDateFormat("d MMM", Locale.ENGLISH)
private fun shortTime(t: Long): String {
    val today = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0) }.timeInMillis
    return if (t >= today) hma.format(Date(t)).lowercase() else dm.format(Date(t))
}
private fun initials(name: String) = name.split(' ', '-', '_').filter { it.isNotBlank() }.take(2).joinToString("") { it.take(1) }.ifBlank { "?" }

@Composable
fun ChatsScreen(onOpen: (ChatSummary) -> Unit, onActivity: () -> Unit, vm: ChatsViewModel = hiltViewModel()) {
    val chats by vm.chats.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) { vm.refresh(); onPauseOrDispose { } }
    var filter by remember { mutableStateOf("All") }
    val shown = when (filter) {
        "PA replied" -> chats.filter { it.paReply != null }
        "Groups" -> chats.filter { it.group }
        "People" -> chats.filter { !it.group }
        else -> chats
    }
    val today0 = remember { Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0) }.timeInMillis }
    val answeredToday = chats.count { (it.paAt ?: 0) >= today0 }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp)) {
        item {
            Text(if (answeredToday == 0) "PA hasn't replied to anyone today" else "PA replied in $answeredToday ${if (answeredToday == 1) "chat" else "chats"} today", style = Paa.T13)
            Text("Chats", style = Paa.H1)
        }
        item {
            LazyRow(Modifier.padding(top = 12.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listOf("All", "PA replied", "People", "Groups")) { f ->
                    FilterChip(
                        selected = filter == f, onClick = { filter = f }, label = { Text(f, style = Paa.T15.copy(color = if (filter == f) Paa.OnAccent else Paa.Text2)) },
                        shape = RoundedCornerShape(10.dp),
                        colors = FilterChipDefaults.filterChipColors(containerColor = Paa.Bg, selectedContainerColor = Paa.Text),
                        border = FilterChipDefaults.filterChipBorder(enabled = true, selected = filter == f, borderColor = Paa.ChipLine, selectedBorderColor = Paa.Text)
                    )
                }
            }
        }
        if (shown.isEmpty()) item {
            Text(if (chats.isEmpty()) "No chats from the last 4 days yet. PA sees chats through notifications and chat reading."
                 else "Nothing here.", style = Paa.T15.copy(color = Paa.Text2), modifier = Modifier.padding(vertical = 16.dp))
        }
        val (handled, rest) = shown.partition { it.paReply != null }
        if (handled.isNotEmpty() && filter != "PA replied") item { SectionLabel("PA replied") }
        items(handled, key = { "h" + it.key }) { c -> Box(Modifier.animateItem()) { ChatRow(c, paLine = true) { onOpen(c) } } }
        if (rest.isNotEmpty()) item { SectionLabel(if (handled.isEmpty()) "Last 4 days" else "Other chats") }
        items(rest, key = { "r" + it.key }) { c -> Box(Modifier.animateItem()) { ChatRow(c, paLine = false) { onOpen(c) } } }
        item {
            QuietButton("Everything PA did, and who it may message", onActivity, Modifier.padding(top = 12.dp))
        }
    }
}

@Composable
private fun ChatRow(c: ChatSummary, paLine: Boolean, onClick: () -> Unit) {
    PaaRow(onClick = onClick) {
        Avatar(initials(c.name))
        Column(Modifier.weight(1f)) {
            Row {
                Text(c.name, style = Paa.T15.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(shortTime(if (paLine) maxOf(c.at, c.paAt ?: 0) else c.at), style = Paa.T13)
            }
            Text(if (paLine) "PA: ${c.paReply}" else c.last, style = Paa.T13, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (c.app != "whatsapp" && c.app.isNotBlank()) Text(c.app.replaceFirstChar { it.uppercase() }, style = Paa.T13.copy(color = Paa.Text3))
    }
}

@Composable
fun ChatDetailScreen(c: ChatSummary, onBack: () -> Unit, vm: ChatsViewModel = hiltViewModel()) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var lines by remember { mutableStateOf<List<SeenLine>>(emptyList()) }
    var memory by remember { mutableStateOf("") }
    LaunchedEffect(c.key) { if (vm.chats.value.isEmpty()) vm.refresh().join(); lines = vm.thread(c.key); memory = vm.memory(ctx, c) }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", tint = Paa.Text) }
            Avatar(initials(c.name))
            Column(Modifier.weight(1f)) {
                Text(c.name, style = Paa.T17, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text((if (c.group) "Group · " else "") + c.app.replaceFirstChar { it.uppercase() }, style = Paa.T13)
            }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
                PaaCard(Modifier.padding(bottom = 10.dp)) {
                    Row {
                        Text("What PA remembers (last 4 days)", style = Paa.T13, modifier = Modifier.weight(1f))
                        if (memory.isNotBlank()) Text("Forget", style = Paa.T13.copy(color = Paa.Text),
                            modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { vm.forget(ctx, c); memory = "" }.padding(horizontal = 4.dp))
                    }
                    Text(memory.ifBlank { "Nothing yet. PA writes a short note here after each conversation it has in this chat." },
                        style = Paa.T15.copy(color = if (memory.isBlank()) Paa.Text2 else Paa.Text))
                }
            }
            item {
                Text("What PA saw here", style = Paa.T17, modifier = Modifier.padding(top = 6.dp))
                Text("Only messages that reached PA through notifications or the open chat, from the last 4 days. The full chat is in WhatsApp.",
                    style = Paa.T13, modifier = Modifier.padding(bottom = 8.dp))
                if (lines.isEmpty()) Text("Nothing yet.", style = Paa.T15.copy(color = Paa.Text2))
            }
            items(lines.size) { i ->
                val l = lines[i]
                val mine = l.who != Who.THEM
                Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
                    Column(
                        Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(14.dp))
                            .background(when (l.who) { Who.PA -> Paa.Raised2; Who.YOU -> Paa.Raised; Who.THEM -> Paa.Surface })
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text(
                            when (l.who) { Who.PA -> "PA · auto reply"; Who.YOU -> "You"; Who.THEM -> l.name } + " · " + shortTime(l.at),
                            style = Paa.T13.copy(color = if (l.who == Who.PA) Paa.Accent else Paa.Text2)
                        )
                        Text(l.text, style = Paa.T15)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
            PrimaryButton("Open in ${if (c.app == "whatsapp") "WhatsApp" else c.app.replaceFirstChar { it.uppercase() }}", {
                val pkg = when (c.app) { "whatsapp" -> "com.whatsapp"; "telegram" -> "org.telegram.messenger"; else -> null }
                pkg?.let { ctx.packageManager.getLaunchIntentForPackage(it) }?.let { ctx.startActivity(it) }
            }, Modifier.weight(1f))
        }
    }
}

