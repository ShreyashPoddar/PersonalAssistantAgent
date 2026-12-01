package com.paa.assistant.core.brain

import android.content.Context

/**
 * P5-T2: "could this message hold a task?" — a hashed n-gram logistic regression (train/train_gate.py, asset
 * task_gate.json). Below the threshold the big model isn't woken. Only used when the owner turns it on, and never for
 * a message that is part of a burst, has open tasks in its chat, is a group follow-up or mentions the owner.
 * The hashing must match train_gate.py exactly (FNV-1a 32-bit over UTF-8, same n-grams).
 */
class TaskGate(private val weights: FloatArray, private val bits: Int, private val bias: Float, val threshold: Float) {

    fun score(message: String, recent: List<String> = emptyList()): Float {
        val f = features(textOf(message, recent), bits)
        if (f.isEmpty()) return 1f
        var s = 0f
        for (c in f) s += weights[c]
        s = s / Math.sqrt(f.size.toDouble()).toFloat() + bias
        return (1.0 / (1.0 + Math.exp(-s.toDouble()))).toFloat()
    }

    /** true = may hold a task, run the model. */
    fun pass(message: String, recent: List<String> = emptyList()) = score(message, recent) >= threshold

    companion object {
        private val WORD = Regex("[a-z0-9\u0900-\u097f']+")

        fun textOf(message: String, recent: List<String>): String = (recent.takeLast(2) + message).joinToString(" \n ").lowercase()

        fun fnv1a(s: String): Int {
            var h = 0x811C9DC5.toInt()
            for (b in s.toByteArray(Charsets.UTF_8)) {
                h = h xor (b.toInt() and 0xFF)
                h *= 0x01000193
            }
            return h
        }

        fun features(text: String, bits: Int): IntArray {
            val words = WORD.findAll(text).map { it.value }.toList()
            val feats = ArrayList<String>()
            words.forEach { feats += "w:$it" }
            for (i in 0 until words.size - 1) feats += "b:${words[i]} ${words[i + 1]}"
            val t = " " + words.joinToString(" ") + " "
            // Python slices by code point; Kotlin strings are UTF-16 — the same for Devanagari/ASCII (no surrogates)
            for (i in 0 until t.length - 2) feats += "c:" + t.substring(i, i + 3)
            feats += "len:" + (minOf(words.size, 30) / 3)
            val mask = (1 shl bits) - 1
            return IntArray(feats.size) { fnv1a(feats[it]) and mask }
        }

        private fun halfToFloat(h: Int): Float {
            val sign = (h ushr 15) and 1; val exp = (h ushr 10) and 0x1F; val man = h and 0x3FF
            val v = when (exp) {
                0 -> man / 1024f * Math.pow(2.0, -14.0).toFloat()
                31 -> if (man == 0) Float.POSITIVE_INFINITY else Float.NaN
                else -> (1 + man / 1024f) * Math.pow(2.0, (exp - 15).toDouble()).toFloat()
            }
            return if (sign == 1) -v else v
        }

        /** From the asset's JSON text; null when it's missing or malformed (the model then reads every message). */
        fun fromJson(json: String): TaskGate? = runCatching {
            val o = org.json.JSONObject(json)
            val bytes = java.util.Base64.getDecoder().decode(o.getString("weights_f16_b64"))
            val w = FloatArray(bytes.size / 2) { i -> halfToFloat((bytes[2 * i].toInt() and 0xFF) or ((bytes[2 * i + 1].toInt() and 0xFF) shl 8)) }
            val bits = o.getInt("bits")
            require(w.size == 1 shl bits)
            TaskGate(w, bits, o.getDouble("bias").toFloat(), o.getDouble("threshold").toFloat())
        }.getOrNull()

        @Volatile private var loaded: TaskGate? = null
        fun get(ctx: Context): TaskGate? = loaded ?: runCatching {
            ctx.assets.open("task_gate.json").bufferedReader().use { it.readText() }
        }.getOrNull()?.let { fromJson(it) }?.also { loaded = it }
    }
}
