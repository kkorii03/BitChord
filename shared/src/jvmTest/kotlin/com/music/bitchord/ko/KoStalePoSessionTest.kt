package com.music.bitchord.ko

import com.music.bitchord.data.MonotonicClock
import com.music.bitchord.ko.KoStalePoSession.Decision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * vis1217: vc247 log 12-17 14:55-15:23, every stream refused with HTTP 403 past
 * the first MiB on `pot=` URLs until a bot check happened to refresh the
 * visitor id (15:23:29) and the PO-token page followed it. The 403 itself now
 * does that refresh, once per walk and at most once per cooldown app-wide, and
 * a refusal that could not get it is not remembered as the 10-minute verdict.
 *
 * The old code has no KoStalePoSession and its resolver neither marks a token
 * refusal nor re-asks, so every test here fails there.
 */
class KoStalePoSessionTest {

    private var now = 1_000_000L
    private val realClock = MonotonicClock.nowMs

    @BeforeTest
    fun setUp() {
        MonotonicClock.nowMs = { now }
        KoStalePoSession.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        MonotonicClock.nowMs = realClock
        KoStalePoSession.resetForTest()
    }

    private val potUrl = "https://rr1---sn-x.googlevideo.com/videoplayback?c=WEB_CREATOR&itag=251&clen=4000000&pot=abc"
    private val noPotUrl = "https://rr1---sn-x.googlevideo.com/videoplayback?c=WEB_CREATOR&itag=251&clen=4000000"

    @Test
    fun `only a 403 past the first MiB on a pot URL is a token refusal`() {
        assertTrue(KoStalePoSession.isTokenRefusal(403, "bytes=1048576-2097151", potUrl))
        assertFalse(KoStalePoSession.isTokenRefusal(403, "bytes=0-1048575", potUrl))
        assertFalse(KoStalePoSession.isTokenRefusal(403, "bytes=1048576-2097151", noPotUrl), "a __nopo URL is refused there by design")
        assertFalse(KoStalePoSession.isTokenRefusal(404, "bytes=1048576-2097151", potUrl))
        assertFalse(KoStalePoSession.isTokenRefusal(403, "garbage", potUrl))
    }

    @Test
    fun `decision follows the visitor and the cooldown`() {
        val cd = KoStalePoSession.COOLDOWN_MS
        assertEquals(Decision.RETRY, KoStalePoSession.decide("old", "new", null, null, now))
        assertEquals(Decision.REFRESH, KoStalePoSession.decide("old", "old", null, null, now))
        assertEquals(Decision.COOLDOWN, KoStalePoSession.decide("old", "old", "other", now - 1_000, now))
        assertEquals(Decision.SPENT, KoStalePoSession.decide("new", "new", "new", now - 1_000, now))
        assertEquals(Decision.REFRESH, KoStalePoSession.decide("new", "new", "new", now - cd, now))
    }

    @Test
    fun `two refused walks refresh once and both ask again`() = runBlocking {
        var current = "old"
        val refreshes = AtomicInteger()
        val results = (1..2).map {
            async(Dispatchers.Default) {
                KoStalePoSession.recover("vid$it", "old", { current }) {
                    refreshes.incrementAndGet()
                    delay(50)
                    current = "new"
                    current
                }
            }
        }.awaitAll()
        assertEquals(listOf(true, true), results)
        assertEquals(1, refreshes.get())
        assertFalse(KoStalePoSession.verdictHeld("vid1"))
        assertFalse(KoStalePoSession.verdictHeld("vid2"))
    }

    @Test
    fun `the fresh visitor refused too is an ordinary refusal and no second refresh`() = runBlocking {
        var current = "old"
        val refreshes = AtomicInteger()
        val refresh: suspend () -> String? = { refreshes.incrementAndGet(); current = "new"; current }
        assertTrue(KoStalePoSession.recover("a", "old", { current }, refresh))
        now += 10_000
        assertFalse(KoStalePoSession.recover("a", "new", { current }, refresh))
        assertEquals(1, refreshes.get())
        assertFalse(KoStalePoSession.verdictHeld("a"), "the retry was tried; the verdict may be stored")
    }

    @Test
    fun `a refresh that brings no fresh visitor holds the verdict and blocks a storm`() = runBlocking {
        val refreshes = AtomicInteger()
        val refresh: suspend () -> String? = { refreshes.incrementAndGet(); "old" }
        assertFalse(KoStalePoSession.recover("a", "old", { "old" }, refresh))
        assertTrue(KoStalePoSession.verdictHeld("a"))
        now += 5_000
        assertFalse(KoStalePoSession.recover("b", "old", { "old" }, refresh))
        assertTrue(KoStalePoSession.verdictHeld("b"))
        assertEquals(1, refreshes.get(), "second track inside the cooldown must not refresh")
        now += KoStalePoSession.COOLDOWN_MS
        assertFalse(KoStalePoSession.verdictHeld("a"), "the hold expires with the cooldown")
    }

    @Test
    fun `a throwing refresh is a held verdict, not a crash`() = runBlocking {
        assertFalse(KoStalePoSession.recover("a", "old", { "old" }) { error("offline") })
        assertTrue(KoStalePoSession.verdictHeld("a"))
    }

    private fun source(path: String): String {
        val root = File(".").canonicalFile
        return listOf("shared/", "", "../shared/")
            .map { File(root, "${it}src/jvmSharedMain/kotlin/com/music/bitchord/$path") }
            .first { it.exists() }
            .readText()
    }

    @Test
    fun `the resolver marks token refusals, re-asks once and holds the verdict`() {
        val resolver = source("data/innertube/StreamResolver.kt")
        assertTrue("KoStalePoSession.isTokenRefusal(response.code, range, url)" in resolver)
        assertEquals(3, Regex("""freshSessionRetry\(videoId, found, staleRetried\)""").findAll(resolver).count())
        assertEquals(2, Regex("""throwIfStaleHeld\(videoId, reason\)""").findAll(resolver).count())
        assertTrue("if (!KoStalePoSession.verdictHeld(videoId)) return" in resolver)
        // One extra pass for the re-ask, one for upstream 1.11.1's IPv4 trial, and neither unearned.
        assertTrue("repeat(INNERTUBEX_ATTEMPTS + 2)" in resolver)
        assertTrue("if (attempt >= INNERTUBEX_ATTEMPTS + bonus) return visionOsByName()" in resolver)
        assertTrue("refresh = { Innertube.ensureVisitorData(refresh = true) }" in resolver)
        val itx = source("data/innertube/InnerTubeXResolver.kt")
        assertTrue("visitorData = visitor," in itx, "the minted URL must carry the visitor it was minted for")
    }
}
