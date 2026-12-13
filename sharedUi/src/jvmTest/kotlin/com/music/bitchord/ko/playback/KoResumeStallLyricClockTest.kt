package com.music.bitchord.ko.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * [KoResumeCeiling.stall] (pause1212, phone log 12-12 15:37:37 and 16:10:59, S24 + JBL Tour Pro 3):
 * after a long pause the sink was started, its reading jumped one buffer ahead and stood still with
 * the audio still queued, and the song stayed silent until the listener paused and played again.
 * Named for the lyric clock (the same class drives the position the lyrics read), so the clock
 * step of ko-wip-check runs it.
 */
class KoResumeStallLyricClockTest {
    @get:Rule
    val koTimeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    /** A sink polled every 10 ms, the way the audio renderer polls it, acting on the answers. */
    private class Sink {
        val lines = mutableListOf<String>()
        val clock = KoResumeCeiling { lines += it }
        var nowNanos = 7_000_000_000_000L
        var queued = true
        val kicks = mutableListOf<Pair<Int, Long>>() // answer, ms since the resume
        var resumedAt = 0L

        fun poll(rawMs: Double) {
            nowNanos += POLL_NANOS
            val raw = (rawMs * 1000).toLong()
            clock.position(raw, nowNanos, 1f)
            val answer = clock.stall(raw, nowNanos) { queued }
            if (answer != KoResumeCeiling.KICK_NONE) kicks += answer to (nowNanos - resumedAt) / 1_000_000L
        }

        /** 92 s played, then a pause of [pauseMs]. Returns where the reading stood. */
        fun playThenPause(pauseMs: Long): Double {
            clock.play(nowNanos)
            var raw = 0.0
            repeat(9_200) { raw += 10; poll(raw) }
            clock.pause(nowNanos)
            nowNanos += pauseMs * 1_000_000L
            return raw
        }

        fun resume() {
            clock.play(nowNanos)
            resumedAt = nowNanos
        }
    }

    @Test
    fun `a sink that jumps a buffer ahead and stands still is paused and started again once`() {
        val sink = Sink()
        val stoppedAt = sink.playThenPause(175_000)
        sink.resume()
        // 15:37:37.965: one buffer ahead at once, then nothing moves (sinceBuffer=7550ms).
        repeat(1_500) { sink.poll(stoppedAt + 3_876) }

        assertEquals(sink.kicks.toString(), listOf(KoResumeCeiling.KICK_PAUSE, KoResumeCeiling.KICK_PLAY), sink.kicks.map { it.first })
        val (pauseAt, playAt) = sink.kicks[0].second to sink.kicks[1].second
        assertTrue("paused at ${pauseAt}ms", pauseAt in 2_500L..2_700L)
        assertTrue("played ${playAt - pauseAt}ms later", playAt - pauseAt in 500L..520L)
        assertTrue(sink.lines.toString(), sink.lines.any { it.contains("stood still") && it.contains("after a 175s pause") })
        assertTrue(sink.lines.toString(), sink.lines.any { it.contains("started the stalled sink again") })
    }

    @Test
    fun `a resume that plays after the same jump is left alone`() {
        // 15:22:38: the same -3.8 s step, then the reading moved with the clock.
        val sink = Sink()
        val stoppedAt = sink.playThenPause(56_000)
        sink.resume()
        var raw = stoppedAt + 3_756
        repeat(1_500) { raw += 10; sink.poll(raw) }
        assertTrue(sink.kicks.toString(), sink.kicks.isEmpty())
    }

    @Test
    fun `a reading that moves in coarse steps is not a stall`() {
        val sink = Sink()
        val stoppedAt = sink.playThenPause(60_000)
        sink.resume()
        var raw = stoppedAt
        for (i in 1..1_500) {
            if (i % 50 == 0) raw += 500 // half a second at a time
            sink.poll(raw)
        }
        assertTrue(sink.kicks.toString(), sink.kicks.isEmpty())
    }

    @Test
    fun `a sink that says it played everything but stands still is still started again`() {
        // 12-13 16:53:21 (vc244): `released a 4000ms hold (sink drained)` 0.76 s after the resume,
        // so hasPendingData() was false, yet the song stayed silent until the listener's pause and
        // play; 16:37:19 `sinceBuffer=5890ms`. The old gate on queued audio never fired.
        val sink = Sink()
        val stoppedAt = sink.playThenPause(877_000)
        sink.queued = false
        sink.resume()
        repeat(1_500) { sink.poll(stoppedAt + 4_000) }
        assertEquals(sink.kicks.toString(), listOf(KoResumeCeiling.KICK_PAUSE, KoResumeCeiling.KICK_PLAY), sink.kicks.map { it.first })
        assertTrue("paused at ${sink.kicks[0].second}ms", sink.kicks[0].second in 2_500L..2_700L)
        assertTrue(sink.lines.toString(), sink.lines.any { it.contains("stood still") && it.contains("queued=false") })
    }

    @Test
    fun `Media3's own rebuffer stops the sink and is not a stall`() {
        val sink = Sink()
        val stoppedAt = sink.playThenPause(60_000)
        sink.queued = false
        sink.resume()
        repeat(100) { sink.poll(stoppedAt) }
        sink.clock.pause(sink.nowNanos) // STATE_BUFFERING: the renderers are stopped, so is the sink
        repeat(1_500) { sink.poll(stoppedAt) }
        assertTrue(sink.kicks.toString(), sink.kicks.isEmpty())
    }

    @Test
    fun `the player's own pause in the gap is not undone by the restart`() {
        val sink = Sink()
        val stoppedAt = sink.playThenPause(94_000)
        sink.resume()
        repeat(260) { sink.poll(stoppedAt + 3_888) } // the pause half of the kick lands at 2.5 s
        assertEquals(listOf(KoResumeCeiling.KICK_PAUSE), sink.kicks.map { it.first })
        sink.clock.pause(sink.nowNanos) // the listener pauses before the restart
        repeat(200) { sink.poll(stoppedAt + 3_888) }
        assertEquals(sink.kicks.toString(), 1, sink.kicks.size)
    }

    @Test
    fun `the first start of a track is not watched`() {
        val sink = Sink()
        sink.clock.play(sink.nowNanos)
        repeat(1_500) { sink.poll(0.0) }
        assertTrue(sink.kicks.toString(), sink.kicks.isEmpty())
    }

    @Test
    fun `a stall that starts after the watch window is left to the output-health check`() {
        val sink = Sink()
        val stoppedAt = sink.playThenPause(60_000)
        sink.resume()
        var raw = stoppedAt
        repeat(1_600) { raw += 10; sink.poll(raw) } // 16 s of good play
        repeat(1_000) { sink.poll(raw) }
        assertTrue(sink.kicks.toString(), sink.kicks.isEmpty())
    }

    private companion object {
        const val POLL_NANOS = 10_000_000L
    }
}
