package com.paa.assistant.services

import android.app.KeyguardManager
import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Log
import com.paa.assistant.ui.overlay.ScreenTaskActivity
import com.paa.assistant.ui.overlay.VoiceOverlayActivity

/**
 * Session service referenced by voice_interaction_service.xml. Holding the power button (or the assist gesture):
 *  - phone locked / screen was off → the "Oyee PA" listener, over the lock screen;
 *  - phone unlocked → read the app on screen, find the task, schedule it ([ScreenTaskActivity]).
 *    No readable text (screen reading off, a secure app, home screen) → the listener instead.
 */
class AssistantSessionService : VoiceInteractionSessionService() {

    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AssistantSession(this)

    private class AssistantSession(context: Context) : VoiceInteractionSession(context) {
        private val main = Handler(Looper.getMainLooper())
        private var waiting = false
        private var done = false

        override fun onShow(args: Bundle?, showFlags: Int) {
            super.onShow(args, showFlags)
            done = false
            val locked = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
            val canRead = ScreenText.enabled(context) && com.paa.assistant.core.shield.A11yToggle.isEnabled(context) &&
                (showFlags and SHOW_WITH_ASSIST) != 0
            Log.i(TAG, "Assist session shown (locked=$locked, read=$canRead)")
            if (locked || !canRead) { openListener(); return }
            // Unlocked: Android sends the screen's text next (onHandleAssist); don't wait forever for it
            waiting = true
            main.postDelayed({ if (waiting) { waiting = false; openListener() } }, 1500)
        }

        @Deprecated("Deprecated in Java")
        override fun onHandleAssist(data: Bundle?, structure: AssistStructure?, content: AssistContent?) {
            if (!waiting) return
            waiting = false
            val pkg = structure?.activityComponent?.packageName
            val text = if (ScreenText.blocked(pkg)) "" else ScreenText.extract(structure)
            if (text.length < 15) { openListener(); return }
            open(Intent(context, ScreenTaskActivity::class.java)
                .putExtra(ScreenTaskActivity.EXTRA_TEXT, text)
                .putExtra(ScreenTaskActivity.EXTRA_PKG, pkg))
        }

        private fun openListener() = open(Intent(context, VoiceOverlayActivity::class.java).putExtra("auto_listen", true))

        private fun open(intent: Intent) {
            if (done) return
            done = true
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                startAssistantActivity(intent)
            } catch (e: Exception) {
                // Some OEM builds refuse assistant activities; start it as a normal activity instead
                Log.w(TAG, "startAssistantActivity failed (${e.javaClass.simpleName}); using startActivity")
                try { context.startActivity(intent) } catch (e2: Exception) {
                    Log.e(TAG, "Could not open PAA: ${e2.javaClass.simpleName}")
                }
            }
            // Hiding immediately can cancel the launch on some devices; give it a moment
            main.postDelayed({ hide() }, 700)
        }
    }

    private companion object {
        const val TAG = "PAA_Assist"
    }
}
