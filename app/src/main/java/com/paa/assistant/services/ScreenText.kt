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

    /**
     * Only what is really on screen: a hidden subtree (e.g. the inbox kept behind an open email) is skipped
     * as a whole, and so is anything scrolled outside the window.
     */
    fun extract(structure: AssistStructure?, max: Int = 7000): String {
        if (structure == null) return ""
        val out = LinkedHashSet<String>()
        val pwTypes = setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        for (w in 0 until structure.windowNodeCount) {
            val win = structure.getWindowNodeAt(w)
            val sw = win.width; val sh = win.height
            fun walk(n: AssistStructure.ViewNode?, ox: Int, oy: Int) {
                if (n == null || out.sumOf { it.length } > max) return
                if (n.visibility != android.view.View.VISIBLE || n.alpha <= 0.01f) return      // hidden: skip the whole subtree
                val l = ox + n.left; val tp = oy + n.top
                val onScreen = n.width > 0 && n.height > 0 && l < sw && tp < sh && l + n.width > 0 && tp + n.height > 0
                if (!onScreen && n.childCount == 0) return
                if (onScreen && (n.inputType and InputType.TYPE_MASK_VARIATION) !in pwTypes) {
                    val txt = (n.text?.toString() ?: n.contentDescription?.toString())?.trim()
                    if (!txt.isNullOrEmpty() && txt.length > 1) out.add(txt.replace(Regex("\\s+"), " "))
                }
                if (!onScreen) return                                                               // children lie inside it
                for (i in 0 until n.childCount) walk(n.getChildAt(i), l - n.scrollX, tp - n.scrollY)
            }
            walk(win.rootViewNode, 0, 0)
        }
        return out.joinToString("\n").take(max)
    }
}
