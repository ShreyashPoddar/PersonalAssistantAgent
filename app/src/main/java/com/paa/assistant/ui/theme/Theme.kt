package com.paa.assistant.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import com.paa.assistant.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Design tokens from docs/UI_DESIGN.md. Three-colour rule: emerald darks dominate, cream is the neutral
 * for text and main buttons, orange is the single pop (now, mic, live work). Flat: no glows or gradients.
 */
@OptIn(ExperimentalTextApi::class)
object Paa {
    val Bg = Color(0xFF020D09)
    val Deepest = Color(0xFF000604)
    val Surface = Color(0xFF041A12)
    val Plate = Color(0xFF03150F)
    val Raised = Color(0xFF072A1E)
    val Raised2 = Color(0xFF0B3D2B)
    val ChipLine = Color(0xFF0F5038)
    val SwitchOff = Color(0xFF14603F)
    val Line = Color(0xFF0A2A1E)
    val Dim = Color(0xFF55675E)

    val Text = Color(0xFFF3EBDD)      // cream: the light neutral
    val Text2 = Color(0xFFC4BCAE)
    val Text3 = Color(0xFF8F8A80)

    val Accent = Color(0xFFFF6A1F)    // orange: the one pop colour, complement of emerald
    val OnAccent = Color(0xFF020D09)
    val DeepAccent = Color(0xFFC2410C)

    val Warn = Color(0xFFFF6A1F)
    val Danger = Color(0xFFC9473A)
    val DangerText = Color(0xFFE58A7B)

    /** Anek Devanagari (OFL): one file for English, Hindi and ₹, with weight and width axes. */
    private fun anek(w: Int, width: Float) = Font(
        R.font.anek, weight = FontWeight(w),
        variationSettings = FontVariation.Settings(FontVariation.weight(w), FontVariation.width(width))
    )
    val Font: FontFamily = FontFamily(listOf(400, 500, 600, 700).map { anek(it, 100f) })
    /** Condensed cut for big times and money. */
    val Condensed: FontFamily = FontFamily(listOf(500, 600, 700).map { anek(it, 75f) })

    val T13 = TextStyle(fontFamily = Font, fontSize = 13.sp, lineHeight = 18.sp, color = Text2)
    val T15 = TextStyle(fontFamily = Font, fontSize = 15.sp, lineHeight = 21.sp, color = Text)
    val T17 = TextStyle(fontFamily = Font, fontSize = 17.sp, lineHeight = 23.sp, color = Text, fontWeight = FontWeight.SemiBold)
    val T21 = TextStyle(fontFamily = Font, fontSize = 21.sp, lineHeight = 25.sp, color = Text, fontWeight = FontWeight.SemiBold)
    val T28 = TextStyle(fontFamily = Font, fontSize = 28.sp, lineHeight = 32.sp, color = Text, fontWeight = FontWeight.SemiBold)
    val H1 = TextStyle(fontFamily = Condensed, fontSize = 40.sp, lineHeight = 42.sp, color = Text, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.5).sp)
    /** Big times and money: tight and tabular. */
    fun hero(size: Int) = TextStyle(
        fontFamily = Condensed, fontSize = size.sp, lineHeight = (size * 0.95).sp, color = Text,
        fontWeight = FontWeight.SemiBold, letterSpacing = (-size / 60f).sp, fontFeatureSettings = "tnum"
    )
}

private val PaaColorScheme = darkColorScheme(
    primary = Paa.Accent,
    onPrimary = Paa.OnAccent,
    primaryContainer = Paa.Raised2,
    onPrimaryContainer = Paa.Text,
    secondary = Paa.DeepAccent,
    onSecondary = Paa.Text,
    background = Paa.Bg,
    onBackground = Paa.Text,
    surface = Paa.Surface,
    onSurface = Paa.Text,
    surfaceVariant = Paa.Raised,
    onSurfaceVariant = Paa.Text2,
    surfaceContainer = Paa.Surface,
    surfaceContainerHigh = Paa.Raised,
    surfaceContainerHighest = Paa.Raised2,
    error = Paa.Danger,
    onError = Color.White,
    outline = Paa.ChipLine,
    outlineVariant = Paa.Line,
)

private val PaaTypography = Typography(
    headlineLarge = Paa.H1,
    titleLarge = Paa.T21,
    titleMedium = Paa.T17,
    bodyLarge = Paa.T15.copy(fontSize = 17.sp),
    bodyMedium = Paa.T15,
    bodySmall = Paa.T13,
    labelLarge = Paa.T15.copy(fontWeight = FontWeight.SemiBold),
    labelMedium = Paa.T13,
)

@Composable
fun PAATheme(
    @Suppress("UNUSED_PARAMETER") darkTheme: Boolean = true, // PAA is always dark
    content: @Composable () -> Unit
) {
    MaterialTheme(colorScheme = PaaColorScheme, typography = PaaTypography, content = content)
}
