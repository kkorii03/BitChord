package com.music.bitchord.ko

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.TrackMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [KO] muzo, user rule 11-30: only a row positively known to be an audio track
 * may ever be asked about on Muzo. Everything else, including a row whose type
 * is not known, reads as "no Muzo" on the playback URI and on the match target.
 */
class KoMuzoRowTest {

    private fun song(
        id: String = "NnRjwEhFU70",
        isVideo: Boolean = false,
        isVideoOrigin: Boolean = isVideo,
        typeUnknown: Boolean = false,
        musicVideoType: String? = null,
        isEpisode: Boolean = false,
        originalTitle: String? = null,
        coverSinger: String? = null,
        coverOriginalArtist: String? = null,
    ) = Song(
        videoId = id,
        title = "Flowers",
        artist = "Miley Cyrus",
        thumbnailUrl = null,
        isVideo = isVideo,
        isEpisode = isEpisode,
        typeUnknown = typeUnknown,
        isVideoOrigin = isVideoOrigin,
        musicVideoType = musicVideoType,
        originalTitle = originalTitle,
        coverSinger = coverSinger,
        coverOriginalArtist = coverOriginalArtist,
    )

    @Test
    fun `audio tracks are the ATV rows only`() {
        assertEquals(true, KoMuzoRow.audioTrack(song(musicVideoType = "MUSIC_VIDEO_TYPE_ATV")))
        assertEquals("&at=1", KoMuzoRow.param(song(musicVideoType = "MUSIC_VIDEO_TYPE_ATV")))
    }

    @Test
    fun `a row that states no type is not known to be an audio track`() {
        // [KO] video guard round: a row rebuilt from storage, a link, a party guest
        // or a youtube.com page loses the type (and sometimes the video flag).
        assertNull(KoMuzoRow.audioTrack(song()))
        assertEquals("", KoMuzoRow.param(song()))
        assertNull(TrackMatcher.targetOf(song()).audioTrack)
    }

    @Test
    fun `a video-radio pick is not an audio track even with an ATV type`() {
        val pick = song(musicVideoType = "MUSIC_VIDEO_TYPE_ATV").copy(videoRadio = true)
        assertEquals(false, KoMuzoRow.audioTrack(pick))
        assertEquals("&at=0", KoMuzoRow.param(pick))
    }

    @Test
    fun `a store keeps the audio type only for a real audio row`() {
        val atv = "MUSIC_VIDEO_TYPE_ATV"
        assertEquals(atv, KoMuzoRow.storedType(song(musicVideoType = atv)))
        assertNull(KoMuzoRow.storedType(song(musicVideoType = atv, isVideoOrigin = true)))
        assertNull(KoMuzoRow.storedType(song(musicVideoType = atv, coverSinger = "Someone")))
        assertNull(KoMuzoRow.storedType(song(musicVideoType = atv, typeUnknown = true)))
        assertNull(KoMuzoRow.storedType(song(musicVideoType = atv).copy(videoRadio = true)))
        // A video type is not kept: the rebuilt row is no Muzo without it, and
        // other readers of the type must not see it on rows they never did.
        assertNull(KoMuzoRow.storedType(song(isVideo = true, musicVideoType = "MUSIC_VIDEO_TYPE_OMV")))
        assertNull(KoMuzoRow.storedType(song(musicVideoType = "MUSIC_VIDEO_TYPE_OMV")))
        assertNull(KoMuzoRow.storedType(song()))
        assertEquals(atv, KoMuzoRow.audioEvidence(atv))
        assertNull(KoMuzoRow.audioEvidence("MUSIC_VIDEO_TYPE_OMV"))
        assertNull(KoMuzoRow.audioEvidence(null))
    }

    @Test
    fun `videos, covers, episodes and converted rows are not`() {
        listOf(
            song(isVideo = true),
            song(isVideo = true, musicVideoType = "MUSIC_VIDEO_TYPE_OMV"),
            song(musicVideoType = "MUSIC_VIDEO_TYPE_OMV"),
            song(musicVideoType = "MUSIC_VIDEO_TYPE_UGC"),
            song(musicVideoType = "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"),
            song(isVideoOrigin = true),
            song(isEpisode = true),
            song(originalTitle = "Flowers"),
            song(coverSinger = "Someone"),
            song(coverOriginalArtist = "Miley Cyrus"),
            // A known video stays a video even when the type flag is also unknown.
            song(isVideo = true, typeUnknown = true),
        ).forEach {
            assertEquals(it.toString(), false, KoMuzoRow.audioTrack(it))
            assertEquals("&at=0", KoMuzoRow.param(it))
        }
    }

    @Test
    fun `an unknown type is not an audio track and adds nothing to the URI`() {
        assertNull(KoMuzoRow.audioTrack(song(typeUnknown = true)))
        assertEquals("", KoMuzoRow.param(song(typeUnknown = true)))
    }

    @Test
    fun `the URI flag reads back, and a missing one is unknown`() {
        assertEquals(true, KoMuzoRow.audioTrackParam("1"))
        assertEquals(false, KoMuzoRow.audioTrackParam("0"))
        assertNull(KoMuzoRow.audioTrackParam(null))
        assertNull(KoMuzoRow.audioTrackParam("yes"))
    }

    @Test
    fun `the lookup key is the row's own YouTube id only`() {
        assertEquals("NnRjwEhFU70", KoMuzoRow.youtubeIdOf(song()))
        // A source-backed row packs another catalogue's key into videoId.
        assertNull(KoMuzoRow.youtubeIdOf(song(id = "source:addon:12345")))
        assertNull(KoMuzoRow.youtubeId("short"))
        assertNull(KoMuzoRow.youtubeId("NnRjwEhFU70&x"))
    }

    @Test
    fun `the match target carries the id and the audio flag`() {
        val target = TrackMatcher.targetOf(song(musicVideoType = "MUSIC_VIDEO_TYPE_ATV"))
        assertEquals("NnRjwEhFU70", target.youtubeId)
        assertEquals(true, target.audioTrack)
        assertEquals(false, TrackMatcher.targetOf(song(isVideo = true)).audioTrack)
        assertNull(TrackMatcher.targetOf(song(typeUnknown = true)).audioTrack)
    }
}
