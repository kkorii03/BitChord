package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Regression coverage for the automatic-mix review of 10-31.
 *
 * Each test pins a case where the planner used to promise something the
 * renderer could not honour, or trusted evidence the policy had already
 * declared unusable.
 */
class AutomixSafety1031Test {

    private fun track(
        id: String,
        bpm: Double,
        beatConfidence: Double = 0.9,
        vocal: Double = 0.1,
        duration: Double = 200.0,
        contentEnd: Double = duration - 2,
    ): TrackAnalysis {
        val beat = 60.0 / bpm
        val downbeats = generateSequence(0.5) { it + 4 * beat }.takeWhile { it < duration - 1 }.toList()
        val energy = (0 until (duration * 2).toInt()).map { EnergySample(it / 2.0, 1.0) }
        return TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = id,
            duration = duration,
            bpm = bpm,
            beatInterval = beat,
            beatConfidence = beatConfidence,
            downbeats = downbeats,
            phraseBoundaries = downbeats.filterIndexed { index, _ -> index % 8 == 0 },
            firstBeat = 0.5,
            key = "C major",
            keyConfidence = 0.9,
            audibleStartTime = 0.5,
            contentEndTime = contentEnd,
            mixInTime = downbeats[4],
            energyCurve = energy,
            vocalProbability = vocal,
        )
    }

    private fun plan(current: TrackAnalysis, next: TrackAnalysis) = MixPlanner.toTransitionPlan(
        KoMixGuards.plan(
            MixPlanInput(
                out = current, into = next, outId = current.trackId, inId = next.trackId,
                outDurationSec = current.duration, inDurationSec = next.duration, earliestOutSec = 10.0,
            ),
        ),
    )

    @Test
    fun anUntrustedIncomingTempoIsNotBeatMatchedOrStretched() {
        val current = track("trusted-out", 120.0, beatConfidence = 0.9)
        val next = track("guessed-in", 111.0, beatConfidence = 0.05)

        val plan = plan(current, next)
        assertEquals(1.0, plan.incomingPlaybackRate, 1e-9, "stretched an incoming grid that is only a guess")
        assertNotEquals(TransitionStyle.DJ_BLEND, plan.transitionStyle, "beat-blended a grid that is only a guess")
        // the same pair, trusted, is
        assertEquals(TransitionStyle.DJ_BLEND, plan(current, track("trusted-in", 111.0)).transitionStyle)
    }

    @Test
    fun aMixNeverRunsPastTheContentEnd() {
        val next = track("next", 120.0)
        for (contentEnd in listOf(198.0, 190.0, 180.0)) {
            val plan = plan(track("quiet-tail", 120.0, contentEnd = contentEnd), next)
            assertTrue(plan.transitionEnd <= contentEnd, "ends at ${plan.transitionEnd}, the sound at $contentEnd")
            assertTrue(plan.transitionStart >= 150.0, "starts at ${plan.transitionStart}, before the last quarter")
        }
    }
}
