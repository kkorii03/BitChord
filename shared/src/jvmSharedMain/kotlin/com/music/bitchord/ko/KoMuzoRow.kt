package com.music.bitchord.ko

import com.music.bitchord.data.model.Song

/**
 * [KO] muzo (user rule 11-30): which rows Muzo may ever be asked about.
 *
 * Muzo looks a FLAC up by the row's own YouTube id. Only a row positively known
 * to be an audio track (a YouTube Music song, `MUSIC_VIDEO_TYPE_ATV` or a song
 * row that states no type) qualifies. A music video, a fan upload, a live take,
 * a cover, an episode, a converted video row ([Song.isVideoOrigin]) or a row
 * whose upload type is still unknown never does: no lookup, no credit, no
 * stream. A video row is never mapped to its audio counterpart for Muzo.
 *
 * Tri-state on purpose: `true` = audio track, `false` = known video/cover/episode,
 * `null` = not known (treated as "no Muzo" by every caller).
 */
object KoMuzoRow {

    /** The playback-URI parameter that carries [audioTrack] to the loader thread. */
    const val PARAM = "at"

    private val YOUTUBE_ID = Regex("^[A-Za-z0-9_-]{11}$")

    /** The row's own YouTube id, when it is one (a source-backed row's packed key is not). */
    fun youtubeIdOf(song: Song): String? = youtubeId(song.videoId)

    fun youtubeId(id: String?): String? = id?.takeIf { YOUTUBE_ID.matches(it) }

    fun audioTrack(song: Song): Boolean? = when {
        song.isVideo || song.isVideoOrigin || song.isEpisode -> false
        song.musicVideoType?.let { !it.endsWith("_ATV", ignoreCase = true) } == true -> false
        // A cover row is matched as the upload it is; its fields say so even when the video flag was lost.
        song.originalTitle != null || song.coverSinger != null || song.coverOriginalArtist != null -> false
        song.typeUnknown -> null
        else -> true
    }

    /** `&at=1` / `&at=0`, or nothing when the type is not known. */
    fun param(song: Song): String = when (audioTrack(song)) {
        true -> "&$PARAM=1"
        false -> "&$PARAM=0"
        null -> ""
    }

    /** Reads [param] back: a missing or unknown value is null, which means no Muzo. */
    fun audioTrackParam(value: String?): Boolean? = when (value) {
        "1" -> true
        "0" -> false
        else -> null
    }
}
