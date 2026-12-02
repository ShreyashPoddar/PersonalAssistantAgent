package com.paa.assistant.core.reminders

import android.content.Context

/** Per-task "no alarm": its due reminder is a normal heads-up notification instead of a ringing alarm. */
object TaskAlarm {
    private const val PREFS = "paa_task_alarm"
    fun setNoAlarm(ctx: Context, taskId: Long, noAlarm: Boolean) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val s = p.getStringSet("no_alarm", emptySet())!!.toMutableSet()
        if (noAlarm) s.add(taskId.toString()) else s.remove(taskId.toString())
        p.edit().putStringSet("no_alarm", s).apply()
    }
    fun noAlarm(ctx: Context, taskId: Long): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet("no_alarm", emptySet())!!.contains(taskId.toString())
}
