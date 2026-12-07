package com.music.bitchord.ko

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.cover.CoverTitles
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.MusicSource
import com.music.bitchord.data.sources.SourceHealth
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.StreamRequest
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.download.Downloads
import com.music.bitchord.download.SavedSongMetadata
import com.music.bitchord.ko.downloads.wasVideoRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** [KO] muzo: [SourceStream.toString] with header names only — a header value (Muzo's bearer) is never printed. */
internal fun koSourceStreamText(s: SourceStream): String =
    "SourceStream(url=${s.url}, format=${s.format}, headers=${s.headers.keys}, belowRequest=${s.belowRequest}, " +
        "durationSec=${s.durationSec}, sourceConfigId=${s.sourceConfigId}, trackId=${s.trackId}, " +
        "trackTitle=${s.trackTitle}, trackArtist=${s.trackArtist}, request=${s.request}, stereoOnly=${s.stereoOnly})"

/**
 * [KO] muzo (11-30): Muzo (data.kouzu.in) as one more built-in lossless source.
 *
 * Muzo is not searched: it answers "is there a FLAC for this YouTube id", so it
 * is asked through [identityOutcome] at the top of the resolver's per-source
 * step, with the row's own id. Everything after that answer — the sound check,
 * the recording print, the version guard, the thin-file and downgrade rules,
 * the download-source rules — runs exactly as for any other source.
 *
 * User rule: never for a video row. [rowOf] is the gate, applied here and again
 * inside [KoMuzoSource] (only an id an audio row vouched for is ever served).
 *
 * With no key in the build ([prepare] got a blank string) Muzo is absent from
 * the walk and the sources screen and makes no network call at all.
 */
internal object KoMuzo {

    private const val TAG = "BitChord"
    private const val LOOKUP_TIMEOUT_SECONDS = 15L
    private const val MAX_BODY_BYTES = 64 * 1024L

    @Volatile private var key: String = ""
    @Volatile private var dir: File? = null

    /** Built on first use from [key]; a JVM test sets its own. */
    @Volatile internal var client: KoMuzoClient? = null

    /** The row playing now — the one lookup that may spend the reserve. */
    @Volatile internal var playingId: String? = null

    /** What the download records say about a saved row; a test seam. Null when the row is not saved. */
    @Volatile internal var savedRow: (String) -> Row? = ::savedRowOf

    /**
     * Whether the row reads as a cover upload; a test seam. [CoverTitles.isCover]
     * also hears "(cover)" titles and a " 커버" byline. A read that fails counts as a
     * cover: unknown means no Muzo.
     */
    @Volatile internal var coverTitle: (TrackMatcher.Target) -> Boolean = ::readsAsCover

    internal fun readsAsCover(target: TrackMatcher.Target): Boolean = runCatching {
        // isCover hears the byline only on a video row; here every row is an audio one.
        target.artist.trimEnd().endsWith(" 커버") || CoverTitles.isCover(
            Song(
                videoId = target.youtubeId.orEmpty(),
                title = target.title,
                artist = target.artist,
                thumbnailUrl = null,
                artistId = target.artistId,
            ),
        )
    }.getOrDefault(true)

    /** The kind of a configured source; a test seam (the registry has no configs in a JVM test). */
    @Volatile internal var kindOf: (String) -> SourceKind? = { runCatching { SourceRegistry.config(it)?.kind }.getOrNull() }

    private val skipLogged = ConcurrentHashMap.newKeySet<String>()

    enum class Row { AUDIO, VIDEO, UNKNOWN }

    /** From `KoAppSettings.prepareBundledKeys`: the key baked into this build, or blank. No IO. */
    fun prepare(context: Context, key: String) {
        this.key = key.trim()
        dir = File(context.noBackupFilesDir, "muzo")
        client = null
    }

    /** Whether Muzo can be offered at all: a key is in the build. */
    fun offered(): Boolean = clientOrNull()?.offered == true

    /** From `AudioCache.onTrackBecameCurrent`. */
    fun onTrackBecameCurrent(mediaId: String?) {
        playingId = mediaId
    }

    private fun clientOrNull(): KoMuzoClient? {
        client?.let { return it }
        if (key.isBlank()) return null
        synchronized(this) {
            client?.let { return it }
            return KoMuzoClient(
                key = key,
                fetch = OkFetch,
                store = dir?.let { FileStore(File(it, "lookups.json")) } ?: KoMuzoClient.Store.None,
                log = { TrackLog.d(TAG, it) },
                backgroundAllowed = {
                    KoHiResPrefetch.allowed(
                        metered = AppSettings.meteredConnection.value == true,
                        lowPower = AppSettings.lowPower.value,
                    )
                },
            ).also { client = it }
        }
    }

    // ── Which rows may use Muzo ─────────────────────────────────────────

    /**
     * AUDIO only for a row positively known to be an audio track: the target's
     * own flags ([KoMuzoRow.audioTrack], carried on the playback URI), then the
     * download record when the row is saved (a row rebuilt from storage can
     * lose its video flag; a file holding a video's sound is never upgraded),
     * then an unmistakable cover title.
     */
    fun rowOf(target: TrackMatcher.Target): Row {
        if (target.isVideo || target.audioTrack == false) return Row.VIDEO
        if (target.audioTrack == null) return Row.UNKNOWN
        val id = target.youtubeId ?: return Row.UNKNOWN
        savedRow(id)?.let { if (it != Row.AUDIO) return it }
        if (coverTitle(target)) return Row.VIDEO
        return Row.AUDIO
    }

    fun rowOf(song: Song): Row = rowOf(TrackMatcher.targetOf(song))

    internal fun savedRowOf(id: String): Row? {
        if (!Downloads.isDownloaded(id)) return null
        if (Downloads.mvSoundSuspectMs(id) != null || Downloads.mvSoundSuspectMs(Downloads.songIdForFile(id)) != null) return Row.VIDEO
        val saved = Downloads.savedValue()
        val meta = Downloads.savedMetadataValue()
        sharedFileRow(id, saved, meta)?.let { return it } // DL-2
        val soundOf = Downloads.savedSoundSourceFor(id)
        if (soundOf != null && soundOf != id) return Row.VIDEO
        return when (Downloads.savedIsVideoFor(id)) {
            true -> Row.VIDEO
            null -> Row.UNKNOWN
            false -> if (Downloads.savedTypeUnknownFor(id)) Row.UNKNOWN else Row.AUDIO
        }
    }

    /**
     * DL-2: a music video's download is also filed under its song version's id
     * (Downloads.remember). That alias reads as audio, but the file is the
     * video's: a Muzo upgrade of it would rewrite the video's file. A saved id is
     * not audio while any other id filed against the same file is a video row,
     * or has no record, or an unknown type.
     */
    internal fun sharedFileRow(id: String, saved: Map<String, String>, meta: Map<String, SavedSongMetadata>): Row? {
        val uri = saved[id] ?: meta[id]?.uri ?: return null
        val others = (saved.filter { (other, value) -> other != id && value == uri }.keys +
            meta.filter { (other, value) -> other != id && value.uri == uri }.keys)
        return when {
            others.any { other -> meta[other]?.wasVideoRow() == true } -> Row.VIDEO
            others.any { other -> meta[other].let { it == null || it.isVideo == null || it.typeUnknown } } -> Row.UNKNOWN
            else -> null
        }
    }

    private fun skipped(id: String, row: Row) {
        if (skipLogged.add(id)) {
            TrackLog.d(TAG, "muzo: skipped video row $id" + if (row == Row.UNKNOWN) " (type unknown)" else "")
        }
    }

    // ── The resolver's per-source step ──────────────────────────────────

    /**
     * Muzo's answer for one walk step, or null when [source] is not Muzo (the
     * ordinary search runs). Logged as an `hq-search:` line like any search.
     */
    suspend fun identityOutcome(
        source: MusicSource,
        target: TrackMatcher.Target,
        request: StreamRequest,
    ): SourceResolver.SearchOutcome? {
        if (source !is KoMuzoSource) return null
        return answer(source, target, request).also { TrackLog.d(TAG, hqSearchLine(target, source, it)) }
    }

    private suspend fun answer(
        source: KoMuzoSource,
        target: TrackMatcher.Target,
        request: StreamRequest,
    ): SourceResolver.SearchOutcome {
        val client = clientOrNull() ?: return SourceResolver.SearchOutcome(verdict = "none")
        val id = target.youtubeId ?: return SourceResolver.SearchOutcome(verdict = "none")
        val row = rowOf(target)
        if (row != Row.AUDIO) {
            if (row == Row.VIDEO) client.refuse(id)
            skipped(id, row)
            return SourceResolver.SearchOutcome(verdict = "video")
        }
        // The resolver's own search skips a row the probe already refused as the wrong file.
        if (KoRefusedRows.refused(source.configId, id)) return SourceResolver.SearchOutcome(verdict = "none")
        client.vouch(id)
        var failed = false
        val stream = SourceResolver.attemptForKo(source) {
            try {
                source.stream(id, request)
            } catch (e: Exception) {
                if (e !is CancellationException) failed = true
                throw e
            }
        }
        return when {
            stream != null -> SourceResolver.SearchOutcome(
                stream = stream.copy(trackTitle = target.title, trackArtist = target.artist),
                results = 1,
                verdict = "match",
            )
            // A 5xx / timeout after its retries: inconclusive, so a later pass may ask again.
            failed -> SourceResolver.SearchOutcome(verdict = "error", conclusive = false)
            else -> SourceResolver.SearchOutcome(verdict = "none")
        }
    }

    /** [KoMuzoSource.stream]: only an id an audio row vouched for (or left on disk) is served. */
    suspend fun stream(source: KoMuzoSource, id: String, request: StreamRequest): SourceStream? {
        val client = clientOrNull() ?: return null
        // Not vouched: no audio row asked for this id. Nothing to log — it is no video skip.
        if (!client.mayServe(id)) return null
        val entry = client.entry(id, request, purposeOf(id)) ?: return null
        return client.streamOf(id, entry.origins.first(), source.configId, request)
    }

    /**
     * [KoMuzoSource.streamFresh], for the sound check's one retry after a CDN
     * 403/410: the next origin of the same answer (no credit), else the one
     * fresh lookup a refusal earns.
     */
    suspend fun streamFresh(source: KoMuzoSource, refused: SourceStream, request: StreamRequest): SourceStream? {
        val client = clientOrNull() ?: return null
        val id = refused.trackId ?: return null
        if (!client.mayServe(id)) return null
        if (client.isGone(id, refused.url)) return stream(source, id, request)
        client.nextOrigin(id, refused.url)?.let { return client.streamOf(id, it, source.configId, request) }
        client.cdnRefused(id, 403)
        return stream(source, id, request)
    }

    private fun purposeOf(id: String): KoMuzoClient.Purpose =
        if (id == playingId) KoMuzoClient.Purpose.PLAYING else KoMuzoClient.Purpose.BACKGROUND

    fun health(): SourceHealth = when {
        !offered() -> SourceHealth.Rejected("이 빌드에는 Muzo 키가 없습니다")
        clientOrNull()?.keyWasRefused == true -> SourceHealth.Rejected("Muzo가 이 빌드의 키를 거절했습니다")
        else -> SourceHealth.Ok()
    }

    // ── Consumers ───────────────────────────────────────────────────────

    /** Whether [stream] is one of Muzo's (it carries the bearer, or names a Muzo config). */
    fun isMuzo(stream: SourceStream): Boolean =
        clientOrNull()?.carriesKey(stream.headers) == true ||
            stream.sourceConfigId?.let(kindOf) == SourceKind.MUZO

    /**
     * Whether a remembered or stored [stream] may serve [target]: any non-Muzo
     * stream may; a Muzo stream only for the audio row whose own id it is.
     */
    fun servesRow(stream: SourceStream, target: TrackMatcher.Target): Boolean =
        !isMuzo(stream) || (stream.trackId != null && stream.trackId == target.youtubeId && rowOf(target) == Row.AUDIO && !isGone(stream))

    fun isGone(stream: SourceStream): Boolean {
        val id = stream.trackId ?: return false
        return isMuzo(stream) && clientOrNull()?.isGone(id, stream.url) == true
    }

    fun goneResponse(spec: DataSpec) = HttpDataSource.InvalidResponseCodeException(
        410, "Muzo URL retired", null, emptyMap(), spec, ByteArray(0),
    )

    fun isGone(url: String, headers: Map<String, String>): Boolean {
        val client = clientOrNull() ?: return false
        if (!client.carriesKey(headers)) return false
        return client.issuedIds(url).any { client.isGone(it, url) }
    }

    suspend fun onGone(url: String, headers: Map<String, String>) {
        val client = clientOrNull() ?: return
        if (!client.carriesKey(headers)) return
        client.issuedIds(url).forEach { client.gone(it, url) }
    }

    /** [servesRow] for the queue item at [uri]; an item with no URI is no audio row. */
    fun servesUri(stream: SourceStream, uri: Uri?): Boolean =
        servesRow(stream, uri?.let(SourceResolver::targetIn) ?: TrackMatcher.Target(title = ""))

    /** For a verified download pair: false for a Muzo pair unless [track] is that id's audio row. */
    fun pairAllowed(track: Song, sourceConfigId: String, trackId: String): Boolean {
        if (kindOf(sourceConfigId) != SourceKind.MUZO) return true
        val ok = KoMuzoRow.youtubeIdOf(track) == trackId && rowOf(track) == Row.AUDIO
        // MUZO-CR-2: an allowed pair is an audio row's own id, so its stream may be served.
        if (ok) clientOrNull()?.vouch(trackId) else skipped(trackId, Row.VIDEO)
        return ok
    }

    /** From the sound check: a Muzo file the CDN refused is dropped and asked for once more. */
    suspend fun onCdnRefused(stream: SourceStream, code: Int?) {
        if (code == null) return
        val id = stream.trackId ?: return
        if (!isMuzo(stream)) return
        val client = clientOrNull() ?: return
        if (code == 410) client.gone(id, stream.url) else client.cdnRefused(id, code)
    }

    /**
     * For Cast: a receiver cannot send Muzo's bearer, so a resolved Muzo spec
     * is cast as the row's YouTube stream instead. Any other spec is unchanged.
     */
    suspend fun forCast(spec: DataSpec, mediaId: String?): Uri {
        if (clientOrNull()?.carriesKey(spec.httpRequestHeaders) != true) return spec.uri
        val id = KoMuzoRow.youtubeId(mediaId) ?: return Uri.EMPTY
        TrackLog.d(TAG, "muzo: cast of $id uses YouTube's stream (the receiver cannot send the key)")
        return runCatching { Uri.parse(StreamResolver.resolve(id)) }.getOrElse {
            if (it is CancellationException) throw it
            Uri.EMPTY
        }
    }

    // ── Production transport and store ──────────────────────────────────

    private object OkFetch : KoMuzoClient.Fetch {
        private val http by lazy {
            Http.transportClient.newBuilder().callTimeout(LOOKUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false).followRedirects(false)
                .addNetworkInterceptor { chain ->
                    val request = chain.request()
                    // A response such as 503 with Retry-After: 0 can still trigger an HTTP follow-up.
                    if (request.tag(java.util.concurrent.atomic.AtomicBoolean::class.java)?.getAndSet(true) == true) {
                        throw java.io.IOException("Muzo lookup follow-up blocked")
                    }
                    chain.proceed(request)
                }.build()
        }

        override suspend fun get(url: String, headers: Map<String, String>): KoMuzoClient.Answer {
            val request = Request.Builder().url(url)
                .tag(java.util.concurrent.atomic.AtomicBoolean::class.java, java.util.concurrent.atomic.AtomicBoolean())
                .apply { headers.forEach { (name, value) -> header(name, value) } }.build()
            return runInterruptible(Dispatchers.IO) {
                http.newCall(request).execute().use { response ->
                    KoMuzoClient.Answer(
                        code = response.code,
                        body = if (response.code == 200) response.peekBody(MAX_BODY_BYTES).string() else null,
                        remaining = response.header("X-RateLimit-Remaining")?.trim()?.toIntOrNull(),
                    )
                }
            }
        }
    }

    /** One small JSON file in no-backup storage, replaced atomically. Holds ids and CDN urls, never the key. */
    private class FileStore(private val file: File) : KoMuzoClient.Store {
        private val json = Json { ignoreUnknownKeys = true }

        override fun load(): KoMuzoClient.Snapshot? =
            file.takeIf { it.isFile }?.readText()?.let { json.decodeFromString(KoMuzoClient.Snapshot.serializer(), it) }

        override fun save(snapshot: KoMuzoClient.Snapshot) {
            val parent = file.parentFile ?: return
            parent.mkdirs()
            val tmp = File(parent, file.name + ".tmp")
            tmp.writeText(json.encodeToString(KoMuzoClient.Snapshot.serializer(), snapshot))
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
