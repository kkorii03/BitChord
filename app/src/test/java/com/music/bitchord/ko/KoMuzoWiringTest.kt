package com.music.bitchord.ko

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [KO] muzo (11-30): the hooks that keep Muzo off video rows and carry its
 * bearer to every reader of a stream live in the player service, the resolver
 * and the download pipeline, which a JVM test cannot drive. Their wiring is
 * pinned on the source.
 */
class KoMuzoWiringTest {

    private val root: File = listOf("app/", "")
        .map { File(File(".").canonicalFile, "${it}src/main") }
        .first { it.exists() }

    private fun source(path: String): String = File(root, "java/com/music/bitchord/$path").readText()

    private fun assertHas(text: String, needle: String, times: Int? = null) {
        val count = Regex(Regex.escape(needle)).findAll(text).count()
        if (times == null) assertTrue("missing: $needle", count > 0) else assertEquals(needle, times, count)
    }

    @Test
    fun `every walk step asks Muzo by the row's own id before any search`() {
        val resolver = source("data/sources/SourceResolver.kt")
        val hook = "com.music.bitchord.ko.KoMuzo.identityOutcome(source, target, request)?.let { return it }"
        assertHas(resolver, hook, times = 1)
        val step = resolver.substringAfter("private suspend fun matchAndStream(")
        assertTrue(step.indexOf(hook) in 0 until step.indexOf("for (query in queries)"))
        // The playback URI carries the row's id and its audio-track flag to the loader thread.
        assertHas(resolver, "youtubeId = com.music.bitchord.ko.KoMuzoRow.youtubeId(uri.getQueryParameter(\"v\"))")
        assertHas(resolver, "audioTrack = com.music.bitchord.ko.KoMuzoRow.audioTrackParam(uri.getQueryParameter(com.music.bitchord.ko.KoMuzoRow.PARAM))")
        assertHas(source("playback/PlayerConnection.kt"), "append(com.music.bitchord.ko.KoMuzoRow.param(this@matchQuery))")
    }

    @Test
    fun `remembered and stored pairs are gated for video rows`() {
        assertHas(source("ko/KoSourceSearchMemo.kt"), "entry.stream.takeIf { KoMuzo.servesRow(it, target) }")
        val pipeline = source("ko/downloads/KoDownloadPipeline.kt")
        val gate = "check(com.music.bitchord.ko.KoMuzo.pairAllowed(track, hq.sourceConfigId, hq.trackId))"
        assertHas(pipeline, gate, times = 1)
        assertTrue(pipeline.indexOf(gate) < pipeline.indexOf("SourceResolver.forDownloadVerified("))
        assertHas(source("playback/AudioCache.kt"), "com.music.bitchord.ko.KoMuzo.onTrackBecameCurrent(mediaId)", times = 1)
    }

    @Test
    fun `a parked Muzo file and every stored row carry only real audio evidence`() {
        // Video guard round C: the shelved upgrade is offered only to its own audio row.
        assertHas(source("playback/PlaybackService.kt"), "?.takeIf { com.music.bitchord.ko.KoMuzo.servesUri(it, uri) }", times = 1)
        // Stores keep the audio type only for a real audio row, never the raw type
        // (a lost typeUnknown / video-origin flag must not leave ATV behind).
        val stored = "com.music.bitchord.ko.KoMuzoRow.storedType("
        assertHas(source("playback/LastPlayed.kt"), "type = ${stored}song)", times = 1)
        assertHas(source("playback/PartyPersonalQueueStash.kt"), "type = ${stored}song)", times = 1)
        assertHas(source("playback/PlayerConnection.kt"), "\"musicVideoType\" to ${stored}this)", times = 1)
        assertHas(source("data/stats/ListeningStats.kt"), "type = ${stored}song)", times = 2)
        assertHas(source("ko/downloads/KoDownloadPipeline.kt"), "musicVideoType = ${stored}song)", times = 1)
        // A converted video row drops the type (asMusicOnlyOf); unit-tested in MusicOnlyConversionTest.
        assertHas(source("playback/MusicOnlyPlayback.kt"), "musicVideoType = null,", times = 1)
    }

    @Test
    fun `a CDN refusal reaches Muzo's own retry and drops the entry`() {
        val verify = source("playback/smart/HqAudioVerify.kt")
        assertHas(verify, "is com.music.bitchord.ko.KoMuzoSource -> source.streamFresh(stream, request)", times = 1)
        assertHas(verify, "com.music.bitchord.ko.KoMuzo.onCdnRefused(stream, 410)", times = 1)
        assertHas(verify, "com.music.bitchord.ko.KoMuzo.onCdnRefused(fresh, secondCode?.takeUnless { it == 410 })", times = 1)
    }

    @Test
    fun `cast never hands a receiver a stream that needs the key`() {
        assertHas(source("playback/PlaybackService.kt"), "com.music.bitchord.ko.KoMuzo.forCast(DirectSourceGate.ungated {", times = 2)
    }

    @Test
    fun `every reader of a source stream sends its headers`() {
        val forEachHeader = "headers.forEach { (name, value) -> header(name, value) }"
        assertHas(source("data/sources/StreamLengthProbe.kt"), "stream.$forEachHeader")
        assertHas(source("ko/KoStreamProbe.kt"), "stream.$forEachHeader")
        assertHas(source("ko/KoManifestHead.kt"), forEachHeader)
        val verify = source("playback/smart/HqAudioVerify.kt")
        assertHas(verify, "stream.$forEachHeader")
        assertHas(verify, "KoManifestHead.fetchOpening(stream.url, stream.headers,")
        val pipeline = source("ko/downloads/KoDownloadPipeline.kt")
        assertHas(pipeline, "Downloader.probe(stream.url, stream.headers,")
        assertHas(pipeline, "Downloader.fetchDirect(stream.url, stream.headers,")
        assertTrue(Regex(Regex.escape(forEachHeader)).findAll(source("download/Downloader.kt")).count() >= 2)
        // Playback, the swap cache, the lossless cache and the next-song prefetch
        // all open the row's URI through the player's resolver, which hands the
        // chosen source stream's own headers to the HTTP data source.
        val service = source("playback/PlaybackService.kt")
        assertHas(service, "else stream.headers,")
        assertHas(service, ".setHttpRequestHeaders(upgraded.headers)")
        assertHas(service, ".setHttpRequestHeaders(serving.headers)")
        assertHas(service, ".setHttpRequestHeaders(won.stream.headers)")
    }

    @Test
    fun `Muzo is registered, hidden without a key and handled in every when over source kinds`() {
        val registry = source("data/sources/SourceRegistry.kt")
        assertHas(registry, "SourceKind.MUZO -> com.music.bitchord.ko.KoMuzoSource(config)", times = 1)
        assertHas(registry, ".filterNot { it.kind == SourceKind.MUZO && !com.music.bitchord.ko.KoMuzo.offered() }", times = 1)
        val screen = source("ui/screens/SourcesScreen.kt")
        assertHas(screen, ".filterNot { it.kind == SourceKind.MUZO && !com.music.bitchord.ko.KoMuzo.offered() }", times = 1)

        // An exhaustive `when` over SourceKind lists YouTube as a branch of its own.
        val branches = Regex("""(?m)^\s*SourceKind\.YOUTUBE\s*->""")
        var whens = 0
        root.resolve("java").walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = file.readText()
            branches.findAll(text).forEach { match ->
                whens += 1
                val block = text.substring(text.lastIndexOf("when", match.range.first).coerceAtLeast(0), match.range.first)
                assertTrue("${file.name}: a when over SourceKind without MUZO", block.contains("SourceKind.MUZO"))
            }
        }
        assertTrue(whens >= 2)
    }

    @Test
    fun `the key is read from the build, never committed, and only as a header`() {
        assertHas(
            source("ko/KoAppSettings.kt"),
            "KoMuzo.prepare(context, context.getString(com.music.bitchord.R.string.default_muzo_api_key))",
            times = 1,
        )
        val strings = File(root, "res/values/strings.xml").readText()
        assertHas(strings, """<string name="default_muzo_api_key" translatable="false"></string>""", times = 1)

        val muzo = listOf("ko/KoMuzo.kt", "ko/KoMuzoClient.kt", "ko/KoMuzoSource.kt").joinToString("\n") { source(it) }
        assertFalse("never uploads listening history", muzo.contains("stream/add"))
        assertHas(muzo, "const val LOOKUP_URL = \"https://data.kouzu.in/api/v1/stream/lossless\"", times = 1)
        assertHas(muzo, "fetch.get(url, mapOf(KEY_HEADER to key))", times = 1)
        // The only URL ever built is the lookup with the id; the CDN URL is always Muzo's own answer.
        assertHas(muzo, "val url = \"\$LOOKUP_URL?id=\$id\"", times = 1)
        assertFalse(Regex("kouzu\\.in/[^\"]*\\\$key").containsMatchIn(muzo))
    }
}
