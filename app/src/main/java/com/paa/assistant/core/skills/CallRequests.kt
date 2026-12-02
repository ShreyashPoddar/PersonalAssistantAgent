package com.paa.assistant.core.skills

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * "call Rahul" → a normal call; "call Rahul and tell him I'll be 10 minutes late" / "Rahul ko call karke bolo ki main
 * late hoon" → an AI call (P4-T6): the laptop's agent says it's an AI calling for the owner, conveys only the brief,
 * shares nothing personal, and reports back. AI calls go only to contacts the owner allowed ("allow AI calls to
 * Rahul") or to a number the owner dictated, and each one needs the fingerprint.
 */
object CallRequests {
    data class AiCall(val who: String, val brief: String)

    // "PA, can you call Rahul and ask…", "call Rahul, tell him…", "call Rahul to ask…", "phone up Rahul then say…"
    private const val LEAD = "^(?:(?:hey |ok |oye+ |oyee )?pa+[,!.]? +)?(?:please |pls |can you |could you |kindly )?"
    private val EN = Regex(LEAD + "(?:call|phone|ring)(?: up)? (.{2,40}?)(?: and| to|,|\\.| then)+ +(?:then )?" +
        // anything of two or more words is the brief ("introduce yourself", "wish her happy birthday"); one word after
        // "and" is usually another person ("call mom and dad") → not an AI call
        "((?!(?:me|us|him|her|them)\\b)\\S+(?:\\s+\\S+)+.{0,300})$",
        RegexOption.IGNORE_CASE)
    private val HI = Regex(LEAD + "(.{2,40}?) ko (?:call|phone|fone) (?:karke|kar ke|karo aur|kar aur|kr ke|kro aur|karo or|karo,|karna aur|lagao aur|lagake|laga ke) +(.{3,300})$",
        RegexOption.IGNORE_CASE)
    private val ALLOW = Regex("^(?:allow|enable) (?:ai|a\\.i\\.|pa|paa) calls? (?:to|for) (.{2,40})$", RegexOption.IGNORE_CASE)
    private val DISALLOW = Regex("^(?:stop|disallow|disable|block) (?:ai|a\\.i\\.|pa|paa) calls? (?:to|for) (.{2,40})$", RegexOption.IGNORE_CASE)

    fun parseAiCall(text: String): AiCall? {
        val t = text.trim().trimEnd('.', '!')
        (EN.matchEntire(t) ?: HI.matchEntire(t))?.let { m ->
            val who = m.groupValues[1].trim().removePrefix("my ").trim()
            return AiCall(who, m.groupValues[2].trim())
        }
        return null
    }

    /** "allow AI calls to Rahul" → (true, "rahul"); "stop AI calls to Rahul" → (false, "rahul"). */
    /** "allow AI calls to everyone / all my contacts" → true; "stop AI calls to everyone" → false. */
    fun parseAllowAll(text: String): Boolean? {
        val t = text.trim().trimEnd('.', '!').lowercase(Locale.ROOT)
        val all = Regex("(?:ai|a\\.i\\.|pa|paa) calls? (?:to|for) (?:everyone|everybody|all(?: of)?(?: my)? contacts|all)$")
        if (!all.containsMatchIn(t)) return null
        return when {
            Regex("^(?:allow|enable)").containsMatchIn(t) -> true
            Regex("^(?:stop|disallow|disable|block)").containsMatchIn(t) -> false
            else -> null
        }
    }

    fun parseAllow(text: String): Pair<Boolean, String>? {
        val t = text.trim().trimEnd('.', '!')
        ALLOW.matchEntire(t)?.let { return true to key(it.groupValues[1]) }
        DISALLOW.matchEntire(t)?.let { return false to key(it.groupValues[1]) }
        return null
    }

    fun key(name: String) = name.trim().lowercase(Locale.ROOT).removePrefix("my ")

    /** A number the owner said themselves ("call 98765 43210 and ask…"). */
    fun dictatedNumber(who: String): String? = who.filter { it.isDigit() || it == '+' }.takeIf { it.count(Char::isDigit) >= 8 }

    // ── allow list (owner's choice, phone only) ──
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("paa_ai_calls", Context.MODE_PRIVATE)
    fun allowed(ctx: Context): Set<String> = prefs(ctx).getStringSet("allowed", emptySet())!!
    fun setAllowed(ctx: Context, who: String, on: Boolean) {
        val s = allowed(ctx).toMutableSet().apply { if (on) add(key(who)) else remove(key(who)) }
        prefs(ctx).edit().putStringSet("allowed", s).apply()
    }
    /** Owner's choice 2026-12-02: AI calls to any saved contact (each one still needs the fingerprint). */
    fun allowAll(ctx: Context) = prefs(ctx).getBoolean("allow_all", false)
    fun setAllowAll(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("allow_all", on).apply()
    fun mayAiCall(ctx: Context, who: String): Boolean = dictatedNumber(who) != null || allowAll(ctx) || key(who) in allowed(ctx)

    /** The best-matching contact's (name, number), or null (no permission / no match). */
    fun findContact(ctx: Context, name: String): Pair<String, String>? {
        dictatedNumber(name)?.let { return name to it }
        if (com.paa.assistant.core.messaging.ContactResolver.isSelf(name)) return null
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val q = name.trim()
        return runCatching {
            ctx.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$q%"), null)?.use { c ->
                val all = ArrayList<Pair<String, String>>()
                while (c.moveToNext()) all += (c.getString(0) ?: q) to (c.getString(1) ?: continue)
                // exact name first, then names starting with it, then the shortest
                all.minWithOrNull(compareBy<Pair<String, String>>({ !it.first.equals(q, true) }, { !it.first.startsWith(q, true) }, { it.first.length }))
            }
        }.getOrNull()
    }
}
