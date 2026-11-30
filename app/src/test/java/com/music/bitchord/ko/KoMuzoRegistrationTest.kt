package com.music.bitchord.ko

import com.music.bitchord.data.sources.SourceConfig
import com.music.bitchord.data.sources.SourceHealth
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SourceStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [KO] muzo (11-30): Muzo is one more built-in lossless source, asked after the
 * sources the listener added and before the title-searching built-ins, and
 * absent while the build carries no key.
 */
class KoMuzoRegistrationTest {

    @Before
    fun setUp() {
        KoMuzo.client = null
    }

    @After
    fun tearDown() {
        KoMuzo.client = null
    }

    @Test
    fun `Muzo is a built-in lossless source that needs no server`() {
        val muzo = SourceKind.MUZO
        assertEquals("Muzo", muzo.label)
        assertTrue(muzo.canServeLossless)
        assertFalse(muzo.needsServer)
        assertTrue(muzo.detail, muzo.detail.trimEnd().endsWith("니다."))
    }

    @Test
    fun `Muzo walks after the listener's sources and before the search-based built-ins`() {
        assertTrue(SourceKind.ADDON.rank < SourceKind.MUZO.rank)
        assertTrue(SourceKind.CUSTOM_MODULE.rank < SourceKind.MUZO.rank)
        assertTrue(SourceKind.MUZO.rank < SourceKind.TELEGRAM.rank)
        assertTrue(SourceKind.MUZO.rank < SourceKind.JIOSAAVN.rank)
        // The built-ins keep their order among themselves.
        assertEquals(SourceKind.MODULE.rank, SourceKind.TELEGRAM.rank)
        assertTrue(SourceKind.TELEGRAM.rank < SourceKind.JIOSAAVN.rank)
        assertTrue(SourceKind.JIOSAAVN.rank < SourceKind.YOUTUBE.rank)

        // An existing install: Muzo is seeded after the stored entries, and the
        // registry's rank sort still asks it right after the listener's addon.
        val stored = listOf(
            SourceConfig(id = "tg", kind = SourceKind.TELEGRAM),
            SourceConfig(id = "mine", kind = SourceKind.ADDON, baseUrl = "https://addon.example"),
            SourceConfig(id = "yt", kind = SourceKind.YOUTUBE),
            SourceConfig(id = "jio", kind = SourceKind.JIOSAAVN),
        )
        val walk = SourceRegistry.sourcesForInit(stored, forceJioSaavnOff = false).sortedBy { it.kind.rank }.map { it.kind }
        assertEquals(
            listOf(SourceKind.ADDON, SourceKind.MUZO, SourceKind.TELEGRAM, SourceKind.JIOSAAVN, SourceKind.YOUTUBE),
            walk,
        )
    }

    @Test
    fun `a fresh install seeds Muzo switched on`() {
        val muzo = SourceRegistry.sourcesForInit(emptyList(), forceJioSaavnOff = true).single { it.kind == SourceKind.MUZO }
        assertTrue(muzo.enabled)
    }

    @Test
    fun `without a key Muzo is refused without a network call`() = runBlocking {
        assertFalse(KoMuzo.offered())
        assertTrue(SourceRegistry.probeCandidate(SourceConfig(kind = SourceKind.MUZO)) is SourceHealth.Rejected)
    }

    @Test
    fun `a printed stream names its headers but never their values`() {
        val marker = "header-value-marker-0003"
        val stream = SourceStream(url = "https://cdn.example/a.flac", headers = mapOf("Authorization" to "Bearer $marker"))
        val text = stream.toString()
        assertFalse(text, text.contains(marker))
        assertTrue(text, text.contains("Authorization"))
        assertTrue(text, text.contains("https://cdn.example/a.flac"))
        // Equality is still the data class's: the override is only the text.
        assertEquals(stream, stream.copy())
    }
}
