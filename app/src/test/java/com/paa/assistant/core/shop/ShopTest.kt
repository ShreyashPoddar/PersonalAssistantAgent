package com.paa.assistant.core.shop

import com.paa.assistant.core.flows.ScreenDriver
import com.paa.assistant.core.flows.ScreenNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShopRequestTest {
    @Test fun parsesAppSizeBrand() {
        val r = ShopRequest.parse("get red chilli powder 100g packing only on zepto")!!
        assertEquals("zepto", r.app.names.first())
        assertEquals(Qty(100.0, QtyUnit.G), r.wants.size)
        assertEquals("red chilli powder", r.wants.query)
        assertNull(r.wants.brand)

        val b = ShopRequest.parse("order aashirvaad brand atta 5 kg from zepto")!!
        assertEquals("aashirvaad", b.wants.brand)
        assertEquals(Qty(5000.0, QtyUnit.G), b.wants.size)
        assertEquals("aashirvaad atta", b.wants.query)

        val h = ShopRequest.parse("zepto se 1 litre amul milk mangao")!!
        assertEquals(Qty(1000.0, QtyUnit.ML), h.wants.size)
        assertEquals("amul milk", h.wants.query)
    }

    @Test fun notShopping() {
        assertNull(ShopRequest.parse("get red chilli powder"))            // no app named
        assertNull(ShopRequest.parse("remind me to buy milk on monday"))
        assertNull(ShopRequest.parse("get milk on amazon"))              // not a shop PAA knows
        assertEquals("blinkit", ShopRequest.parse("get atta 5kg on blinkit")!!.app.key)
        assertEquals("instamart", ShopRequest.parse("order eggs from swiggy instamart")!!.app.key)
        val all = ShopRequest.parse("get red chilli powder 100g on all apps")!!
        assertEquals("all" to "red chilli powder", all.app.key to all.wants.query)
        assertEquals("all", ShopRequest.parse("sab jagah se 1kg sugar mangao")!!.app.key)

        val list = ShopRequest.parse("get red chilli powder 100g, aashirvaad brand atta 5 kg and amul milk 1 litre on all apps")!!
        assertEquals(listOf("red chilli powder", "aashirvaad atta", "amul milk"), list.items.map { it.query })
        assertEquals(listOf(Qty(100.0, QtyUnit.G), Qty(5000.0, QtyUnit.G), Qty(1000.0, QtyUnit.ML)), list.items.map { it.size })
        assertEquals("aashirvaad", list.items[1].brand)
        assertEquals(2, ShopRequest.parse("zepto se chini 1kg aur namak mangao")!!.items.size)

        // price questions: compare only (nothing is added), every shop unless one is named
        val q = ShopRequest.parse("compare white peas half a kilogram on all the apps")!!
        assertEquals(Triple("all", "white peas", true), Triple(q.app.key, q.wants.query, q.compareOnly))
        assertEquals(Qty(500.0, QtyUnit.G), q.wants.size)
        assertEquals("all", ShopRequest.parse("what is the price of aashirvaad atta 5 kg")!!.app.key)
        assertEquals("blinkit", ShopRequest.parse("how much is amul butter 100g on blinkit")!!.app.key)
        assertTrue(ShopRequest.parse("cheapest white peas 500 grams")!!.compareOnly)
        assertEquals(false, ShopRequest.parse("get white peas 500g on all apps")!!.compareOnly)

        val f = ShopRequest.parse("order paneer butter masala and 2 butter naan from behrouz biryani on swiggy")!!
        assertEquals("swiggy", f.app.key)
        assertEquals(listOf("paneer butter masala", "butter naan"), f.items.map { it.query })
        assertEquals(listOf("behrouz biryani", "behrouz biryani"), f.items.map { it.restaurant })
        assertEquals("instamart", ShopRequest.parse("get eggs on swiggy instamart")!!.app.key)
        val z = ShopRequest.parse("order 2 veg fried rice from anjappar on zomato")!!
        assertEquals("zomato", z.app.key)
        assertEquals("anjappar", z.wants.restaurant)
        val both = ShopRequest.parse("order chicken biryani on swiggy or zomato")!!
        assertEquals("food", both.app.key)
        assertEquals("chicken biryani", both.wants.query)
        assertNull(ShopRequest.parse("get biryani"))
    }

    @Test fun leadingNumberWithAUnitIsASizeNotACount() {
        val k = ShopRequest.parse("get 2 kilo atta on zepto")!!
        assertEquals(Triple("atta", Qty(2000.0, QtyUnit.G), 1), Triple(k.wants.query, k.wants.size, k.wants.count))
        val l = ShopRequest.parse("order 2 liters amul milk on blinkit")!!
        assertEquals(Triple("amul milk", Qty(2000.0, QtyUnit.ML), 1), Triple(l.wants.query, l.wants.size, l.wants.count))
        assertEquals(Qty(6.0, QtyUnit.PC), ShopRequest.parse("get 6 piece eggs on zepto")!!.wants.size)
        // a real count stays a count
        val c = ShopRequest.parse("get 3 x amul milk 500ml on zepto")!!
        assertEquals(Triple("amul milk", Qty(500.0, QtyUnit.ML), 3), Triple(c.wants.query, c.wants.size, c.wants.count))
        assertEquals(Qty(1000.0, QtyUnit.ML), Qty.parse("1 liters"))
    }

    @Test fun savedListRoundTrip() {
        val r = ShopRequest.parse("get aashirvaad brand atta 5 kg and 2 amul butter on blinkit")!!
        val back = ShopRequest.fromJson(r.toJson())!!
        assertEquals(r.app.key, back.app.key)
        assertEquals(r.items, back.items)
        assertNull(ShopRequest.fromJson("""{"app":"amazon","items":[{"query":"milk"}]}"""))
        assertNull(ShopRequest.fromJson("""{"app":"zepto","items":[]}"""))
        assertNull(ShopRequest.fromJson("not json"))
    }
}

class ProductPickerTest {
    private fun o(k: String, n: String, p: Double, q: String) = Offer(k, n, p, Qty.parse(q))

    @Test fun qty() {
        assertEquals(Qty(100.0, QtyUnit.G), Qty.parse("1 pack (100 g)"))
        assertEquals(Qty(5000.0, QtyUnit.G), Qty.parse("1 pc (5 kg)"))
        assertEquals(Qty(400.0, QtyUnit.G), Qty.parse("2 x 200 g"))
        assertEquals(Qty(1000.0, QtyUnit.G), Qty.parse("2 x 500 gms"))
        assertEquals(Qty(2000.0, QtyUnit.ML), Qty.parse("2 x 1 litre"))
        assertEquals(Qty(3000.0, QtyUnit.G), Qty.parse("3 x 1 kgs"))
        assertEquals(Qty(91.7, QtyUnit.G), Qty.parse("1 pack (91.7 g or 100 g)"))
        assertEquals(Qty(500.0, QtyUnit.ML), Qty.parse("500ml"))
    }

    private val offers = listOf(
        o("a", "Aashirvaad Red Chilli Powder | Lal Mirch Powder", 45.0, "1 pack (100 g)"),
        o("b", "Aashirvaad Red Chilli Powder | Lal Mirch Powder", 217.0, "1 pack (500 g)"),
        o("c", "Aachi Chilli Powder", 52.0, "1 pack (100 g)"),
        o("d", "Orika Hot Red Chilli Powder", 76.0, "1 pack (200 g)"),
        o("e", "Chilli Flakes", 20.0, "1 pack (100 g)"),
    )

    @Test fun cheapestPerGram() {
        val p = ProductPicker.pick(offers, Wants("red chilli powder"))!!
        assertEquals("d", p.best.key) // 38 per 100 g beats 43.4 and 45; flakes are not powder
        assertEquals(4, p.matching)
    }

    @Test fun sizeAndBrandAreNeverRelaxed() {
        assertEquals("a", ProductPicker.pick(offers, Wants("red chilli powder", size = Qty(100.0, QtyUnit.G)))!!.best.key)
        assertEquals("b", ProductPicker.pick(offers, Wants("aashirvaad red chilli powder", brand = "aashirvaad"))!!.best.key)
        assertNull(ProductPicker.pick(offers, Wants("red chilli powder", size = Qty(1000.0, QtyUnit.G))))
        assertNull(ProductPicker.pick(offers, Wants("red chilli powder", brand = "everest")))
    }

    @Test fun localBrandsAreSkipped() {
        try {
            ProductPicker.setBrands(listOf("aashirvaad", "aachi", "tata sampann"), listOf("onion"))
            val p = ProductPicker.pick(offers, Wants("red chilli powder"))!!
            assertEquals("b", p.best.key)          // Orika (cheaper per gram) is a local brand: skipped
            assertEquals(3, p.matching)
            assertEquals("d", ProductPicker.pick(offers, Wants("orika red chilli powder", brand = "orika"))!!.best.key)
            assertNull(ProductPicker.knownBrand("Daily Good Red Chilli Powder"))
            assertEquals("tata sampann", ProductPicker.knownBrand("Tata Sampann Chilli Powder"))
            assertTrue(ProductPicker.isProduce("onion 1kg"))
        } finally {
            ProductPicker.setBrands(emptyList(), emptyList())
        }
    }

    @Test fun relevance() {
        assertTrue(ProductPicker.relevant("MTR Spice Chilli Powder", "red chili powder"))
        assertFalse(ProductPicker.relevant("Chilli Flakes", "red chilli powder"))
        assertTrue(ProductPicker.relevant("Amul Taaza Toned Milk", "amul milk"))
    }
}

/** A Zepto-shaped fake: home, search, results (one card with sizes), sheet, cart. */
class ShopRunnerTest {
    private class N(
        override val viewId: String? = null, override val text: String? = null, override val desc: String? = null,
        override val clickable: Boolean = false, vararg kids: N,
    ) : ScreenNode {
        override var parent: ScreenNode? = null
        override val children: List<ScreenNode> = kids.toList().onEach { it.parent = this }
    }

    private class Fake : ScreenDriver {
        var screen = "home"
        var typed = ""
        val added = mutableListOf<String>()
        var t = 0L
        override fun screenOn() = true
        override fun foregroundPackage() = "com.zeptoconsumerapp"
        override fun launch(packageName: String) = true
        override fun root(): ScreenNode = when (screen) {
            "home" -> N(null, null, null, false, N("x:id/homepage-search-box", null, "Atta", true))
            "search" -> N(null, null, null, false, N("x:id/search-query-input", "Search", null, true))
            "results", "sheet" -> N(null, null, null, false,
                card("p1", "Aachi Chilli Powder", "₹ 52", "1 pack (100 g)", options = false),
                card("p2", "MTR Spice Chilli Powder", "₹ 120", "1 pack (250 g)", options = true),
                card("p3", "Hot Red Chilli Powder", "₹ 57", "1 pack (100 g)", options = false),
                *(if (screen == "sheet") arrayOf(N("x:id/bottomSheetClose", null, null, true),
                    N("x:id/rollups-product-name", "MTR Spice Chilli Powder"),
                    N("x:id/rollups-quantity-text", "1 pack (500 g)"), N("x:id/rollups-selling-price", "₹202"),
                    N("x:id/v500", null, "ADD", true),
                    N("x:id/rollups-quantity-text", "1 pack (250 g)"), N("x:id/rollups-selling-price", "₹120"),
                    N("x:id/v250", null, "ADD", true)) else emptyArray()),
                *(if (added.isNotEmpty()) arrayOf(N("x:id/floating-cart-button", null, "Cart", true)) else emptyArray()))
            else -> N(null, null, null, false, N("x:id/product-name-of-cart-item", "item"))
        }
        private fun card(id: String, name: String, price: String, qty: String, options: Boolean) =
            N("x:id/product-card-container$id", null, "card", true,
                N("x:id/product-card-add-button$id", null, "Add to Cart ", true),
                N(null, price), N(null, "₹999"), N(null, name), N(null, qty),
                *(if (options) arrayOf(N(null, "2 options")) else emptyArray()))
        override fun tap(node: ScreenNode): Boolean {
            val id = node.viewId.orEmpty()
            when {
                id.endsWith("homepage-search-box") -> screen = "search"
                id.endsWith("bottomSheetClose") -> screen = "results"
                id.endsWith("product-card-add-buttonp2") -> screen = "sheet"
                id.contains("product-card-add-button") -> added += id.substringAfter("button")
                id.endsWith("/v500") || id.endsWith("/v250") -> added += id.substringAfter("/")
                id.endsWith("floating-cart-button") -> screen = "cart"
            }
            return true
        }
        override fun setText(node: ScreenNode, text: String): Boolean { typed = text; return true }
        override fun submit(node: ScreenNode): Boolean { screen = "results"; return true }
        override fun scroll(node: ScreenNode?, forward: Boolean) = false
        override fun back() = true
        override fun nowMs() = t
        override fun sleep(ms: Long) { t += ms }
    }

    @Test fun picksTheCheapestSizeInsideTheSheet() {
        val f = Fake()
        val r = ShopRunner(f, ShopProfile.ZEPTO).run(Wants("red chilli powder"))
        assertTrue(r.toString(), r is ShopResult.InCart)
        assertEquals("red chilli powder", f.typed)
        assertEquals(listOf("v500"), f.added)      // MTR 500 g = 40.4 per 100 g beats 52, 57 and 48
        assertEquals("cart", f.screen)
    }

    @Test fun keepsTheSize() {
        val f = Fake()
        val r = ShopRunner(f, ShopProfile.ZEPTO).run(Wants("red chilli powder", size = Qty(100.0, QtyUnit.G))) as ShopResult.InCart
        assertEquals(listOf("p1"), f.added)
        assertEquals(2, r.matching)
    }

    @Test fun addsNothingWhenNothingFits() {
        val f = Fake()
        assertTrue(ShopRunner(f, ShopProfile.ZEPTO).run(Wants("red chilli powder", brand = "everest")) is ShopResult.NoMatch)
        assertTrue(f.added.isEmpty())
    }
}
