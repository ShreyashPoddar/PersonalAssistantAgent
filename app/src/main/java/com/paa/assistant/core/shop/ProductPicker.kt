package com.paa.assistant.core.shop

import java.util.Locale

/** What the owner asked for. [size] in base units (g / ml / pc); [brand] must appear in the product name. */
data class Wants(
    val query: String,
    val size: Qty? = null,
    val brand: String? = null,
    /** Food: only from a restaurant whose name has these words. */
    val restaurant: String? = null,
    /** How many to add ("2 butter naan", "3 x amul milk 500ml"). */
    val count: Int = 1,
)

enum class QtyUnit { G, ML, PC }

data class Qty(val amount: Double, val unit: QtyUnit) {
    override fun toString(): String {
        val a = if (amount % 1.0 == 0.0) amount.toLong().toString() else amount.toString()
        return when (unit) {
            QtyUnit.G -> if (amount >= 1000 && amount % 1000 == 0.0) "${(amount / 1000).toLong()} kg" else "$a g"
            QtyUnit.ML -> if (amount >= 1000 && amount % 1000 == 0.0) "${(amount / 1000).toLong()} L" else "$a ml"
            QtyUnit.PC -> "$a pc"
        }
    }

    companion object {
        private const val UNITS = "kilograms|kilogram|kilos|kg|kgs|kilo|g|gm|gms|gram|grams|gr|ml|l|ltr|ltrs|litre|litres|liter|liters|pc|pcs|piece|pieces"
        private val ONE = Regex("(\\d+(?:\\.\\d+)?)\\s*($UNITS)\\b")
        // "2 x 500 gms" / "2 x 1 litre": every unit spelling ONE knows, or the multiplier is lost
        private val TIMES = Regex("(\\d+)\\s*[x×]\\s*(\\d+(?:\\.\\d+)?)\\s*($UNITS)\\b")
        private val PACK_OF = Regex("pack of (\\d+)")

        /** "1 pack (100 g)", "2 x 200 g", "1 pc (5 kg)", "500ml", "91.7 g or 100 g" (first one) → base units. */
        fun parse(text: String): Qty? {
            val s = text.lowercase(Locale.ROOT)
            TIMES.find(s)?.let { m ->
                val one = unitOf(m.groupValues[2].toDouble(), m.groupValues[3]) ?: return null
                return one.copy(amount = one.amount * m.groupValues[1].toInt())
            }
            // "1 pc (5 kg)": the size in brackets beats the count in front
            val m = Regex("\\(([^)]*)\\)").findAll(s).firstNotNullOfOrNull { b -> ONE.find(b.groupValues[1]) } ?: ONE.find(s) ?: return null
            val one = unitOf(m.groupValues[1].toDouble(), m.groupValues[2]) ?: return null
            val packs = PACK_OF.find(s)?.groupValues?.get(1)?.toInt()?.takeIf { "each" in s } ?: 1
            return one.copy(amount = one.amount * packs)
        }

        private fun unitOf(v: Double, u: String): Qty? = when (u) {
            "kg", "kgs", "kilo", "kilos", "kilogram", "kilograms" -> Qty(v * 1000, QtyUnit.G)
            "g", "gm", "gms", "gram", "grams", "gr" -> Qty(v, QtyUnit.G)
            "ml" -> Qty(v, QtyUnit.ML)
            "l", "ltr", "ltrs", "litre", "litres", "liter", "liters" -> Qty(v * 1000, QtyUnit.ML)
            "pc", "pcs", "piece", "pieces" -> Qty(v, QtyUnit.PC)
            else -> null
        }
    }
}

/** One buyable thing on screen: a product card, or one size inside its "N options" sheet. [key] finds it again. */
data class Offer(
    val key: String,
    val name: String,
    val price: Double,
    val qty: Qty?,
    val hasOptions: Boolean = false,
) {
    /** Rupees per 100 g / 100 ml / 1 pc; null when the pack size is unknown. */
    val unitPrice: Double? get() = qty?.takeIf { it.amount > 0 }?.let {
        if (it.unit == QtyUnit.PC) price / it.amount else price * 100 / it.amount
    }
    fun unitPriceText(): String = unitPrice?.let {
        "₹" + String.format(Locale.ENGLISH, "%.1f", it) + if (qty!!.unit == QtyUnit.PC) "/pc" else "/100" + (if (qty.unit == QtyUnit.G) "g" else "ml")
    } ?: "?"
}

data class Pick(val best: Offer, val considered: Int, val matching: Int)

object ProductPicker {
    /** Words that describe but don't define the product ("red chilli powder" ≈ "Kashmiri chilli powder"). */
    private val SOFT = setOf(
        "red", "fresh", "pure", "premium", "best", "good", "cheap", "cheapest", "the", "and", "a", "an", "of", "some",
        "pack", "packet", "packets", "organic", "natural", "original",
    )
    private val SPELL = mapOf("chili" to "chilli", "chillies" to "chilli", "chilies" to "chilli", "chillis" to "chilli",
        "tomatoes" to "tomato", "potatoes" to "potato", "dahi" to "curd")

    private fun words(s: String) = s.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
        .map { SPELL[it] ?: if (it.length > 3 && it.endsWith("s") && !it.endsWith("ss")) it.dropLast(1) else it }

    /** Words that make it a different product ("idli chilli powder" is a podi) unless the owner said them. Same list as hub/shop.py. */
    private val OTHER_PRODUCT = setOf(
        "idli", "idly", "dosa", "sambar", "rasam", "chutney", "biryani", "chaat", "pav", "bhaji", "chole", "garam", "curry",
        "kitchen", "mix", "seasoning", "flake", "sauce", "chip", "noodle", "peri", "pickle", "achar", "papad", "namkeen",
        "bhujia", "candy", "toffee", "biscuit", "cookie", "cake", "flavour", "flavoured", "flavor", "essence", "instant",
        "ready", "combo", "gift", "masala", "paneer", "egg", "tikka", "tandoori", "fry", "pizza", "pasta", "maggi", "kashmiri",
    )

    /** Every defining word of the query is in the name (plural/spelling tolerant), and nothing that makes it another product. */
    fun relevant(name: String, query: String): Boolean {
        val have = words(name).toSet()
        val q = words(query)
        val need = q.filter { it !in SOFT && it.length >= 2 && !it.all(Char::isDigit) }
        if (need.isEmpty() || !need.all { it in have }) return false
        return (have intersect OTHER_PRODUCT).none { it !in q }
    }

    // ── known brands only (owner 2026-11-30: "don't add local brand items"); list in assets/brands.json, shared with the hub
    @Volatile var brands: List<String> = emptyList()     // longest first
    @Volatile var produce: List<String> = emptyList()

    fun loadBrands(context: android.content.Context) {
        if (brands.isNotEmpty()) return
        runCatching {
            val o = org.json.JSONObject(context.assets.open("brands.json").bufferedReader().use { it.readText() })
            fun list(k: String) = o.getJSONArray(k).let { a -> (0 until a.length()).map { words(a.getString(it)).joinToString(" ") }.filter { it.isNotBlank() } }
            setBrands(list("brands"), list("produce"))
        }
    }

    fun setBrands(known: List<String>, fresh: List<String>) {
        brands = known.map { words(it).joinToString(" ") }.distinct().sortedByDescending { it.length }
        produce = fresh.map { words(it).joinToString(" ") }
    }

    fun isProduce(query: String): Boolean {
        val q = " " + words(query).joinToString(" ") + " "
        return produce.any { q.contains(" $it ") }
    }

    /** The well-known brand a product name starts with (within its first 4 words), or null (local / store brand). */
    fun knownBrand(name: String): String? {
        val w = words(name)
        for (b in brands) {
            val bw = b.split(" ")
            for (i in 0 until minOf(4, w.size)) if (i + bw.size <= w.size && w.subList(i, i + bw.size) == bw) return b
        }
        return null
    }

    /** The owner's hard limits: exact pack size (±2%) and brand in the name. Never relaxed. */
    fun fits(o: Offer, w: Wants): Boolean {
        if (!relevant(o.name, w.query)) return false
        // only well-known brands unless the owner named one, it's fresh produce, or the list isn't loaded (tests)
        if (w.brand == null && w.restaurant == null && brands.isNotEmpty() && !isProduce(w.query) && knownBrand(o.name) == null) return false
        w.brand?.let { b -> if (!words(o.name).joinToString(" ").contains(words(b).joinToString(" "))) return false }
        w.size?.let { s ->
            val q = o.qty ?: return false
            if (q.unit != s.unit || kotlin.math.abs(q.amount - s.amount) > s.amount * 0.02) return false
        }
        return true
    }

    /** Cheapest per 100 g / 100 ml / pc among the offers that fit; ties → lower price. Null when none fit. */
    fun pick(offers: List<Offer>, w: Wants): Pick? {
        val ok = offers.filter { fits(it, w) && it.unitPrice != null }
        if (ok.isEmpty()) return null
        // Compare like with like: the unit most matching offers use
        val unit = w.size?.unit ?: ok.groupingBy { it.qty!!.unit }.eachCount().maxBy { it.value }.key
        val best = ok.filter { it.qty!!.unit == unit }.minWith(compareBy<Offer>({ it.unitPrice }, { it.price }))
        return Pick(best, offers.size, ok.size)
    }
}
