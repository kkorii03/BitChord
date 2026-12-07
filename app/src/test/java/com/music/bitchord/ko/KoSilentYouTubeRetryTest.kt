package com.music.bitchord.ko

import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.playback.DirectSourceGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException

class KoSilentYouTubeRetryTest {
    @Test
    fun `silent start retries immediately after session replacement or a failed walk`() = runTest {
        for (failure in listOf(CancellationException("InnerTube session changed"), IOException("no stream"))) {
            var calls = 0
            val url = StreamResolver.retryStartWalk(canRetryFailure = { true }) {
                if (++calls == 1) throw failure
                "ready"
            }
            assertEquals("ready", url)
            assertEquals(2, calls)
        }
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun `failed silent start takes only an already completed addon proof`() = runTest {
        val addon = CompletableDeferred<SourceStream?>()
        val failed = CompletableDeferred(Result.failure<String>(IOException("no stream")))
        assertNull(DirectSourceGate.firstAnswer(addon, failed, waitForAddonOnFailure = { false }))
        assertFalse(addon.isCompleted)
        assertEquals(0L, testScheduler.currentTime)
        addon.complete(SourceStream("https://addon.test/proved"))
        assertEquals(DirectSourceGate.FirstAnswer.Addon(SourceStream("https://addon.test/proved")),
            DirectSourceGate.firstAnswer(addon, failed, waitForAddonOnFailure = { false }))
    }

    @Test
    fun `one failure retry shares the budget with session replacement`() = runTest {
        val second = CancellationException("InnerTube session changed")
        var calls = 0
        val result = runCatching {
            StreamResolver.retryStartWalk(canRetryFailure = { true }) {
                if (++calls == 1) throw IOException("no stream")
                throw second
            }
        }
        assertSame(second, result.exceptionOrNull())
        assertEquals(2, calls)
    }

    @Test
    fun `ordinary cancellation never retries a silent start`() = runTest {
        val cancelled = CancellationException("track skipped")
        var calls = 0
        val result = runCatching {
            StreamResolver.retryStartWalk(canRetryFailure = { true }) {
                calls++
                throw cancelled
            }
        }
        assertSame(cancelled, result.exceptionOrNull())
        assertEquals(1, calls)
    }
}
