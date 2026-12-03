package com.paa.assistant.core.skills

import android.content.Context
import android.media.AudioManager
import com.paa.assistant.core.audio.VoskEngine
import com.paa.assistant.core.hub.HubClient
import com.paa.assistant.core.hub.HubSettings
import com.paa.assistant.core.shell.PhonePowers
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.data.repository.TaskRepository
import com.paa.assistant.services.DetectionLog
import com.paa.assistant.services.WakeListenerService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Recognizer
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * PAA on the owner's own calls ("Oyee PA, …"), with phone powers on: while a call is up it reads both sides of the
 * call audio (helper), keeps a short running transcript in memory (both sides, never stored), listens on the owner's
 * side for "Oyee PA", and answers into the call so both people hear it; reminders it's asked for become tasks.
 * The transcript goes only to the owner's own laptop when the owner asks something; it's dropped when the call ends.
 */
@Singleton
class CallCompanion @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val repository: TaskRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private val transcript = ArrayDeque<Pair<String, String>>()   // (owner|other, text) — this call only

    /** Follows the phone's audio mode: starts when a call is up, stops when it ends. */
    fun watch() {
        val am = ctx.getSystemService(AudioManager::class.java)
        am.addOnModeChangedListener(ctx.mainExecutor) { mode ->
            if (mode == AudioManager.MODE_IN_CALL) start() else stop()
        }
        if (am.mode == AudioManager.MODE_IN_CALL) start()
    }

    private fun start() {
        if (job?.isActive == true || PhoneCallAgent.active) return
        // owner (2026-12-03): "stop PAA joining my calls for now" — off until he turns it back on
        if (!enabled(ctx)) return
        job = scope.launch {
            if (!PhonePowers.helperAlive(ctx)) return@launch
            val vosk = VoskEngine(ctx)
            val model = vosk.loadModel() ?: return@launch
            val hindi = vosk.loadHindiModel()
            val owner = PhonePowers.tap(2) ?: return@launch
            val other = PhonePowers.tap(3)
            DetectionLog.add("system", "Oyee PA (call)", "👂 listening on this call — either person can say \"Oyee PA\"")
            synchronized(transcript) { transcript.clear() }
            other?.let { s -> launch { listenSide(s, model, hindi, "other") } }
            listenSide(owner, model, hindi, "owner")
        }
    }

    private fun stop() {
        job?.cancel(); job = null
        synchronized(transcript) { transcript.clear() }
    }

    /**
     * One side of the call → transcript, and "Oyee PA, <request>" → PAA answers into the call. Either person may ask:
     * the owner gets full help; the other person gets guest rules (nothing about the owner; notes for the owner as tasks).
     */
    private suspend fun listenSide(inp: InputStream, model: org.vosk.Model, hindi: org.vosk.Model?, who: String) = inp.use {
        val free = Recognizer(model, VoskEngine.SAMPLE_RATE)
        val wake = Recognizer(model, VoskEngine.SAMPLE_RATE, WakeListenerService.WAKE_GRAMMAR).apply { setWords(true) }
        val wakeHi = hindi?.let { Recognizer(it, VoskEngine.SAMPLE_RATE, WakeListenerService.WAKE_GRAMMAR_HI).apply { setWords(true) } }
        val buf = ByteArray(3200)
        var armedAt = 0L          // when "Oyee PA" was heard; this person's next sentence is the request
        while (job?.isActive == true) {
            val n = readFully(inp, buf) ?: break
            val pcm = upsample(buf, n)
            if (wake.acceptWaveForm(pcm, pcm.size) && WakeListenerService.isWake(words(wake.result))) armedAt = System.currentTimeMillis()
            if (wakeHi != null && wakeHi.acceptWaveForm(pcm, pcm.size) && WakeListenerService.isWakeHindi(words(wakeHi.result)))
                armedAt = System.currentTimeMillis()
            if (free.acceptWaveForm(pcm, pcm.size)) {
                val said = JSONObject(free.result).optString("text").trim()
                if (said.isEmpty()) continue
                if (armedAt > 0 && System.currentTimeMillis() - armedAt < 12_000) {
                    val request = WAKE_PREFIX.replace(said, "").trim()
                    armedAt = 0
                    if (request.split(" ").size >= 2) answer(request, who) else armedAt = System.currentTimeMillis()  // "oyee pa" alone: wait for the request
                } else add(who, said)
            }
        }
        free.close(); wake.close(); wakeHi?.close()
    }

    private suspend fun answer(request: String, asker: String) {
        val s = HubSettings(ctx)
        val hub = s.pairing?.takeIf { s.enabled }?.let { HubClient(it) } ?: return
        val owner = com.paa.assistant.core.profile.UserProfile.names.firstOrNull()?.replaceFirstChar { it.uppercase() } ?: "the owner"
        val tr = JSONArray().apply { synchronized(transcript) { transcript.forEach { (w, t) -> put(JSONObject().put("who", w).put("text", t)) } } }
        val now = java.text.SimpleDateFormat("EEEE yyyy-MM-dd HH:mm", java.util.Locale.ENGLISH).format(java.util.Date())
        val oc = com.paa.assistant.core.brain.OwnerContext
        val about = if (asker == "owner") runCatching { oc.build(ctx, repository) }.getOrDefault("") else ""   // owner only
        val status = if (asker == "other") runCatching { oc.status(ctx, repository)?.phrase }.getOrNull() else null
        val r = hub.callAssist(request, tr, owner, now, asker, about, status).getOrNull() ?: return
        r.optJSONObject("task")?.let { t ->
            val title = t.optString("title").trim()
            if (title.isNotEmpty()) {
                val due = t.optString("when").takeIf { it.isNotBlank() && it != "null" }?.let {
                    runCatching { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ENGLISH).parse(it)?.time }.getOrNull()
                }
                repository.createTask(TaskEntity(title = title, dueTimestamp = due,
                    sourceApp = if (asker == "other") "Call (other person asked PAA)" else "Call (Oyee PA)", sourceMessage = request))
            }
        }
        r.optString("say").takeIf { it.isNotBlank() }?.let { PhoneCallAgent.say(ctx, it, PhonePowers.To.BOTH) }
        DetectionLog.add("system", "Oyee PA (call)", "🗣️ answered on the call")
    }

    private fun add(who: String, text: String) {
        val t = text.trim(); if (t.isEmpty()) return
        synchronized(transcript) { transcript.addLast(who to t); while (transcript.size > 60) transcript.removeFirst() }
    }

    private fun words(json: String?): List<Pair<String, Double>> = runCatching {
        val arr = JSONObject(json ?: "").optJSONArray("result") ?: return@runCatching emptyList()
        (0 until arr.length()).map { arr.getJSONObject(it).let { w -> w.getString("word") to w.getDouble("conf") } }
    }.getOrDefault(emptyList())

    private fun readFully(inp: InputStream, b: ByteArray): Int? {
        var got = 0
        while (got < b.size) { val n = inp.read(b, got, b.size - got); if (n < 0) return if (got > 0) got else null; got += n }
        return got
    }

    private fun upsample(b: ByteArray, n: Int): ShortArray {
        val s = ShortArray(n / 2).also { ByteBuffer.wrap(b, 0, n).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }
        return ShortArray(s.size * 2) { i -> val k = i / 2; if (i % 2 == 0 || k + 1 >= s.size) s[k] else ((s[k] + s[k + 1]) / 2).toShort() }
    }

    companion object {
        /** PAA listening/answering on the owner's own calls. Off by default; prefs paa_call_companion/on = true. */
        fun enabled(ctx: Context) = ctx.getSharedPreferences("paa_call_companion", Context.MODE_PRIVATE).getBoolean("on", false)
        private val WAKE_PREFIX = Regex("^(?:(?:oye+|oy|oi|o|oh|hey)\\s+)?(?:p\\s*a|pa|paa)\\b[\\s,]*", RegexOption.IGNORE_CASE)
    }
}
