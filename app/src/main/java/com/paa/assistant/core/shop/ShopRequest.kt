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
            // Zomato runs in the laptop's emulator (the hub starts it for the request)
            ShopApp("zomato", "Zomato", listOf("zomato", "zomato app"), food = true),
            // a restaurant dish with no app named: the laptop compares Swiggy and Zomato and adds on the cheaper one
            ShopApp("food", "Swiggy or Zomato", listOf("swiggy or zomato", "zomato or swiggy", "swiggy ya zomato",
                "zomato ya swiggy", "any food app"), food = true),
            // the laptop searches every grocery shop at once and adds the cheapest to that one shop
            ShopApp("all", "all shops", listOf("all", "all apps", "all shops", "every app", "everywhere", "anywhere",
                "sab jagah", "sabhi apps", "sab apps", "all the apps", "all the shops", "every shop", "all platforms",
                "quick commerce apps", "all quick commerce apps", "different apps", "all these apps")),
        )
        fun byName(name: String): ShopApp? = ALL.firstOrNull { a -> a.names.any { it == name.trim() } }
    }
}

/** [items]: one or more things to buy, each with its own size/brand limits ("chilli powder 100g, aashirvaad atta 5kg and milk 1l"). */
/** [compareOnly]: a price question ("compare / price of / how much / cheapest …") — report, add nothing. */
data class ShopRequest(val app: ShopApp, val items: List<Wants>, val compareOnly: Boolean = false) {
    val wants: Wants get() = items.first()

    /** Kept as a saved "usual" shopping list (phone DB only). */
    fun toJson(): String {
        val arr = org.json.JSONArray()
        items.forEach { w ->
            arr.put(org.json.JSONObject().put("query", w.query).put("brand", w.brand ?: org.json.JSONObject.NULL)
                .put("restaurant", w.restaurant ?: org.json.JSONObject.NULL).put("count", w.count)
                .put("size", w.size?.let { org.json.JSONArray().put(it.amount).put(it.unit.name) } ?: org.json.JSONObject.NULL))
        }
        return org.json.JSONObject().put("app", app.key).put("items", arr).toString()
    }

    companion object {
        /** Back from [toJson]; null when the shop or the items can't be read. */
        fun fromJson(s: String): ShopRequest? = runCatching {
            val o = org.json.JSONObject(s)
            val app = ShopApp.ALL.firstOrNull { it.key == o.getString("app") } ?: return null
            val arr = o.getJSONArray("items")
            val items = (0 until arr.length()).map { i ->
                val it = arr.getJSONObject(i)
                Wants(query = it.getString("query"),
                    size = it.optJSONArray("size")?.let { z -> Qty(z.getDouble(0), QtyUnit.valueOf(z.getString(1))) },
                    brand = it.optString("brand").takeIf { b -> !it.isNull("brand") && b.isNotBlank() },
                    restaurant = it.optString("restaurant").takeIf { r -> !it.isNull("restaurant") && r.isNotBlank() },
                    count = it.optInt("count", 1).coerceIn(1, 20))
            }
            if (items.isEmpty()) null else ShopRequest(app, items)
        }.getOrNull()

        private val VERB = Regex("^(?:please\\s+)?(?:get|order|buy|add|mangao|mangwa\\s*do|le\\s*aao|cart)\\b\\s*(?:me\\s+)?")
        private val VERB_END = Regex("\\s+(?:mangao|mangwa\\s*do|order\\s+karo|order\\s+kar\\s+do|le\\s+aao|add\\s+karo|chahiye)$")
        private val APP = Regex("\\s*\\b(?:on|from|in|via|using)\\s+([a-z ]+?)\\s*(?:app)?$|^([a-z ]+?)\\s+(?:se|pe|par|me)\\s+")
        // price questions: compare only, never add
        private val ASK = Regex("^(?:please\\s+)?(?:can you\\s+|could you\\s+)?(?:find(?: me)?(?: the)?|search(?: for)?|look for|check(?: the)?|compare(?: the)?|show(?: me)?(?: the)?|tell me(?: the)?|what(?:'s| is| are) the (?:price|cost|rate)s? (?:of|for)|(?:the )?(?:price|cost|rate)s? (?:of|for)|how much (?:is|are|does|do|for)|where (?:is|can i get)(?: the)?|which app has(?: the)?)\\b\\s*(?:the\\s+)?(?:cheapest\\s+|lowest price (?:of|for)\\s+|best price (?:of|for)\\s+)?")
        private val ASK_END = Regex("\\s+(?:kitne ka hai|kitna hai|ka rate|ka price|kahan sasta hai|sabse sasta kahan hai|cost|costs|price|prices)$")
        private val CHEAPEST = Regex("^(?:the\\s+)?cheapest\\s+")
        private val HALF = Regex("\\bhalf (?:a )?(kg|kilo|kilogram|litre|liter|l)\\b")
        // every unit word a size can use; a leading number followed by one is a size, never a count ("2 kilo atta")
        private const val UNITS = "kilograms|kilogram|kilos|kilo|kgs|kg|grams|gram|gms|gm|g|ml|litres|litre|liters|liter|ltrs|ltr|l|pieces|piece|pcs|pc"
        private val SIZE = Regex("\\b(\\d+(?:\\.\\d+)?)\\s*($UNITS)\\b(?:\\s+(?:packing|packets?|pack|pouch|bottle))?(?:\\s+only)?")
        private val BRAND = listOf(
            Regex("\\b([a-z][a-z0-9&']{1,20})\\s+brand(?:\\s+only)?\\b"),   // "aashirvaad brand atta"
            Regex("\\b(?:brand|of brand|from brand)\\s+([a-z][a-z0-9&' ]{1,25}?)(?=\\s*(?:only|,|$|\\d))"),
            Regex("\\bonly\\s+([a-z][a-z0-9&']{1,20}(?:\\s+[a-z][a-z0-9&']{1,20})?)\\s*(?:wala|one)?$"),
        )

        fun parse(input: String): ShopRequest? {
            if (com.paa.assistant.core.money.SavedOrders.isUsualCommand(input)) return null   // "order my usual groceries" is a saved list, not a product
            var s = input.lowercase(Locale.ROOT).trim().trimEnd('.', '!', '?')
                .replace(Regex("\\s+(?:on|in|across|from)\\s+(?:all|every|different)\\s+(?:the\\s+)?(?:quick commerce\\s+)?(?:apps|shops|platforms)\\b"), " on all apps")
            s = HALF.replace(s) { m -> if (m.groupValues[1].startsWith("l")) "500 ml" else "500 g" }
            val verb = VERB.find(s)
            val verbEnd = VERB_END.find(s)
            val ask = if (verb == null && verbEnd == null) ASK.find(s) ?: CHEAPEST.find(s) else null
            val askEnd = if (verb == null && verbEnd == null && ask == null) ASK_END.find(s) else null
            if (verb == null && verbEnd == null && ask == null && askEnd == null) return null
            val compareOnly = verb == null && verbEnd == null
            verb?.let { s = s.substring(it.range.last + 1) }
            verbEnd?.let { s = VERB_END.replace(s, "") }
            ask?.let { s = s.substring(it.range.last + 1) }
            askEnd?.let { s = ASK_END.replace(s, "") }
            s = CHEAPEST.replace(s.trim(), "").trim()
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
            // a price question without a shop means every grocery shop ("price of atta 5kg")
            val app = found ?: (if (compareOnly) ShopApp.byName("all") else null) ?: return null
            // several items: "a, b and c" / "a aur b"
            // food: "... from <restaurant>" (or "<restaurant> se ...") applies to every dish in the request
            var restaurant: String? = null
            if (app.food) {
                Regex("\\s+(?:from|at)\\s+([a-z0-9&' ]{2,40})$").find(s)?.let { m -> restaurant = m.groupValues[1].trim(); s = s.removeRange(m.range).trim() }
            }
            val items = s.split(Regex("\\s*(?:,|;|\\band\\b|\\baur\\b|\\bplus\\b|\\+)\\s*")).mapNotNull { item(it) }
                .map { if (app.food) it.copy(size = null, restaurant = restaurant) else it }.take(8)
            return if (items.isEmpty()) null else ShopRequest(app, items, compareOnly)
        }

        private fun item(segment: String): Wants? {
            var s = segment.trim()
            // a leading count that isn't a pack size: "2 butter naan", "3 x milk 500ml" (not "5 kg atta")
            var count = 1
            Regex("^(\\d{1,2})\\s*(?:x\\s+|\\*\\s*)?(?!(?:$UNITS)\\b)(?=[a-z])").find(s)?.let { m ->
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
