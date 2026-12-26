package com.music.bitchord.playback

import com.music.bitchord.data.Http
import com.music.bitchord.data.net.ProxyConfig
import com.music.bitchord.data.net.ProxyHealthMonitor
import com.music.bitchord.data.net.ProxyMode
import com.music.bitchord.data.net.ProxyPlayback
import com.music.bitchord.data.net.YouTubeProxy
import com.music.bitchord.ko.koSmartBufferCalls
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files

/**
 * [KO] One open of a track is one stream: the smart buffer must never splice the
 * bytes of another rendition or recording into it, must ask for a proxied URL
 * from the address that minted it, and must not hammer a host that said slow down.
 */
class KoSmartBufferStreamTest {

    private val uri = "bitchord://watch?v=one"
    private val playing = ByteArray(SIZE) { 1 }
    private val other = ByteArray(SIZE) { 2 }

    @After
    fun tearDown() {
        YouTubeProxy.update(ProxyConfig(mode = ProxyMode.HTTP, host = "cleanup.invalid", port = 1))
        YouTubeProxy.update(ProxyConfig())
        ProxyHealthMonitor.clear()
    }

    @Test
    fun `a copy of another stream is never handed over to`() {
        val copy = Copy(other, streamUrl = "https://b/audio")
        val engine = engine({ Network(playing, "https://a/audio") }, copy)

        engine.open(HandoverRequest(uri, 0L, -1L, Unit))

        assertArrayEquals(playing, engine.readToEnd())
        assertEquals(0, copy.reads)
        engine.close()
    }

    @Test
    fun `a copy of the same stream still takes over`() {
        val copy = Copy(playing, streamUrl = "https://a/audio")
        val engine = engine({ Network(playing, "https://a/audio") }, copy)

        engine.open(HandoverRequest(uri, 0L, -1L, Unit))

        assertArrayEquals(playing, engine.readToEnd())
        assertTrue(copy.reads > 0)
        assertTrue(engine.readingFromBuffer)
        engine.close()
    }

    @Test
    fun `a stream that changed under the copy ends the read instead of splicing`() {
        // Playing from the copy, the read runs off its end, and by then the URI
        // resolves to another stream.
        val copy = Copy(playing, streamUrl = "https://a/audio", available = 10_000)
        val engine = HandoverEngine<Unit>(
            createUpstream = { Network(other, "https://b/audio") },
            acquirePlayback = { copy },
        )
        engine.open(HandoverRequest(uri, 0L, -1L, Unit))

        val heard = ByteArrayOutputStream()
        val failure = runCatching { engine.readInto(heard) }.exceptionOrNull()

        assertTrue("expected the read to fail, got $failure", failure is IOException)
        assertArrayEquals(playing.copyOf(10_000), heard.toByteArray())
        engine.close()
    }

    @Test
    fun `a rate limited copy stops at the first answer`() = runBlocking {
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(429)
            }
            start()
        }
        val directory = Files.createTempDirectory("smart-buffer-429").toFile()
        try {
            SmartTrackBuffer.prepare(directory)
            val url = server.url("/limited").toString() + "?clen=120000"
            SmartTrackBuffer.recordResolvedStream(uri, url, emptyMap())

            val file = SmartTrackBuffer.download(
                mediaId = "one",
                playbackUri = uri,
                stream = SmartTrackBuffer.Stream(url),
                fetcher = SmartBufferFetcher(OkHttpClient(), chunkBytes = 16_384L),
                retryDelayMs = 1L,
            )

            assertNull(file)
            assertEquals(1, server.requestCount)
        } finally {
            SmartTrackBuffer.release()
            server.shutdown()
            directory.deleteRecursively()
        }
    }

    @Test
    fun `a proxied stream is copied through the proxy`() {
        val proxied = "https://rr1.googlevideo.com/videoplayback?x=copy"
        YouTubeProxy.update(ProxyConfig(mode = ProxyMode.HTTP, host = "primary.example", port = 8080))
        ProxyPlayback.markResolved("one", proxied)

        assertSame(Http.proxyMediaClient, clientFor(proxied))
        assertFalse(clientFor("https://rr1.googlevideo.com/videoplayback?x=direct") === Http.proxyMediaClient)
    }

    /** The client the call was made on; OkHttp's own call class has it, its interface does not. */
    private fun clientFor(url: String): Any? {
        val call = koSmartBufferCalls.newCall(Request.Builder().url(url).build())
        return call.javaClass.getMethod("getClient").invoke(call)
    }

    /** Nothing to acquire at the open, then [copy] at the first checkpoint. */
    private fun engine(upstream: () -> HandoverChannel<Unit>, copy: Copy): HandoverEngine<Unit> {
        var asked = 0
        return HandoverEngine(
            createUpstream = { upstream() },
            acquirePlayback = { if (asked++ == 0) null else copy },
            checkBytesFor = { 4_096L },
        )
    }

    private fun HandoverEngine<Unit>.readToEnd() = ByteArrayOutputStream().also { readInto(it) }.toByteArray()

    private fun HandoverEngine<Unit>.readInto(out: ByteArrayOutputStream) {
        val buffer = ByteArray(2_048)
        while (true) {
            val n = read(buffer, 0, buffer.size)
            if (n < 0) return
            out.write(buffer, 0, n)
        }
    }

    private class Network(private val bytes: ByteArray, override val streamUrl: String) : HandoverChannel<Unit> {
        private var at = 0

        override fun open(payload: Unit, position: Long, length: Long): Long {
            at = position.toInt()
            return (bytes.size - at).toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (at >= bytes.size) return -1
            val n = minOf(length, bytes.size - at)
            bytes.copyInto(buffer, offset, at, at + n)
            at += n
            return n
        }

        override fun close() = Unit
    }

    private class Copy(
        private val bytes: ByteArray,
        override val streamUrl: String,
        private val available: Int = bytes.size,
    ) : BufferedPlayback {
        var reads = 0
            private set

        override val totalBytes: Long get() = bytes.size.toLong()
        override val availablePrefix: Long get() = available.toLong()
        override val complete: Boolean get() = available == bytes.size

        override fun availableFrom(position: Long): Long = (available - position).coerceAtLeast(0L)

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= bytes.size) return -1
            if (position >= available) return 0
            reads++
            val at = position.toInt()
            val n = minOf(length, available - at)
            bytes.copyInto(buffer, offset, at, at + n)
            return n
        }

        override fun requestRange(position: Long, length: Long) = Unit

        override fun close() = Unit
    }

    private companion object {
        const val SIZE = 60_000
    }
}
