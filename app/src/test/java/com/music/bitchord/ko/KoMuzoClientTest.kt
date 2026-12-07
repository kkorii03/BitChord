package com.music.bitchord.ko

import com.music.bitchord.data.sources.StreamRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant

/**
 * [KO] muzo (11-30): the credit book of the Muzo lookup. 100 lookups a day, one
 * credit each, so every answer has to be kept and every refusal honoured; the
 * key may only ever travel as a request header.
 */
class KoMuzoClientTest {

    private class FakeFetch(var answer: suspend (String) -> KoMuzoClient.Answer) : KoMuzoClient.Fetch {
        val calls = mutableListOf<Pair<String, Map<String, String>>>()

        override suspend fun get(url: String, headers: Map<String, String>): KoMuzoClient.Answer {
            synchronized(calls) { calls += url to headers }
            return answer(url)
        }
    }

    private class MemStore : KoMuzoClient.Store {
        var saved: KoMuzoClient.Snapshot? = null
        override fun load(): KoMuzoClient.Snapshot? = saved
        override fun save(snapshot: KoMuzoClient.Snapshot) {
            saved = snapshot
        }
    }

    private var t = Instant.parse("2026-11-30T10:00:00Z").toEpochMilli()
    private val logs = mutableListOf<String>()
    private val pauses = mutableListOf<Long>()

    private fun client(
        fetch: KoMuzoClient.Fetch,
        store: KoMuzoClient.Store = MemStore(),
        key: String = KEY,
        background: () -> Boolean = { true },
    ) = KoMuzoClient(
        key = key,
        fetch = fetch,
        store = store,
        now = { t },
        jitterMs = { 100L * it },
        pause = { synchronized(pauses) { pauses += it } },
        log = { synchronized(logs) { logs += it } },
        backgroundAllowed = background,
    )

    private fun found(remaining: Int? = 99) = KoMuzoClient.Answer(200, BODY, remaining)

    private suspend fun KoMuzoClient.lookUp(
        id: String = ID,
        purpose: KoMuzoClient.Purpose = KoMuzoClient.Purpose.PLAYING,
        request: StreamRequest = StreamRequest.Lossless,
    ): KoMuzoClient.Entry? {
        vouch(id)
        return entry(id, request, purpose)
    }

    @Test
    fun `an empty key is never offered and makes no call`() = runBlocking {
        val fetch = FakeFetch { found() }
        val c = client(fetch, key = "")
        assertFalse(c.offered)
        assertNull(c.lookUp())
        assertEquals(0, fetch.calls.size)
    }

    @Test
    fun `the lookup asks the lossless endpoint with the key as a header only`() = runBlocking {
        val fetch = FakeFetch { found() }
        val entry = client(fetch).lookUp()
        assertNotNull(entry)
        assertEquals(listOf(CDN1, CDN2), entry!!.origins)
        val (url, headers) = fetch.calls.single()
        assertEquals("https://data.kouzu.in/api/v1/stream/lossless?id=$ID", url)
        assertEquals(mapOf("X-API-Key" to KEY), headers)
        assertFalse(url.contains(KEY))
        assertFalse(url.contains("stream/add"))
        assertTrue(logs.contains("muzo: lookup $ID -> 200 remaining=99"))
    }

    @Test
    fun `a cached answer costs no call, also after a restart, until it is a week old`() = runBlocking {
        val store = MemStore()
        val fetch = FakeFetch { found() }
        val c = client(fetch, store)
        assertNotNull(c.lookUp())
        assertNotNull(c.lookUp())
        assertEquals(1, fetch.calls.size)
        assertTrue(logs.contains("muzo: cached $ID"))

        // A new process: the disk entry alone lets the id be served.
        val again = FakeFetch { found() }
        val restarted = client(again, store)
        assertTrue(restarted.mayServe(ID))
        assertNotNull(restarted.entry(ID, StreamRequest.Lossless, KoMuzoClient.Purpose.PLAYING))
        assertEquals(0, again.calls.size)

        t += KoMuzoClient.ENTRY_TTL_MS
        assertNotNull(restarted.lookUp())
        assertEquals(1, again.calls.size)
    }

    @Test
    fun `no file is remembered for seven days across a restart`() = runBlocking {
        val store = MemStore()
        val fetch = FakeFetch { KoMuzoClient.Answer(404, null, 98) }
        val c = client(fetch, store)
        assertNull(c.lookUp())
        assertNull(c.lookUp())
        assertEquals(1, fetch.calls.size)
        assertTrue(logs.contains("muzo: no file $ID (remembered)"))

        val again = FakeFetch { KoMuzoClient.Answer(404, null, 97) }
        val restarted = client(again, store)
        assertNull(restarted.lookUp())
        assertEquals(0, again.calls.size)

        t += KoMuzoClient.MISS_TTL_MS
        assertNull(restarted.lookUp())
        assertEquals(1, again.calls.size)
    }

    @Test
    fun `a 429 stops every lookup until the next UTC midnight, across a restart`() = runBlocking {
        val store = MemStore()
        val fetch = FakeFetch { KoMuzoClient.Answer(429, null, 0) }
        val c = client(fetch, store)
        assertNull(c.lookUp())
        assertTrue(logs.contains("muzo: quota spent until 2026-12-01T00:00:00Z"))
        assertNull(c.lookUp(ID2))
        assertEquals(1, fetch.calls.size)

        val again = FakeFetch { found() }
        val restarted = client(again, store)
        t = Instant.parse("2026-11-30T23:59:59Z").toEpochMilli()
        assertNull(restarted.lookUp(ID2))
        assertEquals(0, again.calls.size)

        t = Instant.parse("2026-12-01T00:00:00Z").toEpochMilli()
        assertNotNull(restarted.lookUp(ID2))
        assertEquals(1, again.calls.size)
    }

    @Test
    fun `remaining zero keeps the file but spends the day`() = runBlocking {
        val fetch = FakeFetch { found(remaining = 0) }
        val c = client(fetch)
        assertNotNull(c.lookUp())
        assertTrue(logs.contains("muzo: quota spent until 2026-12-01T00:00:00Z"))
        assertNull(c.lookUp(ID2))
        assertEquals(1, fetch.calls.size)
    }

    @Test
    fun `background lookups leave the last thirty credits to the playing row`() = runBlocking {
        var remaining = 31
        val fetch = FakeFetch { found(remaining = remaining--) }
        val c = client(fetch)
        assertNotNull(c.lookUp(ID, KoMuzoClient.Purpose.BACKGROUND))
        assertEquals(1, fetch.calls.size)

        // 31 was left before that lookup: one more background ask takes it to 30.
        assertNotNull(c.lookUp(ID2, KoMuzoClient.Purpose.BACKGROUND))
        assertEquals(2, fetch.calls.size)

        // 30 left: the reserve is the playing row's.
        assertNull(c.lookUp(ID3, KoMuzoClient.Purpose.BACKGROUND))
        assertEquals(2, fetch.calls.size)
        assertTrue(logs.contains("muzo: reserve kept remaining=30 for background"))
        assertNotNull(c.lookUp(ID3, KoMuzoClient.Purpose.PLAYING))
        assertEquals(3, fetch.calls.size)

        // A count read yesterday says nothing about today's credits.
        t = Instant.parse("2026-12-01T00:00:01Z").toEpochMilli()
        assertNotNull(c.lookUp(ID4, KoMuzoClient.Purpose.BACKGROUND))
        assertEquals(4, fetch.calls.size)
    }

    @Test
    fun `low power or a metered link stops background lookups only`() = runBlocking {
        val fetch = FakeFetch { found() }
        val c = client(fetch, background = { false })
        assertNull(c.lookUp(ID, KoMuzoClient.Purpose.BACKGROUND))
        assertEquals(0, fetch.calls.size)
        assertNotNull(c.lookUp(ID, KoMuzoClient.Purpose.PLAYING))
        assertEquals(1, fetch.calls.size)
    }

    @Test
    fun `a refused key is logged once and ends every lookup this run`() = runBlocking {
        val fetch = FakeFetch { KoMuzoClient.Answer(401, null, null) }
        val c = client(fetch)
        assertNull(c.lookUp())
        assertNull(c.lookUp(ID2))
        assertNull(c.lookUp(ID3))
        assertEquals(1, fetch.calls.size)
        assertEquals(1, logs.count { it == "muzo: key refused" })
    }

    @Test
    fun `a server error is retried twice with jitter, then a miss for this play only`() = runBlocking {
        val store = MemStore()
        val fetch = FakeFetch { KoMuzoClient.Answer(503, null, 90) }
        val c = client(fetch, store)
        try {
            c.lookUp()
            fail("a failed lookup must reach the caller's cooldown")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("HTTP 503"))
        }
        assertEquals(3, fetch.calls.size)
        assertEquals(listOf(100L, 200L), pauses)
        assertFalse(store.saved?.misses.orEmpty().containsKey(ID))

        // Inside ten minutes the same play does not ask again.
        assertNull(c.lookUp())
        assertEquals(3, fetch.calls.size)

        t += KoMuzoClient.TRANSIENT_MISS_MS
        fetch.answer = { found() }
        assertNotNull(c.lookUp())
        assertEquals(4, fetch.calls.size)
    }

    @Test
    fun `timeouts are retried and keep the transport fault as the cause`() = runBlocking {
        var n = 0
        val fetch = FakeFetch { if (n++ < 2) throw SocketTimeoutException("slow") else found() }
        assertNotNull(client(fetch).lookUp())
        assertEquals(3, fetch.calls.size)

        val dead = FakeFetch { throw SocketTimeoutException("slow") }
        try {
            client(dead).lookUp(ID2)
            fail("a lookup that never answered must throw")
        } catch (e: IOException) {
            assertTrue(e.cause is SocketTimeoutException)
        }
        assertEquals(3, dead.calls.size)
    }

    @Test
    fun `a lossy or capped ask never spends a credit`() = runBlocking {
        val fetch = FakeFetch { found() }
        val c = client(fetch)
        assertNull(c.lookUp(request = StreamRequest.Best))
        assertNull(c.lookUp(request = StreamRequest.Capped(320)))
        assertEquals(0, fetch.calls.size)
    }

    @Test
    fun `an id no audio row vouched for is never looked up`() = runBlocking {
        val fetch = FakeFetch { found() }
        val c = client(fetch)
        assertFalse(c.mayServe(ID))
        assertNull(c.entry(ID, StreamRequest.Lossless, KoMuzoClient.Purpose.PLAYING))
        c.refuse(ID2)
        c.vouch(ID2)
        assertFalse(c.mayServe(ID2))
        assertNull(c.entry(ID2, StreamRequest.Lossless, KoMuzoClient.Purpose.PLAYING))
        assertEquals(0, fetch.calls.size)
    }

    @Test
    fun `the stream carries the bearer and no log line, text or saved file shows the key`() = runBlocking {
        val store = MemStore()
        val fetch = FakeFetch { found() }
        val c = client(fetch, store)
        val entry = c.lookUp()!!
        val stream = requireNotNull(c.streamOf(ID, entry.origins.first(), "muzo", StreamRequest.Lossless))
        assertEquals("Bearer $KEY", stream.headers["Authorization"])
        assertEquals("flac", stream.format.codec)
        assertEquals(ID, stream.trackId)
        assertEquals(CDN1, stream.url)
        assertTrue(c.carriesKey(stream.headers))
        assertFalse(c.carriesKey(mapOf("Authorization" to "Bearer someone-else")))

        assertFalse(stream.toString().contains(KEY))
        assertTrue(stream.toString().contains("Authorization"))
        assertFalse("$stream".contains(KEY))
        logs.forEach { assertFalse(it, it.contains(KEY)) }
        val saved = Json.encodeToString(KoMuzoClient.Snapshot.serializer(), store.saved!!)
        assertFalse(saved.contains(KEY))
    }

    @Test
    fun `a CDN refusal tries the next origin, then earns one fresh lookup`() = runBlocking {
        val fetch = FakeFetch { found() }
        val c = client(fetch)
        c.lookUp()
        assertEquals(CDN2, c.nextOrigin(ID, CDN1))
        assertNull(c.nextOrigin(ID, CDN2))
        assertFalse(c.cdnRefused(ID, 500))
        assertFalse(c.cdnRefused(ID, null))

        assertTrue(c.cdnRefused(ID, 403))
        assertNotNull(c.lookUp())
        assertEquals(2, fetch.calls.size)

        assertTrue(c.cdnRefused(ID, 404))
        assertNull(c.lookUp())
        assertEquals(2, fetch.calls.size)
        assertTrue(logs.any { it.startsWith("muzo: $ID file refused HTTP 404 again") })
    }

    @Test
    fun `walks asking for one id at once spend one credit`() = runBlocking {
        val fetch = FakeFetch {
            delay(50)
            found()
        }
        val c = client(fetch)
        val answers = (1..5).map { async { c.lookUp() } }.awaitAll()
        assertTrue(answers.all { it != null })
        assertEquals(1, fetch.calls.size)
    }

    @Test
    fun `a walk that stops waiting still keeps the answer it paid for`() = runBlocking {
        val sent = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val fetch = FakeFetch {
            sent.complete(Unit)
            answer.await()
            found()
        }
        val c = client(fetch)
        // The walk lost its race to a faster source after the paid ask went out.
        val walk = launch { c.lookUp() }
        sent.await()
        walk.cancelAndJoin()
        answer.complete(Unit)

        // The next walk gets the answer already paid for, not a second charge.
        assertNotNull(c.lookUp())
        assertEquals(1, fetch.calls.size)
    }

    @Test
    fun `a walk whose window ends mid-lookup does not pay twice`() = runBlocking {
        val answer = CompletableDeferred<Unit>()
        val fetch = FakeFetch {
            answer.await()
            found()
        }
        val c = client(fetch)
        // The resolver's per-source window (four seconds on the automatic walks).
        assertNull(withTimeoutOrNull(100) { c.lookUp() })
        answer.complete(Unit)

        assertNotNull(c.lookUp())
        assertEquals(1, fetch.calls.size)
    }

    @Test
    fun `two walks on one failed lookup count the failure once`() = runBlocking {
        val fetch = FakeFetch {
            delay(20)
            KoMuzoClient.Answer(503, null, 90)
        }
        val c = client(fetch)
        val outcomes = (1..2).map { async { runCatching { c.lookUp() } } }.awaitAll()
        assertEquals(1, outcomes.count { it.exceptionOrNull() is IOException })
        assertEquals(1, outcomes.count { it.isSuccess && it.getOrNull() == null })
        assertEquals(3, fetch.calls.size)
    }

    @Test
    fun `an answer without a usable https file is not cached`() = runBlocking {
        val fetch = FakeFetch { KoMuzoClient.Answer(200, """{"format":"flac","url":"http://plain.example/a.flac"}""", 80) }
        val c = client(fetch)
        assertNull(c.lookUp())
        val mp3 = FakeFetch { KoMuzoClient.Answer(200, """{"format":"mp3","url":"$CDN1"}""", 80) }
        assertNull(client(mp3).lookUp(ID2))
    }

    @Test
    fun `the book stays bounded to five hundred entries`() = runBlocking {
        val store = MemStore()
        val fetch = FakeFetch { found() }
        val c = client(fetch, store)
        val ids = (0..KoMuzoClient.MAX_ENTRIES).map { "muzo%07d".format(it) }
        for (id in ids) {
            t += 1
            assertNotNull(c.lookUp(id))
        }
        val entries = store.saved!!.entries
        assertEquals(KoMuzoClient.MAX_ENTRIES, entries.size)
        assertFalse(entries.containsKey(ids.first()))
        assertTrue(entries.containsKey(ids.last()))
    }

    private companion object {
        // Not a real key: a fixed marker the assertions look for in every output.
        const val KEY = "test-muzo-marker-0001"
        const val ID = "NnRjwEhFU70"
        const val ID2 = "dQw4w9WgXcQ"
        const val ID3 = "kJQP7kiw5Fk"
        const val ID4 = "RgKAFK5djSk"
        const val CDN1 = "https://cdn1.example/f.flac"
        const val CDN2 = "https://cdn2.example/f.flac"
        val BODY = """{"id":"$ID","format":"flac","url":"$CDN1","urls":["$CDN1","$CDN2"],"authRequired":true,""" +
            """"authHeader":"Authorization","rateLimit":{"limit":100}}"""
    }
}
