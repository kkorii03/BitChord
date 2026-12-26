package com.music.bitchord.ko

import com.music.bitchord.playback.CrossfadeController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The two edges v1.12's planner moved: where a sleep fade may start, and how a loudness match takes hold. */
class KoBlendEdgesTest {

    @Test
    fun `a sleep fade starts inside the lead every plan keeps`() {
        // A plan is never less than PLAN_LEAD_SEC ahead of the playhead, and with the
        // screen off the next look is a second later: a window shorter than both
        // together never opened, and the song played on under the sleep timer.
        assertTrue(CrossfadeController.SLEEP_FADE_WINDOW_MS >= CrossfadeController.PLAN_LEAD_SEC * 1000 + 1_000)
    }

    @Test
    fun `the outgoing song is not dropped on the first tick`() {
        assertEquals(1f, koMatchGain(0.5, 0f, easeIn = true), 1e-4f)
        assertEquals(0.5f, koMatchGain(0.5, 0.5f, easeIn = true), 1e-4f)
        assertEquals(1f, koMatchGain(0.5, 1f, easeIn = true), 1e-4f)
        // the incoming one is silent there, so it starts matched
        assertEquals(0.5f, koMatchGain(0.5, 0f), 1e-4f)
        assertEquals(1f, koMatchGain(0.5, 1f), 1e-4f)
    }
}
