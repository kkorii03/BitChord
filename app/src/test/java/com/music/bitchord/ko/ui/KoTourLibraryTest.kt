package com.music.bitchord.ko.ui

import com.music.bitchord.ko.koDetailEmptyFlags
import com.music.bitchord.ui.replay.gapBefore
import com.music.bitchord.ui.replay.spacedEnd
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** tour1201 library-1, -3 and -5: what a phone tour of the Library and Replay found. */
class KoTourLibraryTest {

    /** Gradle runs app tests from app/; an IDE may run them from the repo root. */
    private fun source(path: String): String {
        val root = File(".").canonicalFile
        return listOf("", "../").map { File(root, it + path) }.first { it.exists() }.readText()
    }

    private val replayModel = "app/src/main/java/com/music/bitchord/ui/replay/ReplayModel.kt"

    // library-5: "앨범 하나 에 푹 빠졌습니다." — the particle sat a space away from its word.
    @Test
    fun `a Korean end that opens on a particle joins the word before it`() {
        assertEquals("", gapBefore("에 푹 빠졌습니다."))
        assertEquals("", gapBefore("의 음악을 계속 찾아 들었습니다."))
        assertEquals("", gapBefore("이(가) 준비되었습니다."))
        assertEquals("", gapBefore("으로 한 달을 채웠습니다."))
        assertEquals(" ", gapBefore("동안 음악을 들었습니다."))
        assertEquals(" ", gapBefore("on repeat."))
        assertEquals(" ", gapBefore(""))
    }

    // review: the first fix drew only the gap, so every card lost its "…빠졌습니다." end.
    @Test
    fun `a card's last run is the end itself behind its gap`() {
        assertEquals("에 푹 빠졌습니다.", spacedEnd("에 푹 빠졌습니다."))
        assertEquals(" held your attention.", spacedEnd("held your attention."))
    }

    @Test
    fun `every card's last run takes its gap from the end itself`() {
        val model = source(replayModel)
        for (end in listOf("replay_intro_end", "replay_songs_end", "replay_artist_end", "replay_album_end", "replay_genre_end")) {
            val at = model.indexOf("R.string.$end)")
            assertTrue("$end is still read", at >= 0)
            val line = model.substring(model.lastIndexOf('\n', at) + 1, model.indexOf('\n', at))
            assertTrue("$end is not drawn with its gap: $line", line.trimStart().startsWith("spacedEnd("))
        }
    }

    // library-1: the last card read "나의 All time 음악 기록".
    @Test
    fun `the summary card names the period in the app's language`() {
        val summary = source(replayModel)
            .substringAfter("ReplayStoryPage.SUMMARY -> runs(")
            .substringBefore("fun ReplayPeriod.localizedChip")
        assertTrue(summary.contains("localizedLabel(context) to true"))
        assertFalse(summary.contains("label to true,"))
    }

    // library-3: the smart list's description line opened the first row's artist page.
    @Test
    fun `smart lists and Liked Music are smart pages, albums and playlists are not`() {
        assertTrue(koDetailEmptyFlags("smart:top", songsError = false, folderPresent = false, signedIn = true).smartPage)
        assertTrue(koDetailEmptyFlags("smart:liked_unplayed", songsError = false, folderPresent = false, signedIn = false).smartPage)
        assertTrue(koDetailEmptyFlags("VLLM", songsError = false, folderPresent = false, signedIn = true).smartPage)
        assertFalse(koDetailEmptyFlags("VLPLabc", songsError = false, folderPresent = false, signedIn = true).smartPage)
        assertFalse(koDetailEmptyFlags("MPREb_abc", songsError = false, folderPresent = false, signedIn = true).smartPage)
    }

    @Test
    fun `a smart page's header credit opens no artist`() {
        val detail = source("app/src/main/java/com/music/bitchord/ui/screens/DetailScreen.kt")
        assertTrue(detail.contains("onArtistClick = onArtistClick.takeIf { folder == null && !koEmptyFlags.smartPage }"))
    }
}
