package com.paa.assistant.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** App updated or phone restarted: "Oyee PA" tries to listen again (or asks for one tap if Android won't allow it). */
class WakeRestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED && intent.action != Intent.ACTION_BOOT_COMPLETED) return
        WakeListenerService.startIfEnabled(context)
    }
}
