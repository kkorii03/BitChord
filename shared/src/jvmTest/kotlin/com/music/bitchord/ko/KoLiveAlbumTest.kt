package com.music.bitchord.ko

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.TrackMatcher
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 12-17 log (하루하루 c84VnpGFbrw): YouTube refused the song, the blocked
 * start searched JioSaavn and played '하루하루' from the album
 * "2014 YG FAMILY CONCERT IN SEOUL LIVE". The row's own title was plain, so
 * no gate saw a take; only the album said "concert". A plain request must not
 * be replaced by a row whose release is a live/concert album.
 */
class KoLiveAlbumTest {

    private fun row(title: String, album: String?, sec: Int = 255) = Song(
        videoId = "row-${title.hashCode()}-${album.hashCode()}",
        title = title,
        artist = "BIGBANG",
        thumbnailUrl = null,
        durationText = "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}",
        albumId = "album-${album.hashCode()}",
        albumName = album,
    )

    private val plain = TrackMatcher.Target("하루하루", "BIGBANG")

    @Test
    fun aConcertAlbumDoesNotStandInForThePlainSong() {
        val concert = row("하루하루", "2014 YG FAMILY CONCERT IN SEOUL LIVE", 303)
        val korean = row("하루하루", "2009 BigBang 콘서트 라이브 앨범 'Big Show'", 290)
        assertFalse(TrackMatcher.isOriginalRecording(concert, plain))
        assertFalse(TrackMatcher.isOriginalRecording(korean, plain))
        assertFalse(TrackMatcher.isOriginalRecording(concert, plain, allowArtistUnverified = true))
    }

    @Test
    fun theStudioAlbumStillStandsIn() {
        assertTrue(TrackMatcher.isOriginalRecording(row("하루하루", "Stand Up"), plain))
        // "Alive" is a BIGBANG studio album: a whole word, not "live".
        assertTrue(TrackMatcher.isOriginalRecording(row("하루하루", "Alive"), plain))
        assertTrue(TrackMatcher.isOriginalRecording(row("하루하루", null), plain))
    }

    @Test
    fun aLiveRequestStillTakesTheLiveRow() {
        val concert = row("하루하루", "2014 YG FAMILY CONCERT IN SEOUL LIVE", 303)
        val fromLiveAlbum = TrackMatcher.Target(
            "하루하루", "BIGBANG", album = "2014 YG FAMILY CONCERT IN SEOUL LIVE",
        )
        assertTrue(TrackMatcher.isOriginalRecording(concert, fromLiveAlbum))
        assertTrue(
            TrackMatcher.isOriginalRecording(
                row("하루하루 (Live)", "2014 YG FAMILY CONCERT IN SEOUL LIVE", 303),
                TrackMatcher.Target("하루하루 (Live)", "BIGBANG"),
            ),
        )
    }

    @Test
    fun liveReleaseReadsWholeWordsAndScripts() {
        assertTrue(KoTrackMatcher.isLiveRelease("BIGBANG Live Concert"))
        assertTrue(KoTrackMatcher.isLiveRelease("MTV Unplugged"))
        assertTrue(KoTrackMatcher.isLiveRelease("2009 콘서트 라이브"))
        assertFalse(KoTrackMatcher.isLiveRelease("Alive"))
        assertFalse(KoTrackMatcher.isLiveRelease("Deliver"))
        assertFalse(KoTrackMatcher.isLiveRelease(null))
    }
}
