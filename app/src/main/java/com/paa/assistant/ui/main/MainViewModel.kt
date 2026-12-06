package com.paa.assistant.ui.main

import com.paa.assistant.core.privacy.PrivacyGuard
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.paa.assistant.core.ai.GeminiClient
import com.paa.assistant.core.ai.GeminiToolCall
import com.paa.assistant.core.router.ExecutionRoute
import com.paa.assistant.core.router.IntentRouter
import com.paa.assistant.core.router.LocalIntent
import com.paa.assistant.core.router.LocalParseResult
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.data.repository.TaskRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

import android.net.Uri
import com.paa.assistant.core.calendar.CalendarManager
import com.paa.assistant.core.location.GeofenceManager
import com.paa.assistant.core.storage.StorageManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@HiltViewModel
class MainViewModel @Inject constructor(
    private val repository: TaskRepository,
    private val localExecutor: com.paa.assistant.core.router.LocalCommandExecutor,
    private val localLlm: com.paa.assistant.core.ai.LocalLlm,
    private val speechManager: com.paa.assistant.core.audio.SpeechManager,
    private val router: IntentRouter,
    private val geminiClient: GeminiClient,
    private val storageManager: StorageManager,
    private val calendarManager: CalendarManager,
    private val geofenceManager: GeofenceManager,
    private val executor: com.paa.assistant.core.agent.Executor,
    private val moneyDao: com.paa.assistant.data.db.MoneyDao,
    private val phoneAsk: com.paa.assistant.core.brain.PhoneAskRunner,
    private val chatHistory: com.paa.assistant.data.db.ChatHistoryDao,
) : ViewModel() {

    val pendingTasks = repository.observePendingTasks()
    val memoryFacts = repository.observeAllFacts()
    val indexedFiles = repository.observeAllFiles()

    private val _isProcessing = MutableStateFlow(false)
    val isProcessing: StateFlow<Boolean> = _isProcessing.asStateFlow()

    private val _aiResponse = MutableStateFlow<String?>(null)
    val aiResponse: StateFlow<String?> = _aiResponse.asStateFlow()

    fun aiStats(): String = localLlm.lastStats
    fun aiBench(): String? = localLlm.benchSummary()
    private val agentPrefs get() = repository.context.getSharedPreferences("paa_agent", android.content.Context.MODE_PRIVATE)
    /** P5-T2 switch (same key as AgentSettings.taskGate). */
    /** The owner's "Me" context — everything PAA knows about them (shown in the app; sent only to their laptop). */
    suspend fun ownerContext(): String = com.paa.assistant.core.brain.OwnerContext.build(repository.context, repository)

    fun taskGateOn(): Boolean = agentPrefs.getBoolean("task_gate", false)
    fun setTaskGate(on: Boolean) = agentPrefs.edit().putBoolean("task_gate", on).apply()

    // ── VOICE LOCK ENROLMENT ──────────────────────────────────────────────────

    /** Phrases the owner reads: "Oyee P A" with speech after it, like real use, plus normal sentences. */
    val enrolPhrases = listOf(
        "Oyee P A, remind me to call mom at 5",
        "Oyee P A, kal subah 9 baje class hai",
        "Oyee P A, what is my next task",
        "Oyee P A, notes bhej dena yaad dilana",
        "Oyee P A, Shreya di ko message karo ki main late hoon",
        "Oyee P A, set an alarm for 7 in the morning",
        "Mera naam Shreyash hai aur main PAA use karta hoon",
        "Tomorrow I have to submit the assignment before evening",
    )

    /** What the enrolment / test dialog shows; null = closed. */
    data class EnrolPrompt(
        val title: String, val sentence: String?, val status: String,
        val recordLabel: String?, val skipLabel: String?
    )

    private val _enrolPrompt = MutableStateFlow<EnrolPrompt?>(null)
    val enrolPrompt: StateFlow<EnrolPrompt?> = _enrolPrompt.asStateFlow()

    private enum class EnrolPhase { OWNER, OTHERS, TEST }
    private var enrolPhase = EnrolPhase.OWNER
    private val ownerPrints = MutableList<FloatArray?>(enrolPhrases.size) { null }
    private var enrolIndex = 0
    private val otherPrints = mutableListOf<FloatArray>()
    private var recording = false

    private val MAX_OTHERS = 3

    fun voiceLockOn(): Boolean = com.paa.assistant.core.audio.VoicePrint.isOn(repository.context)

    fun setVoiceLock(on: Boolean) {
        com.paa.assistant.core.audio.VoicePrint.setOn(repository.context, on)
        restartWakeListener()
    }

    fun startEnrolment() {
        for (i in ownerPrints.indices) ownerPrints[i] = null
        otherPrints.clear()
        enrolIndex = 0
        enrolPhase = EnrolPhase.OWNER
        com.paa.assistant.services.WakeListenerService.pauseForPopup(repository.context)  // free the microphone
        showOwnerStep("Quiet room, phone held like a call. Tap Record, then read the sentence in your normal voice.")
    }

    /** "Test a voice": anyone speaks for 4 s and sees whether the voice lock would let them in. */
    fun startVoiceTest() {
        enrolPhase = EnrolPhase.TEST
        com.paa.assistant.services.WakeListenerService.pauseForPopup(repository.context)
        _enrolPrompt.value = EnrolPrompt(
            "Test a voice", "Oyee P A, what is my next task",
            "Tap Record and read the sentence. Try it yourself, then let someone else try.", "🎙️ Record (4 s)", null
        )
    }

    fun cancelEnrolment() {
        _enrolPrompt.value = null
        com.paa.assistant.services.WakeListenerService.resumeAfterPopup(repository.context)
    }

    /** The dialog's second button: in the "others" step it finishes without (more) other voices. */
    fun skipEnrolStep() {
        if (enrolPhase == EnrolPhase.OTHERS) finishEnrolment() else cancelEnrolment()
    }

    private fun showOwnerStep(status: String) {
        val done = ownerPrints.count { it != null }
        _enrolPrompt.value = EnrolPrompt(
            "Teach PAA your voice (${done + 1}/${enrolPhrases.size})", enrolPhrases[enrolIndex], status,
            "🎙️ Record (4 s)", "Cancel"
        )
    }

    private fun showOthersStep(status: String) {
        _enrolPrompt.value = EnrolPrompt(
            "Check that others are rejected (${otherPrints.size}/$MAX_OTHERS)", enrolPhrases[2], status,
            "🎙️ Record someone else", if (otherPrints.isEmpty()) "Skip (less safe)" else "Finish"
        )
    }

    private fun status(s: String) { _enrolPrompt.value = _enrolPrompt.value?.copy(status = s) }

    /** Records 4 s and turns it into a voiceprint; the audio is discarded right away. */
    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun recordPrint(): Triple<FloatArray?, Int, String?> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val ctx = repository.context
            val model = com.paa.assistant.core.audio.VoskEngine(ctx).loadModel()
                ?: return@withContext Triple(null, 0, "Speech model not ready — try again in a moment.")
            val spk = com.paa.assistant.core.audio.VoicePrint.speakerModel(ctx)
                ?: return@withContext Triple(null, 0, "Voice model not ready — try again in a moment.")
            val rate = 16000
            val pcm = ShortArray(rate * 4)
            // Same microphone setting as the "Oyee PA" listener, so enrolment and real use sound alike
            val rec = android.media.AudioRecord(
                com.paa.assistant.services.WakeListenerService.MIC_SOURCE, rate,
                android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, rate
            )
            var got = 0
            try {
                rec.startRecording()
                while (got < pcm.size) { val n = rec.read(pcm, got, minOf(1600, pcm.size - got)); if (n <= 0) break; got += n }
            } finally { runCatching { rec.stop() }; rec.release() }
            val audio = pcm.copyOf(got)
            val (print, frames) = com.paa.assistant.core.audio.VoicePrint.of(model, spk, audio, ctx,
                // "Test a voice" compares with the saved print, so use its kind; enrolment uses the strongest available
                if (enrolPhase == EnrolPhase.TEST) com.paa.assistant.core.audio.VoicePrint.load(ctx)?.size else null) ?: (null to 0)
            val problem = com.paa.assistant.core.audio.VoiceCalibration.recordingProblem(audio, frames)
                ?: if (print == null) "Couldn't read a voice from that — try again." else null
            java.util.Arrays.fill(pcm, 0)
            Triple(print, frames, problem)
        }

    fun recordEnrolPhrase() {
        if (recording || _enrolPrompt.value == null) return
        recording = true
        viewModelScope.launch {
            try {
                status("🎙️ Listening… read it now")
                val (print, _, problem) = recordPrint()
                if (problem != null || print == null) { status(problem ?: "Try again."); return@launch }
                when (enrolPhase) {
                    EnrolPhase.OWNER -> addOwnerSample(print)
                    EnrolPhase.OTHERS -> {
                        otherPrints += print
                        if (otherPrints.size >= MAX_OTHERS) finishEnrolment()
                        else showOthersStep("✅ Got it. Another person (or another try from them), or Finish.")
                    }
                    EnrolPhase.TEST -> testResult(print)
                }
            } finally { recording = false }
        }
    }

    private fun addOwnerSample(print: FloatArray) {
        val cal = com.paa.assistant.core.audio.VoiceCalibration
        val vp = com.paa.assistant.core.audio.VoicePrint
        val earlier = ownerPrints.filterNotNull()
        // From the 3rd sample on, a sample unlike the earlier ones is re-recorded at once (noise, another speaker)
        if (earlier.size >= 2 && vp.similarity(print, vp.average(earlier)) < cal.limits(print.size).minAgreement - 0.10) {
            showOwnerStep("That didn't sound like your earlier samples (noise, or a different voice?). Read it again, same distance as before.")
            return
        }
        ownerPrints[enrolIndex] = print
        val next = ownerPrints.indexOfFirst { it == null }
        if (next >= 0) {
            enrolIndex = next
            showOwnerStep("✅ Got it. Next one:")
            return
        }
        // All read: any sample that disagrees with the rest is read again
        val all = ownerPrints.filterNotNull()
        cal.outlier(all)?.let { bad ->
            ownerPrints[bad] = null
            enrolIndex = bad
            showOwnerStep("One sample didn't match the others — please read this one again.")
            return
        }
        enrolPhase = EnrolPhase.OTHERS
        showOthersStep(
            "Your voice is recorded. Now hand the phone to someone else (or play a video of someone talking) " +
                "and tap Record. This checks that other voices are rejected and sets how strict PAA is."
        )
    }

    private fun finishEnrolment() {
        val cal = com.paa.assistant.core.audio.VoiceCalibration
        val vp = com.paa.assistant.core.audio.VoicePrint
        val all = ownerPrints.filterNotNull()
        val owner = vp.average(all)
        val r = cal.calibrate(cal.leaveOneOut(all), otherPrints.filter { it.size == owner.size }.map { vp.similarity(it, owner) }, cal.limits(owner.size))
        if (r.problem != null) {
            // Not saved: a lock that can't tell the owner from others is worse than none
            _enrolPrompt.value = EnrolPrompt("Voice lock not turned on", null, r.problem, null, "Close")
            enrolPhase = EnrolPhase.TEST  // the close button just closes
            return
        }
        vp.save(repository.context, owner, r.threshold)
        _enrolPrompt.value = null
        _aiResponse.value = "🔐 Voice lock is on. Your samples matched at %.2f or better; PAA needs %.2f".format(r.ownerMin, r.threshold) +
            (r.impostorMax?.let { ", the other voice(s) scored at most %.2f.".format(it) } ?: ". No other voice was tested — use \"Test a voice\" with someone.") +
            " Payments still always need your fingerprint."
        otherPrints.clear()
        restartWakeListener()
    }

    private fun testResult(print: FloatArray) {
        val vp = com.paa.assistant.core.audio.VoicePrint
        val owner = vp.load(repository.context)
        if (owner == null) { status("Enrol your voice first."); return }
        val score = vp.similarity(print, owner)
        val needed = vp.threshold(repository.context)
        status(
            if (score >= needed) "✅ Accepted as you — match %.2f (needs %.2f).".format(score, needed)
            else "⛔ Rejected — match %.2f (needs %.2f).".format(score, needed)
        )
    }

    private fun restartWakeListener() {
        val ctx = repository.context
        com.paa.assistant.services.WakeListenerService.stop(ctx)
        com.paa.assistant.services.WakeListenerService.startIfEnabled(ctx)
    }

    /** This app's memory (PSS), as Android counts it when deciding what to kill. */
    fun memoryMb(): Int = runCatching {
        val am = repository.context.getSystemService(android.app.ActivityManager::class.java)
        am.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))[0].totalPss / 1024
    }.getOrDefault(-1)

    fun completeTask(taskId: Long) {
        viewModelScope.launch {
            repository.completeTask(taskId)
        }
    }

    fun deleteTask(taskId: Long) {
        viewModelScope.launch {
            repository.deleteTask(taskId)
        }
    }

    fun createOrUpdateTask(task: TaskEntity) {
        viewModelScope.launch {
            if (task.id == 0L) {
                repository.createTask(task)
            } else {
                repository.updateTask(task)
            }
        }
    }

    fun addFact(topic: String, content: String) {
        viewModelScope.launch {
            repository.saveFact(topic, content)
        }
    }

    /** "Forget all" (after the owner confirmed in the memory card): every fact is deleted for real. */
    fun deleteAllFacts() {
        viewModelScope.launch { repository.deleteAllFacts() }
    }

    fun deleteFact(factId: Long) {
        viewModelScope.launch {
            repository.deleteFact(factId)
        }
    }

    fun clearAiResponse() {
        _aiResponse.value = null
    }

    fun indexDirectory(uri: Uri) {
        viewModelScope.launch {
            _isProcessing.value = true
            try {
                val count = storageManager.indexDirectoryTree(uri)
                _aiResponse.value = "Successfully indexed $count file(s) from selected folder into local PAA memory!"
            } catch (e: Exception) {
                _aiResponse.value = "Failed to index folder: ${e.message}"
            } finally {
                _isProcessing.value = false
            }
        }
    }

    private val _localAiInstalled = kotlinx.coroutines.flow.MutableStateFlow(localLlm.installedModelLooksValid())
    val localAiInstalled: kotlinx.coroutines.flow.StateFlow<Boolean> = _localAiInstalled
    private val _importingModel = kotlinx.coroutines.flow.MutableStateFlow(false)
    val importingModel: kotlinx.coroutines.flow.StateFlow<Boolean> = _importingModel

    /** Copies the picked Gemma model file into the app so chats are understood on-device. */
    fun importModel(uri: Uri) {
        viewModelScope.launch {
            _importingModel.value = true
            com.paa.assistant.services.DetectionLog.add("diagnostics", "Install local AI", "⏳ installing… (2–4 min for 3 GB)")
            val error = localLlm.importModel(uri)
            _importingModel.value = false
            _localAiInstalled.value = localLlm.installedModelLooksValid()
            val result = error?.let { "❌ $it" } ?: "✅ Local AI installed. Tap 🔬 Test local AI to check it runs."
            com.paa.assistant.services.DetectionLog.add("diagnostics", "Install local AI", result)
            _aiResponse.value = result
        }
    }

    fun clearChatTasks() {
        viewModelScope.launch {
            val n = repository.deleteAllChatTasks()
            _aiResponse.value = "Removed $n task(s) that were auto-detected from chats."
        }
    }

    /** Loads the on-device model and runs a tiny prompt, logging the outcome (survives a crash). */
    fun testLocalAi() {
        viewModelScope.launch {
            com.paa.assistant.services.DetectionLog.add("diagnostics", "Test local AI", "⏳ testing…")
            _aiResponse.value = "Testing local AI… (first load can take up to a minute)"
            val result = localLlm.selfTest()
            com.paa.assistant.services.DetectionLog.add("diagnostics", "Test local AI", result)
            _aiResponse.value = result
        }
    }

    /** Asks Android to download the on-device English (India) speech model. */
    fun downloadOfflineSpeech() {
        _aiResponse.value = speechManager.downloadOfflineModel()
    }

    /** A bulk delete/complete waiting for "yes" (anything else cancels it). */
    private var pendingBulk: com.paa.assistant.core.router.BulkTasks? = null

    fun processCommand(input: String, skipBrain: Boolean = false) {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return
        pendingBulk?.let { bulk ->
            pendingBulk = null
            viewModelScope.launch {
                _aiResponse.value = if (com.paa.assistant.core.router.BulkTasks.isYes(trimmed)) bulk.done(repository.applyBulk(bulk))
                    else "Okay, I left your tasks as they are."
            }
            return
        }
        com.paa.assistant.core.shop.Shopper.addLastCompare(repository.context, trimmed) { msg -> _aiResponse.value = msg }?.let {
            _aiResponse.value = it
            return
        }
        // "call me at 7 and remind me to study": PAA rings the owner at that time
        if (skipBrain) com.paa.assistant.core.skills.RingMe.parse(trimmed)?.let { rest ->
            viewModelScope.launch { _aiResponse.value = com.paa.assistant.core.skills.RingMe.schedule(repository.context, repository, rest) }
            return
        }
        // "call Rahul and tell him …" (AI call) / "allow AI calls to Rahul" — rules, before the brain (P4-T6)
        // AI calls / allow list via phone rules only when the laptop's AI didn't handle it (redirects stay rule-based)
        if (skipBrain && (com.paa.assistant.core.skills.CallRequests.parseAiCall(trimmed) != null || com.paa.assistant.core.skills.CallRequests.parseAllow(trimmed) != null) ||
            com.paa.assistant.core.skills.GuestCalls.parseRedirect(trimmed) != null) {
            viewModelScope.launch {
                _aiResponse.value = com.paa.assistant.core.skills.CallCommands.handle(repository.context, trimmed) { a ->
                    executor.submit(a, com.paa.assistant.core.agent.CommandSource.OWNER_UI) } ?: return@launch
            }
            return
        }
        // "remember that …" / "what do you remember" / "forget …": the owner's facts, handled on the phone (P5-T6)
        if (skipBrain && com.paa.assistant.core.brain.PersonalMemory.parse(trimmed) != null) {
            viewModelScope.launch { repository.memoryCommand(trimmed)?.let { _aiResponse.value = it } }
            return
        }
        // PA's one brain (laptop AI, tools on this phone's data, the PA chat as context) reads everything first.
        // Messages, calls, shopping, alarms and phone search come back as a plain command for the handlers below.
        // The phone's rules run only when the laptop is away (owner 2026-12-05: rules misread "change 7500 to 1250").
        if (!skipBrain && com.paa.assistant.core.shop.Shopper.hasPending().not() && !com.paa.assistant.core.money.SavedOrders.isUsualCommand(trimmed)) {
            viewModelScope.launch {
                _isProcessing.value = true
                val out = runCatching { com.paa.assistant.core.brain.PaAgent.turn(repository.context, repository, moneyDao, trimmed,
                    com.paa.assistant.core.brain.PaThread.recentTurns(chatHistory)) }.getOrNull()
                when (out) {
                    is com.paa.assistant.core.brain.PaAgent.Out.Reply -> { _isProcessing.value = false; _aiResponse.value = out.text }
                    is com.paa.assistant.core.brain.PaAgent.Out.Handoff -> {
                        val act = com.paa.assistant.core.router.CommandBrain.ask(repository.context, out.command)
                        val handled = act != null && runBrain(act, out.command)
                        _isProcessing.value = false
                        if (!handled) processCommand(out.command, skipBrain = true)
                    }
                    null -> { _isProcessing.value = false; processCommand(trimmed, skipBrain = true) }
                }
            }
            return
        }
        com.paa.assistant.core.shop.Shopper.handleOrder(repository.context, trimmed, { msg -> _aiResponse.value = msg },
                { a -> executor.submit(a, com.paa.assistant.core.agent.CommandSource.OWNER_UI) })?.let {
            _aiResponse.value = it
            return
        }
        com.paa.assistant.core.shop.ShopRequest.parse(trimmed)?.let { req ->
            _aiResponse.value = com.paa.assistant.core.shop.Shopper.start(repository.context, req) { msg -> _aiResponse.value = msg }
            return
        }
        com.paa.assistant.core.shop.Shopper.startFromText(repository.context, trimmed) { msg -> _aiResponse.value = msg }?.let {
            _aiResponse.value = it
            return
        }
        // A question about the owner's own messages/calls/payments (brain unreachable): searched on the phone, never the cloud
        if (com.paa.assistant.core.brain.PhoneAsk.looksPersonal(trimmed)) {
            viewModelScope.launch { _aiResponse.value = "Looking through your phone…"; _aiResponse.value = phoneAsk.ask(trimmed) }
            return
        }
        // Money, answered from the phone's own data only — never the cloud (P2-T7/T8), same as the voice popup
        com.paa.assistant.core.money.Ledger.parseNote(trimmed)?.let { (person, paise, dir) ->
            viewModelScope.launch {
                moneyDao.addIou(com.paa.assistant.data.models.LedgerEntryEntity(person = person, amountPaise = paise, direction = dir,
                    reason = null, sourceChat = null, createdAt = System.currentTimeMillis()))
                _aiResponse.value = if (dir == "OWED_TO_ME") "Noted: $person owes you ₹${paise / 100}." else "Noted: you owe $person ₹${paise / 100}."
            }
            return
        }
        if (com.paa.assistant.core.money.MoneyQuery.isMoneyQuestion(trimmed)) {
            viewModelScope.launch {
                val rows = moneyDao.since(System.currentTimeMillis() - 400L * 86_400_000L)
                _aiResponse.value = com.paa.assistant.core.money.MoneyQuery.answer(
                    trimmed, rows.map { it.toTxn() }, rows.associate { it.id to (it.category ?: "Uncategorised") },
                    moneyDao.openIous().map { it.toIou() }, System.currentTimeMillis()
                ) ?: "I couldn't answer that from your bank messages yet. Try \"how much did I spend this month\"."
            }
            return
        }
        com.paa.assistant.core.router.BulkTasks.parse(trimmed)?.let { bulk ->
            viewModelScope.launch {
                val q = bulk.question(repository.bulkTargets(bulk.chatOnly).size)
                pendingBulk = bulk.takeIf { q != null }
                _aiResponse.value = q ?: "You have no ${bulk.scope()}."
            }
            return
        }

        viewModelScope.launch {
            _isProcessing.value = true
            try {
                when (val route = router.route(trimmed)) {
                    is ExecutionRoute.LocalExecution -> {
                        // rules never move/finish/delete an existing task (RELIABILITY_PLAN §5)
                        val response = com.paa.assistant.core.router.OfflineRules.refusal(route.result) ?: executeLocally(route.result)
                        _aiResponse.value = response
                    }
                    is ExecutionRoute.CloudEscalation -> {
                        val memoryFacts = repository.factsForCloud(trimmed)
                        // Chat-derived tasks never leave the device
                        val upcomingTasks = PrivacyGuard.cloudSafe(repository.getUpcomingTasks(5))
                        val taskContext = if (upcomingTasks.isNotEmpty()) {
                            upcomingTasks.joinToString("; ") { task ->
                                task.title + (task.dueTimestamp?.let { " (due: ${SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(it))})" } ?: "")
                            }
                        } else {
                            "No pending tasks."
                        }

                        val todayEvents = calendarManager.getTodayEvents()
                        val calendarContext = if (todayEvents.isNotEmpty()) {
                            "Today's Calendar Events: " + todayEvents.joinToString("; ") { "${it.title} at ${it.startTime}" + (if (!it.location.isNullOrBlank()) " (${it.location})" else "") }
                        } else {
                            "No calendar events today."
                        }
                        val combinedContext = "$taskContext\n$calendarContext"

                        // Laptop AI first, with the PA chat's recent turns as its context window. Chat only: edits go
                        // through PaAgent (/pa/turn) alone, so a failed brain turn can't edit by a second path.
                        val turns = com.paa.assistant.core.brain.PaThread.recentTurns(chatHistory)
                        com.paa.assistant.core.brain.PaThread.answer(repository.context, repository, trimmed, turns)?.let {
                            _aiResponse.value = it
                            return@launch
                        }
                        // then Gemini (~1–2 s); the slower on-device model is the offline fallback
                        val geminiResponse = kotlinx.coroutines.withTimeoutOrNull(10_000) {
                            geminiClient.sendTextQuery(userMessage = trimmed, memoryFacts = memoryFacts, taskContext = combinedContext, history = turns)
                        }
                        if (geminiResponse == null || geminiResponse.failed) {
                            val local = localExecutor.interpretWithGemma(trimmed)
                            _aiResponse.value = local?.let { com.paa.assistant.core.router.OfflineRules.refusal(it) ?: executeLocally(it) } ?: geminiResponse?.spokenText ?: "I can't reach your laptop (check Tailscale is on) and couldn't understand that offline."
                            return@launch
                        }
                        val toolReply = geminiResponse.toolCall?.let { executeGeminiToolCall(it) }
                        _aiResponse.value = toolReply ?: geminiResponse.spokenText
                    }
                }
            } catch (e: Exception) {
                _aiResponse.value = "Error: ${e.localizedMessage ?: "Unknown error"}"
            } finally {
                _isProcessing.value = false
            }
        }
    }

    /** Runs a brain action with this screen's handlers; false = let the rules handle the command. */
    private suspend fun runBrain(a: com.paa.assistant.core.router.CommandBrain.Act, raw: String): Boolean {
        // AI calls, call-me, memory, allow list: understood by the laptop's AI first (owner's rule)
        com.paa.assistant.core.router.BrainExtras.handle(repository.context, a, repository) { x ->
            executor.submit(x, com.paa.assistant.core.agent.CommandSource.OWNER_UI) }?.let { _aiResponse.value = it; return true }
        val B = com.paa.assistant.core.router.CommandBrain
        val ctx = repository.context
        B.toLocal(a, raw)?.let { _aiResponse.value = executeLocally(it); return true }
        B.toBulk(a)?.let { bulk ->
            val q = bulk.question(repository.bulkTargets(bulk.chatOnly).size)
            pendingBulk = bulk.takeIf { q != null }
            _aiResponse.value = q ?: "You have no ${bulk.scope()}."
            return true
        }
        B.toShop(a)?.let { req ->
            _aiResponse.value = com.paa.assistant.core.shop.Shopper.start(ctx, req) { msg -> _aiResponse.value = msg }
            return true
        }
        return when (a.intent) {
            "ask_phone" -> { _aiResponse.value = "Looking through your phone…"; _aiResponse.value = phoneAsk.ask(raw); true }
            "call" -> a.contact?.let { who ->
                _aiResponse.value = com.paa.assistant.core.skills.CallCommands.plainCall(ctx, who) { x ->
                    executor.submit(x, com.paa.assistant.core.agent.CommandSource.OWNER_UI) }; true } ?: false
            "shop_add_compared" -> com.paa.assistant.core.shop.Shopper.addLastCompare(ctx, "add it") { msg -> _aiResponse.value = msg }
                ?.let { _aiResponse.value = it; true } ?: false
            "shop_order_cod" -> com.paa.assistant.core.shop.Shopper.handleOrder(ctx,
                "order " + (if (a.app in setOf("none", "all")) "it" else "my ${a.app}") + " cash on delivery",
                { msg -> _aiResponse.value = msg },
                { x -> executor.submit(x, com.paa.assistant.core.agent.CommandSource.OWNER_UI) })?.let { _aiResponse.value = it; true } ?: false
            else -> false
        }
    }

    private suspend fun executeLocally(result: LocalParseResult): String {
        return when (result.intent) {
            LocalIntent.CREATE_TASK -> if (result.locationName != null) localExecutor.createLocationTask(result) else {
                val task = TaskEntity(
                    title = result.taskTitle ?: result.rawInput,
                    dueTimestamp = result.timestamp,
                    priority = result.priority,
                    tags = result.tags.joinToString(","),
                    recurrenceRule = result.recurrenceRule
                )
                repository.createTask(task)
                "Added task: \"${task.title}\""
            }
            LocalIntent.COMPLETE_TASK -> {
                val success = result.taskTitle?.let { repository.completeTaskByTitleFuzzy(it) } ?: false
                if (success) "Marked task as completed!" else "Task not found."
            }
            LocalIntent.LIST_TASKS -> localExecutor.listTasks(result.timestamp)
            LocalIntent.QUERY_AGENDA -> localExecutor.listTasks(result.timestamp)
            LocalIntent.SET_TIMER -> {
                result.timestamp?.let { ts ->
                    val task = TaskEntity(
                        title = result.taskTitle ?: "Alarm",
                        dueTimestamp = ts,
                        priority = 2
                    )
                    repository.createTask(task)
                    "Reminder set for ${task.title}."
                } ?: "Could not parse time."
            }
            LocalIntent.DELETE_TASK -> {
                val hint = result.taskTitle ?: result.rawInput
                val deleted = repository.deleteTaskByTitleFuzzy(hint)
                if (deleted) "Deleted task: \"$hint\"" else "Could not find task to delete."
            }
            LocalIntent.PLAN_TASKS -> localExecutor.planTasks(result.timestamp)
            LocalIntent.RESCHEDULE_TASK -> {
                val due = result.timestamp
                val moved = due?.let { repository.rescheduleTask(result.taskTitle, it) }
                when {
                    due == null -> "What time should I move it to?"
                    moved == null -> "I couldn't find that task to move."
                    else -> "Moved \"${moved.title}\" to " +
                        java.text.SimpleDateFormat("h:mm a, MMM d", java.util.Locale.getDefault()).format(java.util.Date(due)) + "."
                }
            }
            LocalIntent.SAVE_PLACE -> localExecutor.savePlace(result.locationName)
            LocalIntent.SAVE_USUAL_ORDER -> localExecutor.saveUsualOrder(result.taskTitle)
            LocalIntent.REORDER_USUAL -> localExecutor.reorderUsual(result.taskTitle, com.paa.assistant.core.agent.CommandSource.OWNER_UI) { req ->
                com.paa.assistant.core.shop.Shopper.start(repository.context, req) { msg -> _aiResponse.value = msg }
            }
            LocalIntent.SEND_MESSAGE -> "Say it to the voice assistant (🎙️) — it shows the message so you can confirm before it's sent."
            LocalIntent.UNKNOWN -> "I didn't recognize that command."
        }
    }

    /** Executes a Gemini tool call. Returns a reply that replaces the default confirmation, or null. */
    private suspend fun executeGeminiToolCall(toolCall: GeminiToolCall): String? {
        when (toolCall.functionName) {
            "create_task" -> {
                val title = toolCall.args.optString("title", "Untitled task")
                val priority = when (toolCall.args.optString("priority", "MEDIUM").uppercase()) {
                    "URGENT" -> 3; "HIGH" -> 2; "LOW" -> 0; else -> 1
                }
                val due = toolCall.args.optString("due_timestamp_iso", "")
                    .takeIf { it.isNotBlank() }?.let { calendarManager.parseIsoToMillis(it) }
                repository.createTask(
                    TaskEntity(
                        title = title,
                        priority = priority,
                        dueTimestamp = due,
                        reminderMinutesBefore = toolCall.args.optInt("reminder_minutes_before", 0)
                    )
                )
            }
            "create_location_reminder" -> {
                val title = toolCall.args.optString("title", "Location Reminder")
                val locationName = toolCall.args.optString("location_name", "")
                val transitionStr = toolCall.args.optString("transition", "ENTER").uppercase()
                val transition = if (transitionStr == "EXIT") 2 else 1
                val radius = toolCall.args.optDouble("radius_meters", 150.0).toFloat()

                var lat: Double? = if (toolCall.args.has("latitude")) toolCall.args.optDouble("latitude") else null
                var lng: Double? = if (toolCall.args.has("longitude")) toolCall.args.optDouble("longitude") else null

                if (lat == null && locationName.isNotBlank()) {
                    val coords = geofenceManager.resolveCoordinates(locationName)
                    lat = coords?.first
                    lng = coords?.second
                }

                if (lat == null) {
                    val fallback = geofenceManager.getLastKnownLocation()
                    lat = fallback?.first
                    lng = fallback?.second
                }

                val task = TaskEntity(
                    title = title,
                    locationName = locationName.ifBlank { null },
                    latitude = lat,
                    longitude = lng,
                    geofenceRadiusMeters = radius,
                    geofenceTransition = transition,
                    priority = 2
                )
                repository.createTask(task)
            }
            "reschedule_task" -> {
                val due = toolCall.args.optString("new_due_iso", "").takeIf { it.isNotBlank() }
                    ?.let { calendarManager.parseIsoToMillis(it) } ?: return "What time should I move it to?"
                val moved = repository.rescheduleTask(toolCall.args.optString("task_title_hint", "").ifBlank { null }, due)
                    ?: return "I couldn't find that task to move."
                return "Moved \"${moved.title}\" to " +
                    java.text.SimpleDateFormat("h:mm a, MMM d", java.util.Locale.getDefault()).format(java.util.Date(due)) + "."
            }
            "update_task_status" -> {
                val taskId = if (toolCall.args.has("task_id")) toolCall.args.optLong("task_id", -1L) else -1L
                val titleHint = toolCall.args.optString("task_title_hint", "")
                val status = toolCall.args.optString("status", "COMPLETED").uppercase()

                if (status == "CANCELLED" || status == "DELETED") {
                    if (taskId != -1L) {
                        repository.deleteTask(taskId)
                    } else if (titleHint.isNotBlank()) {
                        repository.deleteTaskByTitleFuzzy(titleHint)
                    }
                } else {
                    if (taskId != -1L) {
                        repository.completeTask(taskId)
                    } else if (titleHint.isNotBlank()) {
                        repository.completeTaskByTitleFuzzy(titleHint)
                    }
                }
            }
            "schedule_calendar_event" -> {
                val title = toolCall.args.optString("title", "Scheduled Event")
                val startTime = toolCall.args.optString("start_time_iso", "")
                val endTime = if (toolCall.args.has("end_time_iso")) toolCall.args.optString("end_time_iso") else null
                val location = if (toolCall.args.has("location")) toolCall.args.optString("location") else null
                val notes = if (toolCall.args.has("notes")) toolCall.args.optString("notes") else null
                calendarManager.addEvent(title, startTime, endTime, location, notes)
            }
            "read_device_file" -> {
                val filenameHint = toolCall.args.optString("filename_hint", "")
                if (filenameHint.isBlank()) return null
                val file = storageManager.findFileByName(filenameHint)
                    ?: return "I couldn't find a file matching '$filenameHint'. Tap \"Index Device Files\" first."
                val bytes = storageManager.readFileBytes(Uri.parse(file.uriString))
                    ?: return "I found ${file.fileName} but couldn't read it."
                return geminiClient.sendFileQuery(
                    "Summarize this file (${file.fileName}) and list key takeaways.",
                    bytes,
                    file.mimeType
                ).spokenText
            }
            "save_personal_fact" -> {
                val topic = toolCall.args.optString("topic", "General")
                val factContent = toolCall.args.optString("fact_content", "")
                if (factContent.isNotBlank()) {
                    repository.saveFact(topic, factContent)
                }
            }
            "search_web_grounded" -> {
                val query = toolCall.args.optString("query", "")
                if (query.isNotBlank()) return geminiClient.searchWeb(query)
            }
        }
        return null
    }

    fun addSampleTasks() {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val hourMs = 3600_000L
            repository.createTask(
                TaskEntity(
                    title = "Review PAA Assistant architecture & test Gemini AI",
                    dueTimestamp = now + (2 * hourMs),
                    priority = 3,
                    tags = "#work,#urgent"
                )
            )
            repository.createTask(
                TaskEntity(
                    title = "Team sync meeting & demo",
                    dueTimestamp = now + (5 * hourMs),
                    priority = 2,
                    tags = "#work"
                )
            )
            repository.createTask(
                TaskEntity(
                    title = "Buy groceries & coffee",
                    dueTimestamp = now + (24 * hourMs),
                    priority = 1,
                    tags = "#personal"
                )
            )
            _aiResponse.value = "Added 3 sample tasks for testing!"
        }
    }

    fun addSampleGeofenceTask() {
        viewModelScope.launch {
            val task = TaskEntity(
                title = "Buy whole milk & fresh coffee",
                locationName = "Whole Foods Market",
                latitude = 37.7749, // Default test coordinates (SF)
                longitude = -122.4194,
                geofenceRadiusMeters = 150f,
                geofenceTransition = 1,
                priority = 2,
                tags = "#errand,#location"
            )
            repository.createTask(task)
            _aiResponse.value = "📍 Registered hardware geofence for '${task.title}' at ${task.locationName}!"
        }
    }

    fun testGeminiConnection() {
        viewModelScope.launch {
            _isProcessing.value = true
            try {
                val response = geminiClient.sendTextQuery("Hello PAA! In one short sentence, confirm you are connected and ready to assist.")
                _aiResponse.value = "Gemini AI: ${response.spokenText}"
            } catch (e: Exception) {
                _aiResponse.value = "Gemini Connection Failed: ${e.message}"
            } finally {
                _isProcessing.value = false
            }
        }
    }
}
