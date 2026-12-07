package com.music.bitchord.ko

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.TrackMatcher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KoBilingualTitleTest {
    private val fear = TrackMatcher.Target("겁 (Feat. 태양) Fear (feat. 태양)", "송민호(MINO)", 249)
    private val stereotype = TrackMatcher.Target("색안경 (STEREOTYPE)", "STAYC", 192)

    @Test
    fun eitherPrintedNameMatchesWithOrWithoutBrackets() {
        for ((target, titles) in listOf(fear to listOf("겁", "Fear"), stereotype to listOf("색안경", "STEREOTYPE"))) {
            val artist = if (target == fear) "MINO, TAEYANG" else "STAYC"
            val duration = if (target == fear) "4:09" else "3:12"
            for (title in titles) {
                val row = Song(videoId = "row", title = title, artist = artist, thumbnailUrl = null, durationText = duration)
                assertEquals(row, TrackMatcher.best(listOf(row), target), title)
                assertTrue(TrackMatcher.isOriginalRecording(row, target, maxDriftSec = 2), title)
                assertEquals("match", TrackMatcher.rejectionReason(row, target, true, true, true, 2), title)
            }
        }
    }

    @Test
    fun theTitleAliasDoesNotOverrideCreditRuntimeOrTake() {
        val english = Song(videoId = "row", title = "Fear", artist = "MINO, TAEYANG", thumbnailUrl = null, durationText = "4:09")
        assertFalse(TrackMatcher.isOriginalRecording(english.copy(artist = "Other Artist"), fear, 2))
        assertFalse(TrackMatcher.isOriginalRecording(english.copy(durationText = "4:12"), fear, 2))
        assertFalse(TrackMatcher.isOriginalRecording(english.copy(title = "Fear (Live)"), fear, 2))
        assertFalse(TrackMatcher.isOriginalRecording(english.copy(title = "Fear Again"), fear, 2))
        assertFalse(TrackMatcher.isOriginalRecording(english.copy(title = "태양"), fear, 2))
        assertFalse(TrackMatcher.isOriginalRecording(english, fear.copy(title = "겁 Fear Live"), 2))
    }

    @Test
    fun hangulInsideBracketsAlsoNamesTheSong() {
        val row = Song(videoId = "row", title = "겁", artist = "MINO, TAEYANG", thumbnailUrl = null, durationText = "4:09")
        assertEquals(row, TrackMatcher.best(listOf(row), fear.copy(title = "Fear (겁)")))
        assertTrue(TrackMatcher.isOriginalRecording(row, fear.copy(title = "Fear (겁)"), 2))
    }

    @Test
    fun aTitleWithoutEitherPrintedNameIsNotAnExactMatch() {
        val target = TrackMatcher.Target("또 하루 (feat. 개코)", "개리", 217)
        val row = Song(videoId = "row", title = "Lonely Night (feat.GAEKO)", artist = "GARY, Gaeko", thumbnailUrl = null, durationText = "3:37")
        assertFalse(TrackMatcher.isOriginalRecording(row, target, 2))
    }
}
