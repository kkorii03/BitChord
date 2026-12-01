package com.music.bitchord.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phone 12-01 (vc236, 11:34): the 4×1 widget showed pause while the song was
 * paused and play while it played, so each tap did the opposite of what it
 * showed. The service saved the right state at every tap (log: `cmd: pause from
 * ui` / `resume from ui`); the widget drew an older one.
 */
class KoWidgetLagTest {

    private fun snapshot(playing: Boolean, art: String? = COVER) = MediaWidgetSnapshot(
        mediaId = "HZvycNhd4Yo",
        title = "Lost One's Weeping",
        artist = "",
        artworkUrl = art,
        isPlaying = playing,
        hasPrevious = true,
        hasNext = true,
    )

    @Test
    fun `a push after a slow cover draw shows the state saved during the draw`() {
        // Read before the draw: playing. Saved while the cover was loading: paused.
        val before = snapshot(playing = true)
        val savedDuringDraw = snapshot(playing = false)

        val pushed = MediaWidgetSnapshot.latestFor(before.artworkUrl, savedDuringDraw)

        assertEquals(false, pushed?.isPlaying)
    }

    @Test
    fun `a cover drawn for the last track is not pushed over the next one`() {
        val nextTrack = snapshot(playing = true, art = "https://i.ytimg.com/vi/tVXg_BLHCgc/hq.jpg")

        assertNull(MediaWidgetSnapshot.latestFor(COVER, nextTrack))
    }

    @Test
    fun `a track with no cover still gets its push`() {
        val noCover = snapshot(playing = false, art = null)

        assertEquals(noCover, MediaWidgetSnapshot.latestFor(null, noCover))
    }

    @Test
    fun `only the last refresh in a burst of taps gets the settle redraw`() {
        val settle = WidgetSettle()
        val play = settle.ticket()
        val pause = settle.ticket()
        val playAgain = settle.ticket()

        assertFalse(settle.isLatest(play))
        assertFalse(settle.isLatest(pause))
        assertTrue(settle.isLatest(playAgain))
    }

    /**
     * vc237 log 12-01 13:23: the 4×1 widget still showed the opposite glyph.
     * publishWidgetState runs from onIsPlayingChanged, inside the delegate's
     * callback flush; the session facade (a SimpleBasePlayer) refreshes its
     * copied state only in onEvents, after that, so reading playWhenReady
     * through it saved the state from before the tap. SimpleBasePlayer needs a
     * Looper, so the wiring is pinned on the source like KoFacadeJumpWiringTest.
     */
    @Test
    fun `the widget reads play state from the live deck, not the facade copy`() {
        val root = java.io.File(".").canonicalFile
        val service = listOf("app/", "")
            .map { java.io.File(root, "${it}src/main/java/com/music/bitchord/playback/PlaybackService.kt") }
            .first { it.exists() }
            .readText()
        val publish = service.substringAfter("private fun publishWidgetState(").substringBefore("MediaWidgetSnapshot.save(")
        val reported = publish.lines().first { it.contains("val reported: Player =") }
        assertTrue(
            "the live deck comes before the session facade: $reported",
            reported.contains("sessionFacade?.current ?: mediaSession?.player"),
        )
        assertTrue(publish.contains("isPlaying = playing ?: reported.playWhenReady"))
    }

    private companion object {
        const val COVER = "https://i.ytimg.com/vi/HZvycNhd4Yo/hq.jpg"
    }
}
