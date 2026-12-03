package com.paa.assistant.core.srm

import org.junit.Assert.assertEquals
import org.junit.Test

/** The pure block-merging behind lecture auto-silent (times as plain minutes for readability). */
class LectureSilencerTest {
    private fun m(vararg pairs: Pair<Int, Int>) =
        LectureSilencer.mergeSpans(pairs.map { it.first * 60_000L to it.second * 60_000L }).map { (it.first / 60_000).toInt() to (it.second / 60_000).toInt() }

    @Test fun backToBackClassesAreOneBlock() {
        // 8:00-8:50, 8:50-9:40, 9:50-10:40 (10-min gap swallowed) → one quiet 8:00-10:40 block
        assertEquals(listOf(480 to 640), m(480 to 530, 530 to 580, 590 to 640))
    }

    @Test fun aLongGapSplitsBlocks() {
        // 8:00-8:50 then a free hour then 10:00-10:50 → two blocks, phone rings in between
        assertEquals(listOf(480 to 530, 600 to 650), m(480 to 530, 600 to 650))
    }

    @Test fun unsortedAndOverlapping() {
        assertEquals(listOf(480 to 650), m(600 to 650, 480 to 530, 520 to 600))
    }

    @Test fun empty() {
        assertEquals(emptyList<Pair<Int, Int>>(), m())
    }

    @Test fun exactlyTenMinuteGapMerges() {
        assertEquals(listOf(480 to 600), m(480 to 530, 540 to 600))   // 10-min break stays silent
    }

    @Test fun elevenMinuteGapSplits() {
        assertEquals(listOf(480 to 530, 541 to 600), m(480 to 530, 541 to 600))
    }
}
