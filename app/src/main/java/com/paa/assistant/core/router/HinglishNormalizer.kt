package com.paa.assistant.core.router

/**
 * Rewrites common Hinglish commands into the English forms [LocalTaskParser] understands.
 * Instant and fully offline — no model involved.
 *
 *   "kal 5 baje senior ko call karna yaad dilana"  → "remind me to call tomorrow at 5 senior"
 *   "aaj raat 10 baje tak assignment submit karna hai, remind kar dena" → "remind me to submit tonight at 10 pm assignment"
 *   "assignment ho gaya"                            → "mark assignment as done"
 *   "aaj raat tak kya kaam hai"                      → "what tasks tonight"
 *
 * Input must already be lowercase.
 */
object HinglishNormalizer {

    private val hi = "(?<![a-z])"   // word start (works with ':' and digits nearby)
    private val end = "(?![a-z])"

    // ── Time ────────────────────────────────────────────────────────────────
    private val fractions = listOf(
        Regex("${hi}(?:sadhe|saadhe|saade)\\s+(\\d{1,2})$end") to { m: MatchResult -> "${m.groupValues[1]}:30" },
        Regex("${hi}(?:sava|savva|sawa)\\s+(\\d{1,2})$end") to { m: MatchResult -> "${m.groupValues[1]}:15" },
        Regex("${hi}paune\\s+(\\d{1,2})$end") to { m: MatchResult ->
            val h = m.groupValues[1].toInt(); "${if (h == 1) 12 else h - 1}:45"
        },
        Regex("${hi}dedh$end") to { _: MatchResult -> "1:30" },
        Regex("${hi}(?:dhai|dhaai|arhai)$end") to { _: MatchResult -> "2:30" }
    )

    private val partOfDay = mapOf(
        "subah" to "am", "savere" to "am",
        "dopahar" to "pm", "dopehar" to "pm",
        "shaam" to "pm", "sham" to "pm",
        "raat" to "pm"
    )
    private val pod = partOfDay.keys.joinToString("|")
    private val time = "(\\d{1,2}(?::\\d{2})?)"

    // "shaam 5 baje", "subah ko 7 baje", "5 baje shaam ko"
    private val podBeforeBaje = Regex("$hi($pod)\\s+(?:ko\\s+|mein\\s+|me\\s+)?$time\\s*(?:baje|bje)$end")
    private val bajeBeforePod = Regex("$time\\s*(?:baje|bje)\\s+($pod)(?:\\s+ko|\\s+mein|\\s+me)?$end")
    private val plainBaje = Regex("$time\\s*(?:baje|bje)$end")

    private val relative = listOf(
        Regex("(\\d+)\\s*(?:minute|minutes|min|mins|minat)\\s+(?:mein|me|main|baad)$end") to "in $1 minutes",
        Regex("(\\d+)\\s*(?:ghante|ghanta|ghanto|hour|hours)\\s+(?:mein|me|main|baad)$end") to "in $1 hours",
        Regex("${hi}(?:thodi|thoda)\\s+(?:der|time)\\s*(?:mein|me|main|baad)?$end") to "shortly",
        Regex("(\\d{1,3})\\s*(?:din|dino|days?)\\s+(?:mein|me|main|baad)$end") to "in $1 days",
        Regex("(\\d{1,2})\\s*(?:hafte|hafta|hafton|weeks?)\\s+(?:mein|me|main|baad)$end") to "in $1 weeks",
        Regex("${hi}(?:ek\\s+)?(?:hafte|hafta)\\s+(?:mein|me|main|baad)$end") to "in 1 weeks",
        Regex("${hi}(?:agle|agla|agli)\\s+(?:hafte|hafta|week)$end") to "next week",
        Regex("(\\d{1,2})\\s*(?:mahine|mahina|mahino|months?)\\s+(?:mein|me|main|baad)$end") to "in $1 months",
        Regex("${hi}(?:ek\\s+)?(?:mahine|mahina)\\s+(?:mein|me|main|baad)$end") to "in 1 months",
        Regex("${hi}(?:agle|agla|agli)\\s+(?:mahine|mahina|month)$end") to "next month",
        Regex("${hi}(?:is\\s+)?weekend\\s+(?:pe|par|tak|ko|mein|me)$end|${hi}is\\s+weekend$end") to "this weekend"
    )
    private val nextDay = Regex("${hi}(?:agle|agla|agli)\\s+(?=(?:monday|tuesday|wednesday|thursday|friday|saturday|sunday)$end)")

    // Hindi number words before a duration ("do ghante mein", "teen din baad", "sadhe teen ghante"): only when a
    // unit follows, so "kar do" / "bhej do" (do = give) never become a number
    private val numberWords = mapOf(
        "ek" to 1, "do" to 2, "teen" to 3, "char" to 4, "chaar" to 4, "paanch" to 5, "panch" to 5, "chhe" to 6,
        "chhah" to 6, "saat" to 7, "aath" to 8, "nau" to 9, "das" to 10, "barah" to 12, "baarah" to 12,
        "pandrah" to 15, "pandra" to 15, "bees" to 20, "tees" to 30, "chalis" to 40, "chaalis" to 40,
        "pachas" to 50, "pachaas" to 50
    )
    private val numberWordDuration = Regex(
        "$hi(${numberWords.keys.joinToString("|")})\\s+(?=(?:minute|minutes|min|mins|minat|ghante|ghanta|ghanto|" +
            "hour|hours|din|dino|days?|hafte|hafta|hafton|weeks?|mahine|mahina|mahino|months?)\\s+(?:mein|me|main|baad)$end)"
    )

    private val fracDuration = Regex(
        "$hi(aadha|aadhe|adha|adhe|dedh|dhai|dhaai|arhai|sadhe|saadhe|saade|sava|savva|sawa|paune)\\s+(?:(\\d{1,2})\\s+)?" +
            "(?:ghante|ghanta|ghanto|hour|hours)\\s+(?:mein|me|main|baad)$end"
    )

    // ── Days ────────────────────────────────────────────────────────────────
    private val days = listOf(
        "aaj raat" to "tonight", "aaj (?:shaam|sham)" to "this evening", "aaj (?:subah|savere)" to "this morning",
        "aaj (?:dopahar|dopehar)" to "this afternoon", "kal (?:subah|savere)" to "tomorrow morning",
        "kal (?:shaam|sham)" to "tomorrow evening", "kal (?:dopahar|dopehar)" to "tomorrow afternoon",
        "kal raat" to "tomorrow night", "(?:parso|parson|parsoon|parsu)" to "day after tomorrow",
        "kal" to "tomorrow", "aaj" to "today", "abhi" to "now",
        // both v and w spellings are common in typed Hinglish ("somwar", "shukrawar")
        "som[vw]aa?r" to "monday", "mangal[vw]aa?r" to "tuesday", "budh[vw]aa?r" to "wednesday",
        "guru[vw]aa?r" to "thursday", "brihaspati[vw]aa?r" to "thursday", "shukr[ae]?[vw]aa?r" to "friday",
        "shani[vw]aa?r" to "saturday", "ravi[vw]aa?r" to "sunday", "it[vw]aa?r" to "sunday"
    ).map { (h, e) -> Regex("$hi$h$end") to e }

    // ── Intents ─────────────────────────────────────────────────────────────
    private val createPhrases = Regex(
        "$hi(?:mujhe\\s+|muje\\s+)?(?:yaad\\s+(?:dila|dilaa)\\s*(?:na|do|dena|iyo|ana|dijiye|dijiyega|de)?|" +
            "remind\\s+kar(?:na|do|dena|iyo|a\\s+dena|\\s+dena|\\s+do)|" +
            "reminder\\s+(?:laga|lagaa|set\\s+kar|bana)\\s*(?:do|dena|de|na)?|" +
            "note\\s+kar\\s+(?:lo|le|do|lena))$end"
    )
    private val completePhrases = Regex("$hi(?:ho\\s+gaya|ho\\s+gayi|ho\\s+gya|kar\\s+liya|kar\\s+li|kar\\s+diya|kar\\s+di|khatam\\s+(?:ho\\s+gaya|kar\\s+diya)|done\\s+hai|pura\\s+ho\\s+gaya)$end")
    private val deletePhrases = Regex("$hi(?:hata\\s+(?:do|de|dena)|delete\\s+kar\\s+(?:do|de|dena)|cancel\\s+kar\\s+(?:do|de|dena)|mita\\s+(?:do|de)|remove\\s+kar\\s+(?:do|de))$end")
    private val planPhrases = Regex("$hi(?:kaise|kab)\\s+(?:sab\\s+)?(?:khatam|finish|complete|pura|poora)\\s*(?:karu|karoon|karun|karoon\\s+ga|kar\\s+paunga|karenge|karna\\s+hai)?$end")
    private val listPhrases = Regex("$hi(?:kya|kaun\\s*se|konse|kaunse|kitne)\\s+(?:kya\\s+)?(?:kaam|task|tasks|work)$end|${hi}kya\\s+kya\\s+(?:karna|hai)$end")

    // "senior ko call karna" → "call senior"; "groceries order karna hai" → "order groceries"
    private val karnaTitle = Regex("^(.*?)\\s*(?:ko\\s+)?([a-z]+)\\s+(?:karna|karni|karne|kar\\s+dena|kar\\s+lena|karo|kar\\s+do)$")

    private val fillers = Regex("$hi(?:mujhe|muje|please|plz|pls|zara|na|yaar|bhai)$end")
    private val trailingHai = Regex("\\s+(?:hai|he|h)$")

    /** Only translates Hinglish times and days ("kal 5 baje" → "tomorrow at 5"); keeps everything else. */
    fun translateTimes(input: String): String {
        var s = input
        s = numberWordDuration.replace(s) { m -> "${numberWords.getValue(m.groupValues[1])} " }
        // Fractional durations first ("dedh ghante mein" = in 90 minutes), else the clock fractions below
        // turn "dedh ghante mein" into "1:30 ghante mein" and then "1:in 30 hours"
        s = fracDuration.replace(s) { m ->
            val w = m.groupValues[1]
            val n = m.groupValues[2].toIntOrNull()
            val mins = when {
                n != null && !(w.startsWith("sa") || w == "paune") -> null   // "dedh 2 ghante": unclear, leave it
                w.startsWith("aadh") || w.startsWith("adh") -> 30
                w == "dedh" -> 90
                w.startsWith("dh") || w == "arhai" -> 150
                n == null -> null                                            // "sadhe ghante" without a number
                w.startsWith("sa") && w.endsWith("e") -> n * 60 + 30          // sadhe / saadhe / saade
                w.startsWith("sa") -> n * 60 + 15                              // sava / savva / sawa
                else -> if (n <= 1) 45 else n * 60 - 15                        // paune
            }
            if (mins == null) m.value else "in $mins minutes"
        }
        for ((re, f) in fractions) s = re.replace(s, f)
        s = podBeforeBaje.replace(s) { m -> "at ${m.groupValues[2]} ${partOfDay.getValue(m.groupValues[1])}" }
        s = bajeBeforePod.replace(s) { m -> "at ${m.groupValues[1]} ${partOfDay.getValue(m.groupValues[2])}" }
        s = plainBaje.replace(s) { m -> "at ${m.groupValues[1]}" }
        for ((re, e) in relative) s = re.replace(s, e)
        for ((re, e) in days) s = re.replace(s, e)
        s = nextDay.replace(s, "next ")
        return s.replace(Regex("${hi}tak$end"), "")
    }

    fun toEnglish(input: String): String {
        var s = translateTimes(input)

        var prefix = ""
        var suffix = ""
        when {
            createPhrases.containsMatchIn(s) -> { s = createPhrases.replace(s, " "); prefix = "remind me to " }
            completePhrases.containsMatchIn(s) -> { s = completePhrases.replace(s, " "); prefix = "mark "; suffix = " as done" }
            deletePhrases.containsMatchIn(s) -> { s = deletePhrases.replace(s, " "); prefix = "delete " }
            planPhrases.containsMatchIn(s) -> { s = planPhrases.replace(s, " how can i finish ") }
            listPhrases.containsMatchIn(s) -> { s = listPhrases.replace(s, " ") ; prefix = "what tasks " }
            // No Hinglish command verb: keep only the time/day translations ("remind me kal 5 baje" still works)
            else -> return s.replace(Regex("\\s+"), " ").trim()
        }

        s = fillers.replace(s, " ")
            .replace(Regex("[,.!?]"), " ")
            .replace(Regex("\\s+"), " ").trim()
        s = trailingHai.replace(s, "")
        karnaTitle.find(s)?.let { m -> s = "${m.groupValues[2]} ${m.groupValues[1]}".trim() }

        return (prefix + s + suffix).replace(Regex("\\s+"), " ").trim()
    }
}
