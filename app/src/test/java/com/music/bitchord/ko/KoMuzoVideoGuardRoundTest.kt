package com.music.bitchord.ko

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.listentogether.PartyTrack
import com.music.bitchord.data.model.EntityType
import com.music.bitchord.data.model.SearchHistoryEntity
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.toSong
import com.music.bitchord.data.settings.DownloadQuality
import com.music.bitchord.data.sources.HqTier
import com.music.bitchord.data.sources.SourceConfig
import com.music.bitchord.data.sources.SourceHealth
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.StreamFormat
import com.music.bitchord.data.sources.StreamRequest
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.data.stats.TrackEntry
import com.music.bitchord.data.taste.LocalTrack
import com.music.bitchord.data.taste.asSong
import com.music.bitchord.download.DownloadJobCodec
import com.music.bitchord.download.Downloads
import com.music.bitchord.download.PendingDownload
import com.music.bitchord.download.SavedSongMetadata
import com.music.bitchord.ko.downloads.HqDownloadSource
import com.music.bitchord.ko.downloads.KoDownloadPipeline
import com.music.bitchord.ko.downloads.KoDownloadRecords
import com.music.bitchord.playback.toSong
import com.music.bitchord.testutil.FakeContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * [KO] muzo, user rule 11-30, video guard round: no Muzo for a video song on
 * any path, and "unknown" means no Muzo. Every case drives the production
 * entry point (the walk, the download route, the memo, the source, the client)
 * with rows as the real rebuilders and download records produce them.
 */
class KoMuzoVideoGuardRoundTest {

    private class FakeFetch : KoMuzoClient.Fetch {
        val ids = mutableListOf<String>()
        override suspend fun get(url: String, headers: Map<String, String>): KoMuzoClient.Answer {
            val id = url.substringAfter("id=")
            synchronized(ids) { ids += id }
            return KoMuzoClient.Answer(200, """{"format":"flac","url":"https://cdn.example/$id.flac"}""", 90)
        }
    }

    private val fetch = FakeFetch()
    private val source = KoMuzoSource(SourceConfig(id = CONFIG, kind = SourceKind.MUZO))

    private lateinit var savedBefore: (String) -> KoMuzo.Row?
    private lateinit var coverBefore: (TrackMatcher.Target) -> Boolean
    private lateinit var kindBefore: (String) -> SourceKind?
    private lateinit var savedMapBefore: Map<String, String>
    private lateinit var metaBefore: Map<String, SavedSongMetadata>

    @Before
    fun setUp() {
        SourceResolver.clearSearchAnswers()
        KoSourceCooldown.resetForTest()
        savedBefore = KoMuzo.savedRow
        coverBefore = KoMuzo.coverTitle
        kindBefore = KoMuzo.kindOf
        savedMapBefore = Downloads.savedValue()
        metaBefore = Downloads.savedMetadataValue()
        Downloads.setSaved(emptyMap())
        Downloads.setSavedMetadata(emptyMap())
        KoMuzo.client = KoMuzoClient(KEY, fetch, pause = {})
        KoMuzo.playingId = null
        // The production saved-row and cover readers stay in place; only the
        // registry (empty in a JVM test) is told which config is Muzo.
        KoMuzo.kindOf = { if (it == CONFIG) SourceKind.MUZO else null }
    }

    @After
    fun tearDown() {
        KoMuzo.client = null
        KoMuzo.playingId = null
        KoMuzo.savedRow = savedBefore
        KoMuzo.coverTitle = coverBefore
        KoMuzo.kindOf = kindBefore
        Downloads.setSaved(savedMapBefore)
        Downloads.setSavedMetadata(metaBefore)
        SourceResolver.clearSearchAnswers()
        KoSourceCooldown.resetForTest()
    }

    private fun song(
        id: String,
        title: String = "Flowers",
        artist: String = "Miley Cyrus",
        isVideo: Boolean = false,
        isVideoOrigin: Boolean = isVideo,
        typeUnknown: Boolean = false,
        musicVideoType: String? = null,
        isEpisode: Boolean = false,
        coverSinger: String? = null,
        videoRadio: Boolean = false,
    ) = Song(
        videoId = id,
        title = title,
        artist = artist,
        thumbnailUrl = null,
        durationText = "3:20",
        isVideo = isVideo,
        isEpisode = isEpisode,
        typeUnknown = typeUnknown,
        isVideoOrigin = isVideoOrigin,
        musicVideoType = musicVideoType,
        coverSinger = coverSinger,
        videoRadio = videoRadio,
    )

    private fun walk(song: Song) = runBlocking {
        SourceResolver.matchAndStreamForKo(source, TrackMatcher.targetOf(song), StreamRequest.Lossless)
    }

    private fun record(
        id: String,
        uri: String,
        title: String = "Flowers",
        isVideo: Boolean? = false,
        soundSource: String? = null,
        type: String? = null,
    ) = SavedSongMetadata(
        videoId = id,
        title = title,
        artist = "Miley Cyrus",
        durationText = "3:20",
        uri = uri,
        isVideo = isVideo,
        soundSourceVideoId = soundSource,
        musicVideoType = type,
    )

    private fun refusedRoute(track: Song, trackId: String): String? = runBlocking {
        runCatching {
            KoDownloadPipeline.routeForVerified(
                FakeContext.create(),
                track,
                DownloadQuality.LOSSLESS,
                HqDownloadSource(sourceConfigId = CONFIG, trackId = trackId, tier = HqTier.HI_RES_24_88),
            )
        }.exceptionOrNull()?.message
    }

    // ── Rows rebuilt without their type (L1, L2/P-STATS-1, L4/P-PARTY-1, L5/P-HIST-1, L7, L8, L10, T-REBUILD-1) ──

    @Test
    fun `a row rebuilt from a store that lost its type gets no lookup`() {
        val rebuilt = listOf(
            // Replay / recents / smart playlists: a row recorded before the type was kept.
            TrackEntry(id = "statsLegacy", title = "Flowers", artist = "Miley Cyrus", durationText = "3:20", isVideo = false).asSong(),
            // Search history.
            SearchHistoryEntity(
                id = "historyRow1",
                title = "Flowers",
                subtitle = "Miley Cyrus",
                artworkUrl = null,
                entityType = EntityType.TRACK,
                isVideo = false,
            ).toSong()!!,
            // A party guest's queue: the wire model has no type.
            PartyTrack(videoId = "partyGuest1", title = "Flowers", artist = "Miley Cyrus", durationMs = 200_000L).toSong(),
            // Taste pool / autoplay top-up from the local store.
            LocalTrack(videoId = "tasteRow001", title = "Flowers", artist = "Miley Cyrus", durationText = "3:20", isVideo = false).asSong(),
            // A bare external controller item, a youtube.com web row, a link.
            Song(videoId = "bareItem001", title = "Flowers", artist = "Miley Cyrus", thumbnailUrl = null, durationText = "3:20"),
        )
        for (row in rebuilt) {
            assertNull(row.videoId, KoMuzoRow.audioTrack(row))
            assertEquals(row.videoId, "", KoMuzoRow.param(row))
            val outcome = walk(row)
            assertNull(row.videoId, outcome.stream)
            assertEquals(row.videoId, "video", outcome.verdict)
            assertFalse(row.videoId, KoMuzo.pairAllowed(row, CONFIG, row.videoId))
        }
        assertEquals(emptyList<String>(), fetch.ids)
    }

    @Test
    fun `a Replay row recorded from a typed audio row keeps Muzo, a cover byline does not`() {
        val typed = TrackEntry(
            id = "statsTyped1",
            title = "Flowers",
            artist = "Miley Cyrus",
            durationText = "3:20",
            isVideo = false,
            type = ATV,
        ).asSong()
        assertEquals(true, KoMuzoRow.audioTrack(typed))
        assertNotNull(walk(typed).stream)
        assertEquals(listOf("statsTyped1"), fetch.ids)

        val cover = TrackEntry(
            id = "statsCover1",
            title = "Flowers",
            artist = "Miley Cyrus · 가수 커버",
            isVideo = null,
            type = ATV,
        ).asSong()
        assertFalse(KoMuzoRow.audioTrack(cover) == true)
        assertNull(walk(cover).stream)
        assertEquals(1, fetch.ids.size)
    }

    // ── Download records (L3, DL-2, T-SAVED-1, DL-1) ──

    @Test
    fun `the song-version alias of a saved music video is a video row on every route`() {
        val uri = "content://downloads/mv.m4a"
        Downloads.setSaved(mapOf(MV_ID to uri, ALIAS_ID to uri))
        Downloads.setSavedMetadata(
            mapOf(
                MV_ID to record(MV_ID, uri, title = "Flowers (Official Video)", isVideo = true, soundSource = ALIAS_ID, type = OMV),
                // Written from the fetched song version: its own id, isVideo=false, even an audio type.
                ALIAS_ID to record(ALIAS_ID, uri, soundSource = ALIAS_ID, type = ATV),
            ),
        )
        // As the library upgrade and the song menu rebuild it.
        val alias = KoDownloadRecords.savedSongFor(ALIAS_ID)!!
        assertEquals(KoMuzo.Row.VIDEO, KoMuzo.rowOf(alias))
        assertEquals(KoMuzo.Row.VIDEO, KoMuzo.rowOf(song(ALIAS_ID, musicVideoType = ATV)))
        assertFalse(KoMuzo.pairAllowed(alias, CONFIG, ALIAS_ID))
        assertEquals(REFUSAL, refusedRoute(alias, ALIAS_ID))
        assertNull(walk(alias).stream)
        assertEquals(KoMuzo.Row.VIDEO, KoMuzo.rowOf(song(MV_ID, musicVideoType = ATV)))
        assertEquals(emptyList<String>(), fetch.ids)
    }

    @Test
    fun `a file filed under an id with no record is not known to be audio`() {
        val uri = "content://downloads/orphan.m4a"
        Downloads.setSaved(mapOf(ORPHAN_ID to uri, "orphanOther" to uri))
        Downloads.setSavedMetadata(mapOf(ORPHAN_ID to record(ORPHAN_ID, uri, type = ATV)))
        assertEquals(KoMuzo.Row.UNKNOWN, KoMuzo.rowOf(song(ORPHAN_ID, musicVideoType = ATV)))
        assertEquals(emptyList<String>(), fetch.ids)
    }

    @Test
    fun `a saved video recorded as not a video is no audio row after the rebuild`() {
        val uri = "content://downloads/square.m4a"
        Downloads.setSaved(mapOf(SQUARE_ID to uri))
        // recordedIsVideo missed a square-art music video (or a converted row):
        // isVideo=false, and the record keeps no type for a row that was no audio track.
        assertNull(KoMuzoRow.storedType(song(SQUARE_ID, musicVideoType = OMV)))
        assertNull(KoMuzoRow.storedType(song(SQUARE_ID, isVideoOrigin = true, musicVideoType = ATV)))
        Downloads.setSavedMetadata(mapOf(SQUARE_ID to record(SQUARE_ID, uri, isVideo = false)))
        val rebuilt = KoDownloadRecords.savedSongFor(SQUARE_ID)!!
        assertEquals(KoMuzo.Row.UNKNOWN, KoMuzo.rowOf(rebuilt))
        assertFalse(KoMuzo.pairAllowed(rebuilt, CONFIG, SQUARE_ID))
        assertEquals(REFUSAL, refusedRoute(rebuilt, SQUARE_ID))
        assertNull(walk(rebuilt).stream)
        assertEquals(emptyList<String>(), fetch.ids)
    }

    @Test
    fun `a saved audio track keeps its type through the rebuild, an untyped one does not`() {
        Downloads.setSaved(mapOf(LONE_ID to "content://downloads/lone.flac", UNTYPED_ID to "content://downloads/untyped.flac"))
        Downloads.setSavedMetadata(
            mapOf(
                LONE_ID to record(LONE_ID, "content://downloads/lone.flac", type = ATV),
                UNTYPED_ID to record(UNTYPED_ID, "content://downloads/untyped.flac"),
            ),
        )
        val lone = KoDownloadRecords.savedSongFor(LONE_ID)!!
        assertEquals(ATV, lone.musicVideoType)
        assertEquals(KoMuzo.Row.AUDIO, KoMuzo.rowOf(lone))
        assertTrue(KoMuzo.pairAllowed(lone, CONFIG, LONE_ID))

        val untyped = KoDownloadRecords.savedSongFor(UNTYPED_ID)!!
        assertEquals(KoMuzo.Row.UNKNOWN, KoMuzo.rowOf(untyped))
        assertFalse(KoMuzo.pairAllowed(untyped, CONFIG, UNTYPED_ID))
        assertEquals(REFUSAL, refusedRoute(untyped, UNTYPED_ID))
    }

    // ── The verified-pair download route (T-PAIR-1, B) ──

    @Test
    fun `the verified download route refuses every kind of video row before any call`() {
        val refused = listOf(
            song(PAIR_ID, isVideo = true, musicVideoType = OMV),
            song(PAIR_ID, isVideo = true, musicVideoType = "MUSIC_VIDEO_TYPE_UGC"),
            song(PAIR_ID, musicVideoType = "MUSIC_VIDEO_TYPE_UGC"),
            // A live take or any upload played as video.
            song(PAIR_ID, isVideo = true),
            // A converted video row, even though the catalogue typed its id ATV.
            song(PAIR_ID, isVideoOrigin = true, musicVideoType = ATV),
            song(PAIR_ID, typeUnknown = true),
            song(PAIR_ID),
            song(PAIR_ID, coverSinger = "Someone", musicVideoType = ATV),
            song(PAIR_ID, isEpisode = true),
            // A video-radio pick (B).
            song(PAIR_ID, musicVideoType = ATV, videoRadio = true),
        )
        for (row in refused) {
            assertFalse(row.toString(), KoMuzo.pairAllowed(row, CONFIG, PAIR_ID))
            assertEquals(row.toString(), REFUSAL, refusedRoute(row, PAIR_ID))
        }
        assertTrue(KoMuzo.pairAllowed(song(PAIR_ID, musicVideoType = ATV), CONFIG, PAIR_ID))
        assertEquals(emptyList<String>(), fetch.ids)
    }

    @Test
    fun `a video-radio pick gets no lookup from the walk`() {
        val pick = song("radioPick01", musicVideoType = ATV, videoRadio = true)
        assertEquals("video", walk(pick).verdict)
        assertNull(kotlinx.coroutines.runBlocking { source.stream(pick.videoId, StreamRequest.Lossless) })
        assertEquals(emptyList<String>(), fetch.ids)
    }

    @Test
    fun `a download resumed from the journal keeps every flag that says it is no audio track`() {
        listOf(
            song("radioPick02", musicVideoType = ATV, videoRadio = true),
            song("unknownRow1", musicVideoType = ATV, typeUnknown = true),
            song("convertRow1", musicVideoType = ATV, isVideoOrigin = true),
            song("coverRow001", musicVideoType = ATV, coverSinger = "Someone"),
        ).forEach { row ->
            val journal = DownloadJobCodec.encode(listOf(PendingDownload.from(row, from = null)))
            val resumed = DownloadJobCodec.decode(journal).single().toSong()
            assertFalse(row.videoId, KoMuzoRow.audioTrack(resumed) == true)
            assertNull(row.videoId, walk(resumed).stream)
        }
        assertEquals(emptyList<String>(), fetch.ids)
    }

    // ── Cover reading (T-COVER-1) ──

    @Test
    fun `the production cover reader hears a cover title and a cover byline`() {
        assertEquals(KoMuzo.Row.VIDEO, KoMuzo.rowOf(song("coverTtl001", title = "Flowers (cover)", musicVideoType = ATV)))
        assertEquals(KoMuzo.Row.VIDEO, KoMuzo.rowOf(song("coverByln01", artist = "Miley Cyrus · 가수 커버", musicVideoType = ATV)))
        assertEquals(KoMuzo.Row.AUDIO, KoMuzo.rowOf(song("plainAtv001", musicVideoType = ATV)))
        assertEquals(emptyList<String>(), fetch.ids)
    }

    // ── Remembered originals (T-MEMO-1) ──

    @Test
    fun `a remembered Muzo original never serves a row with the same title that is not that audio row`() {
        val atv = song(MEMO_ID, musicVideoType = ATV)
        val muzo = requireNotNull(KoMuzo.client!!.streamOf(MEMO_ID, "https://cdn.example/memo.flac", CONFIG, StreamRequest.Lossless))
        SourceResolver.rememberOriginal(TrackMatcher.targetOf(atv), muzo)
        assertNotNull(SourceResolver.rememberedOriginal(TrackMatcher.targetOf(atv)))

        listOf(
            song(MEMO_ID, isVideoOrigin = true, musicVideoType = ATV),
            song(MEMO_ID, typeUnknown = true),
            song(MEMO_ID),
            song(MEMO_ID, musicVideoType = ATV, videoRadio = true),
            song("memoOther01", musicVideoType = ATV),
        ).forEach { row ->
            assertNull(row.toString(), SourceResolver.rememberedOriginal(TrackMatcher.targetOf(row)))
        }
        // An old playback URI with no `at`.
        assertNull(SourceResolver.rememberedOriginal(TrackMatcher.targetOf(atv).copy(audioTrack = null)))
        assertEquals(emptyList<String>(), fetch.ids)
    }

    @Test
    fun `a parked Muzo file is offered only to a queue item that is its audio row`() {
        val muzo = requireNotNull(KoMuzo.client!!.streamOf(MEMO_ID, "https://cdn.example/memo.flac", CONFIG, StreamRequest.Lossless))
        val addon = SourceStream(url = "https://addon.example/a.flac", format = StreamFormat("flac"), sourceConfigId = "addon")
        assertFalse(KoMuzo.servesUri(muzo, null))
        assertTrue(KoMuzo.servesUri(addon, null))
    }

    // ── The source and the client (MUZO-CR-2, QUOTA-4, 401 health) ──

    @Test
    fun `an allowed download pair may be served, an unvouched id is not and is no video skip`() = runBlocking {
        val row = song(VOUCH_ID, musicVideoType = ATV)
        assertTrue(KoMuzo.pairAllowed(row, CONFIG, VOUCH_ID))
        assertNotNull(source.stream(VOUCH_ID, StreamRequest.Lossless))
        assertEquals(listOf(VOUCH_ID), fetch.ids)

        assertNull(source.stream(UNVOUCHED_ID, StreamRequest.Lossless))
        assertEquals(0, TrackLog.everything().count { "muzo: skipped video row $UNVOUCHED_ID" in it })
        assertEquals(1, fetch.ids.size)
    }

    @Test
    fun `a retry after a server error stops once another lookup was refused the key`() = runBlocking {
        val calls = mutableListOf<String>()
        lateinit var client: KoMuzoClient
        val refusing = object : KoMuzoClient.Fetch {
            override suspend fun get(url: String, headers: Map<String, String>): KoMuzoClient.Answer {
                val id = url.substringAfter("id=")
                synchronized(calls) { calls += id }
                return if (id == REFUSED_ID) KoMuzoClient.Answer(401, null, null) else KoMuzoClient.Answer(503, null, 90)
            }
        }
        // Between the retries of one lookup, another walk's lookup is refused the key.
        client = KoMuzoClient(
            KEY,
            refusing,
            pause = { client.entry(REFUSED_ID, StreamRequest.Lossless, KoMuzoClient.Purpose.PLAYING) },
        )
        client.vouch(RETRY_ID)
        client.vouch(REFUSED_ID)
        KoMuzo.client = client
        assertTrue(KoMuzo.health() is SourceHealth.Ok)

        val first = try {
            client.entry(RETRY_ID, StreamRequest.Lossless, KoMuzoClient.Purpose.PLAYING)
        } catch (e: IOException) {
            throw AssertionError("the retry went on after the key was refused", e)
        }
        assertNull(first)
        assertEquals(listOf(RETRY_ID, REFUSED_ID), calls)

        // The source reports itself unusable, and nothing is sent again.
        assertTrue(KoMuzo.health() is SourceHealth.Rejected)
        assertNull(client.entry(RETRY_ID, StreamRequest.Lossless, KoMuzoClient.Purpose.PLAYING))
        assertEquals(2, calls.size)
    }

    private companion object {
        const val KEY = "test-muzo-marker-0003"
        const val CONFIG = "muzo-config"
        const val ATV = "MUSIC_VIDEO_TYPE_ATV"
        const val OMV = "MUSIC_VIDEO_TYPE_OMV"
        const val REFUSAL = "동영상 곡에는 Muzo 음원을 쓰지 않습니다"
        const val MV_ID = "mvUpload001"
        const val ALIAS_ID = "aliasAtv001"
        const val ORPHAN_ID = "orphanAlias"
        const val SQUARE_ID = "squareMv001"
        const val LONE_ID = "loneAtv0001"
        const val UNTYPED_ID = "untypedDl01"
        const val PAIR_ID = "pairRow0001"
        const val MEMO_ID = "memoRow0001"
        const val VOUCH_ID = "vouchRow001"
        const val UNVOUCHED_ID = "unvouched01"
        const val RETRY_ID = "retryRow001"
        const val REFUSED_ID = "refusedKey1"
    }
}
