package com.paa.assistant.ui.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.paa.assistant.ui.theme.Paa

/** Shared pieces of the v2 design (docs/UI_DESIGN.md). */

@Composable
fun PaaCard(modifier: Modifier = Modifier, dashed: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (dashed) Paa.Bg else Paa.Surface)
            .border(1.dp, if (dashed) Paa.ChipLine else Paa.Line, RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        content = content
    )
}

/** Small outlined action (Done, Later, Reply). */
@Composable
fun Chip(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    OutlinedButton(
        onClick = onClick, modifier = modifier.height(36.dp),
        shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, Paa.ChipLine),
        contentPadding = PaddingValues(horizontal = 12.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Paa.Text)
    ) { Text(label, style = Paa.T15.copy(fontSize = 14.sp)) }
}

/** The one filled button on a screen. */
@Composable
fun PrimaryButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Button(
        onClick = onClick, modifier = modifier.height(48.dp), shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Paa.Text, contentColor = Paa.OnAccent)
    ) { Text(label, style = Paa.T17.copy(color = Paa.OnAccent)) }
}

@Composable
fun SecondaryButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Button(
        onClick = onClick, modifier = modifier.height(44.dp), shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Paa.Raised2, contentColor = Paa.Text),
        contentPadding = PaddingValues(horizontal = 16.dp)
    ) { Text(label, style = Paa.T15.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)) }
}

@Composable
fun QuietButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    TextButton(onClick = onClick, modifier = modifier.heightIn(min = 44.dp)) { Text(label, style = Paa.T15.copy(color = Paa.Text2)) }
}

@Composable
fun Avatar(letter: String, small: Boolean = false) {
    val s = if (small) 24.dp else 36.dp
    Box(Modifier.size(s).clip(CircleShape).background(Paa.ChipLine), contentAlignment = Alignment.Center) {
        Text(letter.take(2).uppercase(), style = (if (small) Paa.T13.copy(fontSize = 12.sp) else Paa.T15).copy(color = Paa.Text, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold))
    }
}

@Composable
fun SectionLabel(text: String) {
    Text(text, style = Paa.T13, modifier = Modifier.padding(top = 20.dp, bottom = 4.dp))
}

/** List row with a bottom line; at least 56 dp tall. */
@Composable
fun PaaRow(onClick: (() -> Unit)? = null, last: Boolean = false, content: @Composable RowScope.() -> Unit) {
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
                .let { if (onClick != null) it.clickable(onClick = onClick) else it }
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            content = content
        )
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(Paa.Line))
    }
}

/** Top row with a back arrow. */
@Composable
fun BackRow(onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.material3.IconButton(onClick = onBack) {
            androidx.compose.material3.Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", tint = Paa.Text)
        }
    }
}
