package com.paa.assistant.ui.main

import com.paa.assistant.ui.theme.Paa
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.app.AlarmManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import com.paa.assistant.services.FloatingPillService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.data.models.MemoryFactEntity
import com.paa.assistant.data.models.FileIndexEntity
import com.paa.assistant.ui.overlay.VoiceOverlayActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskEditDialog(
    task: TaskEntity,
    onDismiss: () -> Unit,
    onSave: (TaskEntity) -> Unit
) {
    var title by remember { mutableStateOf(task.title) }
    var description by remember { mutableStateOf(task.description ?: "") }
    var priority by remember { mutableIntStateOf(task.priority) }
    var locationName by remember { mutableStateOf(task.locationName ?: "") }
    var recurrenceRule by remember { mutableStateOf(task.recurrenceRule ?: "") }
    var dueTimestamp by remember { mutableStateOf(task.dueTimestamp) }

    val isNew = task.id == 0L

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Paa.Raised,
        title = {
            Text(
                if (isNew) "➕ Create New Task" else "✏️ Edit Task",
                color = Paa.Text,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Task Title *") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description / Notes") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )

                // Priority Selection
                Text("Priority Level:", color = Paa.Text2, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val priorities = listOf(
                        0 to "Low",
                        1 to "Medium",
                        2 to "High",
                        3 to "Urgent"
                    )
                    priorities.forEach { (p, label) ->
                        val selected = priority == p
                        val btnColor = when (p) {
                            3 -> Paa.DangerText
                            2 -> Paa.Accent
                            1 -> Paa.Text2
                            else -> Paa.Text3
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (selected) btnColor else Paa.Raised,
                            modifier = Modifier
                                .weight(1f)
                                .clickable { priority = p }
                        ) {
                            Text(
                                label,
                                color = if (selected) Color.White else Paa.Text2,
                                fontSize = 11.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.padding(vertical = 8.dp),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        }
                    }
                }

                // Due Time Presets
                Text("Due Time:", color = Paa.Text2, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val now = System.currentTimeMillis()
                    val tonightMillis = java.util.Calendar.getInstance().apply {
                        set(java.util.Calendar.HOUR_OF_DAY, 20)
                        set(java.util.Calendar.MINUTE, 0)
                        set(java.util.Calendar.SECOND, 0)
                        set(java.util.Calendar.MILLISECOND, 0)
                        if (timeInMillis <= now) {
                            timeInMillis = now + (2 * 3600_000L) // +2 hours if past 8 PM
                        }
                    }.timeInMillis
                    val presets = listOf(
                        "1 hour" to (now + 3600_000L),
                        "Tonight" to tonightMillis,
                        "Tomorrow" to (java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, 1); set(java.util.Calendar.HOUR_OF_DAY, 9); set(java.util.Calendar.MINUTE, 0) }.timeInMillis),
                        "None" to null
                    )
                    presets.forEach { (lbl, ts) ->
                        val selected = (dueTimestamp == ts) || (ts != null && dueTimestamp != null && Math.abs(dueTimestamp!! - ts) < 60_000L)
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (selected) Paa.Accent else Paa.Raised,
                            modifier = Modifier
                                .weight(1f)
                                .clickable { dueTimestamp = ts }
                        ) {
                            Text(
                                lbl,
                                color = if (selected) Color.White else Paa.Text2,
                                fontSize = 10.sp,
                                modifier = Modifier.padding(vertical = 6.dp),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        }
                    }
                }

                // Location Reminder
                OutlinedTextField(
                    value = locationName,
                    onValueChange = { locationName = it },
                    label = { Text("📍 Location Alert (e.g. Whole Foods)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // Recurrence Rule
                Text("Recurrence:", color = Paa.Text2, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val recurrences = listOf(
                        "" to "None",
                        "RRULE:FREQ=DAILY" to "Daily",
                        "RRULE:FREQ=WEEKLY" to "Weekly"
                    )
                    recurrences.forEach { (rule, label) ->
                        val selected = recurrenceRule == rule
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (selected) Paa.Accent else Paa.Raised,
                            modifier = Modifier
                                .weight(1f)
                                .clickable { recurrenceRule = rule }
                        ) {
                            Text(
                                label,
                                color = if (selected) Color.White else Paa.Text2,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(vertical = 6.dp),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (title.isNotBlank()) {
                        val updated = task.copy(
                            title = title.trim(),
                            description = description.ifBlank { null },
                            priority = priority,
                            locationName = locationName.ifBlank { null },
                            recurrenceRule = recurrenceRule.ifBlank { null },
                            dueTimestamp = dueTimestamp
                        )
                        onSave(updated)
                        onDismiss()
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Paa.Accent),
                enabled = title.isNotBlank()
            ) {
                Text(if (isNew) "Create Task" else "Save Changes")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = Paa.Text2)
            }
        }
    )
}

// ── PERSONAL MEMORY GRAPH DIALOG ──────────────────────────────────────────────
@Composable
internal fun MemoryGraphDialog(
    onDismiss: () -> Unit,
    memoryFacts: List<MemoryFactEntity>,
    onAddFact: (String, String) -> Unit,
    onDeleteFact: (Long) -> Unit,
    onForgetAll: () -> Unit = {}
) {
    var newTopic by remember { mutableStateOf("") }
    var confirmForget by remember { mutableStateOf(false) }
    var newContent by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Paa.Raised,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("🧠 Personal Memory Graph", color = Paa.Text, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Spacer(Modifier.weight(1f))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Paa.Accent.copy(alpha = 0.2f)
                ) {
                    Text(
                        "${memoryFacts.size} facts",
                        color = Paa.Text,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 450.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "PAA uses these memories to personalize advice, recall dates, and answer context-aware queries.",
                    color = Paa.Text2,
                    fontSize = 12.sp
                )

                // Add Fact Form
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Paa.Raised,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("+ Add Personal Memory Fact", color = Paa.Text, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        OutlinedTextField(
                            value = newTopic,
                            onValueChange = { newTopic = it },
                            placeholder = { Text("Topic (e.g. Travel, Family, Preferences)", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = newContent,
                            onValueChange = { newContent = it },
                            placeholder = { Text("Fact (e.g. Flight preference: window seat)", fontSize = 12.sp) },
                            maxLines = 2,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                if (newContent.isNotBlank()) {
                                    onAddFact(newTopic.ifBlank { "General" }, newContent.trim())
                                    newTopic = ""
                                    newContent = ""
                                }
                            },
                            enabled = newContent.isNotBlank(),
                            colors = ButtonDefaults.buttonColors(containerColor = Paa.Accent),
                            modifier = Modifier.align(Alignment.End)
                        ) {
                            Text("Save Fact", fontSize = 12.sp)
                        }
                    }
                }

                // Fact List
                if (memoryFacts.isEmpty()) {
                    Text(
                        "No personal facts stored yet. Speak to PAA (e.g. 'Remember that my wifi password is...') or add one above!",
                        color = Paa.Text3,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                } else {
                    // Forget all: a second tap confirms, then every fact is deleted (not hidden)
                    TextButton(
                        onClick = { if (confirmForget) { onForgetAll(); confirmForget = false } else confirmForget = true },
                        modifier = Modifier.align(Alignment.End)
                    ) {
                        Text(if (confirmForget) "Tap again to delete all ${memoryFacts.size} facts" else "Forget all",
                            color = Paa.DangerText, fontSize = 12.sp)
                    }
                    memoryFacts.forEach { fact ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Paa.Surface,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Surface(
                                        shape = RoundedCornerShape(4.dp),
                                        color = Paa.Accent.copy(alpha = 0.2f)
                                    ) {
                                        Text(
                                            fact.keyTopic.uppercase(),
                                            color = Paa.Text,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    Text(fact.factContent, color = Paa.Text, fontSize = 13.sp)
                                }
                                IconButton(
                                    onClick = { onDeleteFact(fact.id) },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(Icons.Default.Delete, contentDescription = "Delete Fact", tint = Paa.Text3, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = Paa.Accent)
            }
        }
    )
}

// ── INDEXED FILES VIEWER DIALOG ───────────────────────────────────────────────
@Composable
internal fun IndexedFilesDialog(
    onDismiss: () -> Unit,
    indexedFiles: List<FileIndexEntity>,
    onIndexMore: () -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    val filtered = remember(searchQuery, indexedFiles) {
        if (searchQuery.isBlank()) indexedFiles
        else indexedFiles.filter { it.fileName.contains(searchQuery, ignoreCase = true) || it.mimeType.contains(searchQuery, ignoreCase = true) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Paa.Raised,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("📁 Indexed Device Files", color = Paa.Text, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Spacer(Modifier.weight(1f))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Paa.Text2.copy(alpha = 0.2f)
                ) {
                    Text(
                        "${indexedFiles.size} files",
                        color = Paa.Text2,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 450.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "PAA indexes these documents so Gemini can answer questions, summarize PDFs, and extract tasks from your device files.",
                    color = Paa.Text2,
                    fontSize = 12.sp
                )

                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search files...", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                if (filtered.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 20.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (indexedFiles.isEmpty()) "No files indexed yet.\nTap 'Index Folder' to pick a folder via SAF." else "No matching files.",
                            color = Paa.Text3,
                            fontSize = 12.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(filtered, key = { it.id }) { file ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Paa.Surface,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        when {
                                            file.mimeType.contains("pdf") -> "📄"
                                            file.mimeType.contains("image") -> "🖼️"
                                            file.mimeType.contains("audio") -> "🎵"
                                            else -> "📁"
                                        },
                                        fontSize = 18.sp
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(file.fileName, color = Paa.Text, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                                        Text(
                                            "${file.mimeType} • ${formatFileSize(file.sizeBytes)}",
                                            color = Paa.Text3,
                                            fontSize = 10.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onIndexMore,
                colors = ButtonDefaults.buttonColors(containerColor = Paa.Accent)
            ) {
                Text("+ Index Folder", fontSize = 12.sp)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = Paa.Text2)
            }
        }
    )
}

private fun formatFileSize(bytes: Long): String {
    return when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format(Locale.getDefault(), "%.1f MB", bytes.toDouble() / (1024 * 1024))
    }
}
