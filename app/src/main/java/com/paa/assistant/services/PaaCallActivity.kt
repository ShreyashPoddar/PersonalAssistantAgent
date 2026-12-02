package com.paa.assistant.services

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.DisconnectCause
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.paa.assistant.core.reminders.ReminderScheduler
import com.paa.assistant.core.router.LocalTaskParser
import com.paa.assistant.ui.theme.PAATheme
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * The answered "PAA calls you" call.
 *  - A reminder call (it has a task) reads the task aloud and takes "done / snooze 30 minutes / call me again at 6".
 *  - A plain "call me now" is a real two-way chat with PA: a quick greeting, then it just listens and talks back
 *    (the laptop AI), turn after turn, until you say bye — no "say done" scaffolding.
 * Both reuse ONE on-device recognizer across turns (no rebuild lag) and listen again the instant PA finishes talking.
 */
class PaaCallActivity : ComponentActivity() {
    private val status = mutableStateOf("")
    private val heard = mutableStateOf("")
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var onDevice = false
    private var convo = false
    private var turns = 0
    private var ending = false
    private lateinit var call: PaaCallService.PaaConnection

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        WakeListenerService.pauseForPopup(this)  // this call needs the microphone
        val c = PaaCallService.current
        if (c == null) { finish(); return }
        call = c
        if (!intent.getBooleanExtra(EXTRA_ANSWER, true)) {
            ReminderScheduler.snooze(this, call.taskId, call.title, 10)   // declined → a normal reminder in 10 min
            call.end(DisconnectCause.REJECTED); finish(); return
        }
        if (call.state != android.telecom.Connection.STATE_ACTIVE) call.setActive()
        // a bare "call me now" has no real reminder content → a free conversation, not a task prompt
        convo = call.taskId <= 0L || call.title.isBlank() || call.title.equals("Call from PA", true) || call.title.equals("Call from PAA", true)
        status.value = if (convo) "PA is calling" else call.title

        setContent {
            PAATheme {
                Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("📞 PA", fontSize = 28.sp)
                    Text(if (convo) "On a call with PA" else call.title, fontSize = 22.sp, modifier = Modifier.padding(16.dp))
                    if (heard.value.isNotBlank()) Text("“${heard.value}”", fontSize = 15.sp, modifier = Modifier.padding(bottom = 8.dp))
                    Text(status.value, fontSize = 15.sp)
                    if (!convo) {
                        Button(onClick = { finishTask(call, "done") }, modifier = Modifier.padding(top = 24.dp)) { Text("Done") }
                        Button(onClick = { finishTask(call, "snooze 10") }) { Text("⏱ 10 min later") }
                    }
                    Button(onClick = { hangUp(call) }, modifier = Modifier.padding(top = if (convo) 24.dp else 0.dp)) { Text("Hang up") }
                }
            }
        }

        tts = TextToSpeech(this) { ok ->
            if (ok != TextToSpeech.SUCCESS) return@TextToSpeech
            tts?.language = Locale("en", "IN")
            val opening = if (convo) "Hey, it's PA. What's up?"
                          else "Reminder: ${call.title}. Say done, snooze, or call me again at a time."
            speakThen(opening) { listen() }
        }
    }

    /** Speak [text]; run [then] when PA finishes (so it listens right after talking). */
    private fun speakThen(text: String, then: () -> Unit) {
        status.value = text
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onError(id: String?) { runOnUiThread { then() } }
            override fun onDone(id: String?) { runOnUiThread { then() } }
        })
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "u")
    }

    /** One recognizer, reused every turn (rebuilding it per turn was the main lag). */
    private fun listen() {
        if (ending || isFinishing) return
        status.value = "🎙️ Listening…"
        if (recognizer == null) {
            onDevice = android.os.Build.VERSION.SDK_INT >= 33 &&
                runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(this) }.getOrDefault(false)
            recognizer = (if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                          else SpeechRecognizer.createSpeechRecognizer(this)).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onResults(r: Bundle?) =
                        onSaid(r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty())
                    override fun onPartialResults(p: Bundle?) {
                        p?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { heard.value = it }
                    }
                    override fun onError(error: Int) {
                        if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) { runCatching { recognizer?.destroy() }; recognizer = null }
                        if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) { listen(); return }  // silence: keep the line open
                        onSaid("")
                    }
                    override fun onReadyForSpeech(p: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(v: Float) {}
                    override fun onBufferReceived(b: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onEvent(t: Int, p: Bundle?) {}
                })
            }
        }
        heard.value = ""
        runCatching {
            recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                // quicker turn-taking, but enough that a short pause mid-sentence doesn't cut you off
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 900L))
        }.onFailure { listen() }
    }

    private fun onSaid(said: String) {
        if (convo) converse(said) else act(call, said)
    }

    /** Free chat: PA answers through the laptop (SelfChatInbox → owner chat), then listens again. */
    private fun converse(said: String) {
        val s = said.trim()
        heard.value = s
        if (s.isBlank()) { listen(); return }   // didn't catch it — stay on the line
        if (turns++ > 40 || Regex("\\b(bye|good ?bye|that'?s all|thats all|bas|khatam|ok thanks|thank you bye|rakhta hoon|rakhti hoon|hang up|cut)\\b", RegexOption.IGNORE_CASE).containsMatchIn(s.lowercase())) {
            ending = true
            speakThen(if (Regex("thank", RegexOption.IGNORE_CASE).containsMatchIn(s)) "Anytime. Bye!" else "Okay, bye!") { hangUp(call) }
            return
        }
        lifecycleScope.launch {
            status.value = "💭…"
            val inbox = dagger.hilt.android.EntryPointAccessors.fromApplication(applicationContext, InboxEntryPoint::class.java).inbox()
            val answer = kotlinx.coroutines.CompletableDeferred<String>()
            launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { inbox.handle(s) { answer.complete(it) } }.onFailure { answer.complete("Hmm, I couldn't do that just now.") } }
            val reply = kotlinx.coroutines.withTimeoutOrNull(20_000) { answer.await() } ?: "Sorry, that took too long. Say it again?"
            speakThen(reply) { listen() }
        }
    }

    /** Reminder call: done / snooze / call-again, and anything else is a quick question answered out loud. */
    private fun act(call: PaaCallService.PaaConnection, said: String) {
        val s = said.lowercase()
        heard.value = said
        val cmd = s.isBlank() || Regex("\\b(done|ho gaya|ho gya|kar diya|finished|complete|snooze|later|baad me|min|minute|ghante|hour|call me (again )?(at|by)|baje|bye|that's all|thats all|bas|ok thanks|thank you|nothing)\\b").containsMatchIn(s)
        if (!cmd && turns < 6) {
            turns++
            lifecycleScope.launch {
                status.value = "💭 $said"
                val inbox = dagger.hilt.android.EntryPointAccessors.fromApplication(applicationContext, InboxEntryPoint::class.java).inbox()
                val answer = kotlinx.coroutines.CompletableDeferred<String>()
                launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { inbox.handle(said) { answer.complete(it) } } }
                val reply = kotlinx.coroutines.withTimeoutOrNull(20_000) { answer.await() } ?: "Okay, noted."
                speakThen("$reply Anything else?") { listen() }
            }
            return
        }
        finishTask(call, s)
    }

    private fun finishTask(call: PaaCallService.PaaConnection, s0: String) {
        ending = true
        val s = s0.lowercase()
        val repo = dagger.hilt.android.EntryPointAccessors.fromApplication(applicationContext, RepositoryEntryPoint::class.java).repository()
        lifecycleScope.launch {
            val reply = when {
                Regex("\\b(bye|that's all|thats all|bas|ok thanks|thank you|nothing)\\b").containsMatchIn(s) -> "Okay, bye!"
                Regex("\\b(done|ho gaya|ho gya|kar diya|finished|complete)").containsMatchIn(s) -> { repo.completeTask(call.taskId); "Great, marked done." }
                Regex("call me (again )?(at|by)|baje").containsMatchIn(s) && LocalTaskParser().resolveWhen(s) != null -> {
                    val at = LocalTaskParser().resolveWhen(s)!!
                    repo.getTaskById(call.taskId)?.let { repo.updateTask(it.copy(dueTimestamp = at)) }
                    "Okay, I'll call you again at " + java.text.SimpleDateFormat("h:mm a", Locale.ENGLISH).format(java.util.Date(at)) + "."
                }
                else -> {
                    val minutes = Regex("(\\d+)\\s*(min|minute|ghante|hour)").find(s)?.let { m ->
                        m.groupValues[1].toInt() * if (m.groupValues[2].startsWith("h") || m.groupValues[2] == "ghante") 60 else 1
                    } ?: 10
                    ReminderScheduler.snooze(this@PaaCallActivity, call.taskId, call.title, minutes)
                    "Okay, I'll remind you in $minutes minutes."
                }
            }
            speakThen(reply) { hangUp(call) }
        }
    }

    private fun hangUp(call: PaaCallService.PaaConnection) {
        ending = true
        runCatching { recognizer?.cancel() }
        call.end(DisconnectCause.LOCAL)
        finish()
    }

    override fun onDestroy() {
        WakeListenerService.resumeAfterPopup(this)
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_ANSWER = "answer"
        fun intent(context: Context, answer: Boolean) =
            Intent(context, PaaCallActivity::class.java).putExtra(EXTRA_ANSWER, answer).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
interface InboxEntryPoint {
    fun inbox(): SelfChatInbox
}
