package com.music.bitchord.ko

import android.net.FakeUri
import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.music.bitchord.data.sources.StreamLengthProbe
import com.music.bitchord.data.sources.StreamRequest
import com.music.bitchord.download.Downloader
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KoMuzoGoneTest {
    private val id = "cnJZTXF4SmQ"
    private val old = "https://cdn.test/old.flac"
    private val fresh = "https://cdn.test/fresh.flac"
    private var now = 2 * KoMuzoClient.DAY_MS
    private var calls = 0
    private var snapshot = KoMuzoClient.Snapshot(entries = mapOf(id to KoMuzoClient.Entry(old, at = now)))
    private val store = object : KoMuzoClient.Store {
        override fun load() = snapshot
        override fun save(snapshot: KoMuzoClient.Snapshot) { this@KoMuzoGoneTest.snapshot = snapshot }
    }

    private fun client(fetch: (Int) -> KoMuzoClient.Answer) = KoMuzoClient(
        "test-key", KoMuzoClient.Fetch { url, _ ->
            assertEquals("https://data.kouzu.in/api/v1/stream/lossless?id=$id", url)
            fetch(++calls)
        }, store, now = { now }, pause = {},
    ).also { it.vouch(id) }

    private suspend fun KoMuzoClient.lossless() = entry(id, StreamRequest.Lossless, KoMuzoClient.Purpose.PLAYING)

    @Test
    fun `duplicate 410 drops old URL and spends one fresh lookup across restart per UTC day`() = runBlocking {
        val fetch = { _: Int -> KoMuzoClient.Answer(200, """{"url":"$fresh"}""", 90) }
        val first = client(fetch)
        assertEquals(old, first.lossless()?.url)
        assertEquals(1, List(2) { async { first.gone(id, old) } }.awaitAll().count { it })
        assertNull(snapshot.entries[id])
        assertTrue(first.isGone(id, old))
        assertEquals(fresh, first.lossless()?.url)
        first.gone(id, old)
        assertEquals(fresh, first.lossless()?.url)
        first.gone(id, fresh)
        val restarted = client(fetch)
        assertNull(restarted.lossless())
        assertEquals(1, calls)
        now += KoMuzoClient.DAY_MS
        assertNull(restarted.lossless()) // Muzo returned the same known-dead URL.
        assertEquals(2, calls)
    }

    @Test
    fun `a fresh 5xx does not spend a second credit`() = runBlocking {
        val c = client { KoMuzoClient.Answer(503, null, null) }
        c.gone(id, old)
        assertTrue(runCatching { c.lossless() }.isFailure)
        assertEquals(1, calls)
    }

    @Test
    fun `an unsaved reservation cannot spend a recovery credit`() = runBlocking {
        val broken = object : KoMuzoClient.Store {
            override fun load() = snapshot
            override fun save(snapshot: KoMuzoClient.Snapshot) { throw java.io.IOException("disk unavailable") }
        }
        val c = KoMuzoClient("test-key", KoMuzoClient.Fetch { _, _ -> error("unexpected lookup") }, broken, now = { now })
        assertEquals(old, c.lossless()?.url)
        assertTrue(c.gone(id, old))
        assertTrue(runCatching { c.lossless() }.exceptionOrNull() is java.io.IOException)
        assertEquals(0, c.lookups)
    }

    @Test
    fun `a serving 410 blocks the next serving open before it reaches the upstream`() = runBlocking {
        val c = client { error("unexpected lookup") }
        val previous = KoMuzo.client
        KoMuzo.client = c
        try {
            val stream = requireNotNull(c.streamOf(id, requireNotNull(c.lossless()).url, "muzo", StreamRequest.Lossless))
            val spec = DataSpec.Builder().setUri(FakeUri(stream.url)).setHttpRequestHeaders(stream.headers).build()
            var opens = 0
            val serving = KoChunkedHostCost(object : DataSource {
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun getUri(): Uri? = null
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
                override fun close() = Unit
                override fun open(dataSpec: DataSpec): Long {
                    opens++
                    throw HttpDataSource.InvalidResponseCodeException(410, "Gone", null, emptyMap(), dataSpec, ByteArray(0))
                }
            })
            repeat(2) {
                val refusal = runCatching { serving.openWithRateLimitRetry(spec) }.exceptionOrNull()
                assertEquals(410, (refusal as HttpDataSource.InvalidResponseCodeException).responseCode)
            }
            assertEquals(1, opens)
            assertNull(snapshot.entries[id])
        } finally {
            KoMuzo.client = previous
        }
    }

    @Test
    fun `a 410 from the length probe blocks download probe and direct fetch`() = runBlocking {
        val c = client { error("unexpected lookup") }
        val previous = KoMuzo.client
        KoMuzo.client = c
        try {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(410))
                server.enqueue(MockResponse().setBody("unexpected second request"))
                server.enqueue(MockResponse().setBody("unexpected third request"))
                val stream = requireNotNull(c.streamOf(id, server.url("/old.flac").toString(), "muzo", StreamRequest.Lossless))
                assertNull(StreamLengthProbe.bytesOf(stream))
                assertNull(Downloader.probe(stream.url, stream.headers, "flac"))
                val failed = runCatching {
                    Downloader.fetchDirect(stream.url, stream.headers, java.io.ByteArrayOutputStream()) { _, _ -> }
                }
                assertTrue(failed.isFailure)
                assertEquals(1, server.requestCount)
            }
        } finally {
            KoMuzo.client = previous
        }
    }
}
