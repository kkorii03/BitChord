package com.music.bitchord.ko.ui

import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.firstArtworkOrStill
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** tour1201 home-search-1 and -11: what a phone tour of Home and Search found. */
class KoTourHomeSearchTest {

    /** An EP's first row is its music video: no picture, only a video id. */
    private val mvRow = Song(videoId = "dQw4w9WgXcQ", title = "MV", artist = "IVE", thumbnailUrl = null)

    @Test
    fun `a card that showed a cover keeps it over the first row's video still`() {
        // The old code took rows.firstArtworkOrStill() here, so the header
        // showed the MV frame instead of the album cover the card had.
        assertNull(koOpenedPageArtwork(card = "https://lh3.googleusercontent.com/cover", header = null, rows = listOf(mvRow)))
        assertNull(koOpenedPageArtwork(card = "https://lh3.googleusercontent.com/cover", header = "https://header", rows = listOf(mvRow)))
    }

    @Test
    fun `a page opened without a cover takes the header's, then a row's`() {
        assertEquals("https://header", koOpenedPageArtwork(card = null, header = "https://header", rows = listOf(mvRow)))
        // A blank card is no cover either.
        assertEquals("https://header", koOpenedPageArtwork(card = "  ", header = "https://header", rows = listOf(mvRow)))
        val still = listOf(mvRow).firstArtworkOrStill()
        assertNotNull(still)
        assertEquals(still, koOpenedPageArtwork(card = null, header = null, rows = listOf(mvRow)))
        assertEquals(still, koOpenedPageArtwork(card = null, header = "", rows = listOf(mvRow)))
        assertNull(koOpenedPageArtwork(card = null, header = null, rows = emptyList()))
    }

    @Test
    fun `clearing the field resets the filter and typing keeps it`() {
        assertEquals(SearchFilter.ALL, koFilterAfterQueryChange("", SearchFilter.PLAYLISTS))
        assertEquals(SearchFilter.ALL, koFilterAfterQueryChange("   ", SearchFilter.ALBUMS))
        assertEquals(SearchFilter.PLAYLISTS, koFilterAfterQueryChange("아이브", SearchFilter.PLAYLISTS))
    }

    /** Gradle runs app tests from app/; an IDE may run them from the repo root. */
    private fun source(path: String): String {
        val root = File(".").canonicalFile
        return listOf("", "../").map { File(root, it + path) }.first { it.exists() }.readText()
    }

    // home-search-2 and -15: the cards drew "Kis-My-Ft2 • 조회수 809만회" and "EP • 2026년".
    @Test
    fun `cards name the artist without a view count and use the app's separator`() {
        val home = source("sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/ui/screens/HomeScreen.kt")
        val card = home.substringAfter("fun VideoShelfCard(").substringBefore("val VIDEO_ASPECT")
        assertTrue(card.contains("appleSubtitleCredit(item.subtitle)"))
        assertFalse(card.contains("localizeCardSubtitle("))
        val localize = home.substringAfter("fun localizeCardSubtitle(").substringBefore("[leadingCard]")
        assertTrue(localize.contains("joinToString(\" · \")"))
    }

    // home-search-3 and -4: "Gan2M, 조회수 26만회" under a playlist, "구독자 545만명" on an artist.
    @Test
    fun `release and artist pages show no YouTube tallies`() {
        val detail = source("app/src/main/java/com/music/bitchord/ui/screens/DetailScreen.kt")
        val header = detail.substringAfter("fun DetailPage.headerLines(").substringBefore("val localKind")
        assertTrue(header.contains("!isSubtitleTally(it)"))
        val stats = detail.substringAfter("val hasStats = ").substringBefore("val aboutSignature")
        assertFalse(stats.contains("subscriberCountText"))
    }
}
