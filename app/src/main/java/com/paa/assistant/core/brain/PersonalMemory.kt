package com.paa.assistant.core.brain

import java.util.Locale

/**
 * P5-T6: what the owner told PAA to remember. Pure rules: the voice/chat commands, picking the facts that matter for a
 * question (keyword overlap, no model), and keeping secrets (passwords, PINs…) out of anything sent to the cloud.
 * Facts live in the encrypted DB; the owner sees and deletes them in the memory card.
 */
object PersonalMemory {
    data class Fact(val id: Long, val topic: String, val content: String)

    sealed class Command {
        data class Remember(val topic: String, val content: String) : Command()
        data class Recall(val about: String?) : Command()
        data class Forget(val about: String) : Command()
        object ForgetAll : Command()
    }

    private fun norm(s: String) = s.lowercase(Locale.ROOT).trim().trimEnd('.', '!', '?').replace(Regex("\\s+"), " ")

    private val REMEMBER = Regex("^(?:please |pls |paa,? )?(?:remember|note|keep in mind|don't forget)(?: that| ki)? (.{3,300})$")
    private val REMEMBER_HI = Regex("^(?:please |paa,? )?(?:yaad rakhna|yaad rakho|yaad rakh lo|याद रखना|याद रखो)(?: ki| कि)? (.{3,300})$")
    private val RECALL = Regex("^(?:what do you|what all do you|do you) (?:remember|know)(?: about (?:me|my )?(.{2,60}))?$")
    private val FORGET_ALL = Regex("^(?:forget|delete|erase|clear) (?:everything|all)(?: (?:you remember|you know|about me|memories|facts))?$")
    private val FORGET = Regex("^(?:forget|delete the fact|stop remembering)(?: that| about)? (?:my )?(.{2,80})$")

    /** null: not a memory command. ("remember to call mom" is a reminder, not a fact: left to the task rules.) */
    fun parse(text: String): Command? {
        val t = norm(text)
        if (Regex("^(?:please )?(?:remember|remind me) to ").containsMatchIn(t)) return null
        FORGET_ALL.matchEntire(t)?.let { return Command.ForgetAll }
        RECALL.matchEntire(t)?.let { m -> return Command.Recall(m.groupValues[1].trim().ifEmpty { null }) }
        FORGET.matchEntire(t)?.let { m -> return Command.Forget(m.groupValues[1].trim()) }
        val fact = (REMEMBER.matchEntire(t) ?: REMEMBER_HI.matchEntire(t))?.groupValues?.get(1)?.trim() ?: return null
        return Command.Remember(topicOf(fact), fact.replaceFirstChar { it.uppercase() })
    }

    private val TOPICS = listOf(
        "Secrets" to Regex("password|passcode|\\bpin\\b|otp|cvv|wifi key|wi-fi key"),
        "Health" to Regex("allerg|medicine|tablet|doctor|blood group|diet"),
        "Food" to Regex("\\b(?:eat|food|veg|non-veg|spicy|order|biryani|coffee|tea|chai)\\b"),
        "People" to Regex("\\b(?:mom|dad|mother|father|sister|brother|friend|wife|husband|birthday|anniversary)\\b"),
        "Places" to Regex("\\b(?:home|hostel|office|room|address|lives? in|park)\\b"),
        "Money" to Regex("\\b(?:bank|upi|account|salary|rent|budget|emi)\\b"),
    )

    fun topicOf(fact: String): String = TOPICS.firstOrNull { it.second.containsMatchIn(fact.lowercase()) }?.first ?: "General"

    private val STOP = setOf("the", "a", "an", "my", "me", "is", "are", "was", "of", "to", "in", "on", "for", "and", "what",
        "that", "this", "i", "you", "do", "does", "about", "it", "at", "with", "ka", "ki", "ke", "hai", "kya", "mera", "meri")

    private fun words(s: String) = Regex("[a-z0-9\u0900-\u097f]+").findAll(s.lowercase()).map { it.value.removeSuffix("s") }
        .filter { it.length >= 2 && it !in STOP }.toSet()

    /** The [k] facts that share the most words with [query] (topic words count too); ties keep the given order. */
    fun relevant(facts: List<Fact>, query: String, k: Int = 6): List<Fact> {
        val q = words(query)
        if (q.isEmpty()) return emptyList()
        return facts.map { f -> f to (words(f.content) + words(f.topic)).count { it in q } }
            .filter { it.second > 0 }.sortedByDescending { it.second }.take(k).map { it.first }
    }

    /** Facts that may go to the cloud assistant: never secrets. */
    fun cloudSafe(facts: List<Fact>): List<Fact> =
        facts.filter { it.topic != "Secrets" && !TOPICS[0].second.containsMatchIn(it.content.lowercase()) }

    /** What goes with a cloud question: the relevant facts first, then the newest, secrets never, at most [k]. */
    fun forCloud(all: List<Fact>, query: String, k: Int = 8): List<String> {
        val safe = cloudSafe(all)
        return (relevant(safe, query, k) + safe).distinct().take(k).map { it.content }
    }

    fun recallText(facts: List<Fact>, about: String?): String {
        val pick = if (about == null) facts.take(8) else relevant(facts, about, 5)
        if (pick.isEmpty()) return if (about == null) "I don't remember anything yet. Say \"remember that …\"." else "I don't remember anything about $about."
        return (if (about == null) "I remember: " else "About $about: ") + pick.joinToString("; ") { it.content } + "."
    }
}
