package com.music.bitchord.ko

import com.metrolist.innertubex.extraction.PlayerConfig
import com.music.bitchord.data.innertube.InnerTubeXResolver
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * fix1208 (12-08 log, vc240): one failed EJS prep for player 4478f82b left a
 * `.failed` mark, and from then on every extraction had the full player script
 * answered with a local 404 and its config rewritten without it: 426 "cipher
 * deobfuscation produced no url" in a day, against 2 on vc239. The prep failure
 * is intermittent (65ba00d2 prepped at 15:24 and failed at 21:23), so the mark
 * may only stop the prep itself from re-running, never what an extraction may
 * fetch or solve, and a solve that works for the player clears it.
 */
class KoEjsMarkScopeTest {

    private val dir = Files.createTempDirectory("bitchord-ejs-mark").toFile()
    private val url = "https://www.youtube.com/s/player/4478f82b/player_ias.vflset/en_US/base.js"

    private val store = object : InnerTubeXResolver.ConfigStore {
        override fun getString(key: String): String? = null
        override fun getLong(key: String): Long? = null
        override fun putString(key: String, value: String) = Unit
        override fun putLong(key: String, value: Long) = Unit
    }

    @AfterTest
    fun tearDown() {
        InnerTubeXResolver.resetWarmForTest()
        dir.deleteRecursively()
    }

    private fun source(path: String): String {
        val root = File(".").canonicalFile
        return listOf("shared/", "", "../shared/")
            .map { File(root, "${it}src/jvmSharedMain/kotlin/com/music/bitchord/$path") }
            .first { it.exists() }
            .readText()
    }

    @Test
    fun `a player marked failed is still handed to the cipher with its full script URL`() {
        InnerTubeXResolver.init(dir, store, null, ejsPreprocess = { _, _, _ -> null })
        KoEjsFailureCache(File(dir, "innertubex_players")).remember(url)
        val config = PlayerConfig(playerUrl = url, signatureTimestamp = 20_000, visitorData = null, clientVersion = null)

        assertEquals(config, InnerTubeXResolver.extractionConfigForTest(config))
    }

    @Test
    fun `marks never reach the walks and only the Creator ask skips the local solve`() {
        val resolver = source("data/innertube/InnerTubeXResolver.kt")

        assertFalse(resolver.contains("ejsFailures"), "no failure mark may reach the cipher or a walk config")
        assertTrue(resolver.contains("YtConfigParserImpl(http, innerTube, remoteStore, logger), ::playerConfig)"), "the normal walk keeps the full script")
        assertTrue(resolver.contains("YtConfigParserImpl(proxyHttp, proxyInnerTube, proxyRemoteStore, logger), ::playerConfig)"), "the proxy walk keeps the full script")
        assertTrue(resolver.contains("YtConfigParserImpl(proxyHttp, proxyInnerTube, proxyRemoteStore, logger), ::creatorConfig)"), "the 5 s Creator ask skips the local solve")
    }

    @Test
    fun `only the Creator-first config is refused the full player script`() {
        val config = PlayerConfig(playerUrl = url, signatureTimestamp = 20_000, visitorData = null, clientVersion = null)
        val creator = InnerTubeXResolver.creatorConfigForTest(config)

        assertTrue(creator.playerUrl.contains("/s/player/4478f82b/"), "the hash stays for remote solvers")
        assertTrue(InnerTubeXResolver.cipherRefusesForTest(creator.playerUrl))
        assertFalse(InnerTubeXResolver.cipherRefusesForTest(url))
        assertFalse(InnerTubeXResolver.cipherRefusesForTest(InnerTubeXResolver.extractionConfigForTest(config).playerUrl))
    }

    @Test
    fun `a stored solve clears the mark and the next launch may prepare the player again`() = runBlocking {
        val failures = KoEjsFailureCache(dir)
        val bundle = "bundle"
        val key = KoEjsPlayerPrep.sha1("$url:$bundle")
        var solves = 0
        fun prep() = KoEjsPlayerPrep(
            bundleHash = { bundle }, download = { "player" }, preprocess = { solves++; "prepared" },
            store = { _, _ -> }, scope = this, failures = failures,
        )
        failures.remember(url)

        val marked = prep().apply { onPlayerUrl(url) }
        assertNull(marked.onMissing(key), "the mark still stops the prep from re-running")
        assertEquals(0, solves)

        // The library's own full solve worked during an extraction and stored the player.
        marked.onStored(key)
        assertFalse(failures.failed(url))

        val nextLaunch = prep().apply { onPlayerUrl(url) }
        assertEquals("prepared", nextLaunch.onMissing(key))
        assertEquals(1, solves)
    }

    @Test
    fun `a stored player that was never marked or never seen changes nothing`() = runBlocking {
        val failures = KoEjsFailureCache(dir)
        val other = url.replace("4478f82b", "65ba00d2")
        failures.remember(other)
        val prep = KoEjsPlayerPrep(
            bundleHash = { "bundle" }, download = { null }, preprocess = { null },
            store = { _, _ -> }, scope = this, failures = failures,
        )
        prep.onPlayerUrl(url)

        prep.onStored(KoEjsPlayerPrep.sha1("$url:bundle"))
        prep.onStored("not-a-known-key")

        assertTrue(failures.failed(other))
        assertFalse(failures.failed(url))
    }
}
