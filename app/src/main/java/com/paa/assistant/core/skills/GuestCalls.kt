package com.paa.assistant.core.skills

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import androidx.core.app.NotificationCompat
import com.paa.assistant.core.hub.HubClient
import com.paa.assistant.core.shell.PhonePowers
import com.paa.assistant.services.DetectionLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * "PA, call me" on WhatsApp → PAA calls that person back by itself (owner's standing rule, 2026-12-02: no fingerprint
 * or approval for these). Limits that keep it safe: saved contacts only (the chat name must match a contact exactly),
 * at most [PER_PERSON] calls per person and [PER_DAY] in total per day, never while the owner is on a call or PAA is
 * already calling, and only with phone powers on. The call: PAA says who it is, helps, takes a message for the owner,
 * shares nothing about the owner; the owner gets a notification with the outcome.
 */
object GuestCalls {
    private const val PER_PERSON = 3
    private const val PER_DAY = 10
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Starts the call-back, or returns why it can't (said to the person and the owner). */
    suspend fun request(ctx: Context, hub: HubClient, chat: String, sender: String, owner: String): String? {
        if (!PhonePowers.helperAlive(ctx)) return "PAA's phone powers are off"
        val am = ctx.getSystemService(AudioManager::class.java)
        if (onCall(ctx, am) || PhoneCallAgent.active) return "the phone is busy on a call"
        val contact = CallRequests.findContact(ctx, chat)
        if (contact == null || !contact.first.equals(chat, ignoreCase = true)) return "I can only call saved contacts"
        // Owner's per-person rule: call this person back on another saved contact (e.g. their other number)
        val target = redirect(ctx, chat)?.let { alt ->
            CallRequests.findContact(ctx, alt)?.takeIf { it.first.equals(alt, ignoreCase = true) }
                ?: return "their other number isn't saved"
        } ?: contact
        val name = contact.first
        val number = target.second
        val p = ctx.getSharedPreferences("paa_guest_calls", Context.MODE_PRIVATE)
        val day = java.text.SimpleDateFormat("yyyyMMdd", Locale.US).format(java.util.Date())
        val personKey = "n_${day}_${CallRequests.key(name).hashCode()}"
        val dayKey = "n_$day"
        if (p.getInt(personKey, 0) >= PER_PERSON) return "I've already called you $PER_PERSON times today"
        if (p.getInt(dayKey, 0) >= PER_DAY) return "PAA's daily call limit is reached"
        p.edit().putInt(personKey, p.getInt(personKey, 0) + 1).putInt(dayKey, p.getInt(dayKey, 0) + 1).apply()

        val brief = "$sender asked you on WhatsApp to call them. Greet them by name, say you're PAA, $owner's AI assistant, " +
            "calling as they asked, and ask how you can help. Help with general questions, and if they have a message or " +
            "request for $owner, take it down and repeat it back. Never share anything about $owner (plans, location, " +
            "numbers, money). End politely when they're done."
        scope.launch {
            delay(4_000)   // let PAA's WhatsApp reply ("calling you now") go first
            DetectionLog.add("system", "PA call-back", "📞 calling back on request")
            val o = PhoneCallAgent.run(ctx, hub, number, brief, owner, "english", com.paa.assistant.core.messaging.ContactResolver.firstName(sender))
            notify(ctx, "PA called $name back (they asked)", o.text)
        }
        return null
    }

    private val SELF = setOf("me", "mujhe", "mujhko", "mereko", "muje", "mjhe", "back", "now", "please", "pls", "plz",
        "asap", "karo", "kar", "kardo", "karna", "krdo", "kro", "do", "soon", "again", "pa", "paa", "abhi", "jaldi", "na", "us", "you",
        "kab", "kyu", "kyun", "kiya", "karega", "karegi", "karunga", "karenge", "kare", "ki", "ka", "ke", "nahi", "nhi",
        "mat", "later", "tomorrow", "kal", "today", "aaj", "tonight", "log", "logs", "history", "number", "no", "it", "this",
        "that", "if", "when", "and", "or", "to", "in", "at", "on", "for", "from", "is", "was")
    private val CALL_X = Regex("\\b(?:call|ring|dial)\\s+([\\p{L}][\\p{L}.']*)", RegexOption.IGNORE_CASE)
    private val X_KO_CALL = Regex("\\b([\\p{L}][\\p{L}.']*)\\s+(?:ko|ku)\\s+(?:call|phone|ring)", RegexOption.IGNORE_CASE)

    /** "PA call Karthik", "Naman ko call karo", "call him": a call for someone other than the person asking. */
    fun callsSomeoneElse(text: String): Boolean {
        val t = text.replace(Regex("^\\W*(?:pa|paa)\\b[\\s,:!]*", RegexOption.IGNORE_CASE), "")
        if (CALL_X.findAll(t).any { it.groupValues[1].lowercase() !in SELF }) return true
        return X_KO_CALL.findAll(t).any { it.groupValues[1].lowercase().let { w -> w !in SELF && !w.startsWith("mu") && !w.startsWith("me") } }
    }

    // ── owner's call-back redirects ("when X asks, call Y"): kept on the phone only ──
    private fun redirects(ctx: Context) = ctx.getSharedPreferences("paa_guest_calls", Context.MODE_PRIVATE)
    fun redirect(ctx: Context, who: String): String? = redirects(ctx).getString("to_" + CallRequests.key(who), null)
    fun setRedirect(ctx: Context, who: String, to: String?) = redirects(ctx).edit().apply {
        if (to.isNullOrBlank()) remove("to_" + CallRequests.key(who)) else putString("to_" + CallRequests.key(who), to.trim())
    }.apply()

    /** "when Ahana asks to call, call Alo" / "if Ravi says call me, call Ravi Office" → (who, to). */
    fun parseRedirect(text: String): Pair<String, String>? {
        val m = Regex("^(?:when|if) (.{2,40}?) (?:asks?|says?|messages?|wants?)(?: (?:me|you|pa|paa))?(?: to)? (?:to )?call(?: (?:me|her|him|them))?,? (?:then )?call (.{2,40}?)(?: instead)?$",
            RegexOption.IGNORE_CASE).matchEntire(text.trim().trimEnd('.', '!')) ?: return null
        return m.groupValues[1].trim() to m.groupValues[2].trim()
    }

    /** A real call in progress (the phone's call system), not just the audio mode some app may hold. */
    private fun onCall(ctx: Context, am: AudioManager): Boolean = runCatching {
        ctx.getSystemService(android.telecom.TelecomManager::class.java).isInCall
    }.getOrElse { am.mode == AudioManager.MODE_IN_CALL }

    private fun notify(ctx: Context, title: String, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("paa_calls", "PAA calls", NotificationManager.IMPORTANCE_DEFAULT))
        nm.notify(7470 + (System.currentTimeMillis() % 20).toInt(), NotificationCompat.Builder(ctx, "paa_calls")
            .setSmallIcon(com.paa.assistant.R.drawable.ic_stat_call).setColor(0xFFFF6A1F.toInt()).setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true).build())
    }
}
