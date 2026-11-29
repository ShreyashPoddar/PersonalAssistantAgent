package com.paa.assistant.core.shop

import java.util.Locale

/**
 * "get red chilli powder 100g on zepto", "order Aashirvaad brand atta 5 kg from blinkit", "zepto se 1 litre Amul milk
 * mangao" → which app + [Wants]. Size and brand are hard limits for [ProductPicker]. Only shops in [ShopApp.ALL].
 */
/** A shop PAA can fill a cart on. [key] is the hub's name; [profile] = the phone can also do it itself (screen driving). */
data class ShopApp(val key: String, val label: String, val names: List<String>, val profile: ShopProfile? = null,
                   val food: Boolean = false) {
    companion object {
        val ALL = listOf(
            ShopApp("zepto", "Zepto", listOf("zepto"), ShopProfile.ZEPTO),
            ShopApp("blinkit", "Blinkit", listOf("blinkit", "blink it", "grofers")),
            ShopApp("instamart", "Swiggy Instamart", listOf("instamart", "swiggy instamart", "insta mart")),
            ShopApp("minutes", "Flipkart Minutes", listOf("flipkart minutes", "minutes", "flipkart")),
            // food: dishes from one restaurant ("paneer butter masala from Behrouz on swiggy")
            ShopApp("swiggy", "Swiggy", listOf("swiggy", "swiggy food"), food = true),
            // the laptop searches every grocery shop at once and adds the cheapest to that one shop
            ShopApp("all", "all shops", listOf("all", "all apps", "all shops", "every app", "everywhere", "anywhere",
                "sab jagah", "sabhi apps", "sab apps", "all the apps")),
        )
        fun byName(name: String): ShopApp? = ALL.firstOrNull { a -> a.names.any { it == name.trim() } }
    }
}

/** [items]: one or more things to buy, each with its own size/brand limits ("chilli powder 100g, aashirvaad atta 5kg and milk 1l"). */
data class ShopRequest(val app: ShopApp, val items: List<Wants>) {
    val wants: Wants get() = items.first()

    companion object {
        private val VERB = Regex("^(?:please\\s+)?(?:get|order|buy|add|mangao|mangwa\\s*do|le\\s*aao|cart)\\b\\s*(?:me\\s+)?")
        private val VERB_END = Regex("\\s+(?:mangao|mangwa\\s*do|order\\s+karo|order\\s+kar\\s+do|le\\s+aao|add\\s+karo|chahiye)$")
        private val APP = Regex("\\s*\\b(?:on|from|in|via|using)\\s+([a-z ]+?)\\s*(?:app)?$|^([a-z ]+?)\\s+(?:se|pe|par|me)\\s+")
        private val SIZE = Regex("\\b(\\d+(?:\\.\\d+)?)\\s*(kg|kgs|g|gm|gms|gram|grams|ml|l|ltr|litre|litres|liter|pc|pcs|pieces)\\b(?:\\s+(?:packing|packets?|pack|pouch|bottle))?(?:\\s+only)?")
        private val BRAND = listOf(
            Regex("\\b([a-z][a-z0-9&']{1,20})\\s+brand(?:\\s+only)?\\b"),   // "aashirvaad brand atta"
            Regex("\\b(?:brand|of brand|from brand)\\s+([a-z][a-z0-9&' ]{1,25}?)(?=\\s*(?:only|,|$|\\d))"),
            Regex("\\bonly\\s+([a-z][a-z0-9&']{1,20}(?:\\s+[a-z][a-z0-9&']{1,20})?)\\s*(?:wala|one)?$"),
        )

        fun parse(input: String): ShopRequest? {
            var s = input.lowercase(Locale.ROOT).trim().trimEnd('.', '!', '?')
            val verb = VERB.find(s)
            val verbEnd = VERB_END.find(s)
            if (verb == null && verbEnd == null) return null
            verb?.let { s = s.substring(it.range.last + 1) }
            verbEnd?.let { s = VERB_END.replace(s, "") }
            // the shop: "... on/from/in <shop> [app]" at the end (the last such phrase — "from Behrouz on swiggy"),
            // or "<shop> se/pe ..." at the start
            var found: ShopApp? = null
            for (m in Regex("\\b(?:on|from|in|via|using)\\s+").findAll(s).toList().reversed()) {
                val name = s.substring(m.range.last + 1).trim().removeSuffix(" app").trim()
                val a = ShopApp.byName(name) ?: continue
                found = a
                s = s.substring(0, m.range.first).trim()
                break
            }
            if (found == null) Regex("^([a-z ]+?)\\s+(?:se|pe|par|me)\\s+").find(s)?.let { m ->
                ShopApp.byName(m.groupValues[1].trim())?.let { a -> found = a; s = s.removeRange(m.range).trim() }
            }
            val app = found ?: return null
            // several items: "a, b and c" / "a aur b"
            // food: "... from <restaurant>" (or "<restaurant> se ...") applies to every dish in the request
            var restaurant: String? = null
            if (app.food) {
                Regex("\\s+(?:from|at)\\s+([a-z0-9&' ]{2,40})$").find(s)?.let { m -> restaurant = m.groupValues[1].trim(); s = s.removeRange(m.range).trim() }
            }
            val items = s.split(Regex("\\s*(?:,|;|\\band\\b|\\baur\\b|\\bplus\\b|\\+)\\s*")).mapNotNull { item(it) }
                .map { if (app.food) it.copy(size = null, restaurant = restaurant) else it }.take(8)
            return if (items.isEmpty()) null else ShopRequest(app, items)
        }

        private fun item(segment: String): Wants? {
            var s = segment.trim()
            // a leading count that isn't a pack size: "2 butter naan", "3 x milk 500ml" (not "5 kg atta")
            var count = 1
            Regex("^(\\d{1,2})\\s*(?:x\\s+|\\*\\s*)?(?!(?:kg|kgs|g|gm|gms|gram|grams|ml|l|ltr|litre|litres|liter|pc|pcs|pieces)\\b)(?=[a-z])").find(s)?.let { m ->
                count = m.groupValues[1].toInt().coerceIn(1, 20)
                s = s.substring(m.range.last + 1).trim()
            }
            var size: Qty? = null
            SIZE.find(s)?.let { m -> size = Qty.parse(m.groupValues[1] + " " + m.groupValues[2]); s = s.removeRange(m.range) }
            var brand: String? = null
            for (r in BRAND) {
                val m = r.find(s) ?: continue
                brand = m.groupValues[1].trim()
                s = s.removeRange(m.range)
                break
            }
            val query = s.replace(Regex("\\b(only|the|some|a|of|wala|ka|ki|ke|packing|pack|packet)\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (query.isEmpty()) return null
            // Brand said inline ("aashirvaad atta 5kg") stays in the query: it narrows the search and must be in the name
            return Wants(query = listOfNotNull(brand, query).joinToString(" "), size = size, brand = brand, count = count)
        }
    }
}
