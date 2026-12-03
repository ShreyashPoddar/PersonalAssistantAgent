package com.paa.assistant.core.messaging

import android.content.Context
import com.paa.assistant.core.skills.CallRequests

/**
 * Which WhatsApp chat is the owner's own "Message yourself" chat. Notifications and WhatsApp Web call it
 * "<Name> (You)", but the phone's chat screen may title it with the owner's number. PAA learns the name from
 * "(You)" and the number from the owner's saved contact of that name; both stay on the phone.
 */
object SelfIdentity {
    private val SELF = Regex("^(.*?)\\s*\\(\\s*you\\s*\\)\\s*$", RegexOption.IGNORE_CASE)
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("paa_self_identity", Context.MODE_PRIVATE)

    /** Seen a chat title; if it's "<Name> (You)", remember the name and its number. */
    fun learn(ctx: Context, title: String?) {
        val name = selfName(title) ?: return
        val p = prefs(ctx)
        if (p.getString("name", null) == name && p.getString("digits", null) != null) return
        val number = runCatching { CallRequests.findContact(ctx, name)?.takeIf { it.first.equals(name, true) }?.second }.getOrNull()
        p.edit().putString("name", name).apply { number?.let { putString("digits", digits(it)) } }.apply()
    }

    fun name(ctx: Context): String? = prefs(ctx).getString("name", null)

    fun isSelf(ctx: Context, chat: String): Boolean {
        val p = prefs(ctx)
        return matches(chat, p.getString("name", null), p.getString("digits", null))
    }

    /** The name in a "<Name> (You)" title, or null for any other title. */
    internal fun selfName(title: String?): String? =
        title?.let { SELF.matchEntire(it.trim())?.groupValues?.get(1)?.trim() }?.takeIf { it.isNotEmpty() }

    /** [chat] is the self chat by its saved name, or by the last 10 digits of the saved number (8+ digits). */
    internal fun matches(chat: String, name: String?, savedDigits: String?): Boolean =
        (name != null && chat.trim().equals(name, true)) ||
            (savedDigits != null && savedDigits.length >= 8 && digits(chat).let { it.length >= 8 && it == savedDigits })

    internal fun digits(s: String) = s.filter { it.isDigit() }.takeLast(10)
}
