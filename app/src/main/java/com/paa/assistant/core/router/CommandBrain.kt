package com.paa.assistant.core.router

import android.content.Context
import com.paa.assistant.core.hub.HubClient
import com.paa.assistant.core.hub.HubSettings
import com.paa.assistant.core.shop.Qty
import com.paa.assistant.core.shop.QtyUnit
import com.paa.assistant.core.shop.ShopApp
import com.paa.assistant.core.shop.ShopRequest
import com.paa.assistant.core.shop.Wants
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The command brain: every typed/spoken command is first read by the laptop's model (any phrasing — English,
 * Hinglish, Hindi), which returns one action. The phone runs it with its own handlers; anything the brain can't run
 * ([Act.intent] message/call/email/web_question/other) or no laptop → the phone's rules as before.
 * After a failure the laptop is skipped for 2 minutes so an absent laptop doesn't slow every command.
 */
object CommandBrain {
    data class Act(
        val intent: String,
        val title: String?,
        val whenMs: Long?,
        val hasTime: Boolean,
        val scope: String?,
        val app: String,
        val items: List<Wants>,
        val contact: String?,
        val body: String?,
    )

    @Volatile private var downUntil = 0L

    suspend fun ask(context: Context, text: String): Act? {
        if (System.currentTimeMillis() < downUntil) return null
        val s = HubSettings(context)
        val pairing = s.pairing?.takeIf { s.enabled } ?: return null
        val now = SimpleDateFormat("EEEE yyyy-MM-dd HH:mm", Locale.ENGLISH).format(Date())
        val o = kotlinx.coroutines.withTimeoutOrNull(12_000) { HubClient(pairing).command(text, now).getOrNull() }
        if (o == null) { downUntil = System.currentTimeMillis() + 120_000; return null }
        return parse(o)
    }

    fun parse(o: JSONObject): Act {
        fun str(k: String) = if (o.isNull(k)) null else o.optString(k).takeIf { it.isNotBlank() && it != "null" }
        val w = str("when")
        val ms = w?.let { runCatching {
            (if (w.length > 10) SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ENGLISH) else SimpleDateFormat("yyyy-MM-dd", Locale.ENGLISH)).parse(w)?.time
        }.getOrNull() }
        val arr = o.optJSONArray("items")
        val items = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
            val it = arr!!.optJSONObject(i) ?: return@mapNotNull null
            val q = it.optString("query").trim().takeIf { s -> s.isNotEmpty() } ?: return@mapNotNull null
            val size = it.optJSONArray("size")?.let { s ->
                when (s.optString(1)) { "g" -> QtyUnit.G; "ml" -> QtyUnit.ML; "pc" -> QtyUnit.PC; else -> null }?.let { u -> Qty(s.optDouble(0), u) }
            }
            Wants(q, size, it.optString("brand").takeIf { b -> b.isNotBlank() && b != "null" },
                str("restaurant"), it.optInt("count", 1).coerceIn(1, 20))
        }
        return Act(o.optString("intent", "other"), str("title"), ms, (w?.length ?: 0) > 10, str("scope"),
            o.optString("app", "none"), items, str("contact"), str("body"))
    }

    /** Task / alarm actions as the phone's own parse result, or null. */
    fun toLocal(a: Act, raw: String): LocalParseResult? = when (a.intent) {
        "task_add" -> a.title?.let { LocalParseResult(LocalIntent.CREATE_TASK, it, a.whenMs, rawInput = raw) }
        "task_complete" -> a.title?.let { LocalParseResult(LocalIntent.COMPLETE_TASK, it, rawInput = raw) }
        "task_delete" -> a.title?.let { LocalParseResult(LocalIntent.DELETE_TASK, it, rawInput = raw) }
        "tasks_list" -> LocalParseResult(LocalIntent.LIST_TASKS, timestamp = a.whenMs?.let { endOfDay(it) }, rawInput = raw)
        "alarm" -> a.whenMs?.takeIf { a.hasTime }?.let { LocalParseResult(LocalIntent.SET_TIMER, a.title ?: "Alarm", it, rawInput = raw) }
        else -> null
    }

    fun toBulk(a: Act): BulkTasks? = when (a.intent) {
        "tasks_delete_all" -> BulkTasks(delete = true, chatOnly = a.scope == "chat")
        "tasks_complete_all" -> BulkTasks(delete = false, chatOnly = a.scope == "chat")
        else -> null
    }

    fun toShop(a: Act): ShopRequest? {
        if (a.intent != "shop_buy" && a.intent != "shop_compare") return null
        val app = ShopApp.ALL.firstOrNull { it.key == a.app } ?: ShopApp.ALL.first { it.key == "all" }
        return if (a.items.isEmpty()) null else ShopRequest(app, a.items, compareOnly = a.intent == "shop_compare")
    }

    private fun endOfDay(ms: Long): Long = java.util.Calendar.getInstance().apply {
        timeInMillis = ms; set(java.util.Calendar.HOUR_OF_DAY, 23); set(java.util.Calendar.MINUTE, 59)
    }.timeInMillis
}
