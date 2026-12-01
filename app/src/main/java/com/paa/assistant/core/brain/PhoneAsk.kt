package com.paa.assistant.core.brain

import java.util.Locale

/**
 * Ask-my-phone retrieval (pure): given the laptop's search plan (keywords in English / Hinglish / Devanagari, people,
 * how far back), pick the records that best answer the question. Scoring: keyword hits (whole word, or a prefix of 4+
 * letters so "trip" finds "trips"), people in the chat/sender name count double, newer records win ties.
 */
object PhoneAsk {
    data class Doc(val src: String, val at: Long, val title: String, val text: String)
    data class Plan(val keywords: List<String>, val people: List<String>, val sources: Set<String>, val days: Int)

    private val WORD = Regex("[\\p{L}\\p{M}\\p{N}]+")

    private fun words(s: String): List<String> = WORD.findAll(s.lowercase(Locale.ROOT)).map { it.value }.toList()

    private fun hits(textWords: List<String>, kw: String): Boolean {
        val k = words(kw)
        if (k.isEmpty()) return false
        if (k.size > 1) {   // a phrase: all its words in order, next to each other
            for (i in 0..textWords.size - k.size) if ((k.indices).all { textWords[i + it] == k[it] }) return true
            return false
        }
        val w = k[0]
        return textWords.any { it == w || (w.length >= 4 && it.startsWith(w)) || (it.length >= 4 && w.startsWith(it) && w.length - it.length <= 2) }
    }

    fun score(d: Doc, p: Plan): Int {
        val tw = words(d.text)
        val nw = words(d.title)
        var s = p.keywords.count { hits(tw, it) || hits(nw, it) }
        s += 2 * p.people.count { hits(nw, it) || hits(tw, it) }
        return s
    }

    /**
     * The best [limit] records within the plan's window (and [maxChars] in total), newest first among equals.
     * With no keyword hit anywhere, the newest records of the asked sources are returned (e.g. "what did I miss today").
     */
    fun pick(docs: List<Doc>, p: Plan, now: Long, limit: Int = 40, maxChars: Int = 9000): List<Doc> {
        val from = now - p.days * 86_400_000L
        val inWindow = docs.filter { it.at >= from && (p.sources.isEmpty() || it.src in p.sources) }
        val scored = inWindow.map { it to score(it, p) }
        val any = scored.any { it.second > 0 }
        val ranked = (if (any) scored.filter { it.second > 0 } else scored)
            .sortedWith(compareByDescending<Pair<Doc, Int>> { it.second }.thenByDescending { it.first.at })
            .map { it.first }
        val out = ArrayList<Doc>()
        var used = 0
        for (d in ranked) {
            if (out.size >= limit) break
            val len = d.text.length.coerceAtMost(600) + d.title.length + 30
            if (used + len > maxChars) break
            out += d; used += len
        }
        return out.sortedBy { it.at }   // in time order for the model to read
    }

    private val PERSONAL = Regex(
        "\\b(what did|what has|who (?:messaged|texted|called|sent|said|told)|did anyone|kisne|kisko|kya bola|kya kaha|kya likha|" +
            "message(?:s)? (?:from|about)|(?:my|mere|meri) (?:messages|chats|sms|calls|whatsapp)|missed calls?|call kiya|" +
            "paise bheje|paid (?:to )?\\w+ (?:last|yesterday|on)|group (?:mein|me|main) (?:kya|kal))\\b|" +
            "किसने|क्या बोला|क्या कहा|किसको|मैसेज|कॉल किया", RegexOption.IGNORE_CASE)

    /** A question about the owner's own phone data (used when the laptop brain isn't reachable). */
    fun looksPersonal(text: String): Boolean = text.trim().let { t -> (t.endsWith("?") || t.length < 160) && PERSONAL.containsMatchIn(t) }

    /** Without the laptop: the best few records as a plain list (better than a guess). */
    fun offlineAnswer(question: String, found: List<Doc>, fmt: (Long) -> String): String {
        val hindi = Regex("[\\u0900-\\u097f]").containsMatchIn(question)
        if (found.isEmpty()) return if (hindi) "फ़ोन में इसके बारे में कुछ नहीं मिला।" else "I couldn't find anything about that on the phone."
        val head = if (hindi) "लैपटॉप से जुड़ नहीं पाया; फ़ोन में ये मिला:" else "The laptop isn't reachable, so here's what I found on the phone:"
        return head + "\n" + found.takeLast(5).joinToString("\n") { "• ${fmt(it.at)} · ${it.title}: ${it.text.take(160)}" }
    }
}
