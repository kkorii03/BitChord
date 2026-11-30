package com.music.bitchord

import com.music.bitchord.data.model.SearchFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchFilterTest {

    @Test
    fun `library search filter defines correct params and requires auth`() {
        val filter = SearchFilter.LIBRARY
        assertEquals("보관함", filter.label) // [KO] labels are Korean here
        assertEquals("agIYBA==", filter.params)
        assertTrue(filter.requiresAuth)
    }

    @Test
    fun `public catalog search filters do not require auth`() {
        val publicFilters = listOf(
            SearchFilter.ALL,
            SearchFilter.SONGS,
            SearchFilter.VIDEOS,
            SearchFilter.ALBUMS,
            SearchFilter.ARTISTS,
            SearchFilter.PLAYLISTS,
        )
        for (filter in publicFilters) {
            assertFalse("${filter.name} should not require auth", filter.requiresAuth)
        }
    }

    // tour1201 home-search-10: Episodes sat between Videos and Albums.
    @Test
    fun `chips keep the upstream order with episodes after playlists and library last`() {
        assertEquals(
            listOf(
                SearchFilter.ALL,
                SearchFilter.SONGS,
                SearchFilter.VIDEOS,
                SearchFilter.ALBUMS,
                SearchFilter.ARTISTS,
                SearchFilter.PLAYLISTS,
                SearchFilter.EPISODES,
                SearchFilter.LIBRARY,
            ),
            SearchFilter.entries.toList(),
        )
        // The chip row maps ordinals onto the entries without the auth-only one.
        assertTrue(SearchFilter.entries.dropLast(1).none { it.requiresAuth })
    }

    @Test
    fun `all filters have distinct non-empty labels`() {
        val labels = SearchFilter.entries.map { it.label }
        assertEquals(labels.distinct().size, labels.size)
        assertTrue(labels.all { it.isNotBlank() })
    }
}
