package com.music.bitchord.playback.smart

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [KO] The fork's protections around upstream's planner: early plans, wrong timelines, spoken word and live. */
class KoMixGuardsTest {

    private fun track(id: String, duration: Double, outroStart: Double = 0.0, contentEnd: Double = duration - 2) =
        TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = id,
            duration = duration,
            bpm = 120.0,
            beatInterval = 0.5,
            beatConfidence = 0.9,
            downbeats = listOf(0.5),
            firstBeat = 0.5,
            key = "A minor",
            keyConfidence = 0.9,
            introEndTime = 16.0,
            outroStartTime = outroStart,
            contentEndTime = contentEnd,
        )

    private fun input(out: TrackAnalysis, into: TrackAnalysis = track("in", 200.0)) = MixPlanInput(
        out = out, into = into, outId = out.trackId, inId = into.trackId,
        outDurationSec = out.duration, inDurationSec = into.duration, earliestOutSec = 10.0,
    )

    private fun tooEarly(plan: MixPlan, duration: Double) = AutomixWorkPolicy.smartArmTooEarly(
        (plan.mixOutSec * 1000).toLong(), (duration * 1000).toLong(), (plan.durationSec * 1000).toLong(),
    )

    @Test
    fun aPlanTheControllerWouldRefuseIsMovedLaterAndKeepsItsGrid() {
        // a 6:40 song whose outro is measured at 5:05: past upstream's three quarters,
        // but 95 s before the end, where the arm guard refuses to mix
        val input = input(track("long-outro", 400.0, outroStart = 305.0))
        assertTrue(tooEarly(MixPlanner.plan(input), 400.0), "the fixture must be a refused plan")

        val plan = KoMixGuards.plan(input)
        assertTrue(!tooEarly(plan, 400.0), "still refused at ${plan.mixOutSec}")
        assertTrue(plan.style.beatMatched, "lost its beat grid: ${plan.describe}")
        assertTrue(plan.mixOutSec + plan.durationSec <= 398.0)
    }

    @Test
    fun aPlanTheControllerAcceptsIsUpstreamsOwn() {
        val input = input(track("plain", 200.0, outroStart = 180.0))
        assertEquals(MixPlanner.plan(input), KoMixGuards.plan(input))
    }

    @Test
    fun aContentEndOnTheWrongTimelineGivesAPlainCrossfadeAtTheRealEnd() {
        val input = input(track("regional", 300.0, contentEnd = 24.0))
        assertTrue(tooEarly(MixPlanner.plan(input), 300.0), "the fixture must be a refused plan")

        val plan = KoMixGuards.plan(input)
        assertEquals(MixStyleId.CROSSFADE, plan.style.id)
        assertTrue(plan.mixOutSec >= 280.0, "mix at ${plan.mixOutSec}")
    }

    @Test
    fun spokenWordIsNeverMixed() {
        val out = track("out", 200.0, outroStart = 180.0)
        val song = KoMixGuards.TrackText("Song", "Band", "Album")
        assertEquals("spoken word: gapless", KoMixGuards.seamReason(out, 200.0, song, KoMixGuards.TrackText(title = "Episode 12")))
        assertEquals("spoken word: gapless", KoMixGuards.seamReason(out, 200.0, KoMixGuards.TrackText(album = "An Audiobook"), song))
        assertNull(KoMixGuards.seamReason(out, 200.0, song, song))
    }

    @Test
    fun aLiveRecordingIsJoinedUnlessItHasAnOutroToFadeOver() {
        val live = KoMixGuards.TrackText(title = "Song (Live)")
        val song = KoMixGuards.TrackText(title = "Song")
        assertEquals("live or classical: gapless", KoMixGuards.seamReason(track("out", 200.0), 200.0, live, song))
        assertNull(KoMixGuards.seamReason(track("out", 200.0, outroStart = 180.0), 200.0, live, song))
    }

    @Test
    fun onlyTheWayAReleaseLabelsALiveRecordingCounts() {
        val out = track("out", 200.0)
        val song = KoMixGuards.TrackText(title = "Song")
        for (title in listOf("Live It Up", "Live Your Life", "Live While We're Young", "Long Live")) {
            assertNull(KoMixGuards.seamReason(out, 200.0, KoMixGuards.TrackText(title = title), song), title)
        }
        assertNull(KoMixGuards.seamReason(out, 200.0, KoMixGuards.TrackText(title = "Song", artist = "Live"), song))
        for (text in listOf(
            KoMixGuards.TrackText(title = "Song [Live at Wembley]"),
            KoMixGuards.TrackText(title = "Song - Live"),
            KoMixGuards.TrackText(title = "Song", album = "Live: At The Hall"),
        )) {
            assertEquals("live or classical: gapless", KoMixGuards.seamReason(out, 200.0, text, song), "$text")
        }
    }

    @Test
    fun aSeamIsNotLoudnessMatched() {
        val out = track("out", 200.0).copy(loudnessLufs = -8.0)
        val into = track("in", 200.0).copy(loudnessLufs = -14.0)
        val seam = MixPlanner.toTransitionPlan(KoMixGuards.plan(input(out, into).copy(seamReason = "same album: gapless")))
        val blend = MixPlanner.toTransitionPlan(KoMixGuards.plan(input(out, into)))
        assertEquals(LoudnessMatch(), KoMixGuards.loudnessMatch(seam, out, into))
        assertTrue(KoMixGuards.loudnessMatch(blend, out, into).outgoingGain < 1.0)
    }
}
