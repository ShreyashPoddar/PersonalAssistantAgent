package com.paa.assistant.core.ai

/**
 * P5-T7 benchmark: per-run time, the app's memory, and battery used per 100 messages, from the last [KEEP] model runs.
 * Numbers only (never message text). [Run.batteryPct] null = charging or unknown (left out of the battery estimate).
 */
object ModelBench {
    const val KEEP = 200

    data class Run(val at: Long, val ms: Long, val pssMb: Int, val batteryPct: Int?)

    data class Summary(val runs: Int, val medianMs: Long, val p90Ms: Long, val peakMb: Int, val batteryPer100: Double?) {
        fun text(): String = "$runs runs · median ${medianMs / 1000.0}s · p90 ${p90Ms / 1000.0}s · peak $peakMb MB" +
            (batteryPer100?.let { " · ~%.1f%% battery/100 msgs".format(it) } ?: "")
    }

    fun encode(r: Run) = "${r.at},${r.ms},${r.pssMb},${r.batteryPct ?: ""}"

    fun decode(s: String): Run? = s.split(",").takeIf { it.size == 4 }?.let { p ->
        val at = p[0].toLongOrNull(); val ms = p[1].toLongOrNull(); val mb = p[2].toIntOrNull()
        if (at == null || ms == null || mb == null) null else Run(at, ms, mb, p[3].toIntOrNull())
    }

    /**
     * Battery: between two consecutive on-battery runs within 30 min, the % drop is charged to the later run (the
     * phone also does other things, so this is an upper bound); summed over those pairs, scaled to 100 runs.
     */
    fun summarize(runs: List<Run>): Summary? {
        if (runs.isEmpty()) return null
        val ms = runs.map { it.ms }.sorted()
        fun pct(p: Double) = ms[((ms.size - 1) * p).toInt()]
        val pairs = runs.sortedBy { it.at }.zipWithNext().filter { (a, b) ->
            a.batteryPct != null && b.batteryPct != null && b.at - a.at <= 30 * 60_000L && b.batteryPct <= a.batteryPct
        }
        val per100 = if (pairs.size >= 5) pairs.sumOf { (a, b) -> (a.batteryPct!! - b.batteryPct!!).toDouble() } * 100.0 / pairs.size else null
        return Summary(runs.size, pct(0.5), pct(0.9), runs.maxOf { it.pssMb }, per100)
    }
}
