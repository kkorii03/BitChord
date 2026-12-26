package com.music.bitchord.ui.screens

import com.music.bitchord.data.model.ShelfItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The library search field takes what the app's other filter boxes take in Korean. */
class KoLibrarySearchTest {
    private fun item(title: String, subtitle: String = "", browseId: String? = "VL$title") =
        ShelfItem(title = title, subtitle = subtitle, thumbnailUrl = null, videoId = null, browseId = browseId)

    @Test fun initialConsonantsFindATitle() {
        assertTrue(item("좋은 노래 모음").matchesLibraryQuery("ㅈㅇ"))
        assertFalse(item("드라이브").matchesLibraryQuery("ㅈㅇ"))
    }

    @Test fun initialConsonantsFindAMaker() {
        assertTrue(item("Palette", "앨범 • 아이유").matchesLibraryQuery("ㅇㅇㅇ"))
    }

    @Test fun aTitleTypedWithoutItsSpaces() {
        assertTrue(item("좋은 노래 모음").matchesLibraryQuery("좋은노래"))
    }

    @Test fun everyWordStillHasToMatch() {
        assertTrue(item("좋은 노래", "아이유").matchesLibraryQuery("ㅈㅇ 아이유"))
        assertFalse(item("좋은 노래", "아이유").matchesLibraryQuery("ㅈㅇ 태연"))
    }

    @Test fun aPlaylistListedTwiceKeepsItsKeysApart() {
        val keys = shelfCardKeys(listOf(item("a", browseId = "VL1"), item("a", browseId = "VL1"), item("search", browseId = null)))
        assertEquals(keys.size, keys.toSet().size)
        assertFalse("search" in keys)
    }
}
