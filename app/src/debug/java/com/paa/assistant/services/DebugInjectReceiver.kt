package com.paa.assistant.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Debug only: `adb shell am broadcast -a com.paa.assistant.DEBUG_INJECT --es text "..." [--es chat X] [--ez group true] [--ez out true]`. */
@AndroidEntryPoint
class DebugInjectReceiver : BroadcastReceiver() {
    @Inject lateinit var processor: ChatMessageProcessor
    @Inject lateinit var repository: com.paa.assistant.data.repository.TaskRepository

    override fun onReceive(context: Context, intent: Intent) {
        // --el deltask <id>: delete one task the owner asked to remove (stops its ring, cancels its alarm)
        // --es sql "<UPDATE/DELETE …>": one owner-approved data fix on the encrypted DB
        // --es patext "<question>": PA's one brain on this phone's data, reply to logcat (PAA_Debug). Read-only questions
        // only when testing on the owner's phone: edits would really run.
        intent.getStringExtra("patext")?.let { q ->
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val db = com.paa.assistant.data.db.AppDatabase.getInstance(context)
                    val t0 = System.currentTimeMillis()
                    val out = com.paa.assistant.core.brain.PaAgent.turn(context, repository, db.moneyDao(), q, emptyList())
                    android.util.Log.i("PAA_Debug", "pa ${(System.currentTimeMillis() - t0)} ms: $out")
                } catch (e: Exception) {
                    android.util.Log.e("PAA_Debug", "pa failed: ${e.javaClass.simpleName}: ${e.message}")
                } finally { pending.finish() }
            }
            return
        }
        if (intent.hasExtra("deltask") || intent.hasExtra("sql")) {
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val db = com.paa.assistant.data.db.AppDatabase.getInstance(context)
                    if (intent.hasExtra("deltask")) {
                        val id = intent.getLongExtra("deltask", -1L)
                        PaaCallService.current?.onDisconnect()
                        com.paa.assistant.core.reminders.ReminderScheduler.cancel(context, id)
                        db.taskDao().deleteById(id)
                        context.getSystemService(android.app.NotificationManager::class.java).cancelAll()
                        android.util.Log.i("PAA_Debug", "deleted task $id")
                    }
                    intent.getStringExtra("sql")?.let { db.openHelper.writableDatabase.execSQL(it); android.util.Log.i("PAA_Debug", "sql ok") }
                } catch (e: Exception) {
                    android.util.Log.e("PAA_Debug", "fix failed: ${e.javaClass.simpleName}: ${e.message}")
                } finally { pending.finish() }
            }
            return
        }
        // --ez reset true: clean slate for tools/eval_chats.py (chat tasks, chat memory, ✓/✗ examples, log)
        if (intent.getBooleanExtra("reset", false)) {
            // Wipes every chat task, the chat history and the owner's ✓/✗: emulator only. On 2026-11-19 a test
            // script sent this to the owner's phone and destroyed their feedback (tasks/history were restored).
            val emulator = android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.HARDWARE in setOf("goldfish", "ranchu") ||
                android.os.Build.PRODUCT.contains("sdk")
            if (!emulator) { android.util.Log.e("PAA_Debug", "reset refused: not an emulator"); return }
            CoroutineScope(Dispatchers.IO).launch {
                repository.deleteAllChatTasks()
                com.paa.assistant.data.db.AppDatabase.getInstance(context).openHelper.writableDatabase.apply {
                    execSQL("DELETE FROM chat_history")
                    execSQL("DELETE FROM task_feedback")
                }
                DetectionLog.init(context)
                DetectionLog.clear()
            }
            return
        }
        // --es delete_ids "1,2,3": delete exactly these tasks (owner-approved cleanup) and their alarms
        intent.getStringExtra("delete_ids")?.let { csv ->
            val ids = csv.split(",").mapNotNull { it.trim().toLongOrNull() }
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val db = com.paa.assistant.data.db.AppDatabase.getInstance(context).openHelper.writableDatabase
                    ids.forEach { id ->
                        com.paa.assistant.core.reminders.ReminderScheduler.cancel(context, id)
                        db.execSQL("DELETE FROM tasks WHERE id = ?", arrayOf<Any>(id))
                    }
                    android.util.Log.i("PAA_Debug", "deleted tasks ${ids.joinToString(",")}")
                } finally { pending.finish() }
            }
            return
        }
        // --es delete_source_like X: delete tasks whose source contains X (leftover test scenarios) and their alarms
        intent.getStringExtra("delete_source_like")?.takeIf { it.length >= 4 }?.let { like ->
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val db = com.paa.assistant.data.db.AppDatabase.getInstance(context).openHelper.writableDatabase
                    val ids = mutableListOf<Long>()
                    db.query("SELECT id FROM tasks WHERE sourceApp LIKE ?", arrayOf<Any>("%$like%")).use { c -> while (c.moveToNext()) ids += c.getLong(0) }
                    ids.forEach { com.paa.assistant.core.reminders.ReminderScheduler.cancel(context, it) }
                    db.execSQL("DELETE FROM tasks WHERE sourceApp LIKE ?", arrayOf<Any>("%$like%"))
                    db.execSQL("DELETE FROM chat_history WHERE chatKey LIKE ?", arrayOf<Any>("%$like%"))
                    android.util.Log.i("PAA_Debug", "deleted ${ids.size} tasks (and chat lines) like $like")
                } finally { pending.finish() }
            }
            return
        }
        // --ez restore true: put back tasks, chat lines and log entries from files/restore.json (same shape as dumpall),
        // then delete that file
        if (intent.getBooleanExtra("restore", false)) {
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                val f = java.io.File(context.filesDir, "restore.json")
                try {
                    val j = org.json.JSONObject(f.readText())
                    val db = com.paa.assistant.data.db.AppDatabase.getInstance(context).openHelper.writableDatabase
                    fun v(o: org.json.JSONObject, k: String): Any? = if (o.isNull(k)) null else o.getString(k)
                    val tasks = j.getJSONArray("tasks")
                    db.beginTransaction()
                    try {
                        for (i in 0 until tasks.length()) {
                            val t = tasks.getJSONObject(i)
                            db.execSQL(
                                "INSERT OR REPLACE INTO tasks (id,title,status,priority,dueTimestamp,tags,sourceApp,sourceMessage,aiReason," +
                                    "createdAt,updatedAt,category,reminderMinutesBefore,geofenceRadiusMeters,geofenceTransition) " +
                                    "VALUES (?,?,?,?,?,?,?,?,?,?,?,'general',0,150,1)",
                                arrayOf(v(t, "id"), v(t, "title"), v(t, "status"), v(t, "priority"), v(t, "dueTimestamp"), v(t, "tags"),
                                    v(t, "sourceApp"), v(t, "sourceMessage"), v(t, "aiReason"), v(t, "createdAt"), v(t, "updatedAt"))
                            )
                        }
                        val chat = j.getJSONArray("chat")
                        for (i in 0 until chat.length()) {
                            val c = chat.getJSONObject(i)
                            db.execSQL(
                                "INSERT INTO chat_history (chatKey,line,createdAt,pending,isGroup) VALUES (?,?,?,?,?)",
                                arrayOf(v(c, "chatKey"), v(c, "line"), v(c, "createdAt"), v(c, "pending"), v(c, "isGroup"))
                            )
                        }
                        db.setTransactionSuccessful()
                    } finally { db.endTransaction() }
                    DetectionLog.init(context)
                    DetectionLog.restore(j.getJSONArray("log").toString())
                    android.util.Log.i("PAA_Debug", "restored ${tasks.length()} tasks, ${j.getJSONArray("chat").length()} chat lines")
                } catch (e: Exception) {
                    android.util.Log.e("PAA_Debug", "restore failed: ${e.javaClass.simpleName}: ${e.message}")
                } finally { f.delete(); pending.finish() }
            }
            return
        }
        // --ez dumpall true: tasks (with source message + AI reason), saved chat lines and the detection log, as one
        // plaintext JSON in the app's private files (pull with run-as, then delete) — for reviewing faults
        if (intent.getBooleanExtra("dumpall", false)) {
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    DetectionLog.init(context)
                    val db = com.paa.assistant.data.db.AppDatabase.getInstance(context).openHelper.readableDatabase
                    fun rows(sql: String): org.json.JSONArray = org.json.JSONArray().also { arr ->
                        db.query(sql).use { c ->
                            while (c.moveToNext()) arr.put(org.json.JSONObject().also { o ->
                                for (i in 0 until c.columnCount) o.put(c.getColumnName(i), if (c.isNull(i)) org.json.JSONObject.NULL else c.getString(i))
                            })
                        }
                    }
                    val since = System.currentTimeMillis() - 45L * 24 * 3600 * 1000
                    val out = org.json.JSONObject()
                        .put("tasks", rows("SELECT id,title,status,priority,dueTimestamp,tags,sourceApp,sourceMessage,aiReason,createdAt,updatedAt FROM tasks WHERE createdAt > $since ORDER BY createdAt"))
                        .put("chat", rows("SELECT chatKey,line,createdAt,pending,isGroup FROM chat_history ORDER BY createdAt"))
                        .put("log", org.json.JSONArray(DetectionLog.json()))
                        .put("txns", rows("SELECT * FROM transactions WHERE at > $since ORDER BY at"))
                        .put("ledger", rows("SELECT * FROM ledger"))
                        .put("facts", rows("SELECT * FROM memory_facts"))
                    java.io.File(context.filesDir, "dumpall_debug.json").writeText(out.toString())
                } finally { pending.finish() }
            }
            return
        }
        // --ez dumplog true: plaintext copy of the (encrypted) detection log for tools/eval_chats.py
        if (intent.getBooleanExtra("dumplog", false)) {
            DetectionLog.init(context)
            java.io.File(context.filesDir, "detection_log_debug.json").writeText(DetectionLog.json())
            return
        }
        // --ez spk_test true: voice-lock benchmark on synthetic voices (the phone's own TTS voices, en-IN + hi-IN):
        // same-voice vs other-voice scores for WeSpeaker and Vosk → files/spk_test.json (scores only, audio deleted)
        if (intent.getBooleanExtra("spk_test", false)) {
            // Not goAsync(): it takes minutes, far beyond the broadcast time limit (the app's services keep it alive)
            CoroutineScope(Dispatchers.Default).launch {
                try { SpkBench.run(context.applicationContext) } catch (e: Throwable) {
                    java.io.File(context.filesDir, "spk_test.json").writeText("{\"error\":\"${e.javaClass.simpleName}: ${e.message?.take(80)}\"}")
                }
            }
            return
        }
        // --ez ai_calls_all true|false: the owner's "allow AI calls to all my contacts" (set on their instruction)
        if (intent.hasExtra("ai_calls_all")) {
            com.paa.assistant.core.skills.CallRequests.setAllowAll(context, intent.getBooleanExtra("ai_calls_all", false))
            java.io.File(context.filesDir, "powers.txt").writeText("allow_all=" + com.paa.assistant.core.skills.CallRequests.allowAll(context))
            return
        }
        // --ez wa_typecheck true: dry run of PAA typing into the open chat (nothing typed) → files/powers.txt
        if (intent.getBooleanExtra("wa_typecheck", false)) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                java.io.File(context.filesDir, "powers.txt").writeText(ChatTaskAccessibilityService.typeCheck("com.whatsapp"))
            }
            return
        }
        // --ez wa_tree true: WhatsApp's screen structure (no text) → files/wa_tree.txt
        if (intent.getBooleanExtra("wa_tree", false)) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                java.io.File(context.filesDir, "wa_tree.txt").writeText(ChatTaskAccessibilityService.structure("com.whatsapp") ?: "service not running")
            }
            return
        }
        // --ez stt_test true: phone TTS says a known sentence → 8 kHz (call quality) → on-device STT → files/powers.txt
        if (intent.getBooleanExtra("stt_test", false)) {
            CoroutineScope(Dispatchers.Default).launch {
                val r = runCatching {
                    val sentence = "Yes we are open till eleven tonight, you can come at nine"
                    val ready = kotlinx.coroutines.CompletableDeferred<android.speech.tts.TextToSpeech>()
                    var t: android.speech.tts.TextToSpeech? = null
                    t = android.speech.tts.TextToSpeech(context) { ready.complete(t!!) }
                    val tts = ready.await(); tts.language = java.util.Locale("en", "IN")
                    val f = java.io.File(context.cacheDir, "stt_test.wav"); val done = kotlinx.coroutines.CompletableDeferred<Unit>()
                    tts.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(id: String?) {}; override fun onDone(id: String?) { done.complete(Unit) }
                        @Deprecated("") override fun onError(id: String?) { done.complete(Unit) } })
                    tts.synthesizeToFile(sentence, null, f, "x"); done.await(); tts.shutdown()
                    val b = java.nio.ByteBuffer.wrap(f.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN); f.delete()
                    val rate = b.getInt(24); var p = 12; var pcm = ShortArray(0)
                    while (p + 8 <= b.limit()) { val id = String(ByteArray(4) { b.get(p + it) }); val len = b.getInt(p + 4)
                        if (id == "data") { pcm = ShortArray(minOf(len, b.limit() - p - 8) / 2) { b.getShort(p + 8 + 2 * it) }; break }; p += 8 + len + (len and 1) }
                    val n8 = (pcm.size.toLong() * 8000 / rate).toInt()
                    val p8 = ShortArray(n8) { (pcm[(it.toLong() * rate / 8000).toInt()] / 4).toShort() }      // call quality + quiet (silent mode)
                    val up = ShortArray(n8 * 2) { i -> p8[minOf(i / 2, n8 - 1)] }
                    val boosted = com.paa.assistant.core.audio.VoiceCalibration.louder(up)
                    val heard = com.paa.assistant.core.audio.OnDeviceStt.transcribe(context, boosted, "en-IN")
                    // live (streaming) version: 20 ms chunks at real speed, like a call
                    val sess = com.paa.assistant.core.audio.OnDeviceStt.start(context, "en-IN")
                    var i = 0
                    while (sess != null && i < up.size) { val e = minOf(up.size, i + 320); sess.write(up.copyOfRange(i, e).let { com.paa.assistant.core.audio.VoiceCalibration.louder(it) }); i = e; kotlinx.coroutines.delay(20) }
                    val t1 = System.currentTimeMillis(); val live = sess?.finish(); val after = System.currentTimeMillis() - t1
                    "live: $live (ready ${after} ms after speech ended) | said: $sentence | heard: $heard | err=${com.paa.assistant.core.audio.OnDeviceStt.lastError} | ${com.paa.assistant.core.audio.OnDeviceStt.lastMs} ms for ${up.size / 16} ms of audio"
                }.getOrElse { "stt_test error: ${it.javaClass.simpleName}: ${it.message}" }
                java.io.File(context.filesDir, "powers.txt").writeText(r)
            }
            return
        }
        // --ez stt_check true: is Android's on-device speech recognition available (languages)? → files/powers.txt
        if (intent.getBooleanExtra("stt_check", false)) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val avail = runCatching { android.speech.SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrElse { false }
                val any = android.speech.SpeechRecognizer.isRecognitionAvailable(context)
                val r = StringBuilder("ondevice=$avail any=$any")
                if (avail) runCatching {
                    val sr = android.speech.SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    sr.checkRecognitionSupport(android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH),
                        context.mainExecutor, object : android.speech.RecognitionSupportCallback {
                            override fun onSupportResult(s: android.speech.RecognitionSupport) {
                                java.io.File(context.filesDir, "powers.txt").writeText("$r installed=${s.installedOnDeviceLanguages} supported=${s.supportedOnDeviceLanguages.take(12)}")
                                sr.destroy()
                            }
                            override fun onError(e: Int) { java.io.File(context.filesDir, "powers.txt").writeText("$r supportError=$e"); sr.destroy() }
                        })
                }.onFailure { java.io.File(context.filesDir, "powers.txt").writeText("$r err=${it.javaClass.simpleName}") }
                else java.io.File(context.filesDir, "powers.txt").writeText(r.toString())
            }
            return
        }
        // --ez me_check true: does the owner's "Me" context build? → files/powers.txt (sizes + status only, no content)
        if (intent.getBooleanExtra("me_check", false)) {
            CoroutineScope(Dispatchers.IO).launch {
                val r = runCatching {
                    val t = com.paa.assistant.core.brain.OwnerContext.build(context, repository)
                    val st = com.paa.assistant.core.brain.OwnerContext.status(context, repository)
                    "me ok: ${t.length} chars, ${t.lines().count { it.startsWith("- ") }} items, sections=" +
                        t.lines().filter { it.isNotBlank() && !it.startsWith("- ") && !it.startsWith("Right now") }.joinToString("|") +
                        ", status=${st?.kind ?: "none"}"
                }.getOrElse { "me error: ${it.javaClass.simpleName}: ${it.message}" }
                java.io.File(context.filesDir, "powers.txt").writeText(r)
            }
            return
        }
        // --es redirect_cmd "when X asks to call, call Y": the owner's call-back redirect (names stay on the phone)
        intent.getStringExtra("redirect_cmd")?.let { cmd ->
            val r = com.paa.assistant.core.skills.GuestCalls.parseRedirect(cmd)
            if (r != null) com.paa.assistant.core.skills.GuestCalls.setRedirect(context, r.first, r.second)
            java.io.File(context.filesDir, "powers.txt").writeText(if (r != null) "redirect set" else "redirect not understood")
            return
        }
        // --ez powers_up true: what the "PAA powers" tile does → files/powers.txt
        if (intent.getBooleanExtra("powers_up", false)) {
            CoroutineScope(Dispatchers.IO).launch {
                val st = com.paa.assistant.core.shell.PhonePowers.bringUp(context.applicationContext)
                java.io.File(context.filesDir, "powers.txt").writeText("up: $st | wss=${com.paa.assistant.core.shell.PhonePowers.canWriteSecure(context)}")
            }
            return
        }
        // --ez powers_ping true: can PAA reach its shell helper? → files/powers.txt
        if (intent.getBooleanExtra("powers_ping", false)) {
            CoroutineScope(Dispatchers.IO).launch {
                // --es powers_token X (debug): accept a helper started by hand from the laptop with this secret
                intent.getStringExtra("powers_token")?.let {
                    context.getSharedPreferences("paa_powers", android.content.Context.MODE_PRIVATE).edit().putString("token", it).commit()
                }
                var ok = false
                repeat(20) { if (!ok) { ok = com.paa.assistant.core.shell.PhonePowers.helperAlive(context); if (!ok) Thread.sleep(500) } }
                java.io.File(context.filesDir, "powers.txt").writeText("helper=$ok paired=${com.paa.assistant.core.shell.PhonePowers.isPaired(context)} ${com.paa.assistant.core.shell.PhonePowers.keyCheck(context)} | ${com.paa.assistant.core.shell.PhonePowers.connectCheck(context)}")
            }
            return
        }
        // --ez call_probe true: arm the call-audio test (same as the 📞 button; open PAA first so it may use the mic)
        if (intent.getBooleanExtra("call_probe", false)) { CallAudioProbeService.start(context); return }
        // --ez mic_test true: loudness of each microphone source (phone's speaker says a sentence) → files/mic_test.json
        if (intent.getBooleanExtra("mic_test", false)) {
            CoroutineScope(Dispatchers.Default).launch {
                try { MicBench.run(context.applicationContext) } catch (e: Throwable) {
                    java.io.File(context.filesDir, "mic_test.json").writeText("{\"error\":\"${e.javaClass.simpleName}\"}")
                }
            }
            return
        }
        // --es command "remember that …": run a phone-local command (personal memory) and write the reply to
        // files/command_debug.txt (pull with run-as, then delete) — lets tests run without touching the screen
        intent.getStringExtra("command")?.let { cmd ->
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val reply = repository.memoryCommand(cmd) ?: "(not a phone-local command)"
                    java.io.File(context.filesDir, "command_debug.txt").writeText(reply)
                } finally { pending.finish() }
            }
            return
        }
        val text = intent.getStringExtra("text") ?: return
        // Test chats are made-up names: treat them as people unless the test says --ez business true
        if (!intent.getBooleanExtra("business", false)) SenderKinds.testPeople += (intent.getStringExtra("chat") ?: "Rahul").lowercase()
        // Not goAsync(): the AI takes ~1 min, far beyond the broadcast time limit (→ ANR kill)
        CoroutineScope(Dispatchers.Default).launch {
            run {
                DetectionLog.init(context)
                processor.process(
                    ChatMessage(
                        text = text, app = ChatApp.WHATSAPP,
                        outgoing = intent.getBooleanExtra("out", false),
                        chatName = intent.getStringExtra("chat") ?: "Rahul",
                        sender = intent.getStringExtra("sender"),
                        isGroup = intent.getBooleanExtra("group", false)
                    )
                )
            }
        }
    }
}
