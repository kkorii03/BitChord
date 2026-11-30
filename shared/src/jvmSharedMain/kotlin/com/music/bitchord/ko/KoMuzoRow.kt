package com.music.bitchord.ko

import com.music.bitchord.data.model.Song

/**
 * [KO] muzo (user rule 11-30): which rows Muzo may ever be asked about.
 *
 * Muzo looks a FLAC up by the row's own YouTube id. Only a row positively known
 * to be an audio track qualifies, and the one positive evidence is YouTube's
 * own type, `MUSIC_VIDEO_TYPE_ATV`. A row that states no type is not known: many
 * rows are rebuilt from storage, a link, a party guest or a youtube.com page
 * with the type (and sometimes the video flag) lost, so "no flag says video"
 * is not evidence of audio. A music video, a fan upload, a live take, a cover,
 * an episode, a converted video row ([Song.isVideoOrigin]), a video-radio row
 * or a row whose upload type is unknown never qualifies: no lookup, no credit,
 * no stream. A video row is never mapped to its audio counterpart for Muzo.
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
        song.isVideo || song.isVideoOrigin || song.isEpisode || song.videoRadio -> false
        song.musicVideoType?.let { !isAudioType(it) } == true -> false
        // A cover row is matched as the upload it is; its fields say so even when the video flag was lost.
        song.originalTitle != null || song.coverSinger != null || song.coverOriginalArtist != null -> false
        song.typeUnknown -> null
        song.musicVideoType?.let(::isAudioType) == true -> true
        // No type stated: a rebuilt row, a link, a web row. Not known, so no Muzo.
        else -> null
    }

    private fun isAudioType(type: String): Boolean = type.endsWith("_ATV", ignoreCase = true)

    /** [type] when it is the audio type, else null: for a carrier that should add audio evidence and nothing else. */
    fun audioEvidence(type: String?): String? = type?.takeIf(::isAudioType)

    /**
     * The type a store should keep for [song] so a row rebuilt from it carries the
     * same evidence: the audio type, and only when the row itself was an audio
     * track (not a converted video, a video-radio pick, a cover or a type-unknown
     * row). Nothing else is kept: a rebuilt row with no type is already no Muzo,
     * and a stored video type would change what other readers of the type
     * (KoStoredVersionFix, music-only) do with a row they never saw it on.
     */
    fun storedType(song: Song): String? = song.musicVideoType?.takeIf { audioTrack(song) == true }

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
