package com.paa.assistant.core.srm

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import androidx.core.app.NotificationCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Lecture auto-silent: during the owner's SRM class hours the phone goes to Do-Not-Disturb (priority only — alarms,
 * starred contacts and repeat callers still get through), and comes straight back to normal when class ends. Back-to-back
 * classes (and short breaks of 10 min or less) are one quiet block; a longer free gap between classes rings normally.
 *
 * Off by default; needs the one-time "Do Not Disturb access" grant (there's a button in the College tab). It never
 * touches a DND the owner set themselves, and never while a call is in progress. The timetable it reads is the one SRM
 * Academia already synced to this phone — nothing new leaves the device. Boundaries are re-armed every hour by the SRM
 * sync and after a reboot, and a daily 04:30 alarm recomputes for the new day.
 */
object LectureSilencer {
    private const val PREFS = "paa_lecture_dnd"
    private const val KEY_ON = "enabled"
    private const val KEY_SAVED_FILTER = "saved_filter"   // the interruption filter we interrupted, to restore after
    private const val KEY_WE_SET = "we_set"               // true only while our DND is the one in force
    const val ACTION_ENTER = "com.paa.assistant.LECTURE_DND_ENTER"
    const val ACTION_EXIT = "com.paa.assistant.LECTURE_DND_EXIT"
    const val ACTION_REARM = "com.paa.assistant.LECTURE_DND_REARM"
    private const val CHANNEL = "paa_lecture_dnd"
    private const val NOTIF_ID = 920_001
    private const val REQ_BASE = 920_010     // enter/exit pairs: REQ_BASE + i*2 (+1)
    private const val REQ_REARM = 920_009
    private const val MAX_BLOCKS = 12         // cancel range covers this many blocks
    private const val GAP_MS = 10 * 60_000L   // classes <= 10 min apart are one quiet block (short breaks stay silent)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun isEnabled(ctx: Context) = prefs(ctx).getBoolean(KEY_ON, false)
    fun hasPolicyAccess(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ON, on).apply()
        if (on) reschedule(ctx)
        else { cancelAll(ctx); if (prefs(ctx).getBoolean(KEY_WE_SET, false)) unsilence(ctx) }
    }

    /** Today's class hours merged into quiet blocks (start,end epoch ms). Empty when there are no classes today. */
    fun blocksToday(ctx: Context, now: Long = System.currentTimeMillis()): List<Pair<Long, Long>> {
        val date = Srm.isoOf(now)
        if (Srm.day(ctx, date)?.noClasses == true) return emptyList()
        val spans = Srm.classes(ctx, date).mapNotNull { c ->
            val s = Srm.at(date, c.start); val e = Srm.at(date, c.end)
            if (s != null && e != null && e > s) s to e else null
        }
        return mergeSpans(spans)
    }

    /** Class time spans → non-overlapping quiet blocks, with gaps of [GAP_MS] or less swallowed. Pure, for tests. */
    fun mergeSpans(spans: List<Pair<Long, Long>>): List<Pair<Long, Long>> {
        val sorted = spans.sortedBy { it.first }
        if (sorted.isEmpty()) return emptyList()
        val merged = ArrayList<Pair<Long, Long>>()
        var cur = sorted[0]
        for (sp in sorted.drop(1)) {
            cur = if (sp.first - cur.second <= GAP_MS) cur.first to maxOf(cur.second, sp.second)
            else { merged += cur; sp }
        }
        merged += cur
        return merged
    }

    /** Arm exact alarms for today's remaining block boundaries; silence right now if we're mid-class. Idempotent. */
    fun reschedule(ctx: Context) {
        cancelAll(ctx)
        val am = ctx.getSystemService(AlarmManager::class.java)
        setExact(ctx, am, nextDaily(4, 30), ACTION_REARM, REQ_REARM)   // recompute for the new day
        if (!isEnabled(ctx)) { if (prefs(ctx).getBoolean(KEY_WE_SET, false)) unsilence(ctx); return }
        val now = System.currentTimeMillis()
        var insideNow = false
        blocksToday(ctx, now).take(MAX_BLOCKS).forEachIndexed { i, (start, end) ->
            if (now in start until end) insideNow = true
            if (start > now) setExact(ctx, am, start, ACTION_ENTER, REQ_BASE + i * 2)
            if (end > now) setExact(ctx, am, end, ACTION_EXIT, REQ_BASE + i * 2 + 1)
        }
        // started mid-class (just enabled, or rebooted during a lecture): silence immediately
        if (insideNow && !prefs(ctx).getBoolean(KEY_WE_SET, false)) silence(ctx)
        // between classes with our DND still on from a previous block (e.g. an EXIT alarm was dropped): restore
        if (!insideNow && prefs(ctx).getBoolean(KEY_WE_SET, false)) unsilence(ctx)
    }

    /** Enter DND for a class. No-op unless enabled, granted, not on a call, and the phone is on normal (owner's own DND is left alone). */
    fun silence(ctx: Context) {
        if (!isEnabled(ctx) || !hasPolicyAccess(ctx)) return
        val am = ctx.getSystemService(AudioManager::class.java)
        if (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val cur = nm.currentInterruptionFilter
        if (!prefs(ctx).getBoolean(KEY_WE_SET, false)) {
            // only step in from "everything through" — never override a DND the owner chose
            if (cur != NotificationManager.INTERRUPTION_FILTER_ALL && cur != NotificationManager.INTERRUPTION_FILTER_UNKNOWN) return
            prefs(ctx).edit().putInt(KEY_SAVED_FILTER, cur).putBoolean(KEY_WE_SET, true).apply()
        }
        runCatching { nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY) }
        val until = blocksToday(ctx).firstOrNull { System.currentTimeMillis() in it.first until it.second }?.second
        notifySilenced(ctx, until)
    }

    /** Leave DND: restore the filter that was in force before, and clear the notice. */
    fun unsilence(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (prefs(ctx).getBoolean(KEY_WE_SET, false) && hasPolicyAccess(ctx)) {
            val saved = prefs(ctx).getInt(KEY_SAVED_FILTER, NotificationManager.INTERRUPTION_FILTER_ALL)
            runCatching { nm.setInterruptionFilter(if (saved == 0) NotificationManager.INTERRUPTION_FILTER_ALL else saved) }
        }
        prefs(ctx).edit().putBoolean(KEY_WE_SET, false).apply()
        nm.cancel(NOTIF_ID)
    }

    private fun notifySilenced(ctx: Context, until: Long?) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Silent during class", NotificationManager.IMPORTANCE_LOW).apply {
            description = "A quiet note while PA has your phone on Do-Not-Disturb for a lecture"
            setShowBadge(false)
        })
        val ends = until?.let { SimpleDateFormat("h:mm a", Locale.ENGLISH).format(Date(it)) }
        val ring = PendingIntent.getBroadcast(ctx, REQ_BASE - 1,
            Intent(ctx, LectureDndReceiver::class.java).setAction(ACTION_EXIT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        nm.notify(NOTIF_ID, NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(com.paa.assistant.R.drawable.ic_stat_paa).setColor(0xFFFF6A1F.toInt())
            .setContentTitle("🔕 Silenced for class")
            .setContentText(ends?.let { "Back to normal at $it. Alarms and repeat callers still ring." } ?: "Back to normal when class ends.")
            .setOngoing(true).setShowWhen(false).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, "Ring now", ring)
            .build())
    }

    /** End of the current (or, between classes, the next) block today — for "remind me after class". Null if none left today. */
    fun classEndAfter(ctx: Context, now: Long = System.currentTimeMillis()): Long? =
        blocksToday(ctx, now).firstOrNull { it.second > now }?.second

    private fun nextDaily(hour: Int, min: Int): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, min); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
    }.timeInMillis

    private fun cancelAll(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        cancel(ctx, am, ACTION_REARM, REQ_REARM)
        for (i in 0 until MAX_BLOCKS) {
            cancel(ctx, am, ACTION_ENTER, REQ_BASE + i * 2)
            cancel(ctx, am, ACTION_EXIT, REQ_BASE + i * 2 + 1)
        }
    }

    private fun cancel(ctx: Context, am: AlarmManager, action: String, req: Int) {
        PendingIntent.getBroadcast(ctx, req, Intent(ctx, LectureDndReceiver::class.java).setAction(action),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)?.let { am.cancel(it); it.cancel() }
    }

    private fun setExact(ctx: Context, am: AlarmManager, at: Long, action: String, req: Int) {
        val pi = PendingIntent.getBroadcast(ctx, req, Intent(ctx, LectureDndReceiver::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        runCatching {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms())
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }
}

/** Fires at class boundaries (and a daily re-arm) to flip DND on and off. */
class LectureDndReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            LectureSilencer.ACTION_ENTER -> LectureSilencer.silence(ctx)
            LectureSilencer.ACTION_EXIT -> LectureSilencer.unsilence(ctx)
            else -> LectureSilencer.reschedule(ctx)   // REARM / boot
        }
    }
}
