package com.music.bitchord.data.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LyricsSourceUpgradeTest {
    // Read the way AppSettings.readLyricsSourceOrder reads a saved order: names this build no
    // longer has (PaxSenix, Musixmatch — removed in 1.10.1) fall out instead of throwing.
    private fun named(vararg names: String) = names.mapNotNull { name -> LyricsSource.entries.firstOrNull { it.name == name } }

    private val removed = listOf("PAXSENIX", "PAXSENIX_SPOTIFY", "PAXSENIX_MUSIXMATCH", "MUSIXMATCH")

    private val oldDefault = named(
        "AMLL_TTML", "LRC_RED", "BINI_LYRICS", "BETTER_LYRICS", "BETTER_LYRICS_PORTATO", "PAXSENIX",
        "PAXSENIX_SPOTIFY", "PAXSENIX_MUSIXMATCH", "LYRICS_PLUS", "VIBE", "BUGS", "UNISON",
        "YOUTUBE_TRANSCRIPT", "YOUTUBE_MUSIC", "KUGOU", "LRCLIB", "MUSIXMATCH", "GENIUS",
    )

    @Test
    fun `word-timed KuGou comes before the line-timed services and fallbacks by default`() {
        val order = LyricsSource.offered
        val kugou = order.indexOf(LyricsSource.KUGOU)
        val lineTimed = listOf(
            LyricsSource.VIBE, LyricsSource.BUGS, LyricsSource.YOUTUBE_TRANSCRIPT, LyricsSource.YOUTUBE_MUSIC,
            LyricsSource.LRCLIB, LyricsSource.GENIUS,
        )
        assertTrue(lineTimed.all { order.indexOf(it) > kugou }, "order $order")
    }

    @Test
    fun `an old default nobody changed becomes today's`() {
        assertEquals(LyricsSource.offered, LyricsSource.upgraded(oldDefault))
    }

    @Test
    fun `an old default saved by a build that already had some new sources also becomes today's`() {
        val savedWithSome = oldDefault.take(9) + listOf(LyricsSource.SYNCLRC, LyricsSource.QQ_MUSIC) + oldDefault.drop(9)
        assertEquals(LyricsSource.offered, LyricsSource.upgraded(savedWithSome))
    }

    @Test
    fun `an order the listener made is kept, with new sources slotted in`() {
        val mine = listOf(LyricsSource.LRCLIB) + oldDefault.filterNot { it == LyricsSource.LRCLIB }
        val upgraded = LyricsSource.upgraded(mine)
        assertEquals(LyricsSource.LRCLIB, upgraded.first())
        assertTrue(LyricsSource.QQ_MUSIC in upgraded && LyricsSource.SYNCLRC in upgraded)
        assertTrue(upgraded.indexOf(LyricsSource.KUGOU) > upgraded.indexOf(LyricsSource.YOUTUBE_MUSIC))
    }

    @Test
    fun `the removed PaxSenix and Musixmatch names are no longer sources`() {
        removed.forEach { name -> assertTrue(LyricsSource.entries.none { it.name == name }, name) }
        assertTrue(named(*removed.toTypedArray()).isEmpty())
    }

    @Test
    fun `a saved order naming removed sources keeps the listener's order of the rest`() {
        // Genius first, LRCLIB second, the removed ones scattered between: what an older build saved.
        val saved = named("GENIUS", "PAXSENIX", "LRCLIB", "MUSIXMATCH", "PAXSENIX_SPOTIFY", "KUGOU", "PAXSENIX_MUSIXMATCH")
        assertEquals(listOf(LyricsSource.GENIUS, LyricsSource.LRCLIB, LyricsSource.KUGOU), saved)
        val upgraded = LyricsSource.upgraded(saved)
        assertEquals(LyricsSource.offered.toSet(), upgraded.toSet())
        assertEquals(LyricsSource.offered.size, upgraded.size)
        assertTrue(upgraded.indexOf(LyricsSource.GENIUS) < upgraded.indexOf(LyricsSource.LRCLIB))
        assertTrue(upgraded.indexOf(LyricsSource.LRCLIB) < upgraded.indexOf(LyricsSource.KUGOU))
    }

    @Test
    fun `a saved order of only removed sources becomes today's default`() {
        assertEquals(LyricsSource.offered, LyricsSource.upgraded(named(*removed.toTypedArray())))
    }
}
