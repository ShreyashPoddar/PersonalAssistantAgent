package com.paa.assistant.ui.overlay

import com.paa.assistant.core.privacy.PrivacyGuard
import android.net.Uri
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.paa.assistant.core.ai.GeminiClient
import com.paa.assistant.core.audio.SpeechEvent
import com.paa.assistant.core.audio.SpeechManager
import com.paa.assistant.core.calendar.CalendarManager
import com.paa.assistant.core.location.GeofenceManager
import com.paa.assistant.core.router.ExecutionRoute
import com.paa.assistant.core.router.IntentRouter
import com.paa.assistant.core.router.LocalIntent
import com.paa.assistant.core.router.LocalParseResult
import com.paa.assistant.core.router.LocalTaskParser
import com.paa.assistant.core.storage.StorageManager
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.data.repository.TaskRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class AssistantState {
    IDLE,           // Mic is off, no activity
    LISTENING,      // Actively recording user speech
    PROCESSING,     // Routing / calling local engine or Gemini
    SPEAKING,       // TTS is playing the response
    ERROR           // Something went wrong
}

data class VoiceUiState(
    val state: AssistantState = AssistantState.IDLE,
    val partialText: String = "",           // Live partial speech transcription
    val finalUserText: String = "",         // Finalized user utterance
    val responseText: String = "",          // PAA's response to display
    val errorMessage: String = "",
    /** A message waiting for the owner's OK: shown with Send / Cancel. */
    val pendingSend: PendingSend? = null,
    /** Close the popup (e.g. an app was just opened on top). */
    val close: Boolean = false
)

data class PendingSend(
    val contact: com.paa.assistant.core.messaging.Contact, val text: String,
    val alternatives: List<com.paa.assistant.core.messaging.Contact> = emptyList(),
    /** Who asked: spoken (OWNER_VOICE) or typed (OWNER_UI), and whether the voice was the owner's. */
    val source: com.paa.assistant.core.agent.CommandSource = com.paa.assistant.core.agent.CommandSource.OWNER_VOICE,
    val voiceVerified: Boolean = false,
    /** Send as an SMS instead of WhatsApp ("sms Riya that …"). */
    val sms: Boolean = false,
    /** The name fits several contacts: PA asked "which one?" and nothing is chosen yet. */
    val choose: Boolean = false
)

/**
 * VoiceOverlayViewModel — the brain behind the voice assistant UI.
 *
 * Orchestrates the full voice command pipeline:
 *  1. SpeechManager.startListening() → receive SpeechEvents
 *  2. On Final speech → run IntentRouter.route()
 *  3. LocalExecution → execute task in TaskRepository → confirm via TTS
 *  4. CloudEscalation → send to GeminiClient → execute returned tool call → respond via TTS
 *  5. Multimodal SAF & WhatsApp file analysis
 */
@HiltViewModel
class VoiceOverlayViewModel @Inject constructor(
    private val speechManager: SpeechManager,
    private val router: IntentRouter,
    private val parser: LocalTaskParser,
    private val repository: TaskRepository,
    private val localExecutor: com.paa.assistant.core.router.LocalCommandExecutor,
    private val geminiClient: GeminiClient,
    private val storageManager: StorageManager,
    private val calendarManager: CalendarManager,
    private val geofenceManager: GeofenceManager,
    private val claude: com.paa.assistant.core.ai.ClaudeClient,
    private val executor: com.paa.assistant.core.agent.Executor,
    private val appDirectory: com.paa.assistant.core.skills.AppDirectory,
    private val moneyDao: com.paa.assistant.data.db.MoneyDao,
    private val phoneAsk: com.paa.assistant.core.brain.PhoneAskRunner,
    private val chatHistory: com.paa.assistant.data.db.ChatHistoryDao,
) : ViewModel() {

    private val tag = "VoiceOverlayVM"

    /** Last turns of this popup session (non-private only), sent to Gemini as conversation history. */
    private val turns = ArrayDeque<Pair<String, String>>()
    private var lastInputPrivate = false

    /** Opened by voice: after each reply, listen again briefly for a follow-up ("no, make it 7"). */
    var followUpEnabled = false
    private var inFollowUp = false

    private val _uiState = MutableStateFlow(VoiceUiState())
    val uiState: StateFlow<VoiceUiState> = _uiState.asStateFlow()
    val micLevel: StateFlow<Float> get() = speechManager.level

    init {
        // Context window: the last turns of the owner's conversation with PA (voice, the app's chat, "Message yourself")
        // from the last 30 min, so a follow-up in a new popup ("make it 7") still has its referent
        viewModelScope.launch {
            val earlier = com.paa.assistant.core.brain.PaThread.recentTurns(chatHistory)
            synchronized(turns) { earlier.asReversed().forEach { turns.addFirst(it) }; while (turns.size > 8) turns.removeFirst() }
        }
        // Each popup gets a fresh chance at Android's recognizer (one earlier error shouldn't stick)
        speechManager.resetEngineChoice()
        // Observe speech events from the mic
        viewModelScope.launch {
            speechManager.speechEvents.collect { event ->
                handleSpeechEvent(event)
            }
        }
    }

    fun startListening(keepResponse: Boolean = false) {
        speechManager.stopSpeaking()
        _uiState.value = _uiState.value.copy(
            state = AssistantState.LISTENING,
            partialText = "",
            finalUserText = "",
            responseText = if (keepResponse) _uiState.value.responseText else "",
            errorMessage = ""
        )
        speechManager.startListening()
    }

    fun stopListening() {
        speechManager.stopListening()
        _uiState.value = _uiState.value.copy(state = AssistantState.IDLE)
    }

    /**
     * Called when the user taps the mic button while listening.
     * If speech has already been transcribed, commits and executes it immediately.
     */
    fun commitCurrentSpeech() {
        val captured = _uiState.value.partialText.ifBlank { speechManager.commitOrStop() ?: "" }
        if (captured.isNotBlank()) {
            speechManager.stopListening()
            _uiState.value = _uiState.value.copy(
                state = AssistantState.PROCESSING,
                finalUserText = captured,
                partialText = ""
            )
            processCommand(captured, spoken = true)
        } else {
            stopListening()
        }
    }

    /**
     * Handle incoming shared files or text from WhatsApp or other apps.
     */
    fun handleSharedContent(uriString: String?, sharedText: String?) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(state = AssistantState.PROCESSING)

            if (!uriString.isNullOrBlank()) {
                val uri = Uri.parse(uriString)
                val (filename, mime) = storageManager.getFileMetadata(uri)
                _uiState.value = _uiState.value.copy(finalUserText = "Analyzing shared document: $filename")

                val bytes = storageManager.readFileBytes(uri)
                if (bytes != null) {
                    val prompt = "Analyze this shared file from WhatsApp ($filename). Summarize key details and extract any actionable tasks, deadlines, or dates."
                    val memoryFacts = repository.factsForCloud(filename)
                    val response = geminiClient.sendFileQuery(prompt, bytes, mime, memoryFacts)
                    response.toolCall?.let { executeGeminiToolCall(it) }
                    deliverResponse(response.spokenText)
                } else {
                    deliverResponse("I couldn't read the attached file from WhatsApp.")
                }
            } else if (!sharedText.isNullOrBlank()) {
                processCommand(sharedText)
            }
        }
    }

    private fun handleSpeechEvent(event: SpeechEvent) {
        when (event) {
            is SpeechEvent.ListeningStarted -> {
                _uiState.value = _uiState.value.copy(state = AssistantState.LISTENING)
            }
            is SpeechEvent.Partial -> {
                _uiState.value = _uiState.value.copy(partialText = event.text)
            }
            is SpeechEvent.Final -> {
                inFollowUp = false
                _uiState.value = _uiState.value.copy(
                    state = AssistantState.PROCESSING,
                    finalUserText = event.text,
                    partialText = ""
                )
                processCommand(event.text, spoken = true)
            }
            is SpeechEvent.ListeningStopped -> { /* handled by Final event or debounce */ }
            is SpeechEvent.Error -> {
                val captured = _uiState.value.partialText
                if (captured.isNotBlank()) {
                    Log.d(tag, "Recovered from speech error using partialText: $captured")
                    _uiState.value = _uiState.value.copy(
                        state = AssistantState.PROCESSING,
                        finalUserText = captured,
                        partialText = "",
                        errorMessage = ""
                    )
                    processCommand(captured, spoken = true)
                    return
                }

                // Silence after a reply just ends the follow-up window — not an error
                if (inFollowUp) {
                    inFollowUp = false
                    _uiState.value = _uiState.value.copy(state = AssistantState.IDLE, errorMessage = "")
                    return
                }
                if (event.isRecoverable) {
                    _uiState.value = _uiState.value.copy(
                        state = AssistantState.IDLE,
                        errorMessage = event.message
                    )
                } else {
                    _uiState.value = _uiState.value.copy(
                        state = AssistantState.ERROR,
                        errorMessage = event.message
                    )
                }
            }
        }
    }

    /** @param localOnly true for text derived from private chats: never escalate to the cloud. */
    private var smsNext = false
    private val SMS_COMMAND = Regex("^(?:please\\s+)?(?:sms|send an? sms to|text message)\\s+(.+)$", RegexOption.IGNORE_CASE)

    /** How the current command came in (see [PendingSend.source]). */
    private var commandSource = com.paa.assistant.core.agent.CommandSource.OWNER_VOICE
    private var commandVoiceVerified = false

    /** A bulk delete/complete waiting for "yes" (anything else cancels it). */
    private var pendingBulk: com.paa.assistant.core.router.BulkTasks? = null

    fun processCommand(input: String, localOnly: Boolean = false, spoken: Boolean = false, skipBrain: Boolean = false) {
        if (!localOnly && chooseBySaying(input)) { _uiState.value = _uiState.value.copy(finalUserText = input, partialText = ""); return }
        if (!localOnly) pendingBulk?.let { bulk ->
            pendingBulk = null
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            if (com.paa.assistant.core.router.BulkTasks.isYes(input)) {
                viewModelScope.launch { deliverResponse(bulk.done(repository.applyBulk(bulk))) }
            } else deliverResponse("Okay, I left your tasks as they are.")
            return
        }
        if (!localOnly) com.paa.assistant.core.router.BulkTasks.parse(input)?.let { bulk ->
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            viewModelScope.launch {
                val q = bulk.question(repository.bulkTargets(bulk.chatOnly).size)
                pendingBulk = bulk.takeIf { q != null }
                deliverResponse(q ?: "You have no ${bulk.scope()}.")
            }
            return
        }
        if (_uiState.value.pendingSend != null) {
            val said = input.trim().lowercase()
            if (Regex("^(send|send it|yes|haan|ha|bhej do|bhejo|bhej de|ok send)\\b").containsMatchIn(said)) { confirmSend(); return }
            if (Regex("^(cancel|no|nahi|mat bhejo|don'?t)\\b").containsMatchIn(said)) { cancelSend(); return }
        }
        val now = System.currentTimeMillis()
        val wake = com.paa.assistant.services.WakeListenerService
        val locked = repository.context.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
        // Spoken into a popup the owner opened by touch on an unlocked phone = as good as typed. Hands-free
        // ("Oyee PA") or from the lock screen = anyone near the phone could have said it.
        val handsFree = now - wake.wakeOpenedAt < 60_000L
        commandSource = if (spoken && (handsFree || locked)) com.paa.assistant.core.agent.CommandSource.OWNER_VOICE
            else com.paa.assistant.core.agent.CommandSource.OWNER_UI
        // Spoken within a minute of an "Oyee PA" that matched the owner's voiceprint
        commandVoiceVerified = spoken && now - wake.verifiedWakeAt < 60_000L
        // "bus from Chennai to Hosur on Friday" → web fares (route + date only, no personal data); booking stays with you (P3-T5)
        // "order it cash on delivery" after a shopping reply → confirm the exact total → "yes" places it (COD)
        // "call me at 7 and remind me to study": PAA rings the owner at that time
        if (skipBrain || localOnly) com.paa.assistant.core.skills.RingMe.parse(input)?.let { rest ->
            viewModelScope.launch { deliverResponse(com.paa.assistant.core.skills.RingMe.schedule(repository.context, repository, rest)) }
            return
        }
        // "call Rahul and tell him …" (AI call) / "allow AI calls to Rahul" — rules, before the brain (P4-T6)
        // AI calls / allow list via phone rules only when the laptop's AI didn't handle it (redirects stay rule-based)
        if ((skipBrain || localOnly) && (com.paa.assistant.core.skills.CallRequests.parseAiCall(input) != null || com.paa.assistant.core.skills.CallRequests.parseAllow(input) != null) ||
            com.paa.assistant.core.skills.GuestCalls.parseRedirect(input) != null) {
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            viewModelScope.launch {
                com.paa.assistant.core.skills.CallCommands.handle(repository.context, input) { a ->
                    executor.submit(a, commandSource, voiceVerified = commandVoiceVerified) }?.let { deliverResponse(it) }
            }
            return
        }
        // "remember that …" / "what do you remember" / "forget …": the owner's facts, handled on the phone (P5-T6)
        if ((skipBrain || localOnly) && com.paa.assistant.core.brain.PersonalMemory.parse(input) != null) {
            val reveal = commandSource == com.paa.assistant.core.agent.CommandSource.OWNER_UI || commandVoiceVerified
            viewModelScope.launch { repository.memoryCommand(input, reveal)?.let { deliverResponse(it) } }
            return
        }
        // The command brain (laptop model) reads it first; what it can't run goes through the rules below
        if (!localOnly && !skipBrain && !com.paa.assistant.core.shop.Shopper.hasPending() && !com.paa.assistant.core.money.SavedOrders.isUsualCommand(input)) {
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            viewModelScope.launch {
                // only the owner (typed, voice-verified, or voice lock off) gets PA's one brain with write tools
                val owner = commandSource == com.paa.assistant.core.agent.CommandSource.OWNER_UI || commandVoiceVerified ||
                    !com.paa.assistant.core.audio.VoicePrint.isOn(repository.context)
                val out = if (!owner) null else runCatching { com.paa.assistant.core.brain.PaAgent.turn(repository.context, repository,
                    moneyDao, input, synchronized(turns) { turns.toList() }) }.getOrNull()
                when (out) {
                    is com.paa.assistant.core.brain.PaAgent.Out.Reply -> deliverResponse(out.text)
                    is com.paa.assistant.core.brain.PaAgent.Out.Handoff -> {
                        val act = com.paa.assistant.core.router.CommandBrain.ask(repository.context, out.command)
                        val handled = act != null && runBrain(act, out.command)
                        if (!handled) processCommand(out.command, localOnly, spoken, skipBrain = true)
                    }
                    null -> {
                        val act = if (owner) null else com.paa.assistant.core.router.CommandBrain.ask(repository.context, input)
                        val handled = act != null && runBrain(act, input)
                        if (!handled) processCommand(input, localOnly, spoken, skipBrain = true)
                    }
                }
            }
            return
        }
        if (!localOnly) com.paa.assistant.core.shop.Shopper.addLastCompare(repository.context, input) { msg -> viewModelScope.launch { deliverResponse(msg) } }?.let {
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            deliverResponse(it)
            return
        }
        if (!localOnly) com.paa.assistant.core.shop.Shopper.handleOrder(repository.context, input,
                { msg -> viewModelScope.launch { deliverResponse(msg) } },
                { a -> executor.submit(a, commandSource, voiceVerified = commandVoiceVerified) })?.let {
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            deliverResponse(it)
            return
        }
        // "get red chilli powder 100g on zepto" → cheapest per 100 g that keeps size/brand, into the cart; owner pays
        if (!localOnly) com.paa.assistant.core.shop.ShopRequest.parse(input)?.let { req ->
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            deliverResponse(com.paa.assistant.core.shop.Shopper.start(repository.context, req) { msg -> viewModelScope.launch { deliverResponse(msg) } })
            return
        }
        // anything else that sounds like shopping (Hindi, other phrasing): the laptop model reads it
        if (!localOnly) com.paa.assistant.core.shop.Shopper.startFromText(repository.context, input) { msg -> viewModelScope.launch { deliverResponse(msg) } }?.let {
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            deliverResponse(it)
            return
        }
        com.paa.assistant.core.skills.TravelQuery.parse(input)?.let { q ->
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            viewModelScope.launch {
                val date = q.whenPhrase?.let { parser.resolveWhen(it) }?.let {
                    java.text.SimpleDateFormat("EEE d MMM yyyy", java.util.Locale.ENGLISH).format(java.util.Date(it))
                } ?: q.whenPhrase
                val answer = runCatching { geminiClient.searchWeb(q.webQuestion(date)) }.getOrNull()?.takeIf { it.isNotBlank() }
                if (answer != null) deliverResponse(answer + "\n\nBook in the app you prefer — PAA doesn't book or pay.")
                else {
                    runCatching {
                        repository.context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(q.searchUrl(date))).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    deliverResponse("Opened a search for ${mapOf("bus" to "buses", "train" to "trains", "flight" to "flights")[q.modes.first()]} from ${q.from} to ${q.to}" + (date?.let { " on $it" } ?: "") + ".")
                }
            }
            return
        }
        // "write an email to a@b.com saying …" → Gmail compose, filled in; the owner taps Send (P2-T3)
        com.paa.assistant.core.skills.EmailSkill.parse(input)?.let { (to, subject, body) ->
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            viewModelScope.launch {
                deliverResponse(executor.submit(com.paa.assistant.core.agent.Action.SendEmail(to, subject, body), commandSource,
                    voiceVerified = commandVoiceVerified).message)
            }
            return
        }
        // "sms Riya that I'm late" → same preview as WhatsApp, sent as an SMS (P2-T2)
        SMS_COMMAND.matchEntire(input.trim())?.let { m ->
            parser.parseSendMessage("message " + m.groupValues[1])?.let { r ->
                _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
                smsNext = true
                val reply = if (r.taskTitle == null) prepareBareMessage(r.recipient ?: "") else prepareMessage(r.recipient ?: "", r.taskTitle)
                smsNext = false
                deliverResponse(reply)
                return
            }
        }
        // A question about the owner's own messages/calls/payments (brain unreachable): searched on the phone, never the cloud
        if (com.paa.assistant.core.brain.PhoneAsk.looksPersonal(input)) {
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            viewModelScope.launch { askPhone(input) }
            return
        }
        // Money, answered from the phone's own data only — never the cloud (P2-T7/T8)
        com.paa.assistant.core.money.Ledger.parseNote(input)?.let { (person, paise, dir) ->
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            viewModelScope.launch {
                moneyDao.addIou(com.paa.assistant.data.models.LedgerEntryEntity(person = person, amountPaise = paise, direction = dir,
                    reason = null, sourceChat = null, createdAt = System.currentTimeMillis()))
                deliverResponse(if (dir == "OWED_TO_ME") "Noted: $person owes you ₹${paise / 100}." else "Noted: you owe $person ₹${paise / 100}.")
            }
            return
        }
        if (com.paa.assistant.core.money.MoneyQuery.isMoneyQuestion(input)) {
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            lastInputPrivate = true  // money answers never go into the cloud conversation history
            viewModelScope.launch {
                val rows = moneyDao.since(System.currentTimeMillis() - 400L * 86_400_000L)
                val answer = com.paa.assistant.core.money.MoneyQuery.answer(
                    input, rows.map { it.toTxn() }, rows.associate { it.id to (it.category ?: "Uncategorised") },
                    moneyDao.openIous().map { it.toIou() }, System.currentTimeMillis()
                )
                deliverResponse(answer ?: "I couldn't answer that from your bank messages yet. Try \"how much did I spend this month\".")
            }
            return
        }
        // "SOS" / "bachao" (whole utterance): straight to the SOS countdown, no model (P1-T9)
        if (com.paa.assistant.core.sos.SosMessage.isTrigger(input)) {
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            viewModelScope.launch {
                val src = if (commandSource == com.paa.assistant.core.agent.CommandSource.OWNER_UI) commandSource
                    else com.paa.assistant.core.agent.CommandSource.OWNER_VOICE
                deliverResponse(executor.submit(com.paa.assistant.core.agent.Action.Sos("voice"), src).message)
            }
            return
        }
        // "open insta" / "youtube kholo": on-device, no model (P1-T8)
        com.paa.assistant.core.skills.AppDirectory.parseOpen(input)?.let { phrase ->
            val app = com.paa.assistant.core.skills.AppDirectory.match(phrase, appDirectory.apps())
            if (app != null) {
                _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
                viewModelScope.launch {
                    val r = executor.submit(com.paa.assistant.core.agent.Action.OpenApp(app.pkg, app.label), commandSource)
                    deliverResponse(r.message)
                    if (r.ok) _uiState.value = _uiState.value.copy(close = true)
                }
                return
            }
        }
        // Owner's "All alarms off" switch — a local setting, not an Action
        com.paa.assistant.core.reminders.AlarmSwitch.voiceCommand(input)?.let { on ->
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            viewModelScope.launch {
                com.paa.assistant.core.reminders.AlarmSwitch.set(repository.context, off = !on)
                deliverResponse(
                    if (on) "Alarms are back on for upcoming tasks."
                    else "All alarms are off and will stay off. Say 'alarms on' to bring them back. Your tasks are kept."
                )
            }
            return
        }
        // Owner's screen-reading switch ("banking mode") — a local setting, not an Action
        com.paa.assistant.core.shield.A11yToggle.voiceCommand(input)?.let { on ->
            _uiState.value = _uiState.value.copy(finalUserText = input, partialText = "", errorMessage = "")
            deliverResponse(com.paa.assistant.core.shield.A11yToggle.applyVoice(repository.context, on))
            return
        }
        lastInputPrivate = localOnly
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                state = AssistantState.PROCESSING,
                finalUserText = input,
                partialText = "",
                errorMessage = ""
            )

            val route = if (localOnly) {
                ExecutionRoute.LocalExecution(parser.parse(input))
            } else {
                router.route(input)
            }
            when (route) {
                is ExecutionRoute.LocalExecution -> {
                    Log.i(tag, "Local execution: ${route.result.intent}")
                    val response = com.paa.assistant.core.router.OfflineRules.refusal(route.result) ?: executeLocally(route.result)
                    deliverResponse(response)
                }
                is ExecutionRoute.CloudEscalation -> {
                    Log.i(tag, "Cloud escalation: ${route.reason}")
                    val memoryFacts = repository.factsForCloud(input)
                    // Chat-derived tasks never leave the device
                    val upcomingTasks = PrivacyGuard.cloudSafe(repository.getUpcomingTasks(5))
                    val taskSummary = if (upcomingTasks.isNotEmpty()) {
                        upcomingTasks.joinToString("; ") { task ->
                            task.title + (task.dueTimestamp?.let { " (due: ${java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).format(java.util.Date(it))})" } ?: "")
                        }
                    } else {
                        "No pending tasks."
                    }

                    val todayEvents = calendarManager.getTodayEvents()
                    val calendarSummary = if (todayEvents.isNotEmpty()) {
                        "Today's Calendar Events: " + todayEvents.joinToString("; ") { "${it.title} at ${it.startTime}" + (if (!it.location.isNullOrBlank()) " (${it.location})" else "") }
                    } else {
                        "No calendar events today."
                    }
                    val combinedContext = "$taskSummary\n$calendarSummary"

                    // Laptop AI first: it answers as PA, knowing the owner and this conversation (context window)
                    val ownerAsks = commandSource == com.paa.assistant.core.agent.CommandSource.OWNER_UI || commandVoiceVerified ||
                    !com.paa.assistant.core.audio.VoicePrint.isOn(repository.context)
                    (if (ownerAsks) com.paa.assistant.core.brain.AppBlueprint.handle(repository.context, repository, moneyDao, input, synchronized(turns) { turns.toList() })
                     else com.paa.assistant.core.brain.PaThread.answer(repository.context, repository, input, synchronized(turns) { turns.toList() }))?.let {
                        deliverResponse(it)
                        return@launch
                    }
                    // Heavy, non-private requests (plans, comparisons, write-ups) → Claude, if configured
                    if (claude.isConfigured && com.paa.assistant.core.ai.ClaudeClient.isHeavy(input)) {
                        _uiState.value = _uiState.value.copy(partialText = "Thinking it through…")
                        claude.ask(input, combinedContext, deep = com.paa.assistant.core.ai.ClaudeClient.wantsDeepest(input))?.let {
                            deliverResponse(it)
                            return@launch
                        }
                    }
                    // Gemini first: ~1–2 s. The on-device model takes far longer on this phone and may be
                    // busy with a call recording, so it's only the offline fallback.
                    val geminiResponse = kotlinx.coroutines.withTimeoutOrNull(10_000) {
                        geminiClient.sendTextQuery(userMessage = input, memoryFacts = memoryFacts, taskContext = combinedContext, history = synchronized(turns) { turns.toList() })
                    }
                    if (geminiResponse == null || geminiResponse.failed) {
                        val local = localExecutor.interpretWithGemma(input)
                        deliverResponse(local?.let { com.paa.assistant.core.router.OfflineRules.refusal(it) ?: executeLocally(it) } ?: geminiResponse?.spokenText ?: "I can't reach your laptop (check Tailscale is on) and couldn't understand that offline.")
                        return@launch
                    }

                    // If Gemini returned a function call, execute it locally; some tools produce their own reply
                    val toolReply = geminiResponse.toolCall?.let { toolCall ->
                        executeGeminiToolCall(toolCall)
                    }

                    deliverResponse(toolReply ?: geminiResponse.spokenText)
                }
            }
        }
    }

    /** Runs a brain action with the overlay's handlers; false = let the rules handle the command. */
    /** Ask-my-phone. Private: a locked phone or an unverified hands-free voice gets no answer read out. */
    private suspend fun askPhone(q: String) {
        lastInputPrivate = true   // never goes into the cloud conversation history
        if (commandSource != com.paa.assistant.core.agent.CommandSource.OWNER_UI && !commandVoiceVerified) {
            deliverResponse("I only answer questions about your messages when the phone is unlocked or your voice is verified.")
            return
        }
        deliverResponse(phoneAsk.ask(q))
    }

    private suspend fun runBrain(a: com.paa.assistant.core.router.CommandBrain.Act, raw: String): Boolean {
        // AI calls, call-me, memory, allow list: understood by the laptop's AI first (owner's rule)
        com.paa.assistant.core.router.BrainExtras.handle(repository.context, a, repository) { x ->
            executor.submit(x, com.paa.assistant.core.agent.CommandSource.OWNER_VOICE) }?.let { deliverResponse(it); return true }
        val B = com.paa.assistant.core.router.CommandBrain
        val ctx = repository.context
        val say: (String) -> kotlin.Unit = { msg -> viewModelScope.launch { deliverResponse(msg) } }
        B.toLocal(a, raw)?.let { deliverResponse(executeLocally(it)); return true }
        B.toBulk(a)?.let { bulk ->
            val q = bulk.question(repository.bulkTargets(bulk.chatOnly).size)
            pendingBulk = bulk.takeIf { q != null }
            deliverResponse(q ?: "You have no ${bulk.scope()}.")
            return true
        }
        B.toShop(a)?.let { req -> deliverResponse(com.paa.assistant.core.shop.Shopper.start(ctx, req, say)); return true }
        return when (a.intent) {
            "shop_add_compared" -> com.paa.assistant.core.shop.Shopper.addLastCompare(ctx, "add it", say)?.let { deliverResponse(it); true } ?: false
            "shop_order_cod" -> com.paa.assistant.core.shop.Shopper.handleOrder(ctx,
                "order " + (if (a.app in setOf("none", "all")) "it" else "my ${a.app}") + " cash on delivery", say,
                { x -> executor.submit(x, commandSource, voiceVerified = commandVoiceVerified) })?.let { deliverResponse(it); true } ?: false
            "ask_phone" -> { askPhone(raw); true }
            "call" -> a.contact?.let { who ->
                deliverResponse(com.paa.assistant.core.skills.CallCommands.plainCall(ctx, who) { x ->
                    executor.submit(x, commandSource, voiceVerified = commandVoiceVerified) }); true } ?: false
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
                buildConfirmation(result)
            }
            LocalIntent.COMPLETE_TASK -> {
                val success = result.taskTitle?.let { repository.completeTaskByTitleFuzzy(it) } ?: false
                if (success) "Done! I've marked that as completed."
                else "I couldn't find a matching task. Could you be more specific?"
            }
            LocalIntent.LIST_TASKS -> localExecutor.listTasks(result.timestamp)
            LocalIntent.QUERY_AGENDA -> localExecutor.listTasks(result.timestamp)
            LocalIntent.SET_TIMER -> {
                result.timestamp?.let { ts ->
                    executor.submit(
                        com.paa.assistant.core.agent.Action.SetAlarm(ts, result.taskTitle ?: "Alarm"),
                        commandSource, voiceVerified = commandVoiceVerified
                    ).message
                } ?: "I couldn't understand the time. Please try again."
            }
            LocalIntent.DELETE_TASK -> {
                val titleHint = result.taskTitle ?: result.rawInput
                val deleted = repository.deleteTaskByTitleFuzzy(titleHint)
                if (deleted) "I've deleted '$titleHint' from your tasks."
                else "I couldn't find a task matching '$titleHint' to remove."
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
            LocalIntent.REORDER_USUAL -> localExecutor.reorderUsual(result.taskTitle, commandSource, commandVoiceVerified) { req ->
                com.paa.assistant.core.shop.Shopper.start(repository.context, req) { msg -> viewModelScope.launch { deliverResponse(msg) } }
            }
            LocalIntent.SEND_MESSAGE -> if (result.taskTitle == null) prepareBareMessage(result.recipient ?: "")
                else prepareMessage(result.recipient ?: "", result.taskTitle)
            LocalIntent.UNKNOWN -> "I didn't quite catch that. Could you rephrase?"
        }
    }

    /** Executes a Gemini tool call. Returns a reply that replaces the default confirmation, or null. */
    private suspend fun executeGeminiToolCall(toolCall: com.paa.assistant.core.ai.GeminiToolCall): String? {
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
                    ?: return "I couldn't find a file matching '$filenameHint'. Tap \"Index Device Files\" in the app first."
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

    /** Finds the contact and shows the exact message for confirmation — nothing is sent yet. */
    private fun prepareMessage(who: String, text: String): String {
        val ctx = repository.context
        if (!com.paa.assistant.core.messaging.ContactResolver.hasPermission(ctx)) {
            _uiState.value = _uiState.value.copy(errorMessage = "PAA needs Contacts permission to find $who — allow it, then ask again.")
            return "I need access to your contacts to find $who."
        }
        // "Sarthak from SRM" / "Sarthak my brother": the extra words pick the right contact; still unclear → ask
        val pick = com.paa.assistant.core.messaging.ContactResolver.resolve(ctx, who)
        if (pick is com.paa.assistant.core.messaging.ContactResolver.Pick.Many) {
            _uiState.value = _uiState.value.copy(pendingSend = PendingSend(pick.options.first(), text, pick.options.drop(1).take(4),
                commandSource, commandVoiceVerified, sms = smsNext, choose = true))
            return com.paa.assistant.core.messaging.ContactResolver.whichOne(pick)
        }
        var matches = (pick as? com.paa.assistant.core.messaging.ContactResolver.Pick.One)?.contact?.let { listOf(it) }
            ?: com.paa.assistant.core.messaging.ContactResolver.find(ctx, who)
        // Two words heard ("Riya ECE") but saved as just "Riya": try the first word.
        if (matches.isEmpty() && who.contains(' ')) matches = com.paa.assistant.core.messaging.ContactResolver.find(ctx, who.substringBefore(' '))
        if (matches.isEmpty()) {
            Log.i(tag, "send: no contact match")
            return "I couldn't find \"$who\" in your contacts."
        }
        Log.i(tag, "send: confirm popup shown (${matches.size} match(es))")
        _uiState.value = _uiState.value.copy(
            pendingSend = PendingSend(matches.first(), text, matches.drop(1).take(3), commandSource, commandVoiceVerified, sms = smsNext)
        )
        return "Send to ${matches.first().name}?\n\"$text\"" + if (matches.size > 1) "\n(Other matches below.)" else ""
    }

    /** "message Riya Sharma test": the longest leading words (up to 3) that match a saved contact are the name. */
    private fun prepareBareMessage(rest: String): String {
        val ctx = repository.context
        val words = rest.split(Regex("\\s+"))
        if (com.paa.assistant.core.messaging.ContactResolver.hasPermission(ctx)) {
            for (n in minOf(3, words.size - 1) downTo 1) {
                val name = words.take(n).map { it.lowercase() }
                val hit = com.paa.assistant.core.messaging.ContactResolver.find(ctx, name.joinToString(" ")).any { c ->
                    val parts = c.name.lowercase().split(Regex("\\s+"))
                    name.all { w -> parts.any { it.startsWith(w) } }
                }
                if (hit) return prepareMessage(words.take(n).joinToString(" "), words.drop(n).joinToString(" ").replaceFirstChar { it.uppercase() })
            }
        }
        return prepareMessage(words.first(), words.drop(1).joinToString(" ").replaceFirstChar { it.uppercase() })
    }

    /** The owner tapped Send (or said "send"/"bhej do"). */
    fun confirmSend(contact: com.paa.assistant.core.messaging.Contact? = null) {
        val p = _uiState.value.pendingSend ?: return
        val to = contact ?: p.contact
        _uiState.value = _uiState.value.copy(pendingSend = null)
        // The popup already showed the exact text and the owner tapped Send, so it counts as previewed.
        viewModelScope.launch {
            val action = if (p.sms) com.paa.assistant.core.agent.Action.SendSms(to.phoneE164, to.name, p.text)
                else com.paa.assistant.core.agent.Action.SendMessage("WhatsApp", to.phoneE164, to.name, p.text)
            val result = executor.submit(action, p.source, preConfirmed = true, voiceVerified = p.voiceVerified)
            deliverResponse(if (result.ok || result.message.startsWith("I've already")) result.message else "Not sent: ${result.message}")
        }
    }

    /** The owner picked one of the people PA asked about. */
    fun choose(contact: com.paa.assistant.core.messaging.Contact) {
        val p = _uiState.value.pendingSend ?: return
        _uiState.value = _uiState.value.copy(pendingSend = p.copy(contact = contact, alternatives = emptyList(), choose = false))
        deliverResponse("Send to ${contact.name}?\n\"${p.text}\"")
    }

    /** "the SRM one" / "Sarthak bhai": a spoken answer to "which one?" — the option whose saved name has those words. */
    private fun chooseBySaying(said: String): Boolean {
        val p = _uiState.value.pendingSend?.takeIf { it.choose } ?: return false
        val opts = listOf(p.contact) + p.alternatives
        val shared = opts.map { it.name.lowercase().split(Regex("\\s+")).first() }.toSet()
        val words = said.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 && it !in shared }
        val hit = opts.filter { o -> val n = o.name.lowercase().split(Regex("\\s+")); words.any { w -> n.any { it.startsWith(w) } } }
        if (hit.size != 1) return false
        choose(hit.first())
        return true
    }

    fun cancelSend() {
        _uiState.value = _uiState.value.copy(pendingSend = null)
        deliverResponse("Okay, not sent.")
    }

    // Replies are shown as text in the popup only — never read aloud (user preference: privacy)
    fun speakText(text: String) {
        _uiState.value = _uiState.value.copy(
            state = AssistantState.IDLE,
            responseText = text,
            finalUserText = ""
        )
    }

    private fun deliverResponse(text: String) {
        val asked = _uiState.value.finalUserText
        if (asked.isNotBlank() && !lastInputPrivate) synchronized(turns) {
            turns.addLast(asked to text)
            while (turns.size > 8) turns.removeFirst()
        }
        // the PA chat thread shows every exchange (private ones too: it stays on the phone)
        if (asked.isNotBlank()) viewModelScope.launch {
            com.paa.assistant.core.brain.PaThread.add(chatHistory, mine = true, text = asked)
            com.paa.assistant.core.brain.PaThread.add(chatHistory, mine = false, text = text)
        }
        _uiState.value = _uiState.value.copy(
            state = AssistantState.IDLE,
            responseText = text
        )
        if (followUpEnabled) viewModelScope.launch {
            kotlinx.coroutines.delay(700)
            if (_uiState.value.state == AssistantState.IDLE) {
                inFollowUp = true
                startListening(keepResponse = true)
            }
        }
    }

    private fun buildConfirmation(result: LocalParseResult): String {
        val title = result.taskTitle ?: "your task"
        return if (result.timestamp != null) {
            val formattedTime = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).format(java.util.Date(result.timestamp))
            "Got it! I've scheduled '$title' for $formattedTime."
        } else {
            "Added '$title' to your tasks."
        }
    }

    /** Popup closed. SpeechManager is app-wide, so only stop it — releasing killed speech for later popups. */
    fun release() {
        speechManager.stopListening()
        speechManager.stopSpeaking()
        speechManager.releaseRecognizer()
    }
}
