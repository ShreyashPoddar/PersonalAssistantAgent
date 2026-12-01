package com.paa.assistant.core.audio

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Pure checks for voice-lock enrolment: is a recording usable, do the owner's samples agree, and where to put the
 * accept/reject line between the owner's scores and other people's.
 */
object VoiceCalibration {
    /** A 4 s sentence should give well over this (≈1.5 s of actual speech). */
    const val ENROL_MIN_FRAMES = 150

    /** Each owner sample must match the average of the others at least this well. */
    const val MIN_AGREEMENT = 0.60

    /** Never accept below this, whatever the samples say. */
    const val FLOOR = 0.55
    const val CEILING = 0.85

    /** Room below the owner's weakest sample, so the owner on a bad day still gets in. */
    const val OWNER_MARGIN = 0.08

    /** Room above the best impostor score. */
    const val IMPOSTOR_MARGIN = 0.05

    /** Why a recording can't be used, or null if it can. */
    fun recordingProblem(pcm: ShortArray, frames: Int): String? {
        if (pcm.isEmpty()) return "Nothing was recorded — check the microphone permission."
        val rms = speechLevel(pcm)
        val clipped = pcm.count { abs(it.toInt()) >= 32000 }.toDouble() / pcm.size
        return when {
            rms < 1 -> "The microphone gave only silence — another app may be using it. Close it and try again."
            rms < QUIET || rms < 2.5 * noiseLevel(pcm) -> "Couldn't hear you over the background — speak a bit closer, in a quieter spot."
            clipped > 0.01 -> "Too loud or too close — the sound was distorted. Hold it a little further away."
            frames < ENROL_MIN_FRAMES -> "Didn't hear enough speech — read the whole sentence without pausing."
            else -> null
        }
    }

    /**
     * Loudness of the speech itself: RMS of the loudest third of 100 ms windows (pauses before/after the sentence
     * don't count). Some phones' recognition microphone is quiet (no gain), so the bar is low; the voiceprint
     * normalises loudness anyway (fbank mean removal).
     */
    const val QUIET = 20.0
    fun speechLevel(pcm: ShortArray, win: Int = 1600): Double {
        if (pcm.isEmpty()) return 0.0
        val e = (0 until (pcm.size + win - 1) / win).map { w ->
            val a = w * win; val b = minOf(pcm.size, a + win)
            (a until b).sumOf { pcm[it].toDouble() * pcm[it] } / (b - a)
        }.sortedDescending()
        val top = e.take(maxOf(1, e.size / 3))
        return sqrt(top.average())
    }

    /** Background level: RMS of the quietest third of 100 ms windows. */
    fun noiseLevel(pcm: ShortArray, win: Int = 1600): Double {
        if (pcm.isEmpty()) return 0.0
        val e = (0 until (pcm.size + win - 1) / win).map { w ->
            val a = w * win; val b = minOf(pcm.size, a + win)
            (a until b).sumOf { pcm[it].toDouble() * pcm[it] } / (b - a)
        }.sorted()
        return sqrt(e.take(maxOf(1, e.size / 3)).average())
    }

    /** Digital gain so quiet speech reaches a normal level (up to 30×), clipped to 16 bits. */
    fun louder(pcm: ShortArray, target: Double = 3000.0): ShortArray {
        val lv = speechLevel(pcm)
        if (lv < 1 || lv >= target / 1.5) return pcm
        val g = minOf(30.0, target / lv)
        return ShortArray(pcm.size) { (pcm[it] * g).toInt().coerceIn(-32767, 32767).toShort() }
    }

    /** Each sample's similarity to the average of all the others. */
    fun leaveOneOut(prints: List<FloatArray>): List<Double> = prints.indices.map { i ->
        VoicePrint.similarity(prints[i], VoicePrint.average(prints.filterIndexed { j, _ -> j != i }))
    }

    /** Index of the sample that disagrees with the rest, or null if all agree. */
    fun outlier(prints: List<FloatArray>): Int? {
        if (prints.size < 3) return null
        val loo = leaveOneOut(prints)
        val worst = loo.indices.minByOrNull { loo[it] } ?: return null
        return worst.takeIf { loo[it] < limits(prints.first().size).minAgreement }
    }

    /** Accept-line limits per voiceprint kind: Vosk's (128) or WeSpeaker's (256), whose scores sit lower. */
    data class Limits(val floor: Double, val ceiling: Double, val minAgreement: Double)
    val VOSK = Limits(FLOOR, CEILING, MIN_AGREEMENT)
    val STRONG = Limits(0.60, 0.88, 0.60)   // phone test 2026-12-01, 8 voices: same 0.81-0.90, others ≤ 0.71 (avg 0.34)
    fun limits(dim: Int) = if (dim == SpeakerNet.DIM) STRONG else VOSK

    data class Result(val threshold: Double, val ownerMin: Double, val impostorMax: Double?, val problem: String?)

    /**
     * Threshold from the owner's leave-one-out scores and (optional) other people's scores against the owner.
     * [problem] is set when the voice lock would not be safe or reliable.
     */
    fun calibrate(ownerScores: List<Double>, impostorScores: List<Double>, lim: Limits = VOSK): Result {
        val ownerMin = ownerScores.minOrNull() ?: return Result(lim.floor, 0.0, null, "No samples.")
        val impostorMax = impostorScores.maxOrNull()
        var t = (ownerMin - OWNER_MARGIN).coerceIn(lim.floor, lim.ceiling)
        if (impostorMax != null) t = maxOf(t, impostorMax + IMPOSTOR_MARGIN).coerceAtMost(lim.ceiling)
        val problem = when {
            ownerMin < lim.minAgreement -> "Your samples don't agree well enough — record again in a quiet room."
            impostorMax != null && impostorMax + IMPOSTOR_MARGIN > ownerMin - 0.02 ->
                "Someone else scored too close to you (%.2f vs your %.2f) — the voice lock can't tell you apart reliably."
                    .format(impostorMax, ownerMin)
            else -> null
        }
        return Result(t, ownerMin, impostorMax, problem)
    }
}
