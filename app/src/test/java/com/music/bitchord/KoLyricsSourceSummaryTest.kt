package com.music.bitchord

import com.music.bitchord.data.lyrics.LyricsSource
import com.music.bitchord.ko.koLyricsSourcesInOrder
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 12-01 phone tour: the Lyrics page summary listed the sources in declaration
 * order while the sources dialog (and the lookup) used the listener's order.
 */
class KoLyricsSourceSummaryTest {

    @Test
    fun `the summary follows the chosen priority, not declaration order`() {
        val entries = LyricsSource.entries
        val reordered = entries.reversed()
        val enabled = setOf(entries[0], entries[1], entries.last())

        assertEquals(
            listOf(entries.last(), entries[1], entries[0]),
            koLyricsSourcesInOrder(reordered, enabled),
        )
    }

    @Test
    fun `disabled sources are left out and unordered ones go last`() {
        val entries = LyricsSource.entries
        val order = listOf(entries[2], entries[0])
        val enabled = setOf(entries[0], entries[1], entries[2])

        assertEquals(
            listOf(entries[2], entries[0], entries[1]),
            koLyricsSourcesInOrder(order, enabled),
        )
        assertEquals(emptyList<LyricsSource>(), koLyricsSourcesInOrder(order, emptySet()))
    }
}
