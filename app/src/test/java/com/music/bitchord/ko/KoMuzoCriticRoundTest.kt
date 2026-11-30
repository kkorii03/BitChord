package com.music.bitchord.ko

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.ko.KoMuzoCacheGate.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [KO] muzo critic round, user rule 11-30: no Muzo for a row not known to be an
 * audio track, on any path.
 *
 * MUZO-CACHE-1: the cache entry, the parked upgrade stream and the stream pin
 * were all chosen by YouTube id alone, so an `at=0` or typeless row with the id
 * of an audio row played earlier was handed that row's Muzo bytes. The cache key
 * path, the resolver and the hq-ahead standby run on Android classes, so the
 * decision is pure ([KoMuzoCacheGate]) and its wiring is pinned on the source.
 *
 * MUZO-AUTOVER-1: music-only's raw late answer (an `_ATV` row, not video-origin)
 * was installed over the video row as is, which made the installed row `at=1`.
 */
class KoMuzoCriticRoundTest {

    private val root: File = listOf("app/", "")
        .map { File(File(".").canonicalFile, "${it}src/main") }
        .first { it.exists() }

    private fun source(path: String): String = File(root, "java/com/music/bitchord/$path").readText()

    private fun assertHas(text: String, needle: String, times: Int? = null) {
        val count = Regex(Regex.escape(needle)).findAll(text).count()
        if (times == null) assertTrue("missing: $needle", count > 0) else assertEquals(needle, times, count)
    }

    private val kinds: (String) -> SourceKind? = {
        when (it) {
            "muzo-1" -> SourceKind.MUZO
            "jio-1" -> SourceKind.JIOSAAVN
            else -> null
        }
    }

    private fun song(isVideoOrigin: Boolean = false, musicVideoType: String? = "MUSIC_VIDEO_TYPE_ATV", typeUnknown: Boolean = false) = Song(
        videoId = "AAAAAAAAAAA",
        title = "Flowers",
        artist = "Miley Cyrus",
        thumbnailUrl = null,
        durationText = "3:20",
        isVideoOrigin = isVideoOrigin,
        musicVideoType = musicVideoType,
        typeUnknown = typeUnknown,
    )

    /** The `at` value a row's playback URI carries, as the loader thread reads it back. */
    private fun atOf(song: Song): String? = KoMuzoRow.param(song).takeIf { it.isNotEmpty() }?.substringAfter("=")

    // ── MUZO-CACHE-1: who is barred ─────────────────────────────────────

    @Test
    fun `every queue row not known to be an audio track is barred, a bare internal uri is not`() {
        // A converted video row on the ATV id, a typeless rebuilt row, a type-unknown row.
        assertTrue(KoMuzoCacheGate.barred("Flowers", atOf(song(isVideoOrigin = true))))
        assertTrue(KoMuzoCacheGate.barred("Flowers", atOf(song(musicVideoType = null))))
        assertTrue(KoMuzoCacheGate.barred("Flowers", atOf(song(musicVideoType = null, typeUnknown = true))))
        // A row with a blank title still carries `n=`.
        assertTrue(KoMuzoCacheGate.barred("", null))
        assertTrue(KoMuzoCacheGate.barred("Flowers", "garbage"))
        // The audio row itself may use its Muzo copy.
        assertEquals("1", atOf(song()))
        assertFalse(KoMuzoCacheGate.barred("Flowers", atOf(song())))
        // `bitchord://watch?v=X` from read-ahead and key lookups names no row.
        assertFalse(KoMuzoCacheGate.barred(null, null))
    }

    @Test
    fun `an entry is a Muzo copy only by its own served-source tag`() {
        assertTrue(KoMuzoCacheGate.muzoServed("muzo-1|AAAAAAAAAAA|flac", kinds))
        assertTrue(KoMuzoCacheGate.muzoServed("muzo-1", kinds))
        assertFalse(KoMuzoCacheGate.muzoServed("jio-1|123|aac", kinds))
        assertFalse(KoMuzoCacheGate.muzoServed("removed-config|x|flac", kinds))
        assertFalse(KoMuzoCacheGate.muzoServed(null, kinds))
        assertFalse(KoMuzoCacheGate.muzoServed("", kinds))
        assertFalse(KoMuzoCacheGate.muzoServed("|x|flac", kinds))
        assertFalse(KoMuzoCacheGate.muzoServed("muzo-1|x", { error("registry down") }))
    }

    // ── MUZO-CACHE-1: the cache key ─────────────────────────────────────

    @Test
    fun `a barred row never reads the entry an audio row filled from Muzo`() {
        // The audio row's complete Muzo copy sits under the substitute key.
        val tags = mapOf("AAAAAAAAAAA#alt" to "muzo-1|AAAAAAAAAAA|flac", "AAAAAAAAAAA" to null)
        val muzoCopy: (String) -> Boolean = { KoMuzoCacheGate.muzoServed(tags[it], kinds) }
        // Before: the video-origin row's key was the same `#alt` entry, so its first
        // open read the Muzo FLAC straight off disk.
        val barredKey = KoMuzoCacheGate.keyFor("AAAAAAAAAAA#alt", barred = true, muzoCopy)
        assertEquals("AAAAAAAAAAA#alt#nomuzo", barredKey)
        assertTrue(KoMuzoCacheGate.isDiverted(barredKey))
        assertTrue(KoMuzoCacheGate.isDiverted("$barredKey#watch"))
        // Its own entry is a separate key of the same family: a family discard still reaches it.
        assertEquals("AAAAAAAAAAA", barredKey.substringBefore('#'))
        // The audio row keeps its copy; a barred row over a YouTube entry keeps the plain key.
        assertEquals("AAAAAAAAAAA#alt", KoMuzoCacheGate.keyFor("AAAAAAAAAAA#alt", barred = false, muzoCopy))
        assertEquals("AAAAAAAAAAA", KoMuzoCacheGate.keyFor("AAAAAAAAAAA", barred = true, muzoCopy))
        assertFalse(KoMuzoCacheGate.isDiverted("AAAAAAAAAAA#alt"))
        assertFalse(KoMuzoCacheGate.isDiverted(null))
    }

    // ── MUZO-CACHE-1: the resolver ──────────────────────────────────────

    private val never: () -> Boolean = { error("not asked") }

    @Test
    fun `the resolver never serves a barred row the id's Muzo pin`() {
        // An audio row, or a barred row with no Muzo in sight: as before, cache not read.
        assertEquals(Step.PROCEED, KoMuzoCacheGate.step(barred = false, diverted = false, muzoPinned = true, marked = false, heldByYouTube = never, holdsNothing = never))
        assertEquals(Step.PROCEED, KoMuzoCacheGate.step(barred = true, diverted = false, muzoPinned = false, marked = false, heldByYouTube = never, holdsNothing = never))
        // Its own entry: YouTube, the pin left to the shared entry whose Muzo bytes it continues.
        assertEquals(Step.YOUTUBE, KoMuzoCacheGate.step(barred = true, diverted = true, muzoPinned = true, marked = false, heldByYouTube = never, holdsNothing = never))
        assertEquals(Step.YOUTUBE, KoMuzoCacheGate.step(barred = true, diverted = true, muzoPinned = false, marked = false, heldByYouTube = never, holdsNothing = never))
        // Before: a live Muzo pin was served to the barred row (the 15-minute pin window).
        assertEquals(Step.REPIN, KoMuzoCacheGate.step(barred = true, diverted = false, muzoPinned = true, marked = false, heldByYouTube = { true }, holdsNothing = never))
        assertEquals(Step.REPIN, KoMuzoCacheGate.step(barred = true, diverted = false, muzoPinned = true, marked = false, heldByYouTube = { false }, holdsNothing = { true }))
        // Some other file's bytes: either answer splices, so the open fails.
        assertEquals(Step.REFUSE, KoMuzoCacheGate.step(barred = true, diverted = false, muzoPinned = true, marked = false, heldByYouTube = { false }, holdsNothing = { false }))
        // An upgrade entry whose parked stream is gone: re-resolved as before when no Muzo pin
        // is live (the walk asks Muzo nothing for a barred row); with one, neither file is its own.
        assertEquals(Step.PROCEED, KoMuzoCacheGate.step(barred = true, diverted = true, muzoPinned = false, marked = true, heldByYouTube = never, holdsNothing = never))
        assertEquals(Step.REFUSE, KoMuzoCacheGate.step(barred = true, diverted = false, muzoPinned = true, marked = true, heldByYouTube = never, holdsNothing = never))
        assertEquals(Step.REFUSE, KoMuzoCacheGate.step(barred = true, diverted = true, muzoPinned = true, marked = true, heldByYouTube = never, holdsNothing = never))
    }

    @Test
    fun `the cache key path skips and diverts Muzo copies for a barred row`() {
        val cache = source("playback/AudioCache.kt")
        val key = cache.substringAfter("private fun phoneKey(").substringBefore("private fun completeSibling(")
        assertHas(key, "com.music.bitchord.ko.KoMuzoCacheGate.barred(")
        assertHas(key, "spec.uri.getQueryParameter(com.music.bitchord.ko.KoMuzoRow.PARAM)")
        assertHas(key, "val skip: (String) -> Boolean = { barred && isMuzoCopy(it) }")
        assertHas(key, "completeUpgradeRendition(videoId, skip)", times = 2)
        assertHas(key, "completeSibling(videoId, it, skip)")
        assertHas(key, "completeSibling(videoId, videoId, skip)")
        assertHas(key, "}.let { com.music.bitchord.ko.KoMuzoCacheGate.keyFor(it, barred, ::isMuzoCopy) }")
        // The source-backed branch and the watch suffix are untouched.
        assertTrue(key.indexOf("KoMuzoCacheGate.keyFor(") < key.indexOf("spec.uri.takeIf { it.authority == \"source\" }"))

        val sibling = cache.substringAfter("private fun completeSibling(").substringBefore("private fun completeUpgradeRendition(")
        assertHas(sibling, "if (cache.getCachedSpans(preferred).isNotEmpty() && !skip(preferred)) return null")
        assertHas(sibling, ".filter { it != preferred && !skip(it) }")
        assertHas(sibling, "if (preferred != videoId && !skip(preferred)) return null")

        val copy = cache.substringAfter("private fun isMuzoCopy(").substringBefore("\n    }")
        assertHas(copy, "com.music.bitchord.ko.KoMuzoCacheGate.muzoServed(")
        assertHas(copy, "get(META_SERVED_SOURCE, null as String?)")

        val lossless = source("ko/KoLosslessCache.kt")
        val choice = lossless.substringAfter("fun completeUpgradeRendition(").substringBefore("private fun renditionCandidates(")
        assertHas(choice, "renditionCandidates(videoId, skip)")
        // A Muzo copy this play read is not kept for a barred row either.
        assertHas(choice, "?.takeUnless(skip) ?: chosen")
        assertHas(lossless, "refused = { isRefused(it) || skip(it) },")
    }

    @Test
    fun `a barred entry is never tagged as Muzo's`() {
        val cache = source("playback/AudioCache.kt")
        val record = cache.substringAfter("fun recordServed(").substringBefore("private fun originOf(")
        assertHas(record, "val youtubeOnly = com.music.bitchord.ko.KoMuzoCacheGate.isDiverted(key) && QualityUpgrade.cacheTag(spec.uri) == null")
        assertHas(record, "val servedSource = if (youtubeOnly) null else servedSourceOf(spec.uri, mediaId).identity")
        val served = cache.substringAfter("private fun servedSourceOf(").substringBefore("private data class ServedSource(")
        assertHas(served, "QualityUpgrade.forcedStream(uri)?.takeUnless(muzoBarred)")
        assertHas(served, "StreamChoice.of(mediaId)?.takeUnless(muzoBarred)")
    }

    @Test
    fun `the resolver gates the parked stream and the pin before serving`() {
        val service = source("playback/PlaybackService.kt")
        val resolver = service.substringAfter("val muzoBarredRow = com.music.bitchord.ko.KoMuzoCacheGate.barred(")
        val forced = resolver.indexOf("?.takeUnless { muzoBarredRow && com.music.bitchord.ko.KoMuzo.isMuzo(it) }")
        assertTrue("forced gate", forced >= 0)
        assertTrue(forced < resolver.indexOf("?.let { upgraded ->"))
        val expired = resolver.indexOf("StreamChoice.consumeExpired(videoId)")
        val gate = resolver.indexOf("if (muzoBarredRow) {")
        val splice = resolver.indexOf("KoCachedPrefixStart.refusesSplice(")
        val pinServed = resolver.indexOf("if (serving != null) {")
        assertTrue("step after the expiry discard", expired in 0 until gate)
        assertTrue("step before any pin is served", gate < splice && gate < pinServed)
        val block = resolver.substring(gate, splice)
        assertHas(block, "muzoPinned = serving != null && com.music.bitchord.ko.KoMuzo.isMuzo(serving)")
        assertHas(block, "diverted = com.music.bitchord.ko.KoMuzoCacheGate.isDiverted(muzoKey)")
        assertHas(block, "holdsNothing = { AudioCache.holdsNothing(muzoKey) }")
        assertHas(block, "if (repin) StreamChoice.remember(videoId, SourceStream(streamUrl, headers = headers), substituted = false)")
        assertHas(block, "Step.REFUSE ->")

        // The hq-ahead standby parks the id's pin only for a row it serves.
        val swap = source("ko/KoPlaybackLosslessSwap.kt")
            .substringAfter("internal fun MediaItem.koLosslessAheadItem(")
            .substringBefore("internal fun PlaybackService.koLogHqAhead(")
        val serves = swap.indexOf("if (!KoMuzo.servesUri(choice, uri)) return null")
        assertTrue("standby gate", serves >= 0)
        assertTrue(serves < swap.indexOf("QualityUpgrade.force(id, choice)"))
    }

    // ── MUZO-AUTOVER-1 ──────────────────────────────────────────────────

    @Test
    fun `a version installed over a video row is video-origin`() {
        // Music-only's raw late answer: YouTube's own ATV row, not marked video-origin.
        val answer = song()
        assertEquals("&at=1", KoMuzoRow.param(answer))
        // What the install now plays: the same row as every songVersion answer.
        val installed = answer.copy(isVideoOrigin = true)
        assertEquals("&at=0", KoMuzoRow.param(installed))
        assertEquals(KoMuzo.Row.VIDEO, KoMuzo.rowOf(installed))
        assertTrue(KoMuzoCacheGate.barred(installed.title, atOf(installed)))

        val controller = source("playback/SongVersionController.kt")
        val install = controller.substringAfter("private fun installSongVersionBeforeAudio(")
            .substringBefore("private fun ", "")
        assertHas(install, "resolved.copy(isVideoOrigin = true).toMediaItem(useDownloadedFile = !forceStream)")
        assertFalse(install.contains("resolved.toMediaItem("))
    }
}
