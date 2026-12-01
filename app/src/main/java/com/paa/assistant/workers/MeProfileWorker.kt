package com.paa.assistant.workers

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.paa.assistant.core.brain.MeProfile
import com.paa.assistant.core.brain.ScreenNotes
import com.paa.assistant.core.hub.HubClient
import com.paa.assistant.core.hub.HubSettings
import com.paa.assistant.data.db.AppDatabase
import com.paa.assistant.services.DetectionLog
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import org.json.JSONObject

/**
 * Every 6 h: new chat lines + screen text since last time → the laptop's model, in chunks, with the profile so far →
 * new / changed facts merged into [MeProfile]. Nothing leaves the owner's phone and laptop. If the laptop can't be
 * reached, the evidence waits for the next run.
 */
@HiltWorker
class MeProfileWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted params: WorkerParameters,
    private val database: AppDatabase,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        runCatching { learn(context, database) }
        return Result.success()
    }

    companion object {
        private const val PREFS = "paa_me"
        private const val CHUNK_CHARS = 9_000
        private const val MAX_CHUNKS = 12

        /** One learning pass; returns how many facts the laptop found. */
        suspend fun learn(ctx: Context, db: AppDatabase): Int {
            val s = HubSettings(ctx)
            val hub = s.pairing?.takeIf { s.enabled }?.let { HubClient(it) } ?: return 0
            val owner = com.paa.assistant.core.profile.UserProfile.names.firstOrNull()?.replaceFirstChar { it.uppercase() } ?: "the owner"
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val after = p.getLong("chat_after", 0L)
            // chat lines, oldest first ("You:" = the owner)
            val lines = db.chatHistoryDao().since(after + 1, 6000).filter { !it.pending }.sortedBy { it.id }
            val chat = lines.map { l ->
                JSONObject().put("src", l.chatKey.substringAfter('|').take(40)).put("text", l.line.replaceFirst(Regex("^You:"), "Me:"))
                    .put("at", l.createdAt)
            }
            val screen = ScreenNotes.drain(ctx)
            val all = chat + screen
            if (all.isEmpty()) return 0
            var found = 0
            var chunks = 0
            var i = 0
            var lastChatAt = after
            val failedScreen = ArrayList<JSONObject>()
            while (i < all.size) {
                val chunk = ArrayList<JSONObject>()
                var size = 0
                while (i < all.size && size < CHUNK_CHARS) { chunk.add(all[i]); size += all[i].optString("text").length + 40; i++ }
                if (chunks++ >= MAX_CHUNKS) {   // the rest next time
                    failedScreen.addAll(chunk.filter { it.optString("src").startsWith("screen:") })
                    failedScreen.addAll(all.drop(i).filter { it.optString("src").startsWith("screen:") }); break
                }
                val profile = MeProfile.forLaptop(MeProfile.all(ctx))
                val facts = hub.meInfer(owner, profile, org.json.JSONArray(chunk)).getOrNull()
                if (facts == null) {   // laptop busy / away: keep everything from here on for next time
                    failedScreen.addAll(chunk.filter { it.optString("src").startsWith("screen:") })
                    failedScreen.addAll(all.drop(i).filter { it.optString("src").startsWith("screen:") })
                    break
                }
                val list = (0 until facts.length()).map { facts.getJSONObject(it) }.map {
                    MeProfile.Found(it.optString("section"), it.optString("field"), it.optString("value"), it.optDouble("confidence", 0.5),
                        it.optBoolean("sensitive"), if (it.isNull("replaces")) null else it.optInt("replaces"))
                }
                MeProfile.merge(ctx, list, if (chunk.any { it.optString("src").startsWith("screen:") }) "chat+screen" else "chat")
                found += list.size
                chunk.filter { !it.optString("src").startsWith("screen:") }.maxOfOrNull { it.optLong("at") }?.let { lastChatAt = maxOf(lastChatAt, it) }
            }
            p.edit().putLong("chat_after", lastChatAt).apply()
            ScreenNotes.restore(ctx, failedScreen)
            DetectionLog.add("system", "Me profile", "learned $found new / changed facts from ${all.size} lines")
            return found
        }
    }
}
