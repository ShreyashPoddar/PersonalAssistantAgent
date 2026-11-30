package com.paa.assistant.core.shop

import android.content.Context
import com.paa.assistant.core.hub.HubClient
import com.paa.assistant.core.hub.HubSettings
import kotlinx.coroutines.launch

/**
 * Where a shopping request runs: the laptop first (PAA Shopper in the owner's Chrome — the phone stays free), else the
 * phone itself when it can drive that app (Zepto). Either way it stops at the cart; the owner pays.
 */
object Shopper {
    fun start(context: Context, req: ShopRequest, onDone: (String) -> kotlin.Unit): String {
        val settings = HubSettings(context)
        val pairing = settings.pairing?.takeIf { settings.enabled }
        if (pairing != null) {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                val items = req.items.map { w ->
                    HubClient.ShopItem(w.query, w.size?.let { it.amount to when (it.unit) { QtyUnit.G -> "g"; QtyUnit.ML -> "ml"; QtyUnit.PC -> "pc" } }, w.brand, w.restaurant, w.count)
                }
                HubClient(pairing).shop(req.app.key, items, here(context), req.compareOnly)
                    .onSuccess {
                        if (it.added && it.shop != null) { lastShop = it.shop; lastShopAt = System.currentTimeMillis() }
                        if (req.compareOnly) { lastCompare = req; lastCompareAt = System.currentTimeMillis() }
                        onDone(when {
                            req.compareOnly -> it.text + " Say \"add it\" to put it in the cart."
                            it.added && it.shop != null -> it.text + " Say \"order it cash on delivery\" if you want me to order."
                            else -> it.text
                        })
                    }
                    .onFailure { phoneOrGiveUp(req, onDone) }
            }
            val what = req.items.joinToString(", ") { it.query }
            if (req.compareOnly) return "Checking prices for $what" + (if (req.app.key == "all") " on Zepto, Blinkit, Instamart and Flipkart Minutes…" else " on ${req.app.label}…")
            if (req.app.food) return "Looking for $what on ${req.app.label}" + (req.wants.restaurant?.let { " from $it" } ?: "") + "…"
            return if (req.app.key == "all") "Comparing $what on Zepto, Blinkit, Instamart and Flipkart Minutes… (about a minute per few items)"
                else "Looking for the cheapest ${req.wants.query} on ${req.app.label} on the laptop…"
        }
        phoneOrGiveUp(req, onDone)
        return "Looking for the cheapest ${req.wants.query} on ${req.app.label}… keep the phone unlocked."
    }

    // ── ordering (cash on delivery) ──────────────────────────────────────────────────────────────────────────────
    @Volatile private var lastCompare: ShopRequest? = null
    @Volatile private var lastCompareAt = 0L
    private val ADD_IT = Regex("^(?:ok(?:ay)?,?\\s+|yes,?\\s+|haan,?\\s+)?(?:add (?:it|that|this|them|these|those)(?: to (?:the |my )?cart)?|put (?:it|them) in (?:the |my )?cart|add karo|add kar do|cart me daal do|daal do)\\b")

    /** "add it" after a price comparison: run that same request for real (adds to the cheapest shop's cart). */
    fun addLastCompare(context: Context, input: String, onDone: (String) -> kotlin.Unit): String? {
        val req = lastCompare ?: return null
        if (System.currentTimeMillis() - lastCompareAt > 15 * 60_000 || !ADD_IT.containsMatchIn(input.lowercase().trim())) return null
        lastCompare = null
        return start(context, req.copy(compareOnly = false), onDone)
    }

    @Volatile private var lastShop: String? = null
    @Volatile private var lastShopAt = 0L
    private data class PendingOrder(val app: String, val total: Double, val at: Long)
    @Volatile private var pending: PendingOrder? = null

    private val ORDER = Regex("\\b(order (it|this|that|kar do|karo|kardo|place karo)|place (the |my )?order|cash on delivery|\\bcod\\b|order now|order kar)\\b")

    /**
     * "order it cash on delivery" after a shopping reply → read that shop's cart and ask to confirm its exact total;
     * "yes" → place it (COD). Returns the immediate reply, or null when [input] isn't about ordering.
     * Nothing is ordered without that yes, and any other answer cancels.
     */
    fun handleOrder(context: Context, input: String, onDone: (String) -> kotlin.Unit): String? {
        val said = input.lowercase().trim()
        val now = System.currentTimeMillis()
        pending?.let { p ->
            pending = null
            if (now - p.at > 3 * 60_000) return null   // stale: treat this as a new command
            if (!com.paa.assistant.core.router.BulkTasks.isYes(said)) return "Okay, I didn't order anything."
            val pairing = pairing(context) ?: return "The laptop isn't reachable, so I can't order. Nothing was ordered."
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                onDone(HubClient(pairing).placeOrder(p.app, p.total).getOrElse {
                    "I lost the connection to the laptop while ordering. Check the app before trying again — I won't retry."
                })
            }
            return "Placing the order with cash on delivery…"
        }
        if (!ORDER.containsMatchIn(said)) return null
        if (ShopRequest.parse(said) != null) return null   // "order atta 5kg on blinkit…": shop first; ordering is asked after
        val named = ShopApp.ALL.firstOrNull { a -> a.key != "all" && a.names.any { Regex("\\b" + Regex.escape(it) + "\\b").containsMatchIn(said) } }?.key
        val app = named ?: lastShop?.takeIf { now - lastShopAt < 30 * 60_000 }
            ?: return "Which shop's cart should I order? Say, for example, \"order my Blinkit cart cash on delivery\"."
        val pairing = pairing(context) ?: return "The laptop isn't reachable, so I can't order."
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            HubClient(pairing).previewOrder(app)
                .onSuccess { (text, total) -> if (total != null) pending = PendingOrder(app, total, System.currentTimeMillis()); onDone(text) }
                .onFailure { onDone("I couldn't read that cart from the laptop. Nothing was ordered.") }
        }
        return "Checking your cart…"
    }

    private fun pairing(context: Context) = HubSettings(context).let { s -> s.pairing?.takeIf { s.enabled } }

    /** Where the phone is now (≤ 8 s, else the last known fix); null without location permission. */
    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun here(context: Context): Pair<Double, Double>? {
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) return null
        return runCatching {
            val client = com.google.android.gms.location.LocationServices.getFusedLocationProviderClient(context)
            val loc = kotlinx.coroutines.withTimeoutOrNull(8_000) {
                com.google.android.gms.tasks.Tasks.await(client.getCurrentLocation(
                    com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY,
                    com.google.android.gms.tasks.CancellationTokenSource().token))
            } ?: com.google.android.gms.tasks.Tasks.await(client.lastLocation)
            loc?.let { it.latitude to it.longitude }
        }.getOrNull()
    }

    private fun phoneOrGiveUp(req: ShopRequest, onDone: (String) -> kotlin.Unit) {
        if (req.app.profile == null || req.items.size > 1) {
            onDone("The laptop shopper isn't reachable (Chrome with PAA Shopper must be open on the laptop). Nothing was added." +
                if (req.app.profile != null) " The phone alone can only do one item at a time." else "")
        } else {
            com.paa.assistant.services.ChatTaskAccessibilityService.shop(req, onDone)
        }
    }
}
