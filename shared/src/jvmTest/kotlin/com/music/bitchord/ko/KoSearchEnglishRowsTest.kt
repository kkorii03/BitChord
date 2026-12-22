package com.music.bitchord.ko

import com.music.bitchord.data.YtMusicRepository.SearchPage
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking

/** 12-23: "youngblood" searched in Korean listed everyone's Youngblood but 5 Seconds of Summer's. */
class KoSearchEnglishRowsTest {

    private fun track(id: String, title: String, artist: String) =
        SearchResult.Track(Song(videoId = id, title = title, artist = artist, thumbnailUrl = null))

    private val hit = track("CXNv4_wQjKQ", "Youngblood", "5 Seconds of Summer")
    private val korean = listOf(
        track("a", "Youngblood", "Another Singer"),
        track("b", "Young Blood", "The Naked and Famous"),
    )

    private fun ask(
        query: String,
        filter: SearchFilter = SearchFilter.SONGS,
        page: Result<SearchPage> = Result.success(SearchPage(korean, "next")),
        english: suspend () -> List<SearchResult>,
    ) = runBlocking { KoSearch.searchPage(query, filter, "ko", { page }, english) }

    @Test
    fun `the song the Korean page left out comes first and the page keeps its continuation`() {
        val page = ask("youngblood") { listOf(hit) + korean }.getOrThrow()
        assertEquals(listOf(hit) + korean, page.rows)
        assertEquals("next", page.continuation)
        assertEquals(listOf(hit) + korean, ask("Youngblood -5 Seconds of Summer") { listOf(hit) }.getOrThrow().rows)
    }

    @Test
    fun `nothing is doubled and a row that does not say the query stays out`() {
        val same = track("other-id", "YOUNGBLOOD", "Another Singer")
        val unrelated = track("z", "Easier", "5 Seconds of Summer")
        assertEquals(korean, ask("youngblood") { listOf(korean[0], same, unrelated) }.getOrThrow().rows)
    }

    @Test
    fun `the mixed page keeps its top card and gets one row under it`() {
        val top = SearchResult.TopTrack(korean[0].song)
        val second = track("c", "Youngblood (Live)", "5 Seconds of Summer")
        val page = Result.success(SearchPage(listOf(top) + korean.drop(1), null))
        val rows = ask("youngblood", SearchFilter.ALL, page) { listOf(hit, second) }.getOrThrow().rows
        assertEquals(listOf(top, hit) + korean.drop(1), rows)
    }

    @Test
    fun `a Hangul query an English app and the other tabs ask once`() {
        assertFalse(KoSearch.asksEnglishToo("밤편지", SearchFilter.SONGS, "ko"))
        assertFalse(KoSearch.asksEnglishToo("아이유 blueming", SearchFilter.SONGS, "ko"))
        assertFalse(KoSearch.asksEnglishToo("youngblood", SearchFilter.SONGS, "en"))
        assertFalse(KoSearch.asksEnglishToo("youngblood", SearchFilter.ALBUMS, "ko"))
        assertFalse(KoSearch.asksEnglishToo("1004", SearchFilter.SONGS, "ko"))
        assertTrue(KoSearch.asksEnglishToo("beyoncé halo", SearchFilter.ALL, "ko"))
    }

    @Test
    fun `an English ask that fails or hangs leaves the ordinary page alone`() {
        assertEquals(korean, ask("youngblood") { error("offline") }.getOrThrow().rows)
        val started = System.nanoTime()
        assertEquals(korean, ask("youngblood") { awaitCancellation() }.getOrThrow().rows)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 10_000)
        assertTrue(ask("youngblood", page = Result.failure(IllegalStateException("x"))) { listOf(hit) }.isFailure)
    }

    @Test
    fun `the search screen asks through it`() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
        val model = File(root, "app/src/main/java/com/music/bitchord/ui/MainViewModel.kt").readText()
        assertTrue("KoSearch.searchPage(" in model)
        assertFalse("YtMusicRepository.searchPage(" in model)
    }
}
