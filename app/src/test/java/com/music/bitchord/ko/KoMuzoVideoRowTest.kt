package com.music.bitchord.ko

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.SourceConfig
import com.music.bitchord.data.sources.SourceHealth
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.StreamFormat
import com.music.bitchord.data.sources.StreamRequest
import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [KO] muzo, user rule 11-30: no Muzo for a video song on any path. A music
 * video, a fan upload, a live take, a cover, a converted video row, a row whose
 * type is unknown and a saved file holding a video's sound get no lookup (no
 * credit) and no stream — not from the walk, not from the source directly, not
 * from a cached answer another row left behind.
 */
class KoMuzoVideoRowTest {

    private class FakeFetch : KoMuzoClient.Fetch {
        var calls = 0
        var code = 200

        override suspend fun get(url: String, headers: Map<String, String>): KoMuzoClient.Answer {
            calls += 1
            val id = url.substringAfter("id=")
            return KoMuzoClient.Answer(code, """{"format":"flac","url":"https://cdn.example/$id.flac"}""", 90)
        }
    }

    private val fetch = FakeFetch()
    private val source = KoMuzoSource(SourceConfig(id = CONFIG, kind = SourceKind.MUZO))
    private val saved = mutableMapOf<String, KoMuzo.Row>()
    private var covers = setOf<String>()

    private lateinit var savedBefore: (String) -> KoMuzo.Row?
    private lateinit var coverBefore: (TrackMatcher.Target) -> Boolean
    private lateinit var kindBefore: (String) -> SourceKind?

    @Before
    fun setUp() {
        SourceResolver.clearSearchAnswers()
        KoSourceCooldown.resetForTest()
        savedBefore = KoMuzo.savedRow
        coverBefore = KoMuzo.coverTitle
        kindBefore = KoMuzo.kindOf
        KoMuzo.client = KoMuzoClient(KEY, fetch, pause = {})
        KoMuzo.playingId = null
        KoMuzo.savedRow = { saved[it] }
        KoMuzo.coverTitle = { it.title in covers }
        KoMuzo.kindOf = { if (it == CONFIG) SourceKind.MUZO else null }
    }

    @After
    fun tearDown() {
        KoMuzo.client = null
        KoMuzo.playingId = null
        KoMuzo.savedRow = savedBefore
        KoMuzo.coverTitle = coverBefore
        KoMuzo.kindOf = kindBefore
        SourceResolver.clearSearchAnswers()
        KoSourceCooldown.resetForTest()
    }

    private fun song(
        id: String,
        title: String = "Flowers",
        isVideo: Boolean = false,
        isVideoOrigin: Boolean = isVideo,
        typeUnknown: Boolean = false,
        musicVideoType: String? = null,
        isEpisode: Boolean = false,
        originalTitle: String? = null,
        coverSinger: String? = null,
    ) = Song(
        videoId = id,
        title = title,
        artist = "Miley Cyrus",
        thumbnailUrl = null,
        durationText = "3:20",
        isVideo = isVideo,
        isEpisode = isEpisode,
        typeUnknown = typeUnknown,
        isVideoOrigin = isVideoOrigin,
        musicVideoType = musicVideoType,
        originalTitle = originalTitle,
        coverSinger = coverSinger,
    )

    private suspend fun walk(target: TrackMatcher.Target) =
        SourceResolver.matchAndStreamForKo(source, target, StreamRequest.Lossless)

    private fun skips(id: String) = TrackLog.everything().count { "muzo: skipped video row $id" in it }

    @Test
    fun `no video row gets a lookup or a stream from the walk or the source`() = runBlocking {
        val rows = listOf(
            song("omvRow00001", isVideo = true, musicVideoType = "MUSIC_VIDEO_TYPE_OMV"),
            // Rebuilt from storage with the video flag lost: the type still says video.
            song("omvLost0001", musicVideoType = "MUSIC_VIDEO_TYPE_OMV"),
            song("ugcRow00001", isVideo = true, musicVideoType = "MUSIC_VIDEO_TYPE_UGC"),
            song("ugcLost0001", musicVideoType = "MUSIC_VIDEO_TYPE_UGC"),
            // A live take or any other upload played as video.
            song("liveRow0001", isVideo = true),
            // A converted catalogue row keeps its video origin.
            song("originRow01", isVideoOrigin = true),
            song("unknownRow1", typeUnknown = true),
            song("coverRow001", originalTitle = "Flowers", coverSinger = "Someone"),
            song("episodeRow1", isEpisode = true),
        )
        for (row in rows) {
            assertFalse(row.videoId, KoMuzoRow.audioTrack(row) == true)
            val outcome = walk(TrackMatcher.targetOf(row))
            assertNull(row.videoId, outcome.stream)
            assertEquals(row.videoId, "video", outcome.verdict)
            assertNull(row.videoId, source.stream(row.videoId, StreamRequest.Lossless))
        }
        assertEquals(0, fetch.calls)
    }

    @Test
    fun `a target that does not say it is an audio track gets nothing`() = runBlocking {
        // An old playback URI carries no `at`: unknown, so no Muzo.
        val old = TrackMatcher.Target("Flowers", "Miley Cyrus", durationSec = 200, youtubeId = "oldUri00001")
        assertNull(walk(old).stream)
        // A source-backed row has no YouTube id of its own.
        val packed = TrackMatcher.Target("Flowers", "Miley Cyrus", audioTrack = true)
        assertNull(walk(packed).stream)
        assertEquals(0, fetch.calls)
    }

    @Test
    fun `a saved file holding a video's sound, or a legacy record, is never upgraded`() = runBlocking {
        val markedVideo = song("savedVideo1", musicVideoType = "MUSIC_VIDEO_TYPE_ATV")
        val legacy = song("savedLegacy", musicVideoType = "MUSIC_VIDEO_TYPE_ATV")
        saved[markedVideo.videoId] = KoMuzo.Row.VIDEO
        saved[legacy.videoId] = KoMuzo.Row.UNKNOWN
        assertEquals(KoMuzo.Row.VIDEO, KoMuzo.rowOf(markedVideo))
        assertEquals(KoMuzo.Row.UNKNOWN, KoMuzo.rowOf(legacy))
        assertNull(walk(TrackMatcher.targetOf(markedVideo)).stream)
        assertNull(walk(TrackMatcher.targetOf(legacy)).stream)
        assertEquals(0, fetch.calls)
    }

    @Test
    fun `a cover title is a video row even without the cover fields`() = runBlocking {
        covers = setOf("Flowers (cover)")
        // Typed as an audio track, so only the cover title can refuse it.
        val upload = song("coverTitle1", title = "Flowers (cover)", musicVideoType = "MUSIC_VIDEO_TYPE_ATV")
        assertEquals(KoMuzo.Row.VIDEO, KoMuzo.rowOf(upload))
        assertNull(walk(TrackMatcher.targetOf(upload)).stream)
        assertEquals(0, fetch.calls)
    }

    @Test
    fun `an audio track row is looked up by its own id and carries the bearer`() = runBlocking {
        val track = song(AUDIO_ID, musicVideoType = "MUSIC_VIDEO_TYPE_ATV")
        val outcome = walk(TrackMatcher.targetOf(track))
        val stream = outcome.stream
        assertNotNull(stream)
        assertEquals("match", outcome.verdict)
        assertEquals("Bearer $KEY", stream!!.headers["Authorization"])
        assertEquals(AUDIO_ID, stream.trackId)
        assertEquals(CONFIG, stream.sourceConfigId)
        assertEquals("https://cdn.example/$AUDIO_ID.flac", stream.url)
        assertEquals(1, fetch.calls)
        assertFalse(stream.toString().contains(KEY))

        // [KO] video guard round: a row with no type stated is not known to be an
        // audio track (rebuilt rows lose the video flag), so it gets no lookup.
        assertNull(walk(TrackMatcher.targetOf(song("plainSong01"))).stream)
        assertEquals(1, fetch.calls)
    }

    @Test
    fun `a video row never reuses the file an audio row's lookup cached under the same id`() = runBlocking {
        val track = song(SHARED_ID, musicVideoType = "MUSIC_VIDEO_TYPE_ATV")
        assertNotNull(walk(TrackMatcher.targetOf(track)).stream)
        assertEquals(1, fetch.calls)

        val asVideo = song(SHARED_ID, isVideo = true, musicVideoType = "MUSIC_VIDEO_TYPE_OMV")
        val outcome = walk(TrackMatcher.targetOf(asVideo))
        assertNull(outcome.stream)
        assertEquals("video", outcome.verdict)
        // The refusal reaches the source itself: the cached answer is not handed out.
        assertNull(source.stream(SHARED_ID, StreamRequest.Lossless))
        assertEquals(1, fetch.calls)
    }

    @Test
    fun `the skip is logged once per row`() = runBlocking {
        val row = song("logOnce0001", isVideo = true, musicVideoType = "MUSIC_VIDEO_TYPE_OMV")
        walk(TrackMatcher.targetOf(row))
        walk(TrackMatcher.targetOf(row))
        source.stream(row.videoId, StreamRequest.Lossless)
        assertEquals(1, skips(row.videoId))
    }

    @Test
    fun `a remembered or stored Muzo stream serves only its own audio row`() {
        val audio = TrackMatcher.targetOf(song(AUDIO_ID, musicVideoType = "MUSIC_VIDEO_TYPE_ATV"))
        val other = TrackMatcher.targetOf(song("otherId0001", musicVideoType = "MUSIC_VIDEO_TYPE_ATV"))
        val video = TrackMatcher.targetOf(song(AUDIO_ID, isVideo = true, musicVideoType = "MUSIC_VIDEO_TYPE_OMV"))
        val muzo = requireNotNull(KoMuzo.client!!.streamOf(AUDIO_ID, "https://cdn.example/a.flac", CONFIG, StreamRequest.Lossless))
        // Named by its config only (a header-less copy) is still Muzo's.
        val byConfig = SourceStream(url = "https://cdn.example/a.flac", sourceConfigId = CONFIG, trackId = AUDIO_ID)
        val addon = SourceStream(url = "https://addon.example/a.flac", format = StreamFormat("flac"), sourceConfigId = "addon")

        assertTrue(KoMuzo.servesRow(muzo, audio))
        assertFalse(KoMuzo.servesRow(muzo, other))
        assertFalse(KoMuzo.servesRow(muzo, video))
        assertFalse(KoMuzo.servesRow(byConfig, video))
        assertTrue(KoMuzo.servesRow(addon, video))
    }

    @Test
    fun `a verified download pair from Muzo is refused for a video row`() {
        val audio = song(AUDIO_ID, musicVideoType = "MUSIC_VIDEO_TYPE_ATV")
        val video = song(AUDIO_ID, isVideo = true, musicVideoType = "MUSIC_VIDEO_TYPE_OMV")
        assertTrue(KoMuzo.pairAllowed(audio, CONFIG, AUDIO_ID))
        assertFalse(KoMuzo.pairAllowed(video, CONFIG, AUDIO_ID))
        assertFalse(KoMuzo.pairAllowed(audio, CONFIG, "otherId0001"))
        assertTrue(KoMuzo.pairAllowed(video, "addon", "anything"))
    }

    @Test
    fun `a failed lookup is inconclusive so a later pass may ask again`() = runBlocking {
        fetch.code = 503
        val outcome = walk(TrackMatcher.targetOf(song("failRow0001", musicVideoType = "MUSIC_VIDEO_TYPE_ATV")))
        assertNull(outcome.stream)
        assertEquals("error", outcome.verdict)
        assertFalse(outcome.conclusive)
        assertEquals(3, fetch.calls)
    }

    @Test
    fun `without a key Muzo answers nothing and makes no call`() = runBlocking {
        KoMuzo.client = null
        assertFalse(KoMuzo.offered())
        assertTrue(KoMuzo.health() is SourceHealth.Rejected)
        val outcome = walk(TrackMatcher.targetOf(song("noKeyRow001", musicVideoType = "MUSIC_VIDEO_TYPE_ATV")))
        assertNull(outcome.stream)
        assertEquals("none", outcome.verdict)
        assertNull(source.stream("noKeyRow001", StreamRequest.Lossless))
        assertEquals(0, fetch.calls)
    }

    @Test
    fun `any other source is searched as before`() = runBlocking {
        val other = object : com.music.bitchord.data.sources.MusicSource {
            override val configId = "addon"
            override val kind = SourceKind.ADDON
            override val displayName = "addon"
            override suspend fun health() = SourceHealth.Ok()
            override suspend fun search(
                query: String,
                limit: Int,
                waitForAll: Boolean,
                request: StreamRequest?,
                target: TrackMatcher.Target?,
            ): List<Song> = emptyList()
            override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? = null
        }
        assertNull(KoMuzo.identityOutcome(other, TrackMatcher.targetOf(song(AUDIO_ID)), StreamRequest.Lossless))
    }

    private companion object {
        const val KEY = "test-muzo-marker-0002"
        const val CONFIG = "muzo-config"
        const val AUDIO_ID = "audioRow001"
        const val SHARED_ID = "sharedRow01"
    }
}
