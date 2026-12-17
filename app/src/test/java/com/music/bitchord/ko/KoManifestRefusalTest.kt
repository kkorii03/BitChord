package com.music.bitchord.ko

import com.music.bitchord.data.sources.addon.AddonAuthException
import com.music.bitchord.data.sources.addon.AddonClient
import com.music.bitchord.playback.HqHostTracker
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * OPT1226: phone 12-15..17, every search to an addon that refused its
 * credential (402/403/401) or was gone (410) sent the manifest request twice
 * before the search. A refused manifest is now answered for a minute without a
 * request; the search itself is still sent every time.
 */
class KoManifestRefusalTest {

    private lateinit var server: MockWebServer
    private val paths = mutableListOf<String>()

    @Before
    fun setUp() {
        HqHostTracker.resetForTest()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        HqHostTracker.resetForTest()
    }

    private fun answer(code: Int) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(paths) { paths += request.requestUrl?.encodedPath.orEmpty() }
                return MockResponse().setResponseCode(code)
            }
        }
    }

    private fun manifestRequests() = synchronized(paths) { paths.count { it.endsWith("/manifest.json") } }
    private fun searchRequests() = synchronized(paths) { paths.count { it.endsWith("/search") } }

    @Test
    fun `a refused manifest is asked once for a search, and the search is still sent`() = runBlocking {
        for (code in listOf(401, 402, 403, 410)) {
            synchronized(paths) { paths.clear() }
            answer(code)
            val client = AddonClient(server.url("/").toString())

            assertTrue(client.manifest().isFailure) // AddonSource's policy check
            val result = client.search("Flowers", AddonClient.TIER_LOSSLESS)

            assertTrue(result.isFailure)
            assertEquals("HTTP $code: manifest asked once", 1, manifestRequests())
            assertEquals("HTTP $code: the search itself still goes out", 1, searchRequests())

            // A second search a moment later: the search is sent again, the manifest is not.
            assertTrue(client.search("Flowers 2", AddonClient.TIER_LOSSLESS).isFailure)
            assertEquals(1, manifestRequests())
            assertEquals(2, searchRequests())
        }
    }

    @Test
    fun `the refusal keeps its kind for the caller`() = runBlocking {
        answer(402)
        val client = AddonClient(server.url("/").toString())
        assertTrue(client.manifest().isFailure)
        val again = client.manifest().exceptionOrNull()
        assertTrue(again is AddonAuthException)
        assertEquals(402, (again as AddonAuthException).status)
    }

    @Test
    fun `a manual retry or an edited source asks the manifest again`() = runBlocking {
        answer(403)
        val client = AddonClient(server.url("/").toString())
        assertTrue(client.manifest().isFailure)
        client.clearCompletedTrackCalls()
        assertTrue(client.manifest().isFailure)
        assertEquals(2, manifestRequests())
        client.clear()
        assertTrue(client.manifest().isFailure)
        assertEquals(3, manifestRequests())
    }

    @Test
    fun `a server fault is not held`() = runBlocking {
        answer(500)
        val client = AddonClient(server.url("/").toString())
        assertTrue(client.manifest().isFailure)
        assertTrue(client.manifest().isFailure)
        assertEquals(2, manifestRequests())
    }
}
