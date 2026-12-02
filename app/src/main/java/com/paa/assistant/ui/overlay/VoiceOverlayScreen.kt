package com.paa.assistant.ui.overlay

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.paa.assistant.ui.app.Chip
import com.paa.assistant.ui.app.PrimaryButton
import com.paa.assistant.ui.app.SecondaryButton
import com.paa.assistant.ui.theme.Paa
import kotlin.math.PI
import kotlin.math.sin

/**
 * "Oyee PA" listener (docs/UI_DESIGN.md §5): a plate over the current app.
 * States: listening (live words + voice line), thinking, answer, confirm (Send / Cancel).
 */
@Composable
fun VoiceOverlayScreen(
    viewModel: VoiceOverlayViewModel,
    onRequestMicPermission: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    val level by viewModel.micLevel.collectAsStateWithLifecycle()
    LaunchedEffect(ui.close) { if (ui.close) onDismiss() }
    var typing by remember { mutableStateOf(false) }
    var typed by remember { mutableStateOf("") }
    val view = androidx.compose.ui.platform.LocalView.current
    val ok = android.os.Build.VERSION.SDK_INT >= 30
    LaunchedEffect(ui.responseText) {
        if (ui.responseText.isNotBlank()) view.performHapticFeedback(if (ok) android.view.HapticFeedbackConstants.CONFIRM else android.view.HapticFeedbackConstants.CONTEXT_CLICK)
    }
    LaunchedEffect(ui.state) {
        if (ui.state == AssistantState.ERROR) view.performHapticFeedback(if (ok) android.view.HapticFeedbackConstants.REJECT else android.view.HapticFeedbackConstants.LONG_PRESS)
    }

    val listening = ui.state == AssistantState.LISTENING
    val status = when (ui.state) {
        AssistantState.LISTENING -> "Listening"
        AssistantState.PROCESSING -> "Thinking"
        AssistantState.SPEAKING -> "Speaking"
        AssistantState.ERROR -> "Didn't work"
        AssistantState.IDLE -> if (ui.responseText.isNotBlank()) "Answer" else "Ready"
    }
    val words = ui.partialText.ifBlank { ui.finalUserText }
    val hasAnswer = ui.responseText.isNotBlank() || ui.pendingSend != null

    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onDismiss() },
        contentAlignment = Alignment.BottomCenter
    ) {
        val appear = remember { androidx.compose.animation.core.MutableTransitionState(false).apply { targetState = true } }
        androidx.compose.animation.AnimatedVisibility(
            visibleState = appear,
            // rises from the bottom and settles in ~220 ms
            enter = androidx.compose.animation.slideInVertically(androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 700f)) { it / 3 } +
                androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(140)) +
                androidx.compose.animation.scaleIn(androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 700f), initialScale = 0.96f)
        ) {
        Column(
            Modifier
                .navigationBarsPadding().imePadding()
                .padding(8.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(Paa.Plate)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                .padding(start = 18.dp, end = 18.dp, top = 10.dp, bottom = 14.dp)
                .animateContentSize(tween(250)),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(Modifier.align(Alignment.CenterHorizontally).width(36.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(Paa.SwitchOff))

            // status
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(listening, ui.state == AssistantState.PROCESSING)
                Text(status, style = Paa.T15.copy(fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
                Text("EN · हिं", style = Paa.T13, modifier = Modifier.border(1.dp, Paa.ChipLine, RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 2.dp))
            }

            Column(Modifier.verticalScroll(rememberScrollState()).weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // what you said (or a hint)
                when {
                    words.isNotBlank() && hasAnswer -> Text(words, style = Paa.T15.copy(color = Paa.Text2))
                    words.isNotBlank() -> Text(words, style = Paa.T28.copy(fontWeight = FontWeight.Medium))
                    !hasAnswer && ui.state != AssistantState.PROCESSING ->
                        Text("Say something like “remind me at 9 to call Mom”", style = Paa.T21.copy(color = Paa.Text3, fontWeight = FontWeight.Medium))
                }


                if (ui.responseText.isNotBlank() && ui.state != AssistantState.PROCESSING) Text(ui.responseText, style = Paa.T21.copy(fontWeight = FontWeight.Medium, lineHeight = 28.sp))

                // confirm: nothing is sent until the owner taps Send
                ui.pendingSend?.let { p ->
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Paa.Raised)
                            .border(1.dp, Paa.ChipLine, RoundedCornerShape(14.dp)).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (p.choose) {
                            Text("Which one? Tap a name, or say something that tells them apart", style = Paa.T13)
                            Text(p.text, style = Paa.T17.copy(fontWeight = FontWeight.Normal))
                            (listOf(p.contact) + p.alternatives).forEach { o ->
                                Text(o.name, style = Paa.T17.copy(color = Paa.Text),
                                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                        .border(1.dp, Paa.ChipLine, RoundedCornerShape(10.dp)).clickable { viewModel.choose(o) }
                                        .padding(horizontal = 12.dp, vertical = 10.dp))
                            }
                        } else {
                        Text("PA wants to send this to ${p.contact.name}" + if (p.sms) " by SMS" else "", style = Paa.T13)
                        Text(p.text, style = Paa.T17.copy(fontWeight = FontWeight.Normal))
                        p.alternatives.forEach { alt ->
                            Text("Send to ${alt.name} instead", style = Paa.T15.copy(color = Paa.Accent),
                                modifier = Modifier.clickable { viewModel.confirmSend(alt) }.padding(vertical = 6.dp))
                        }
                        }
                    }
                }

                if (ui.errorMessage.isNotBlank()) {
                    Text(ui.errorMessage, style = Paa.T15.copy(color = if (ui.state == AssistantState.ERROR) Paa.DangerText else Paa.Text2))
                    if (ui.errorMessage.contains("permission", ignoreCase = true)) SecondaryButton("Allow microphone", onRequestMicPermission)
                }
            }

            androidx.compose.animation.Crossfade(ui.state == AssistantState.PROCESSING, animationSpec = tween(160), label = "think") { thinking ->
                if (thinking) ThinkingWave(Modifier.fillMaxWidth().height(36.dp))
                else VoiceLine(listening, level, Modifier.fillMaxWidth().height(36.dp))
            }

            // shortcuts before you've said anything
            if (!hasAnswer && words.isBlank() && !typing) {
                Text("Or tap one", style = Paa.T13)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("What's next today?" to "what is my next task", "Spent today?" to "how much did I spend today",
                        "Who called me?" to "who called me").forEach { (label, cmd) ->
                        Chip(label, { viewModel.processCommand(cmd) })
                    }
                }
            }

            if (typing) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Paa.Raised), verticalAlignment = Alignment.CenterVertically) {
                    val send = { if (typed.isNotBlank()) { viewModel.processCommand(typed); typed = ""; typing = false } }
                    TextField(
                        typed, { typed = it }, Modifier.weight(1f), singleLine = true, textStyle = Paa.T17.copy(fontWeight = FontWeight.Normal),
                        placeholder = { Text("Ask PA or add a task", style = Paa.T17.copy(color = Paa.Text3, fontWeight = FontWeight.Normal)) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { send() }),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                            cursorColor = Paa.Accent, focusedTextColor = Paa.Text, unfocusedTextColor = Paa.Text
                        )
                    )
                    IconSquare(Icons.AutoMirrored.Outlined.Send, "Send", enabled = typed.isNotBlank()) { send() }
                }
            }

            // actions
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    ui.pendingSend?.choose == true -> SecondaryButton("Cancel", { viewModel.cancelSend() }, Modifier.weight(1f).height(48.dp))
                    ui.pendingSend != null -> {
                        PrimaryButton("Send", { viewModel.confirmSend() }, Modifier.weight(1f))
                        SecondaryButton("Cancel", { viewModel.cancelSend() }, Modifier.height(48.dp))
                    }
                    else -> {
                        IconSquare(if (typing) Icons.Outlined.Mic else Icons.Outlined.Keyboard, if (typing) "Talk instead" else "Type instead") {
                            typing = !typing; if (typing) viewModel.stopListening()
                        }
                        when {
                            listening -> PrimaryButton("Done talking", { viewModel.commitCurrentSpeech() }, Modifier.weight(1f))
                            ui.state == AssistantState.PROCESSING -> SecondaryButton("Thinking…", {}, Modifier.weight(1f).height(48.dp))
                            else -> PrimaryButton(if (hasAnswer) "Ask again" else "Talk", { typing = false; viewModel.startListening() }, Modifier.weight(1f))
                        }
                    }
                }
                IconSquare(Icons.Outlined.Close, "Close", onClick = onDismiss)
            }
        }
        }
    }
}

@Composable
private fun IconSquare(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(RoundedCornerShape(14.dp)).background(Paa.Raised2)
            .clickable(enabled = enabled, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) { Icon(icon, null, tint = if (enabled) Paa.Text else Paa.Text3, modifier = Modifier.size(22.dp)) }
}

/** Voice line: follows the real mic level while listening, flat otherwise. Not an orb. */
@Composable
private fun VoiceLine(active: Boolean, level: Float, modifier: Modifier) {
    val amp by animateFloatAsState(if (active) 0.15f + level * 0.85f else 0f, tween(120), label = "amp")
    var phase by remember { mutableStateOf(0f) }
    LaunchedEffect(active) {
        while (active) { androidx.compose.runtime.withFrameMillis { phase = (it % 100_000L) / 1000f } }
    }
    Canvas(modifier) {
        val w = size.width; val mid = size.height / 2; val h = size.height / 2.2f
        if (amp < 0.01f) {
            drawLine(Paa.SwitchOff, Offset(0f, mid), Offset(w, mid), strokeWidth = 2.dp.toPx())
            return@Canvas
        }
        val path = Path()
        val steps = 80
        for (i in 0..steps) {
            val x = w * i / steps
            val env = sin(PI * i / steps).toFloat()          // quiet at the edges
            val y = mid + h * amp * env * sin(i * 0.55f + phase * 9f).toFloat() * (0.6f + 0.4f * sin(i * 0.17f - phase * 4f).toFloat())
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, Paa.Accent, style = Stroke(2.25.dp.toPx()))
    }
}


/** Status dot: solid orange while listening, a quick orange pulse while PA is thinking. */
@Composable
private fun StatusDot(listening: Boolean, thinking: Boolean) {
    val pulse = androidx.compose.animation.core.rememberInfiniteTransition(label = "dot")
    val s by pulse.animateFloat(0.7f, 1.15f, androidx.compose.animation.core.infiniteRepeatable(
        tween(420, easing = androidx.compose.animation.core.FastOutSlowInEasing), androidx.compose.animation.core.RepeatMode.Reverse), label = "s")
    Box(Modifier.size(10.dp).graphicsLayer { if (thinking) { scaleX = s; scaleY = s } }.clip(CircleShape)
        .background(if (listening || thinking) Paa.Accent else Paa.Text3))
}

/**
 * PA is thinking: five dots ride a quick wave across the line (one cycle in 0.9 s), cream with the crest in orange.
 * Flat, no glow; replaces the voice line until the answer arrives.
 */
@Composable
fun ThinkingWave(modifier: Modifier) {
    val t = androidx.compose.animation.core.rememberInfiniteTransition(label = "think")
    val phase by t.animateFloat(0f, (2 * Math.PI).toFloat(), androidx.compose.animation.core.infiniteRepeatable(
        tween(900, easing = androidx.compose.animation.core.LinearEasing)), label = "phase")
    androidx.compose.foundation.Canvas(modifier) {
        val n = 5
        val gap = 18.dp.toPx()
        val cx = size.width / 2; val mid = size.height / 2
        val amp = size.height * 0.28f
        drawLine(Paa.Line, androidx.compose.ui.geometry.Offset(0f, mid), androidx.compose.ui.geometry.Offset(size.width, mid), strokeWidth = 2.dp.toPx())
        for (i in 0 until n) {
            val a = phase - i * 0.9f
            val y = kotlin.math.sin(a.toDouble()).toFloat()
            val x = cx + (i - (n - 1) / 2f) * gap
            val lift = (-y).coerceAtLeast(0f)   // 0..1 at the crest
            drawCircle(if (lift > 0.75f) Paa.Accent else Paa.Text, radius = 3.dp.toPx() + 1.5.dp.toPx() * lift,
                center = androidx.compose.ui.geometry.Offset(x, mid + y * amp))
        }
    }
}
