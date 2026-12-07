package com.music.bitchord.ko

import kotlinx.coroutines.runBlocking
import com.music.bitchord.data.innertube.StreamResolver
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KoColdPlayerFailureTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `Creator leads only an eligible proxy audio walk with no learned winner`() {
        val creator = StreamResolver::creatorFirstManifest
        assertEquals("WEB_CREATOR", creator(true, true, true, null, emptySet()))
        assertNull(creator(false, true, true, null, emptySet()))
        assertNull(creator(true, false, true, null, emptySet()))
        assertNull(creator(true, true, false, null, emptySet()))
        assertNull(creator(true, true, true, "IOS", emptySet()))
        assertNull(creator(true, true, true, null, setOf("WEB_CREATOR__po")))
    }

    @Test
    fun `failed solve survives a new instance and URL variant but rotation permits one solve`() = runBlocking {
        val dir = folder.newFolder()
        val bundle = "bundle"
        var solves = 0
        fun prep() = KoEjsPlayerPrep(
            bundleHash = { bundle }, download = { "player" }, preprocess = { solves++; null },
            store = { _, _ -> }, scope = this, failures = KoEjsFailureCache(dir),
        )
        suspend fun ask(prep: KoEjsPlayerPrep, id: String, locale: String) {
            val url = "https://www.youtube.com/s/player/$id/player_ias.vflset/$locale/base.js"
            prep.onPlayerUrl(url)
            assertNull(prep.onMissing(KoEjsPlayerPrep.sha1("$url:$bundle")))
        }
        ask(prep(), "05692067", "en_US")
        ask(prep(), "05692067", "en_GB")
        assertEquals(1, solves)
        ask(prep(), "15692067", "en_US")
        ask(prep(), "15692067", "en_US")
        assertEquals(2, solves)
    }

    @Test
    fun `failure marker matches rotated script paths by player ID and excludes page requests`() {
        val failures = KoEjsFailureCache(folder.newFolder())
        val old = "https://www.youtube.com/s/player/05692067/player_ias.vflset/en_US/base.js"
        val next = old.replace("05692067", "15692067")
        val watch = "https://www.youtube.com/watch?v=abcdefghijk"
        assertFalse(failures.failed(old))
        failures.remember(old)
        assertTrue(failures.failed(old.replace("en_US", "en_GB")))
        assertFalse(failures.failed(next))
        assertFalse(failures.failed(watch))
    }
}
