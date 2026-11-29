package com.paa.assistant.core.shop

/** What PAA says after a shopping run. */
object ShopText {
    fun of(r: ShopResult, req: ShopRequest): String {
        val limits = listOfNotNull(req.wants.size?.let { "$it pack" }, req.wants.brand?.let { "$it only" }).joinToString(", ")
        val lim = if (limits.isEmpty()) "" else " ($limits)"
        return when (r) {
            is ShopResult.InCart -> {
                val o = r.offer
                val what = "${o.name}${o.qty?.let { ", $it" } ?: ""} at ₹${fmt(o.price)} (${o.unitPriceText()})"
                (if (r.alreadyThere) "$what was already in your ${req.app.label} cart" else "Added $what to your ${req.app.label} cart") +
                    " — the cheapest of ${r.matching} that fit$lim. The cart is open; check it and pay yourself."
            }
            is ShopResult.NoMatch -> "Nothing on ${req.app.label} fits$lim for \"${req.wants.query}\" — I added nothing."
            is ShopResult.Stopped -> "I stopped shopping on ${req.app.label}: ${r.reason}. Nothing was paid."
        }
    }

    private fun fmt(v: Double) = if (v % 1.0 == 0.0) v.toLong().toString() else String.format(java.util.Locale.ENGLISH, "%.2f", v)
}
