package com.paa.assistant.ui.main

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.paa.assistant.core.brain.MeProfile
import com.paa.assistant.core.brain.ScreenNotes
import kotlinx.coroutines.launch

/** The owner's "Me" profile learned from chats and screen: confirm ✓ or reject ✕ each fact, learn now, or wipe it. */
@Composable
fun MeReviewDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var facts by remember { mutableStateOf<List<MeProfile.Fact>>(emptyList()) }
    var screenOn by remember { mutableStateOf(ScreenNotes.enabled(ctx)) }
    var note by remember { mutableStateOf<String?>(null) }
    var wipeArmed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { facts = MeProfile.all(ctx) }
    fun reload() = scope.launch { facts = MeProfile.all(ctx) }

    AlertDialog(
        onDismissRequest = onClose,
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        title = { Text("What PAA learned about you") },
        text = {
            Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Learn from what's on my screen", Modifier.weight(1f), fontSize = 13.sp)
                    Switch(checked = screenOn, onCheckedChange = { screenOn = it; ScreenNotes.setEnabled(ctx, it) })
                }
                Text("Never read: gallery / albums, Signal, Snapchat, notes apps, Tor browser, password fields.", fontSize = 11.sp)
                TextButton(onClick = {
                    androidx.work.WorkManager.getInstance(ctx).enqueue(
                        androidx.work.OneTimeWorkRequestBuilder<com.paa.assistant.workers.MeProfileWorker>().build())
                    note = "Learning on your laptop now — reopen this in a few minutes."
                }) { Text("🔄 Learn now") }
                note?.let { Text(it, fontSize = 11.sp) }
                Spacer(Modifier.height(6.dp))
                val shown = facts.filter { it.status != MeProfile.REJECTED }
                if (shown.isEmpty()) Text("Nothing learned yet.", fontSize = 13.sp)
                shown.groupBy { it.section }.forEach { (sec, fs) ->
                    Text(sec, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    fs.sortedByDescending { it.confidence }.forEach { f ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val tag = when {
                                f.status == MeProfile.CONFIRMED -> " ✓"
                                f.sensitive -> " (private — confirm to use)"
                                f.confidence < 0.6 -> " (unsure)"
                                f.confidence < 0.85 -> " (probably)"
                                else -> ""
                            }
                            Text("${f.field}: ${f.value}$tag", Modifier.weight(1f), fontSize = 12.sp)
                            if (f.status != MeProfile.CONFIRMED)
                                TextButton(onClick = { scope.launch { MeProfile.setStatus(ctx, f.id, MeProfile.CONFIRMED); reload() } }) { Text("✓") }
                            TextButton(onClick = { scope.launch { MeProfile.setStatus(ctx, f.id, MeProfile.REJECTED); reload() } }) { Text("✕") }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = {
                    if (!wipeArmed) { wipeArmed = true; return@TextButton }
                    scope.launch { MeProfile.clear(ctx); ScreenNotes.clear(ctx); wipeArmed = false; reload() }
                }) { Text(if (wipeArmed) "Tap again to delete everything learned" else "🗑 Forget everything learned") }
                Text("Learned on your own laptop's AI; kept encrypted on this phone; never sent to cloud AI or shown to anyone else.",
                    fontSize = 11.sp)
            }
        }
    )
}
