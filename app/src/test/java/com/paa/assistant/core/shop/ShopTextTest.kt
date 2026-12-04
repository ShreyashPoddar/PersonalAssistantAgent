package com.paa.assistant.core.shop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ShopTextTest {
    private val zepto = ShopApp.ALL.first { it.key == "zepto" }

    private fun req(size: Qty? = null, brand: String? = null) =
        ShopRequest(zepto, listOf(Wants("atta", size = size, brand = brand)))

    @Test fun addedWithLimitsAndUnitPrice() {
        val o = Offer("k", "Aashirvaad Atta", 250.0, Qty(5000.0, QtyUnit.G))
        val s = ShopText.of(ShopResult.InCart(o, 10, 3, false), req(Qty(5000.0, QtyUnit.G), "aashirvaad"))
        assertEquals(
            "Added Aashirvaad Atta, 5 kg at ₹250 (₹5.0/100g) to your Zepto cart — the cheapest of 3 that fit " +
                "(5 kg pack, aashirvaad only). The cart is open; check it and pay yourself.", s)
    }

    @Test fun alreadyInCartPaisePriceNoLimits() {
        val o = Offer("k", "Milk", 33.5, Qty(500.0, QtyUnit.ML))
        val s = ShopText.of(ShopResult.InCart(o, 4, 2, true), req())
        assertTrue(s, s.startsWith("Milk, 500 ml at ₹33.50 (₹6.7/100ml) was already in your Zepto cart — the cheapest of 2 that fit."))
    }

    @Test fun unknownSizeShowsQuestionMark() {
        val o = Offer("k", "Eggs", 90.0, null)
        assertTrue(ShopText.of(ShopResult.InCart(o, 1, 1, false), req()).startsWith("Added Eggs at ₹90 (?) to"))
    }

    @Test fun noMatchAndStopped() {
        assertEquals("Nothing on Zepto fits (aashirvaad only) for \"atta\" — I added nothing.",
            ShopText.of(ShopResult.NoMatch(7), req(brand = "aashirvaad")))
        assertEquals("I stopped shopping on Zepto: search box not found. Nothing was paid.",
            ShopText.of(ShopResult.Stopped("search box not found"), req()))
    }

    @Test fun pricesStayLatinOnAnyLocale() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val o = Offer("k", "Milk", 33.5, Qty(500.0, QtyUnit.ML))
            val s = ShopText.of(ShopResult.InCart(o, 1, 1, false), req())
            assertTrue(s, s.contains("₹33.50 (₹6.7/100ml)"))
        } finally { Locale.setDefault(old) }
    }
}
