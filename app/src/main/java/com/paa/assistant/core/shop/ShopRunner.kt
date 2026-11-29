package com.paa.assistant.core.shop

import com.paa.assistant.core.flows.FlowSafety
import com.paa.assistant.core.flows.ScreenDriver
import com.paa.assistant.core.flows.ScreenNode
import java.util.Locale

/** One shopping app's screen ids (mapped by hand from its real screens). */
data class ShopProfile(
    val label: String,
    val pkg: String,
    val names: List<String>,
    val searchEntryId: String,
    val searchInputId: String,
    val cardIdPrefix: String,
    val addIdPrefix: String,
    val sheetNameId: String,
    val sheetQtyId: String,
    val sheetPriceId: String,
    val sheetCloseId: String,
    val cartButtonId: String,
    val cartItemId: String,
) {
    companion object {
        /** Zepto 2026-11 (React Native testIDs). */
        val ZEPTO = ShopProfile(
            label = "Zepto", pkg = "com.zeptoconsumerapp", names = listOf("zepto"),
            searchEntryId = "homepage-search-box", searchInputId = "search-query-input",
            cardIdPrefix = "product-card-container", addIdPrefix = "product-card-add-button",
            sheetNameId = "rollups-product-name", sheetQtyId = "rollups-quantity-text", sheetPriceId = "rollups-selling-price",
            sheetCloseId = "bottomSheetClose", cartButtonId = "floating-cart-button", cartItemId = "product-name-of-cart-item",
        )
        val ALL = listOf(ZEPTO)
        fun byName(name: String): ShopProfile? = ALL.firstOrNull { p -> p.names.any { it == name.trim() } }
    }
}

sealed class ShopResult {
    /** The item is in the cart and the cart is open; the owner reviews and pays. */
    data class InCart(val offer: Offer, val considered: Int, val matching: Int, val alreadyThere: Boolean) : ShopResult()
    /** Nothing on the results fits the owner's limits (nothing was added). */
    data class NoMatch(val considered: Int) : ShopResult()
    /** Stopped; [reason] is safe to show (no screen text). */
    data class Stopped(val reason: String) : ShopResult()
}

/**
 * Search → read every result (and every size in "N options" sheets) → pick the cheapest per 100 g/ml that keeps the
 * owner's size and brand → add it → open the cart and stop. Never touches checkout or payment (FlowSafety), only acts
 * while the app is in front with the screen on. Logs never carry product names or the query.
 */
class ShopRunner(
    private val d: ScreenDriver,
    private val p: ShopProfile,
    private val log: (String) -> Unit = {},
    private val pollMs: Long = 250,
    private val maxScrolls: Int = 3,
    private val maxSheets: Int = 6,
) {
    private class Stop(val reason: String) : Exception(reason)

    fun run(w: Wants): ShopResult = try {
        doRun(w)
    } catch (e: Stop) {
        log("shop ${p.label}: stopped (${e.reason})")
        ShopResult.Stopped(e.reason)
    }

    private fun doRun(w: Wants): ShopResult {
        if (!d.launch(p.pkg)) throw Stop("couldn't open ${p.label}")
        if (!waitUntil(10_000) { d.foregroundPackage() == p.pkg }) throw Stop("${p.label} didn't come to the front")
        openSearch()
        val input = await(10_000) { byIdEnd(it, p.searchInputId) } ?: throw Stop("${p.label}'s search box didn't open")
        if (FlowSafety.isSecretField(input) || !d.setText(input, w.query)) throw Stop("couldn't type the search")
        d.submit(input)
        await(15_000) { cards(it).firstOrNull() } ?: throw Stop("${p.label} showed no results")
        d.sleep(1_000) // let the list settle

        // 1) Read results over a few screens
        val offers = linkedMapOf<String, Offer>()
        repeat(maxScrolls + 1) { i ->
            guard()
            d.root()?.let { r -> cards(r).forEach { c -> readCard(c)?.let { offers.putIfAbsent(it.key, it) } } }
            if (i < maxScrolls && !d.scroll(null, true)) return@repeat
            d.sleep(800)
        }
        log("shop ${p.label}: ${offers.size} results read")

        // 2) Sizes hidden behind "N options": open the sheets of relevant products (bounded)
        val sheetOffers = mutableListOf<Offer>()
        offers.values.filter { it.hasOptions && ProductPicker.relevant(it.name, w.query) }.take(maxSheets).forEach { card ->
            if (openSheet(card.key)) {
                sheetOffers += readSheet(card.key)
                closeSheet()
            }
        }
        // A card with sizes counts only through its sheet (its own ADD opens the sheet, it doesn't add)
        val all = offers.values.filterNot { it.hasOptions } + sheetOffers
        val pick = ProductPicker.pick(all, w) ?: return ShopResult.NoMatch(all.size)
        val best = pick.best
        log("shop ${p.label}: picked 1 of ${pick.matching} matching")

        // 3) Add it
        val already: Boolean
        if ("|" in best.key) {
            val (cardKey, addId) = best.key.split("|", limit = 2)
            if (!openSheet(cardKey)) throw Stop("couldn't reopen the sizes")
            val add = await(5_000) { r -> byIdEnd(r, addId) } ?: throw Stop("that size disappeared")
            already = add.desc?.contains("ADD", true) != true && add.text?.contains("ADD", true) != true
            if (!already) safeTap(add)
            d.sleep(1_000)
            closeSheetIfOpen()
        } else {
            val card = findCardScrolling(best.key) ?: throw Stop("couldn't find the product again")
            val add = addButton(card)
            already = add == null
            if (add != null) safeTap(add)
            d.sleep(1_000)
        }

        // 4) Open the cart and stop
        val cart = await(8_000) { r -> byIdEnd(r, p.cartButtonId) } ?: throw Stop("the cart button didn't show")
        safeTap(cart)
        await(10_000) { r -> byIdContains(r, p.cartItemId) } ?: throw Stop("the cart didn't open")
        return ShopResult.InCart(best, pick.considered, pick.matching, already)
    }

    // ── screen helpers ──────────────────────────────────────────────────────────────────────────────────────────

    private fun guard() {
        if (!d.screenOn()) throw Stop("the screen turned off")
        if (d.foregroundPackage() != p.pkg) throw Stop("a different app came to the front")
    }

    private fun openSearch() {
        repeat(4) {
            guard()
            val r = d.root() ?: return@repeat
            if (byIdEnd(r, p.searchInputId) != null) return
            byIdEnd(r, p.searchEntryId)?.let { safeTap(it); return }
            d.back(); d.sleep(1_000) // deep inside the app: go back towards home
        }
        throw Stop("couldn't find ${p.label}'s search")
    }

    private fun safeTap(node: ScreenNode) {
        guard()
        val target = FlowSafety.clickTarget(node) ?: throw Stop("nothing to tap there")
        if (FlowSafety.isPaymentControl(node) || FlowSafety.containsPaymentControl(target)) throw Stop("refused: that button would pay")
        if (!d.tap(target)) throw Stop("the tap didn't work")
    }

    private fun cards(root: ScreenNode) = all(root) { it.viewId?.let { id -> tail(id).startsWith(p.cardIdPrefix) } == true }

    private fun addButton(card: ScreenNode): ScreenNode? = all(card) { n ->
        val id = n.viewId?.let(::tail) ?: return@all false
        id.startsWith(p.addIdPrefix) && !id.endsWith("-minus") && !id.endsWith("-plus")
    }.firstOrNull()

    private fun readCard(card: ScreenNode): Offer? {
        val key = card.viewId?.let(::tail)?.removePrefix(p.cardIdPrefix) ?: return null
        val texts = all(card) { !it.text.isNullOrBlank() }.map { it.text!!.trim() }
        val price = texts.firstNotNullOfOrNull { rupees(it) } ?: return null
        val qtyText = texts.firstOrNull { QTY_LINE.containsMatchIn(it.lowercase(Locale.ROOT)) && Qty.parse(it) != null }
        val name = texts.filter { t -> rupees(t) == null && !NOISE.matches(t.lowercase(Locale.ROOT)) && t != qtyText }
            .maxByOrNull { it.length } ?: return null
        val qty = qtyText?.let(Qty::parse) ?: Qty.parse(name)
        return Offer(key, name, price, qty, hasOptions = texts.any { OPTIONS.matches(it.lowercase(Locale.ROOT)) })
    }

    private fun openSheet(cardKey: String): Boolean {
        val card = findCardScrolling(cardKey) ?: return false
        val add = addButton(card) ?: return false
        safeTap(add)
        return await(5_000) { r -> byIdEnd(r, p.sheetQtyId) } != null
    }

    /** Sizes in the open sheet, in screen order: quantity → price → its ADD button. */
    private fun readSheet(cardKey: String): List<Offer> {
        val root = d.root() ?: return emptyList()
        val name = byIdEnd(root, p.sheetNameId)?.text ?: return emptyList()
        val out = mutableListOf<Offer>()
        var qty: Qty? = null
        var price: Double? = null
        fun walk(n: ScreenNode) {
            val id = n.viewId?.let(::tail)
            when {
                id == p.sheetQtyId -> { qty = n.text?.let(Qty::parse); price = null }
                id == p.sheetPriceId -> price = n.text?.let(::rupees)
                (n.desc?.trim().equals("ADD", true) || n.text?.trim().equals("ADD", true)) && n.clickable && id != null && price != null -> {
                    out += Offer("$cardKey|$id", name, price!!, qty)
                    qty = null; price = null
                }
            }
            n.children.forEach(::walk)
        }
        walk(root)
        return out
    }

    private fun closeSheet() {
        d.root()?.let { r -> byIdEnd(r, p.sheetCloseId) }?.let { safeTap(it) } ?: d.back()
        waitUntil(3_000) { d.root()?.let { byIdEnd(it, p.sheetQtyId) } == null }
    }

    private fun closeSheetIfOpen() {
        if (d.root()?.let { byIdEnd(it, p.sheetQtyId) } != null) closeSheet()
    }

    /** The card with [key] on screen, scrolling back up (then down) to find it. */
    private fun findCardScrolling(key: String): ScreenNode? {
        fun here() = d.root()?.let { r -> cards(r).firstOrNull { it.viewId?.let(::tail) == p.cardIdPrefix + key } }
        here()?.let { return it }
        repeat(maxScrolls + 1) { if (!d.scroll(null, false)) return@repeat; d.sleep(600); here()?.let { return it } }
        repeat(maxScrolls + 1) { if (!d.scroll(null, true)) return@repeat; d.sleep(600); here()?.let { return it } }
        return null
    }

    private fun await(timeoutMs: Long, find: (ScreenNode) -> ScreenNode?): ScreenNode? {
        var found: ScreenNode? = null
        waitUntil(timeoutMs) { guard(); found = d.root()?.let(find); found != null }
        return found
    }

    private fun waitUntil(timeoutMs: Long, check: () -> Boolean): Boolean {
        val end = d.nowMs() + timeoutMs
        while (true) {
            if (check()) return true
            if (d.nowMs() >= end) return false
            d.sleep(pollMs)
        }
    }

    companion object {
        private val QTY_LINE = Regex("^\\s*(\\d+\\s*(pack|pc|pcs|piece|pieces|unit|units|packs)\\b|\\d+(\\.\\d+)?\\s*(g|kg|ml|l)\\b|pack of)")
        private val NOISE = Regex("^(add|add to cart|\\d+ options|buy again|sponsored|ad|\\d(\\.\\d)?|\\(\\d+(\\.\\d+)?[kml]?\\)|.*\\boff\\b.*|\\d+ mins?|\\|)$")
        private val OPTIONS = Regex("^\\d+ options$")
        private val RUPEES = Regex("^₹[\\s\\u200a\\u00a0]*([\\d,]+(?:\\.\\d+)?)$")

        fun tail(id: String) = id.substringAfter(":id/")
        fun rupees(t: String): Double? = RUPEES.find(t.trim())?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()

        fun all(root: ScreenNode, pred: (ScreenNode) -> Boolean): List<ScreenNode> {
            val out = mutableListOf<ScreenNode>()
            var seen = 0
            fun walk(n: ScreenNode, depth: Int) {
                if (++seen > 6_000 || depth > 60) return
                if (pred(n)) out += n
                n.children.forEach { walk(it, depth + 1) }
            }
            walk(root, 0)
            return out
        }

        fun byIdEnd(root: ScreenNode, id: String) = all(root) { n -> n.viewId?.let { tail(it) == id } == true }.firstOrNull()
        fun byIdContains(root: ScreenNode, id: String) = all(root) { n -> n.viewId?.contains(id) == true }.firstOrNull()
    }
}
