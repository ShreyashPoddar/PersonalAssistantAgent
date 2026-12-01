package com.paa.assistant.core.shell

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Receives the phone-powers helper's Binder (checked against the secret PAA started it with). */
class PowersBinderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.paa.assistant.POWERS_BINDER") return
        val extras = intent.extras ?: return
        PhonePowers.onBinder(context.applicationContext, extras.getBinder("binder"), extras.getString("token"))
    }
}
