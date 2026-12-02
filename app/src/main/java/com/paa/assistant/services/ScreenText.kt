package com.paa.assistant.services

import android.app.assist.AssistStructure
import android.content.Context
import android.text.InputType

/**
 * Text of the app on screen, from Android's assist API (needs PAA as the digital assistant and
 * "Use text from screen" on). Password fields are skipped. Nothing is stored.
 */
object ScreenText {
    private const val PREFS = "paa_power_hold"

    /** Owner's switch: holding power with the phone unlocked reads the screen for a task (on by default). */
    fun enabled(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("read_screen", true)
    fun setEnabled(ctx: Context, on: Boolean) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("read_screen", on).apply()

    /** Apps PA never reads, whatever is on screen. */
    private val NEVER = listOf("password", "authenticator", "bitwarden", "1password", "keepass", "lastpass", "com.paa.assistant")
    fun blocked(pkg: String?) = pkg != null && NEVER.any { pkg.lowercase().contains(it) }

    fun extract(structure: AssistStructure?, max: Int = 7000): String {
        if (structure == null) return ""
        val out = LinkedHashSet<String>()
        fun walk(n: AssistStructure.ViewNode?) {
            if (n == null || out.sumOf { it.length } > max) return
            val pw = n.inputType and InputType.TYPE_MASK_VARIATION in setOf(
                InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, InputType.TYPE_NUMBER_VARIATION_PASSWORD)
            if (!pw && n.visibility == android.view.View.VISIBLE) {
                val t = (n.text?.toString() ?: n.contentDescription?.toString())?.trim()
                if (!t.isNullOrEmpty() && t.length > 1) out.add(t.replace(Regex("\\s+"), " "))
            }
            for (i in 0 until n.childCount) walk(n.getChildAt(i))
        }
        for (w in 0 until structure.windowNodeCount) walk(structure.getWindowNodeAt(w).rootViewNode)
        return out.joinToString("\n").take(max)
    }
}
