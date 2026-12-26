package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.math.pow

/**
 * The pure half of the transition-quality pass: loudness matching, and what a
 * matched pair and a live pair get from the planner behind the fork's guards.
 */
class AutomixQualityTest {

    private fun track(
        id: String,
        bpm: Double,
        key: String = "C major",
        loudnessLufs: Double = 0.0,
        duration: Double = 200.0,
        energy: Double = 1.0,
    ): TrackAnalysis {
        val beat = 60.0 / bpm
        val downbeats = generateSequence(0.5) { it + 4 * beat }.takeWhile { it < duration - 1 }.toList()
        val curve = (0 until (duration * 2).toInt()).map { EnergySample(it / 2.0, energy) }
        return TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = id,
            duration = duration,
            bpm = bpm,
            beatInterval = beat,
            beatConfidence = 0.9,
            downbeats = downbeats,
            phraseBoundaries = downbeats.filterIndexed { index, _ -> index % 8 == 0 },
            firstBeat = 0.5,
            key = key,
            keyConfidence = 0.9,
            loudnessLufs = loudnessLufs,
            audibleStartTime = 0.5,
            contentEndTime = duration - 2,
            mixInTime = downbeats[4],
            energyCurve = curve,
        )
    }

    @Test
    fun loudnessMatchTrimsTheLouderSideAndNeverBoosts() {
        val quieterIncoming = loudnessMatch(outgoingLufs = -9.0, incomingLufs = -13.0)
        assertEquals(1.0, quieterIncoming.incomingGain, 1e-6)
        assertEquals(10.0.pow(-4.0 / 20.0), quieterIncoming.outgoingGain, 1e-6)
        assertEquals(4.0, quieterIncoming.gainDb, 1e-6)

        val louderIncoming = loudnessMatch(outgoingLufs = -13.0, incomingLufs = -9.0)
        assertEquals(10.0.pow(-4.0 / 20.0), louderIncoming.incomingGain, 1e-6)
        assertEquals(1.0, louderIncoming.outgoingGain, 1e-6)
        assertEquals(-4.0, louderIncoming.gainDb, 1e-6)

        assertEquals(LoudnessMatch(), loudnessMatch(0.0, -13.0))
        assertEquals(LoudnessMatch(), loudnessMatch(-10.0, -10.2))
    }

    @Test
    fun unmeasuredZeroLoudnessLeavesBothSidesAtUnity() {
        val outgoingMissing = loudnessMatch(outgoingLufs = 0.0, incomingLufs = -13.0)
        assertEquals(1.0, outgoingMissing.incomingGain, 1e-6)
        assertEquals(1.0, outgoingMissing.outgoingGain, 1e-6)

        val incomingMissing = loudnessMatch(outgoingLufs = -9.0, incomingLufs = 0.0)
        assertEquals(1.0, incomingMissing.incomingGain, 1e-6)
        assertEquals(1.0, incomingMissing.outgoingGain, 1e-6)
    }

    private fun plan(out: TrackAnalysis, into: TrackAnalysis, seamReason: String? = null) = KoMixGuards.plan(
        MixPlanInput(
            out = out, into = into, outId = out.trackId, inId = into.trackId,
            outDurationSec = out.duration, inDurationSec = into.duration,
            earliestOutSec = 10.0, seamReason = seamReason,
        ),
    )

    @Test
    fun aMatchedPairIsBeatMatchedAndLoudnessMatched() {
        val current = track("a", 120.0, loudnessLufs = -9.0)
        val next = track("b", 120.0, loudnessLufs = -13.0)
        val plan = plan(current, next)
        assertTrue(plan.style.beatMatched, "matched grids got ${plan.describe}")
        assertEquals(1.0, plan.rate, 1e-6)
        val phrase = (plan.mixOutSec - 0.5) / 2.0
        assertEquals(phrase, kotlin.math.round(phrase), 1e-6, "the blend opens on a downbeat")

        val loudness = KoMixGuards.loudnessMatch(MixPlanner.toTransitionPlan(plan), current, next)
        assertEquals(4.0, loudness.gainDb, 1e-6)
        assertEquals(1.0, loudness.incomingGain, 1e-6)
        assertEquals(10.0.pow(-4.0 / 20.0), loudness.outgoingGain, 1e-6)
    }

    @Test
    fun aLivePairIsJoinedGaplesslyAndNotLoudnessMatched() {
        val current = track("live", 120.0, loudnessLufs = -9.0)
        val next = track("next", 120.0, loudnessLufs = -13.0)
        val reason = KoMixGuards.seamReason(
            current, current.duration,
            KoMixGuards.TrackText(title = "Live at Wembley"),
            KoMixGuards.TrackText(title = "Next"),
        )
        val plan = MixPlanner.toTransitionPlan(plan(current, next, reason))
        assertEquals(TransitionStyle.GAPLESS, plan.transitionStyle)
        assertTrue(plan.fadeSeconds <= 0.12, "gapless should be a handoff, not a blend")
        assertEquals(LoudnessMatch(), KoMixGuards.loudnessMatch(plan, current, next))
    }
}
