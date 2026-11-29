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
                    HubClient.ShopItem(w.query, w.size?.let { it.amount to when (it.unit) { QtyUnit.G -> "g"; QtyUnit.ML -> "ml"; QtyUnit.PC -> "pc" } }, w.brand)
                }
                HubClient(pairing).shop(req.app.key, items, here(context))
                    .onSuccess { onDone(it) }
                    .onFailure { phoneOrGiveUp(req, onDone) }
            }
            val what = req.items.joinToString(", ") { it.query }
            return if (req.app.key == "all") "Comparing $what on Zepto, Blinkit, Instamart and Flipkart Minutes… (about a minute per few items)"
                else "Looking for the cheapest ${req.wants.query} on ${req.app.label} on the laptop…"
        }
        phoneOrGiveUp(req, onDone)
        return "Looking for the cheapest ${req.wants.query} on ${req.app.label}… keep the phone unlocked."
    }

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
