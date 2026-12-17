package com.music.bitchord.ko

import com.music.bitchord.TestFiles
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 12-17 log (idvFw4wr1S8): the song played from a 2 MB cached prefix, YouTube
 * refused the rest, and at 116 s the failure path skipped it because the
 * high-quality rescue was start-only. The rescue copy is held to the same
 * recording (strictOriginal + hq-verify), so a row already heard now resumes
 * on it at its position. Another upload stays start-only. Source-level: the
 * path is PlaybackService/ExoPlayer.
 */
class KoMidSongHqTest {

    private val src = TestFiles.file("app/src/main/java/com/music/bitchord/ko/KoPlaybackRecovery.kt").readText()
    private val hqStep = src.substringAfter("BlockedStartStep.HIGH_QUALITY ->").substringBefore("TrackLog.d(")
    private val swap = src.substringAfter("if (highQuality != null) {").substringBefore("return@withContext\n")

    @Test
    fun theHighQualityStepIsNotGatedOnTheRowBeingUnheard() {
        assertTrue(hqStep.contains("shouldSearchHighQuality("))
        assertTrue(hqStep.contains("allowAlternateRecording = true,"))
        assertFalse(hqStep.contains("allowAlternateRecording = allowAlternateRecording"))
    }

    @Test
    fun anotherUploadStaysStartOnly() {
        val alternate = src.substringAfter("BlockedStartStep.ALTERNATE ->").substringBefore("BlockedStartStep.HIGH_QUALITY ->")
        assertTrue(alternate.contains("alternate = if (allowAlternateRecording)"))
    }

    @Test
    fun theHighQualityRungKeepsALateFloor() {
        val rung = src.substringAfter("BlockedStartStep.HIGH_QUALITY ->").substringBefore("BlockedStartStep.HIGH_QUALITY,\n")
        assertTrue(rung.contains("rescue.timeoutFor(BlockedStartStep.HIGH_QUALITY) > 0L"))
        assertTrue(rung.contains("BlockedStartPolicy.highQualityWindowMs(0L)"))
        assertTrue(rung.contains("hqRescue.runStep(BlockedStartStep.HIGH_QUALITY)"))
    }

    @Test
    fun aHeardRowResumesAtItsPosition() {
        assertTrue(swap.contains("if (allowAlternateRecording) 0L else live.currentPosition"))
        assertTrue(swap.contains("live.seekTo(live.currentMediaItemIndex, resumeAtMs)"))
        assertFalse(swap.contains("live.seekTo(live.currentMediaItemIndex, 0L)"))
    }
}
