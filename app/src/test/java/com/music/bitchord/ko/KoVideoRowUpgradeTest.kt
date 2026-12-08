package com.music.bitchord.ko

import com.music.bitchord.data.NerdStats
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.playback.QualityUpgrade
import java.io.File
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * fix1208 (12-08 log, vc240): a video row (Price Tag cover video t7TD-Sm1148,
 * next-prep `hq=none(video)`) still had the lossless race marked, so the player
 * said "품질 업그레이드 중" over a row that is never upgraded (user decision).
 * One rule, the one the upgrade path already uses: `Target.isVideo` / `&m=1`.
 */
class KoVideoRowUpgradeTest {

    private val id = "ko-video-row-test"
    private val video = TrackMatcher.Target("Price Tag", "오화요", durationSec = 200, isVideo = true)
    private val audio = TrackMatcher.Target("Price Tag", "Jessie J", durationSec = 200)

    @Before
    @After
    fun reset() {
        QualityUpgrade.forget(id)
        NerdStats.onLosslessRaceEnd(id)
    }

    private fun source(path: String): String {
        val root = File(".").canonicalFile
        return listOf("app/", "").map { File(root, "${it}src/main/java/com/music/bitchord/$path") }
            .first { it.exists() }
            .readText()
            .replace("\r\n", "\n")
    }

    @Test
    fun `a video row never enters the lossless race`() {
        assertFalse(KoQualityUpgrade.startRace(id, video))
        assertFalse(id in NerdStats.racingLossless.value)
    }

    @Test
    fun `an audio row still marks its race`() {
        assertTrue(KoQualityUpgrade.startRace(id, audio))
        assertTrue(id in NerdStats.racingLossless.value)
    }

    @Test
    fun `asking by hand does not adopt a video row`() {
        QualityUpgrade.askByHand(id)

        assertFalse(KoQualityUpgrade.adoptByHand(id, video, playing = null))
        assertFalse(QualityUpgrade.isPending(id))
        assertFalse(id in NerdStats.racingLossless.value)
    }

    @Test
    fun `the resolve race, the direct lookup and the parked re-offer all skip video rows`() {
        val service = source("playback/PlaybackService.kt")
        val race = service.substringAfter("private suspend fun resolveWithModulePriority(")
            .substringBefore("private suspend fun resolveDirect(")
        assertTrue(race.contains("KoQualityUpgrade.startRace(videoId, target)"))
        assertFalse(race.contains("NerdStats.onLosslessRaceStart(videoId)"))
        assertTrue(service.contains("?.takeIf { !com.music.bitchord.ko.KoQualityUpgrade.isVideoRow(uri) }"))

        val start = source("playback/DirectSourceGate.kt")
            .substringAfter("private fun start(videoId: String, target: TrackMatcher.Target): Lookup? {")
        val guard = start.indexOf("if (target.isVideo) return null")
        assertTrue("the lookup refuses a video row", guard >= 0)
        assertTrue("before any search starts", guard < start.indexOf("KoWindowClock.step(videoId, \"gate\")"))
    }
}
