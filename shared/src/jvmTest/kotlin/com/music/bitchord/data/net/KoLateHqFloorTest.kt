package com.music.bitchord.data.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * 12-17 log (하루하루 c84VnpGFbrw): YouTube's two walks spent the nine seconds,
 * the high-quality rung got zero and the row was skipped, though the second tap
 * played a catalogue copy found in 1.4 s. The rung keeps a late floor.
 */
class KoLateHqFloorTest {

    @Test
    fun aSpentBudgetStillLeavesTheHighQualityRungAWindow() {
        assertEquals(0L, BlockedStartPolicy.timeoutFor(BlockedStartStep.HIGH_QUALITY, 11_600L))
        assertEquals(
            BlockedStartPolicy.HIGH_QUALITY_LATE_FLOOR_MS,
            BlockedStartPolicy.highQualityWindowMs(0L),
        )
        assertTrue(BlockedStartPolicy.HIGH_QUALITY_LATE_FLOOR_MS in 1L..BlockedStartPolicy.HIGH_QUALITY_TIMEOUT_MS)
    }

    @Test
    fun anUnspentShareIsKept() {
        assertEquals(4_000L, BlockedStartPolicy.highQualityWindowMs(4_000L))
        assertEquals(1_200L, BlockedStartPolicy.highQualityWindowMs(1_200L))
    }

    @Test
    fun aFreshClockOnTheFloorRunsTheRung() = runBlocking {
        val now = 50_000L
        val floor = BlockedStartRescue(
            startedAtMs = now,
            nowMs = { now },
            totalBudgetMs = BlockedStartPolicy.highQualityWindowMs(0L),
        )
        assertEquals(BlockedStartPolicy.HIGH_QUALITY_LATE_FLOOR_MS, floor.timeoutFor(BlockedStartStep.HIGH_QUALITY))
        val found = floor.runStep(BlockedStartStep.HIGH_QUALITY) { "copy" }
        assertEquals("copy", found)
    }
}
