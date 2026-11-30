package com.music.bitchord.ko

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.MusicSource
import com.music.bitchord.data.sources.SourceConfig
import com.music.bitchord.data.sources.SourceHealth
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.StreamRequest
import com.music.bitchord.data.sources.TrackMatcher

/**
 * [KO] muzo (11-30): the [SourceKind.MUZO] instance the registry builds.
 *
 * Never searched — Muzo answers by YouTube id, so the resolver asks it through
 * [KoMuzo.identityOutcome] with the row's own id. [stream] serves only an id an
 * audio row vouched for; a video row's id gets nothing from any path.
 */
internal class KoMuzoSource(override val config: SourceConfig) : MusicSource, SourceRegistry.ConfigBacked {
    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.MUZO
    override val displayName: String get() = config.label.ifBlank { SourceKind.MUZO.label }

    /** No network call: whether the build carries a key is the whole answer. */
    override suspend fun health(): SourceHealth = KoMuzo.health()

    /** Muzo has no search; a text query would only spend credits on guesses. */
    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> = emptyList()

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? =
        KoMuzo.stream(this, trackId, request)

    /** The sound check's one retry after a CDN refusal: the next origin, else one fresh lookup. */
    suspend fun streamFresh(refused: SourceStream, request: StreamRequest): SourceStream? =
        KoMuzo.streamFresh(this, refused, request)
}
