/*
 * Copyright (C) 2026 BitChord Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package com.music.bitchord.download

import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.Song
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * The minimum durable description of a queued download. The full [Song] is
 * intentionally not serialized; the resolver only needs these fields to
 * rebuild the row and its destination metadata after a process restart.
 */
@Serializable
internal data class PendingDownload(
    val videoId: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String? = null,
    val durationText: String? = null,
    val albumName: String? = null,
    val radioName: String? = null,
    val isVideo: Boolean = false,
    val sourceQuality: String? = null,
    val sourceHiRes: Boolean = false,
    val from: String? = null,
    val enqueuedAt: Long = 0L,
    /**
     * TrackMatcher.targetOf reads it to pick the explicit or the clean cut when
     * a download is matched on another source; without it a download resumed
     * after process death could come back as the radio edit. Defaulted, so a
     * journal written before this field still decodes.
     */
    val isExplicit: Boolean? = null,
    /*
     * [KO] up1101: the fork's identity fields. The matcher and the cover and
     * version checks read them (which artist's catalogue, whose cover, which
     * kind of upload), and a download resumed without them could be matched to
     * another recording. All defaulted, so a journal without them still decodes.
     */
    val artistId: String? = null,
    val albumId: String? = null,
    val channelId: String? = null,
    val isVideoOrigin: Boolean? = null,
    val typeUnknown: Boolean = false,
    val originalTitle: String? = null,
    val originalArtist: String? = null,
    val coverSinger: String? = null,
    val coverOriginalArtist: String? = null,
    val uploadTitle: String? = null,
    val musicVideoType: String? = null,
    /*
     * [KO] up1101 (DL-2): Song.artists as two parallel lists (ArtistRef is not
     * serializable). TrackMatcher.targetOf and KoTrackMatcher match a collab or
     * featured artist's channel by these ids. Defaulted, so an older journal
     * still decodes.
     */
    val artistNames: List<String> = emptyList(),
    val artistIds: List<String?> = emptyList(),
    /** [KO] muzo: a video-radio pick plays as video; a resumed download must not read as an audio track. */
    val videoRadio: Boolean = false,
) {
    fun toSong(): Song = Song(
        videoId = videoId,
        title = title,
        artist = artist,
        thumbnailUrl = thumbnailUrl,
        durationText = durationText,
        albumName = albumName,
        radioName = radioName,
        isVideo = isVideo,
        sourceQuality = sourceQuality,
        sourceHiRes = sourceHiRes,
        isExplicit = isExplicit,
        artistId = artistId,
        albumId = albumId,
        channelId = channelId,
        isVideoOrigin = isVideoOrigin ?: isVideo,
        typeUnknown = typeUnknown,
        originalTitle = originalTitle,
        originalArtist = originalArtist,
        coverSinger = coverSinger,
        coverOriginalArtist = coverOriginalArtist,
        uploadTitle = uploadTitle,
        musicVideoType = musicVideoType,
        artists = artistNames.mapIndexed { i, name -> ArtistRef(name, artistIds.getOrNull(i)) },
        videoRadio = videoRadio, // [KO] muzo
    )

    companion object {
        fun from(song: Song, from: String?, enqueuedAt: Long = System.currentTimeMillis()) = PendingDownload(
            videoId = song.videoId,
            title = song.title,
            artist = song.artist,
            thumbnailUrl = song.thumbnailUrl,
            durationText = song.durationText,
            albumName = song.albumName,
            radioName = song.radioName,
            isVideo = song.isVideo,
            sourceQuality = song.sourceQuality,
            sourceHiRes = song.sourceHiRes,
            from = from,
            enqueuedAt = enqueuedAt,
            isExplicit = song.isExplicit,
            artistId = song.artistId,
            albumId = song.albumId,
            channelId = song.channelId,
            isVideoOrigin = song.isVideoOrigin.takeIf { it != song.isVideo },
            typeUnknown = song.typeUnknown,
            originalTitle = song.originalTitle,
            originalArtist = song.originalArtist,
            coverSinger = song.coverSinger,
            coverOriginalArtist = song.coverOriginalArtist,
            uploadTitle = song.uploadTitle,
            musicVideoType = song.musicVideoType,
            artistNames = song.artists.map { it.name },
            artistIds = song.artists.map { it.browseId },
            videoRadio = song.videoRadio, // [KO] muzo
        )
    }
}

/** Versioned JSON codec for the durable pending-download journal. */
internal object DownloadJobCodec {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val list = ListSerializer(PendingDownload.serializer())

    fun encode(jobs: Collection<PendingDownload>): String =
        json.encodeToString(list, jobs.toList())

    fun decode(raw: String?): List<PendingDownload> =
        runCatching { json.decodeFromString(list, raw ?: return emptyList()) }
            .getOrDefault(emptyList())
}

/**
 * The jobs still worth resuming when a drain stops, in journal order.
 *
 * A track with no journal entry (one fetched by [Downloads.downloadNow]) has
 * nowhere to be restored from and is not included; everything with one keeps
 * its original place whether it was waiting or already running.
 */
internal fun recoverableDownloads(
    ids: Collection<String>,
    jobs: Map<String, PendingDownload>,
): List<PendingDownload> = jobs.values.filter { it.videoId in ids }
