package com.music.bitchord.playback.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fork measures a track in two window passes (its opening and its ending),
 * while v1.12's planner reads each end's own grid, voice and level. Merged
 * without them, the planner stretched the opening's grid over minutes to the
 * ending, saw no singing and no silence, and compared energies of two scales.
 */
class KoWindowMixEvidenceTest {

    private val headGrid = BeatTracker.Grid(
        beats = listOf(0.5, 1.0), downbeats = listOf(0.5, 2.5), bpm = 120.0,
        beatInterval = 0.5, firstBeat = 0.5, beatConfidence = 0.9,
    )
    private val tailGrid = headGrid.copy(beats = listOf(196.3, 196.8), downbeats = listOf(196.3, 198.3), firstBeat = 196.3)

    private fun window(at: Double) = CurveWindow(at, 10.0, FloatArray(450) { 0.9f })

    private fun side(grid: BeatTracker.Grid, at: Double, lufs: Double) = TrackAnalysis(
        status = TrackAnalysis.STATUS_READY,
        trackId = "track",
        duration = 240.0,
        bpm = grid.bpm,
        beatInterval = grid.beatInterval,
        beatConfidence = grid.beatConfidence,
        downbeats = grid.downbeats,
        firstBeat = grid.firstBeat,
        loudnessLufs = lufs,
        energyCurve = listOf(EnergySample(at, 1.0), EnergySample(at + 44.0, 1.0)),
        vocalWindows = listOf(window(at)),
        levelWindows = listOf(window(at)),
    )

    private val head = side(headGrid, 0.0, lufs = -20.0).copy(headBeats = windowBeats(headGrid, null))
    private val tail = side(tailGrid, 195.0, lufs = -10.0).copy(tailBeats = windowBeats(tailGrid, null))
    private val merged = mergeWindowResults("track", head, tail, 240.0)

    @Test
    fun `each end is mixed on its own grid`() {
        assertEquals(0.5, MixPlanner.gridFor(merged, outgoing = false)!!.downbeatSec, 1e-9)
        assertEquals(196.3, MixPlanner.gridFor(merged, outgoing = true)!!.downbeatSec, 1e-9)
    }

    @Test
    fun `the voice and the level of both ends reach the planner`() {
        assertEquals(1.0, MixPlanner.sungShare(merged.vocalWindows, 200.0, 216.0)!!, 1e-9)
        assertEquals(1.0, MixPlanner.sungShare(merged.vocalWindows, 0.0, 16.0)!!, 1e-9)
        assertNotNull(MixPlanner.soundStart(merged))
        assertNotNull(MixPlanner.soundEnd(merged, 240.0))
    }

    @Test
    fun `a hushed opening is not as loud as the finale`() {
        val curve = merged.energyCurve
        assertEquals(curve.map { it.time }.sorted(), curve.map { it.time })
        // 10 dB quieter: a third of the energy, not the same
        assertEquals(0.316, curve.first().energy, 0.001)
        assertEquals(1.0, curve.last().energy, 1e-9)
    }

    @Test
    fun `overlapping windows of a short track keep the ending's samples`() {
        val late = tail.copy(energyCurve = listOf(EnergySample(40.0, 0.5), EnergySample(80.0, 0.5)), loudnessLufs = 0.0)
        assertEquals(listOf(0.0, 40.0, 80.0), joinWindowEnergy(head, late).map { it.time })
        assertSame(head.energyCurve, joinWindowEnergy(head, late.copy(energyCurve = emptyList())))
    }

    @Test
    fun `an end with no grid at all has no side`() {
        assertNull(windowBeats(null, null))
        assertTrue(windowBeats(headGrid, null)!!.confidence == 0.9)
    }
}
