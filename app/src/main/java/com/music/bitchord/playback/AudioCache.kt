package com.music.bitchord.playback

import android.content.Context
import android.media.MediaDataSource
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.SystemClock
import com.music.bitchord.R
import com.music.bitchord.data.StoredSongDisplay
import com.music.bitchord.data.TrackLog
import com.music.bitchord.playback.smart.AutomixAnalysisSource
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.SimpleCache
import java.io.IOException
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.DeviceCodecs
import com.music.bitchord.ko.KoAnalysisHeadEngine
import com.music.bitchord.ko.KoAnalysisWaits
import com.music.bitchord.ko.analysisWaitKeys
import com.music.bitchord.ko.KoCacheHolder
import com.music.bitchord.ko.KoNetworkPolicy
import com.music.bitchord.ko.KoCacheRetention
import com.music.bitchord.ko.KoCachingDataSource
import com.music.bitchord.ko.KoLosslessCache
import com.music.bitchord.ko.KoPlaybackReadTracker
import com.music.bitchord.ko.KoPrefetchQueue
import com.music.bitchord.ko.KoRenditionEvents
import com.music.bitchord.data.sources.CachedRenditionBar
import com.music.bitchord.data.sources.HqQuality
import com.music.bitchord.data.sources.HqTier
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.StreamContainerSniff
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.download.Downloads
import com.music.bitchord.startup.StartupWork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/**
 * On-disk cache of the audio itself, and the read-ahead that fills it.
 *
 * Two problems, one cache:
 *
 *  - **Seeking.** Everything played is written to disk on the way through, so
 *    seeking back is always a file read. Seeking *forward* past what the
 *    player has buffered is the gap, and it closes once a track is on disk in
 *    full — which is why read-ahead fetches whole tracks rather than openings.
 *  - **Track changes.** The next track needs a stream URL resolved (an
 *    Innertube round trip, plus running YouTube's player JavaScript to
 *    de-obfuscate the `n` parameter) before its first byte can even be asked
 *    for. Fetching its opening ahead of time moves all of that off the gap
 *    between songs.
 *
 * The cache is keyed by videoId, not by URL: googlevideo URLs are single-use,
 * expire within hours, and differ between resolves of the same track, so
 * keying on them would cache every track afresh on every play. Because
 * [CacheDataSource] sits *outside* the resolving data source it sees the
 * original `bitchord://watch?v=<id>` request, and a cache hit never resolves a
 * URL at all.
 */
@UnstableApi
object AudioCache {

    private const val TAG = "BitChord"

    /**
     * The disk budget, straight from [AppSettings] — 512MB by default, roughly
     * 150 tracks at the highest bitrate offered, adjustable up to 10GB — or
     * unlimited — from Settings. Least-recently-used entries are dropped past it, so it's a
     * ceiling rather than something the listener has to manage day to day.
     */
    private val evictor = DynamicLruCacheEvictor(AppSettings.DEFAULT_CACHE_LIMIT_BYTES)

    /**
     * How much of the next track to fetch. About 50 seconds at 160kbps — long
     * enough that playback starts instantly and keeps going while the rest
     * streams, without spending the listener's data on a track they may well
     * skip past.
     */
    private const val PRELOAD_BYTES = 1L * 1024 * 1024

    /**
     * Size of each range the whole-track fetch asks for.
     *
     * Ranges, not one long read, because googlevideo paces a continuous
     * response down to roughly playback speed after the first megabyte or so —
     * a track fetched that way finishes caching around the time it finishes
     * playing, which is far too late to be worth anything to a seek. Bounded
     * ranges are served at line rate: two megabytes lands in about a third of a
     * second on this connection, against seventy seconds streamed.
     */
    private const val CHUNK_BYTES = 2L * 1024 * 1024

    /**
     * What [cacheWholeOnce] risks before committing to a whole [CHUNK_BYTES].
     *
     * Sized to answer one question — did this write land at all — as cheaply
     * as that question can be asked, not to be worth anything on its own.
     */
    private const val LOCK_PROBE_BYTES = 64L * 1024

    /**
     * How much a cache writer holds before committing it to disk where other
     * readers can see it. Media3's default is 5 MiB — more than most whole
     * songs here — so a track the player was preloading stayed invisible for
     * as long as its paused load kept the entry open: Automix's analyzer saw
     * nothing cached, its own fetch lost the entry's lock and wrote nothing,
     * and the next song sat on "waiting" until a seek dropped the preload and
     * the bytes were finally committed. At 1 MiB they show up as they arrive.
     */
    private const val FRAGMENT_BYTES = 1L * 1024 * 1024

    /**
     * How far into a rendition [cachedPrefixBytes] looks when its real length
     * isn't known yet. Only an upper bound on the answer, so it costs nothing
     * to set well past the half-minute of audio any caller actually wants —
     * eight megabytes covers that even for lossless.
     */
    private const val HEAD_PROBE_BYTES = 8L * 1024 * 1024

    /**
     * What [requestAnalysisHead] asks for when the track's real size can't be
     * had.
     *
     * Twelve seconds of audio is what the head pass needs and four megabytes
     * clears that for anything short of lossless. Only reached when
     * [StreamResolver] cannot say how long the file is, which is rare — it has
     * just resolved the stream — and a blind request is the one case where
     * spending more would be the listener's data spent on a guess.
     */
    private const val MAX_ANALYSIS_HEAD_BYTES = 4L * 1024 * 1024

    /**
     * The most [requestAnalysisHead] will pull for one track when its size *is*
     * known.
     *
     * A bound rather than "the whole file, always": a substituted lossless
     * rendition runs to thirty or forty megabytes, and the analyzer only ever
     * reads the head and the tail. Sixteen covers every YouTube Opus stream in
     * full — a ten-minute track at 160 kbps is twelve — which is the case this
     * exists for.
     *
     * Taking the whole file in one request is also what keeps the entry
     * single-sourced; see [analysisHeadSize].
     */
    private const val MAX_ANALYSIS_TRACK_BYTES = 16L * 1024 * 1024

    /**
     * How long [renditionKeysFor]'s answer is reused. Short enough that a
     * rendition which just started downloading is picked up well inside the
     * several seconds an analysis takes anyway.
     */
    private const val RENDITION_KEYS_TTL_MS = 5_000L

    /**
     * Grace period before reading ahead. The seconds just after a track starts
     * are when the player is filling its own buffer and the listener is waiting
     * on sound; read-ahead competing for bandwidth there would trade the gap
     * between songs for a gap at the start of one. It also collapses a burst of
     * skips into a single fetch of wherever the listener lands, and leaves the
     * player's opening burst holding the cache entry alone — see [fetchWhole].
     *
     * Ten seconds, not eight: by then the track has demonstrably started, and
     * the next item's stream URL has been resolved in the background well
     * before the queue reaches it — which is what makes a track change start
     * instantly instead of waiting out a client walk.
     */
    private const val PREFETCH_DELAY_MS = 10_000L

    /** How long to leave the player alone with an entry before trying again. */
    private const val RETRY_DELAY_MS = 5_000L

    /** Enough to cover a hand-over, not enough to keep chasing a lost race. */
    private const val MAX_ATTEMPTS = 4

    /**
     * How many tracks past the immediate next one get their stream URL warmed
     * ahead of time. Only the very next track is worth spending bytes on — see
     * [prefetchQueue] — but resolving a URL costs a handful of small round
     * trips, not a stream's worth of data, so paying that cost several tracks
     * early is worth it purely to keep a fast run of skips from ever landing
     * on a track that has to resolve cold.
     *
     * One, not three, and the difference is not the round trips. While every
     * player client is being refused, *every* warm-up falls through to NewPipe
     * extraction — the one step in this app that does not share out when it is
     * run concurrently, but collapses: 1.8s alone against 30.3s with three in
     * flight. Warming three tracks ahead therefore did not cost three cheap
     * resolves in the background, it cost the track the listener was waiting on
     * a thirty-second start. See
     * [StreamResolver][com.music.bitchord.data.innertube.StreamResolver]'s
     * extraction gate, which serialises what is left of that.
     */
    private const val QUEUE_LOOKAHEAD = 1

    /** Spacing between queued resolves, so warming the queue never competes with the track actually playing. */
    private const val QUEUE_RESOLVE_STAGGER_MS = 500L

    /** How many upcoming tracks are worth gathering for [prefetchQueue] — the caller doesn't need to know why. */
    const val QUEUE_DEPTH = QUEUE_LOOKAHEAD + 1

    private var appContext: Context? = null

    private val koCache = KoCacheHolder( // [KO] cache-open
        context = { appContext },
        evictor = evictor,
        cacheDirName = CACHE_DIR_NAME,
        legacyDirName = LEGACY_CACHE_DIR_NAME,
        migrate = ::migrateFromCacheDir,
    )

    /** Set once the cache is open; null until someone needs it. See [cache]. */
    private val openedCache: SimpleCache? get() = koCache.opened // [KO] cache-open

    /** [KO] cache-open */
    private val cache: SimpleCache get() = koCache.get() // [KO] cache-open

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * Kept in the app's no-backup files directory, not its cache directory.
     *
     * It used to live in `cacheDir`, on the reasoning that it is disposable.
     * It is not disposable to the listener any more: the Cached songs folder
     * lists it, offline playback reads from it, and Settings lets it grow
     * without a ceiling. Android treats `cacheDir` as its own to reclaim — it
     * empties whole cache directories, largest-over-quota first, during idle
     * maintenance whenever storage runs low — and a multi-gigabyte song cache
     * is exactly the app it picks first. That is the "everything vanished
     * overnight, all at once" report: the evictor never touched it, the system
     * did. Here only [DynamicLruCacheEvictor], [clear] and the folder's own
     * remove actions take anything out. No-backup rather than plain
     * `filesDir` so gigabytes of audio are never offered to Auto Backup.
     *
     * [SimpleCache] still copes with files disappearing underneath it by
     * dropping the spans that named them.
     */
    fun init(context: Context) {
        appContext = context.applicationContext
        val app = context.applicationContext
        evictor.maxBytes = AppSettings.audioCacheLimitBytes.value
        // The open itself, the one-time migrations and schema cleanup, and the
        // foreign-entry sweep all touch every cached key; none of them is
        // needed for the first frame, so they run on the startup thread.
        StartupWork.background("audio-cache") {
            // Opens (and, for a build that cached under `cacheDir`, migrates)
            // the song cache where upstream keeps it: no-backup files, so the
            // system never reclaims a multi-gigabyte library during idle.
            cache
            val state = app.getSharedPreferences(CACHE_STATE_PREFS, Context.MODE_PRIVATE)
            // Replaces wiping the whole cache on every app update, which emptied
            // the Cached songs folder each time a new build was installed. Only a
            // build that actually changes what a key means, or how its bytes are
            // laid out, bumps [CACHE_FORMAT]. An install that has never recorded a
            // format is taken to be current rather than wiped.
            val format = state.getInt(KEY_CACHE_FORMAT, -1)
            if (format in 0 until CACHE_FORMAT) {
                cache.keys.toList().forEach { runCatching { cache.removeResource(it) } }
                TrackLog.d(TAG, "cleared the song cache for cache format $CACHE_FORMAT")
            }
            if (format != CACHE_FORMAT) state.edit().putInt(KEY_CACHE_FORMAT, CACHE_FORMAT).apply()
            // Builds before album/explicit/video-aware and credit-aware matching
            // may have cached a completely different recording under a YouTube
            // track's `#alt` key.
            // Those bytes otherwise outlive the matcher fix: playback serves them
            // without resolving, then refuses the correct 320kbps replacement as
            // no quality gain. Drop only the substitution-capable entries once;
            // ordinary YouTube cache entries remain warm.
            if (state.getInt(KEY_MATCHING_SCHEMA, 0) < MATCHING_SCHEMA) {
                val stale = cache.keys.filter { it.endsWith(ALT_SUFFIX) }
                stale.forEach { runCatching { cache.removeResource(it) } }
                state.edit().putInt(KEY_MATCHING_SCHEMA, MATCHING_SCHEMA).apply()
                TrackLog.d(TAG, "invalidated ${stale.size} source cache entries after matcher upgrade")
            }
            // Nothing is playing yet, so nothing an addon served is worth keeping —
            // see [dropForeignEntries].
            dropForeignEntries(keep = emptySet())
        }
        // A SimpleCache can only be opened once per process, so the ceiling
        // moves by mutating this evictor rather than reopening the cache —
        // see [DynamicLruCacheEvictor].
        scope.launch {
            AppSettings.audioCacheLimitBytes.collect { maxBytes ->
                evictor.maxBytes = maxBytes
                evictor.applyNow(cache)
            }
        }
    }

    /**
     * Moves a cache left in `cacheDir` by an older build to [dir], keeping
     * every track in it. A rename within app storage, so instant and free; the
     * index survives with it, because [SimpleCache] keys its database tables on
     * the uid file inside the directory. Should the rename fail, the old copy
     * is deleted rather than left for the system to find.
     */
    private fun migrateFromCacheDir(legacy: File, dir: File, databaseProvider: StandaloneDatabaseProvider) {
        if (!legacy.isDirectory) return
        if (!dir.exists()) {
            dir.parentFile?.mkdirs()
            if (legacy.renameTo(dir)) {
                TrackLog.d(TAG, "moved the song cache out of the system-clearable cache directory")
                return
            }
        }
        runCatching { SimpleCache.delete(legacy, databaseProvider) }
            .onFailure { legacy.deleteRecursively() }
    }

    /** Drops everything on disk. The listener asked; no grace period. */
    fun clear(onComplete: () -> Unit = {}) {
        cancel()
        // The bookkeeping describes bytes that are about to stop existing: a
        // one-round-per-track claim over an entry that just got deleted starts
        // nothing on the next switch until the wait's settle pass evicts it,
        // a remembered `want` is a size for a file that is gone, and the key
        // memo lists keys with nothing behind them. Cleared with the disk so
        // the first switch after a wipe asks for its head from a clean slate —
        // [discardBadRendition] clears one track's claim for the same reason.
        analysisHeads.clear()
        analysisHeadsInFlight.clear()
        analysisHeadDeferredLogged.clear()
        analysisHeadsHeldElsewhere.clear()
        analysisHeadWant.clear()
        stalledAnalysisHeads.clear()
        renditionKeys.clear()
        koRetention.resetIndex() // [KO] purge-index
        scope.launch {
            cache.keys.toList().forEach { runCatching { cache.removeResource(it) } }
            _contentsChanged.value++
            withContext(Dispatchers.Main) { onComplete() }
        }
    }

    /**
     * Throws away everything held for the track [uri] plays, so the next open
     * fetches it again from the top.
     *
     * For when what is on disk is the problem rather than the network: a
     * half-written entry, or one filled from two different files and now
     * unreadable at the seam. Nothing here can tell which of those it is
     * looking at, so every rendition of the track goes — the `#alt` and
     * `#hifi` siblings as well as the entry named — and the cost is a
     * re-download rather than a track that cannot be played at all.
     *
     * A key still locked by a live reader can't be removed; that throw is
     * caught rather than prevented, because the alternative is holding a lock
     * of our own across the player's teardown.
     *
     * Runs on the caller's thread rather than off in [scope], so that a caller
     * about to re-open the track can be sure the old bytes are gone first.
     * Call it off the main thread.
     *
     * @param keepComplete spare every entry that is on disk in full. For a
     *   failure that was the network's rather than the file's — a dropped
     *   connection, an expired URL, no connection at all. A complete entry is
     *   never written to again, so it cannot be the half-filled seam this
     *   exists to clear, and throwing it away for a network error is how
     *   playing offline used to delete the very songs it was playing.
     * @return true when every entry this was asked to remove is gone. A key
     *   still held by a live reader is a false, so a caller that must not
     *   continue a partial prefix can retry rather than assume it was cleared.
     */
    fun discard(uri: Uri, keepComplete: Boolean = false): Boolean {
        // Local files and content rows are read straight from their source, not
        // through this cache (see [playbackFactory]). Their path must never be
        // handed to removeResource: that can only remove a cache file, so at
        // best this logged a discard that never happened, next to the user's
        // own download.
        if (uri.scheme != "bitchord") return true
        val exact = keyFactory.buildCacheKey(DataSpec(uri))
        val about = mediaIdIn(uri)
        val family = uri.getQueryParameter("v")?.let { videoId ->
            cache.keys.filter { it == videoId || it.startsWith("$videoId#") }
        } ?: emptyList()
        var cleared = true
        (family + exact).distinct().forEach { key ->
            if (keepComplete && isComplete(key)) {
                TrackLog.d(TAG, "kept complete cache entry $key through a network failure", about = about)
                return@forEach
            }
            runCatching { cache.removeResource(key) }
                .onSuccess {
                    forgetPurgeCandidate(key)
                    TrackLog.d(TAG, "discarded cache entry $key", about = about)
                }
                .onFailure {
                    cleared = false
                    TrackLog.d(TAG, "cache entry $key still in use: ${it.message}", about = about)
                }
        }
        return cleared
    }

    /**
     * Throws away only the rendition [uri] names, leaving the track's other
     * entries where they are.
     *
     * [discard]'s scorched-earth pass is right when what is on disk cannot be
     * trusted and there is no telling which entry is at fault. This is for the
     * case where there is: an upgrade that was fetched and then not used — an
     * audition that failed to prove itself, a swap the player put back — has
     * written a prefix of one file under the `#hifi` key and stopped. Left
     * there, the *next* upgrade of the same track keys to that same `#hifi`
     * entry, is served the abandoned prefix, and streams a different file into
     * the middle of it. Taking the whole family instead would throw away the
     * bytes of the stream still playing, which is the one thing that is
     * definitely fine.
     *
     * Runs on the caller's thread; call it off the main one.
     *
     * @return true when the bytes are actually gone. A key still held by a
     *   live reader is a false, and a caller that must not continue a partial
     *   prefix can retry rather than assume it was cleared.
     */
    fun discardRendition(uri: Uri): Boolean {
        val key = keyFactory.buildCacheKey(DataSpec(uri))
        return runCatching { cache.removeResource(key) }
            .onSuccess {
                forgetPurgeCandidate(key)
                TrackLog.d(TAG, "discarded unused rendition $key", about = mediaIdIn(uri))
            }
            .onFailure { TrackLog.d(TAG, "rendition $key still in use: ${it.message}", about = mediaIdIn(uri)) }
            .isSuccess
    }

    /**
     * Throws away one named rendition of [uri] because its bytes cannot be
     * decoded, so the next attempt starts from a clean copy.
     *
     * The analyzer can tell a corrupt file from a merely incomplete one — a
     * container that reports two and a half minutes and decodes fourteen seconds
     * is not still downloading — but until this existed, knowing that led
     * nowhere. It recorded the rendition as bad and moved on, the bytes stayed on
     * disk looking complete, and every later attempt (including after a restart,
     * which clears that memory) re-read the same file and reached the same
     * answer. Two tracks were observed stuck that way permanently.
     *
     * Refuses to touch the rendition the player is currently reading from, whose
     * bytes are by definition fine — the decode that failed was of a *sibling*
     * copy. [Cache.removeResource] would also throw on the live entry's lock, but
     * relying on that would mean asking for playback's bytes to be deleted and
     * being saved by a race.
     *
     * Runs on the caller's thread; call it off the main one.
     *
     * @return true when the bytes are actually gone, which the caller must treat
     *   as "stop holding this key against the track" — a copy that no longer
     *   exists cannot be the reason to refuse the one replacing it.
     */
    fun discardBadRendition(uri: Uri, key: String): Boolean {
        if (openedCache == null) return false
        val about = mediaIdIn(uri)
        if (key == keyFactory.buildCacheKey(DataSpec(uri))) {
            TrackLog.d(TAG, "keeping undecodable rendition $key: it is the one playing", about = about)
            return false
        }
        return runCatching { cache.removeResource(key) }
            .onSuccess {
                forgetPurgeCandidate(key)
                TrackLog.d(TAG, "discarded undecodable rendition $key", about = about)
                // Deleting the bytes is only half of it. The head fetch runs once
                // per track per session, so without this the entry it just made
                // room for is never refilled and the discard buys nothing.
                uri.getQueryParameter("v")?.let {
                    analysisHeads.remove(it)
                    analysisHeadDeferredLogged.remove(it)
                    analysisHeadsHeldElsewhere.remove(it)
                    stalledAnalysisHeads.remove(it)
                }
            }
            .onFailure {
                TrackLog.d(TAG, "undecodable rendition $key still in use: ${it.message}", about = about)
            }
            .isSuccess
    }

    /**
     * The videoId behind a request. Playback asks through the custom scheme;
     * read-ahead builds the same URI, so both land on one cache entry.
     */
    /**
     * Marks a read made for the BitChord watch app. Its streams are capped below
     * lossless — see [AppSettings.streamCeilingOverride] — and so are kept apart
     * from this phone's own: a lossless file cached by the phone must never be
     * what the watch is handed, and the other way round.
     */
    const val WATCH_READ_PARAM = "watch_read"

    private val keyFactory = CacheKeyFactory { spec ->
        val key = phoneKey(spec)
        if (spec.uri.getQueryParameter(WATCH_READ_PARAM) != null) "$key#watch" else key
    }

    private fun phoneKey(spec: androidx.media3.datasource.DataSpec): String =
        spec.uri.getQueryParameter("v")
            // A YouTube id can name several different recordings on disk: the
            // Opus rendition YouTube serves, whatever a source ranked above it
            // hands over instead — see [SourceResolver.substituteForYouTube] —
            // and the better copy that replaces *that* mid-track when one
            // turns up, see [QualityUpgrade]. Sharing one entry between them
            // survives neither a reorder nor a half-cached track: the next
            // play would serve a FLAC prefix and then stream Opus into the
            // middle of it. Each gets its own entry, and the duplication costs
            // a re-download rather than a corrupt file.
            //
            // Written as a `when` rather than a chain of `?.let`: the previous
            // form ended `cacheTag(...)?.let { return@let "$videoId#$it" }`,
            // where `return@let` binds to the *inner* lambda, not the outer
            // one it was meant for. The upgraded key was built, discarded as
            // an unused expression, and every upgraded track fell through to
            // the `#alt` entry belonging to the stream it had just replaced —
            // so a 320kbps AAC was written into the middle of a half-cached
            // WebM, which is the exact corruption the paragraph above exists
            // to prevent. It cost `IllegalStateException: No valid varint
            // length mask found` at the seam, and eight-second stalls before
            // that, when the swap blocked on a cache lock the outgoing reader
            // still held.
            ?.let { videoId ->
                val rendition = QualityUpgrade.cacheTag(spec.uri)
                // [KO] MUZO-CACHE-1: a row not known to be an audio track never reads an entry holding Muzo's bytes.
                val barred = com.music.bitchord.ko.KoMuzoCacheGate.barred(
                    spec.uri.getQueryParameter("n"),
                    spec.uri.getQueryParameter(com.music.bitchord.ko.KoMuzoRow.PARAM),
                )
                val skip: (String) -> Boolean = { barred && isMuzoCopy(it) }
                when {
                    rendition != null -> "$videoId#$rendition"
                    SourceResolver.canSubstituteForYouTube() ->
                        completeUpgradeRendition(videoId, skip)
                            ?: "$videoId#alt${atmosKeySuffix()}".let { completeSibling(videoId, it, skip) ?: it }
                    else -> completeUpgradeRendition(videoId, skip)
                        ?: completeSibling(videoId, videoId, skip)
                        ?: videoId
                }.let { com.music.bitchord.ko.KoMuzoCacheGate.keyFor(it, barred, ::isMuzoCopy) }
            }
            // A source-backed track keys on the source and its track id alone.
            // The full URI would work but carries the title and artist used
            // for cross-source matching, and the same track queued from a row
            // that spelled either of them differently would then occupy a
            // second copy of itself on disk.
            ?: spec.uri.takeIf { it.authority == "source" }?.let { uri ->
                val source = uri.getQueryParameter("s")
                val track = uri.getQueryParameter("t")
                if (source != null && track != null) {
                    // A stereo row picked by hand gets an entry of its own: the
                    // shared one may hold the Atmos mix the addon used to send
                    // for it — see [SourceResolver.MIX_PARAM].
                    val stereo = uri.getQueryParameter(SourceResolver.MIX_PARAM) == SourceResolver.MIX_STEREO
                    val base = if (stereo) "$source|$track#stereo" else "$source|$track"
                    QualityUpgrade.cacheTag(uri)?.let { "$base#$it" } ?: base
                } else {
                    null
                }
            }
            ?: spec.key
            ?: spec.uri.toString()

    /**
     * The complete copy of [videoId] the cache holds under a sibling key, when
     * [preferred] — the key the current settings name — holds nothing at all.
     *
     * Which key a track lands under depends on settings that can change after
     * it was cached: ranking a source above YouTube, or turning Dolby Atmos
     * off, moves it from `videoId` to `videoId#alt` or `#alt-noatmos`, and
     * un-ranking it moves it back. Offline that made a track the Cached songs
     * folder lists — fully on disk — fail to play at all, because the player
     * asked for an empty entry and the network to fill it was not there.
     *
     * Only for a copy that is complete: a complete entry is never written to
     * again, so reading it cannot start the mixed-file seam [phoneKey] keeps
     * renditions apart to prevent.
     *
     * Online it depends on the direction. With a source ranked above YouTube
     * the preferred `#alt` key keeps its own rendition — falling back to the
     * plain entry would hand back a YouTube Opus copy in place of the better
     * one a source would resolve, and `#alt` against `#alt-noatmos` is the
     * Atmos setting itself. With nothing ranked above YouTube, the plain key
     * would only ever resolve the same YouTube stream, so a kept YouTube or
     * JioSaavn copy under `#alt` is taken online too. Measured: East Side Flow
     * cached under `#alt` while a source was ranked first, the source then
     * dropped — every online play re-resolved through InnerTubeX and wrote a
     * second, byte-identical 3.8 MB itag 251 file under the plain key, while
     * offline plays came straight off disk.
     */
    private fun completeSibling(videoId: String, preferred: String, skip: (String) -> Boolean = { false }): String? {
        if (openedCache == null) return null
        // Ahead of the connectivity check, which is a binder call: nearly every
        // open is of an entry that already holds something.
        // [KO] MUZO-CACHE-1: a Muzo copy is no answer for a barred row ([skip]), nor is a sibling holding one.
        if (cache.getCachedSpans(preferred).isNotEmpty() && !skip(preferred)) return null
        val siblings = listOf(videoId, "$videoId$ALT_SUFFIX", "$videoId$ALT_SUFFIX-noatmos")
            .filter { it != preferred && !skip(it) }
        // [KO] A copy whose source row was refused since (another recording) is no sibling.
        if (isOffline()) return siblings.firstOrNull { key -> isComplete(key) && !isRefusedCopy(key) }
        if (preferred != videoId && !skip(preferred)) return null
        return siblings.firstOrNull { key -> isComplete(key) && isKeptOrigin(key) && !isRefusedCopy(key) }
    }

    /**
     * A complete upgraded rendition of [videoId], if one is on disk.
     *
     * Checked before [completeSibling] because that function deliberately stops
     * as soon as the preferred base entry holds anything: the Opus copy from an
     * earlier play is complete and would otherwise keep winning for the rest of
     * the track's life, even though the verified lossless copy sits fully
     * cached under `videoId#hifi`. See [CacheRenditionChoice].
     */
    /** [KO] hq-lossless */
    private fun completeUpgradeRendition(videoId: String, skip: (String) -> Boolean = { false }): String? =
        koLossless.completeUpgradeRendition(videoId, skip) // [KO] hq-lossless

    /** [KO] MUZO-CACHE-1: whether [key]'s entry was written from a Muzo stream (its served-source tag). */
    private fun isMuzoCopy(key: String): Boolean = runCatching {
        if (openedCache == null) return@runCatching false
        com.music.bitchord.ko.KoMuzoCacheGate.muzoServed(
            cache.getContentMetadata(key).get(META_SERVED_SOURCE, null as String?),
            com.music.bitchord.ko.KoMuzo.kindOf,
        )
    }.getOrDefault(false)

    /** [KO] Review SW7A-2: keeps [videoId]'s plain key off any complete upgrade copy until the queue moves on. */
    fun deferUpgradeKey(videoId: String) = koLossless.deferUpgradeKey(videoId)

    /** Whether [key] was written from a stream the quality ladder calls lossless. */
    private fun isLosslessRendition(key: String): Boolean = runCatching {
        cache.getContentMetadata(key).get(META_HQ_LOSSLESS, null as String?) == "1"
    }.getOrDefault(false)

    /**
     * Whether [key]'s bytes came from YouTube or JioSaavn — the copies kept
     * past playback, see [Origin]. An addon's file is dropped once the queue
     * moves past it, but until then may sit under `#alt` as an Atmos or
     * lossless rendition nothing ranked above YouTube would serve.
     */
    private fun isKeptOrigin(key: String): Boolean = runCatching {
        val origin = cache.getContentMetadata(key).get(META_ORIGIN, null as String?)
        origin == Origin.YOUTUBE.name || origin == Origin.JIOSAAVN.name
    }.getOrDefault(false)

    /**
     * Who filled the entry the player reads [uri] from, as [recordServed]
     * tagged it — null when nothing is cached for it, or the tag is missing.
     *
     * The one record of a track's provenance that outlives the process.
     * [StreamChoice] answers the same question only for a track resolved in
     * this one, and a track replayed from disk after a restart is never
     * resolved at all.
     */
    fun originOf(uri: Uri): Origin? {
        if (openedCache == null || uri.scheme != "bitchord") return null
        val key = keyFactory.buildCacheKey(DataSpec(uri))
        return runCatching { cache.getContentMetadata(key).get(META_ORIGIN, null as String?) }
            .getOrNull()
            ?.let { name -> Origin.values().firstOrNull { it.name == name } }
    }

    /**
     * Whether [key] already holds bytes of YouTube's own stream.
     *
     * Such an entry may only be finished by YouTube. [CacheDataSource] serves
     * what is on disk without a resolve and calls the resolver only where the
     * bytes run out, so any other source answering that call is a different
     * file streamed into the middle of a WebM — the corruption [StreamChoice]
     * exists to prevent, reachable whenever [StreamChoice] has nothing to say:
     * after a restart, or once its choice has expired.
     */
    fun heldByYouTube(key: String?): Boolean {
        if (key == null || openedCache == null) return false
        return runCatching {
            cache.getCachedSpans(key).isNotEmpty() &&
                cache.getContentMetadata(key).get(META_ORIGIN, null as String?) == Origin.YOUTUBE.name
        }.getOrDefault(false)
    }

    /** [KO] MUZO-CACHE-1: whether the entry [key] holds no bytes at all (no open cache holds none; an unreadable one: false). */
    fun holdsNothing(key: String): Boolean {
        if (openedCache == null) return true
        return runCatching { cache.getCachedSpans(key).isEmpty() }.getOrDefault(false)
    }

    /** Whether every byte of the entry [key] is on disk. */
    private fun isComplete(key: String): Boolean = runCatching {
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        length > 0 && cache.isCached(key, 0, length)
    }.getOrDefault(false)

    /**
     * Whether the device has no usable connection right now. Asked by the
     * places that must behave differently offline — choosing a cache entry,
     * and deciding whether a failed read means the bytes on disk are bad.
     */
    /** [KO] offline-policy */
    fun isOffline(): Boolean = KoNetworkPolicy.isOffline(appContext) // [KO] offline-policy

    /**
     * Splits the `#alt` bucket in two along whatever this process currently
     * believes about Dolby Atmos, so a listener who turns the setting off
     * cannot be handed an Atmos file back out of the cache.
     *
     * Without this, `#alt` names one entry regardless of which rendition of
     * "not YouTube" ended up in it, and [CacheDataSource] answers from that
     * entry without ever calling the resolver — see the class doc. A track
     * first played with Atmos on writes an Atmos file under `#alt`; turning
     * the setting off changes nothing about that file, so the very next play
     * of the same track reads it straight off disk, atmosAllowed check and
     * all, because the check lives in [ModuleSource.unplayable] and that code
     * never runs. The suffix means "atmos off" resolves and caches under a
     * key the "atmos on" file was never written to, so the setting actually
     * takes effect on replay; flipping back on reads the original file again
     * rather than re-fetching it.
     */
    private fun atmosKeySuffix(): String =
        if (DeviceCodecs.playsDolbyAtmos && AppSettings.dolbyAtmos.value) "" else "-noatmos"

    /**
     * Which kind of server a cache entry's bytes came from, as recorded by
     * [recordServed].
     *
     * Only [YOUTUBE] and [JIOSAAVN] are kept on disk once a track stops
     * playing — they are what the player reaches first, before any addon
     * has answered, so they are the copies worth having instantly next time.
     * Everything else — an addon's or a module's stream, a lossless upgrade
     * from one of them — is [OTHER]: cached while it plays, so seeking and
     * Automix's analysis work exactly as before, then dropped by
     * [dropForeignEntries].
     *
     * The origin alone is not what the Cached songs folder shows. An entry is
     * listed only once the player has actually played the track from it
     * ([META_PLAYED]) — not for Automix's own YouTube Opus copy
     * ([META_ANALYSIS]), which is a separate download made for analysis even
     * while the track plays from JioSaavn or an addon, and not for read-ahead
     * of a track the queue never reached.
     */
    enum class Origin { YOUTUBE, JIOSAAVN, OTHER }

    /** One track in the Cached songs folder. */
    data class CachedSong(
        val song: Song,
        val origin: Origin,
        /** Bytes on disk across every kept rendition of the track. */
        val bytes: Long,
        /** When any of those bytes were last read or written, epoch millis. */
        val lastUsedMs: Long,
        /**
         * Whether one of those renditions is on disk from first byte to last —
         * what playing it with no connection, and saving it to Downloads
         * straight from the cache, both need. See [completeCopyOf].
         */
        val complete: Boolean,
    )

    private val _contentsChanged = MutableStateFlow(0)

    /** Bumped whenever the cache is emptied, so an open Cached songs folder can re-read itself. */
    val contentsChanged: StateFlow<Int> = _contentsChanged.asStateFlow()

    private val koEvents = KoRenditionEvents( // [KO] rendition-completion
        cache = { openedCache },
        renditionFor = ::renditionFor,
        renditionKeysFor = ::renditionKeysFor,
    )

    /** [KO] rendition-completion */
    val renditionCompleted: SharedFlow<String> get() = koEvents.renditionCompleted // [KO] rendition-completion

    /** [KO] rendition-completion */
    val completedRenditions: StateFlow<Set<String>> get() = koEvents.completedRenditions // [KO] rendition-completion

    /** [KO] rendition-completion */
    fun watchRenditionCompletion(videoId: String) = koEvents.watch(videoId, ALT_SUFFIX) // [KO] rendition-completion

    /** [KO] rendition-completion */
    internal fun completionSurvivesSpanRemoval(
        removedKey: String,
        remainingKeys: List<String>,
        isComplete: (String) -> Boolean,
    ): Boolean = KoRenditionEvents.completionSurvivesSpanRemoval(
        removedKey,
        remainingKeys,
        isComplete,
    )

    /** [KO] served-progress */
    val served: SharedFlow<String> get() = koEvents.served // [KO] rendition-completion

    /** [KO] served-progress */
    private fun notePlayedBytes(videoId: String, bytes: Int) = koEvents.notePlayedBytes(videoId, bytes) // [KO] rendition-completion

    /**
     * What the queue said about the tracks the cache is about to hold.
     *
     * The resolver seam [recordServed] runs at only has a DataSpec in hand —
     * a read-ahead URI is nothing but a video id — so the title and artwork
     * the folder shows are noted here by the player as tracks are queued
     * up and become current. Bounded: only tracks near the playhead are ever
     * being written.
     */
    private val notedSongs = ConcurrentHashMap<String, Song>()

    /**
     * Tracks that have become current this session — the ones playback has
     * really played. Read by [recordServed] for entries whose first bytes
     * arrive after the track became current.
     */
    private val playedIds = ConcurrentHashMap.newKeySet<String>()

    /**
     * Remembers [songs]' metadata for the cache entries they are about to
     * fill, and backfills it into any entry already tagged without it.
     */
    fun noteSongs(songs: List<Song>) {
        val playable = songs.filter { it.localUri == null && it.videoId.isNotBlank() }
        if (playable.isEmpty()) return
        if (notedSongs.size > MAX_NOTED_SONGS) notedSongs.clear()
        playable.forEach { notedSongs[it.videoId] = it }
        if (openedCache == null) return
        scope.launch {
            val keys = cache.keys
            playable.forEach { song ->
                val base = cacheKeyBaseOf(song.videoId)
                keys.filter { it == base || it.startsWith("$base#") }.forEach { key ->
                    runCatching {
                        val meta = cache.getContentMetadata(key)
                        if (meta.get(META_ORIGIN, null as String?) == null) return@runCatching
                        if (meta.get(META_TITLE, null as String?) != null &&
                            meta.get(META_ART, null as String?) != null
                        ) {
                            return@runCatching
                        }
                        cache.applyContentMetadataMutations(
                            key,
                            ContentMetadataMutations().also { describe(it, song, null) },
                        )
                    }
                }
            }
        }
    }

    /**
     * The track [song] just became current, playing from [uri]: marks the
     * entry the player reads it from as played — see [Origin].
     *
     * The key comes from the same [keyFactory] the player's [CacheDataSource]
     * uses, so it names exactly the rendition playback is reading, never a
     * sibling copy something else wrote. A track replayed entirely from disk
     * never reaches [recordServed], so this is also what keeps such a replay
     * counted. If the entry doesn't exist yet, [recordServed] marks it as its
     * first bytes arrive.
     */
    fun notePlayed(song: Song, uri: Uri?) {
        if (song.localUri != null || song.videoId.isBlank()) return
        if (playedIds.size > MAX_NOTED_SONGS) playedIds.clear()
        playedIds += song.videoId
        noteSongs(listOf(song))
        if (openedCache == null || uri?.scheme != "bitchord") return
        scope.launch {
            val key = keyFactory.buildCacheKey(DataSpec(uri))
            runCatching {
                val meta = cache.getContentMetadata(key)
                if (meta.get(META_ORIGIN, null as String?) == null) return@runCatching
                if (meta.get(META_PLAYED, null as String?) != null) {
                    updatePurgeCandidate(key, purgeCandidate(meta))
                    return@runCatching
                }
                cache.applyContentMetadataMutations(
                    key,
                    ContentMetadataMutations().set(META_PLAYED, "1"),
                )
                updatePurgeCandidate(
                    key,
                    BatteryPolicy.cacheEntryNeedsPurge(
                        origin = meta.get(META_ORIGIN, null as String?),
                        foreignOrigin = Origin.OTHER.name,
                        hasAnalysis = meta.get(META_ANALYSIS, null as String?) != null,
                        hasPlayback = meta.get(META_PLAYBACK, null as String?) != null,
                        hasPlayed = true,
                    ),
                )
            }
        }
    }

    /**
     * Tags the cache entry [spec] is filling with who is serving it.
     *
     * Called from the player's resolving data source, the one place where the
     * `bitchord://` request and the real stream URL it resolved to are both in
     * hand — see PlaybackService. [CacheDataSource] has already put the cache
     * key it is writing under into [DataSpec.key], so the tag lands on exactly
     * the entry being filled, whichever rendition that is.
     *
     * Stored in the entry's own content metadata rather than a side table:
     * it is evicted, discarded and cleared together with the bytes it
     * describes, and there is nothing to keep in step.
     */
    fun recordServed(spec: DataSpec, servedUrl: String) {
        if (openedCache == null) return
        if (spec.uri.scheme != "bitchord") return
        val mediaId = mediaIdIn(spec.uri) ?: return
        koEvents.noteServed(mediaId) // [KO] served-progress
        val key = spec.key ?: keyFactory.buildCacheKey(spec)
        val origin = originOf(spec.uri, mediaId, servedUrl)
        // [KO] MUZO-CACHE-1: a barred row's own plain `#nomuzo` entry is filled from YouTube only; no source to name.
        // (Its upgrade entry is filled by its own parked stream, which names itself.)
        val youtubeOnly = com.music.bitchord.ko.KoMuzoCacheGate.isDiverted(key) && QualityUpgrade.cacheTag(spec.uri) == null
        val servedSource = if (youtubeOnly) null else servedSourceOf(spec.uri, mediaId).identity
        val song = notedSongs[mediaId]
        // Automix's analysis-only read: its own YouTube Opus download, made
        // whatever the track is actually playing from. Never playback.
        val analysis = AutomixAnalysisSource.requestsYouTubeOpus(
            spec.uri.getQueryParameter(AutomixAnalysisSource.OPUS_QUERY_PARAMETER),
        )
        runCatching {
            val meta = cache.getContentMetadata(key)
            fun has(name: String) = meta.get(name, null as String?) != null
            val usedByPlayback = has(META_PLAYBACK) || !analysis
            val played = has(META_PLAYED) || (!analysis && mediaId in playedIds)
            val tagged = meta.get(META_ORIGIN, null as String?) == origin.name &&
                meta.get(META_MEDIA_ID, null as String?) == mediaId &&
                (servedSource == null || meta.get(META_SERVED_SOURCE, null as String?) == servedSource) &&
                has(META_PLAYBACK) == usedByPlayback &&
                (usedByPlayback || has(META_ANALYSIS)) &&
                has(META_PLAYED) == played
            // Every re-open — a seek, a continuation fetch — passes through
            // here. Only write when something would actually change.
            if (tagged && (song == null || has(META_TITLE))) {
                updatePurgeCandidate(key, purgeCandidate(meta))
                return
            }
            cache.applyContentMetadataMutations(
                key,
                ContentMetadataMutations().also { mutations ->
                    mutations.set(META_ORIGIN, origin.name)
                    mutations.set(META_MEDIA_ID, mediaId)
                    if (servedSource != null) mutations.set(META_SERVED_SOURCE, servedSource)
                    if (usedByPlayback) mutations.set(META_PLAYBACK, "1") else mutations.set(META_ANALYSIS, "1")
                    if (played) mutations.set(META_PLAYED, "1")
                    describe(mutations, song, spec.uri)
                },
            )
            updatePurgeCandidate(
                key,
                BatteryPolicy.cacheEntryNeedsPurge(
                    origin = origin.name,
                    foreignOrigin = Origin.OTHER.name,
                    hasAnalysis = !usedByPlayback,
                    hasPlayback = usedByPlayback,
                    hasPlayed = played,
                ),
            )
        }.onFailure {
            TrackLog.d(TAG, "could not tag cache entry $key: ${it.message}", about = mediaId)
        }
    }

    /**
     * Whose file [servedUrl] is.
     *
     * The host settles it for the two kinds that are kept: YouTube only ever
     * hands out googlevideo URLs and JioSaavn its own CDN. The source that was
     * chosen is the fallback, for a JioSaavn URL on a host this doesn't know
     * — read in the same order the resolver answers in: an upgrade's stream,
     * then a source-backed track's own source, then the choice already
     * serving the track. Anything not positively one of the two is [Origin.OTHER].
     */
    private fun originOf(uri: Uri, mediaId: String, servedUrl: String): Origin {
        val host = runCatching { Uri.parse(servedUrl).host }.getOrNull()?.lowercase(Locale.ROOT).orEmpty()
        if (host.endsWith("googlevideo.com") || host.endsWith("youtube.com")) return Origin.YOUTUBE
        if (host.endsWith("saavncdn.com") || host.endsWith("jiosaavn.com")) return Origin.JIOSAAVN
        val kind = servedSourceOf(uri, mediaId).configId?.let { SourceRegistry.config(it)?.kind }
        return if (kind == SourceKind.JIOSAAVN) Origin.JIOSAAVN else Origin.OTHER
    }

    /**
     * The source that filled the entry [uri] names, as far as the resolver
     * knows it: an upgrade's stream, a source-backed track's own source, or
     * the choice already serving the track.
     */
    private fun servedSourceOf(uri: Uri, mediaId: String): ServedSource {
        // [KO] MUZO-CACHE-1: the resolver never serves a barred row Muzo's parked or pinned stream, so neither names its entry.
        val barred = com.music.bitchord.ko.KoMuzoCacheGate.barred(
            uri.getQueryParameter("n"),
            uri.getQueryParameter(com.music.bitchord.ko.KoMuzoRow.PARAM),
        )
        val muzoBarred: (SourceStream) -> Boolean = { barred && com.music.bitchord.ko.KoMuzo.isMuzo(it) }
        val upgrade = QualityUpgrade.forcedStream(uri)?.takeUnless(muzoBarred)
        val choice = if (upgrade == null && uri.getQueryParameter("s") == null) {
            StreamChoice.of(mediaId)?.takeUnless(muzoBarred)
        } else {
            null
        }
        val configId = when {
            upgrade != null -> upgrade.sourceConfigId
            uri.getQueryParameter("s") != null -> uri.getQueryParameter("s")
            else -> choice?.sourceConfigId
        }
        val stream = upgrade ?: choice
        return ServedSource(
            configId = configId,
            trackId = stream?.trackId ?: uri.getQueryParameter("t"),
            codec = stream?.format?.codec,
        )
    }

    private data class ServedSource(
        val configId: String?,
        val trackId: String?,
        val codec: String?,
    ) {
        val identity: String? get() = sourceIdentity(configId, trackId, codec)
    }

    /**
     * A stable name for one source's rendition of one track. The codec is part
     * of it so a stereo copy and an Atmos copy of the same row are not the
     * same file.
     */
    private fun sourceIdentity(configId: String?, trackId: String?, codec: String?): String? =
        configId?.let { listOfNotNull(it, trackId, codec).joinToString("|") }

    /** Writes what the folder shows about a track into [mutations]. */
    private fun describe(mutations: ContentMetadataMutations, song: Song?, uri: Uri?) {
        val title = song?.title?.takeIf { it.isNotBlank() } ?: uri?.getQueryParameter("n")
        val artist = song?.artist?.takeIf { it.isNotBlank() } ?: uri?.getQueryParameter("a")
        val album = song?.albumName?.takeIf { it.isNotBlank() } ?: uri?.getQueryParameter("l")
        val duration = song?.durationText
            ?: uri?.getQueryParameter("d")?.toIntOrNull()?.let { "%d:%02d".format(Locale.ROOT, it / 60, it % 60) }
        title?.takeIf { it.isNotBlank() }?.let { mutations.set(META_TITLE, it) }
        artist?.takeIf { it.isNotBlank() }?.let { mutations.set(META_ARTIST, it) }
        album?.takeIf { it.isNotBlank() }?.let { mutations.set(META_ALBUM, it) }
        duration?.takeIf { it.isNotBlank() }?.let { mutations.set(META_DURATION, it) }
        song?.thumbnailUrl?.takeIf { it.isNotBlank() }?.let { mutations.set(META_ART, it) }
    }

    /**
     * Every track the player has played from YouTube or JioSaavn audio that is
     * still on disk, most recently used first — what the Cached songs folder
     * lists. Only the entries playback read from count; see [Origin].
     *
     * A track owns up to several entries (see [keyFactory]); they are folded
     * into one row. Spans are checked against the disk rather than trusted:
     * the system's "Clear cache" deletes the files underneath a running
     * [SimpleCache], which goes on believing in them until it next reads one.
     */
    suspend fun cachedSongs(): List<CachedSong> = withContext(Dispatchers.IO) {
        // A page read, not a hot path: opening the cache here is exactly what
        // the caller is asking for, and it is off the main thread.
        class Entry(
            val origin: Origin,
            val meta: ContentMetadata,
            val bytes: Long,
            val touched: Long,
            val complete: Boolean,
        )
        val byTrack = LinkedHashMap<String, MutableList<Entry>>()
        for (key in cache.keys) {
            val meta = runCatching { cache.getContentMetadata(key) }.getOrNull() ?: continue
            val origin = meta.get(META_ORIGIN, null as String?)
                ?.let { runCatching { Origin.valueOf(it) }.getOrNull() }
                ?: continue
            if (origin == Origin.OTHER) continue
            if (meta.get(META_PLAYED, null as String?) == null) continue
            val mediaId = meta.get(META_MEDIA_ID, null as String?) ?: continue
            val spans = cache.getCachedSpans(key).filter { it.isCached && it.file?.exists() == true }
            val bytes = spans.sumOf { it.length }
            if (bytes <= 0L) continue
            val touched = spans.maxOf { it.lastTouchTimestamp }
            val length = ContentMetadata.getContentLength(meta)
            val complete = length > 0 && bytes >= length && cache.isCached(key, 0, length)
            byTrack.getOrPut(mediaId) { mutableListOf() } += Entry(origin, meta, bytes, touched, complete)
        }
        byTrack.map { (mediaId, entries) ->
            fun field(name: String): String? =
                entries.firstNotNullOfOrNull { it.meta.get(name, null as String?)?.takeIf(String::isNotBlank) }
            val bytes = entries.sumOf { it.bytes }
            val lastUsed = entries.maxOf { it.touched }
            val origin = entries.maxBy { it.bytes }.origin
            val complete = entries.any { it.complete }
            val noted = notedSongs[mediaId]
            val art = field(META_ART) ?: noted?.thumbnailUrl
                ?: mediaId.takeIf { SourceRegistry.parseTrackKey(it) == null }
                    ?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" }
            CachedSong(
                song = StoredSongDisplay.clean(
                    Song(
                        videoId = mediaId,
                        title = field(META_TITLE) ?: noted?.title?.takeIf(String::isNotBlank) ?: mediaId,
                        artist = field(META_ARTIST) ?: noted?.artist.orEmpty(),
                        thumbnailUrl = art,
                        durationText = field(META_DURATION) ?: noted?.durationText,
                        albumName = field(META_ALBUM) ?: noted?.albumName,
                        // The row's second line: where the copy came from, what
                        // it costs on disk, and — when only part of it is there —
                        // that it will need a connection to play to the end.
                        downloadFormat = listOfNotNull(
                            origin.label,
                            formatBytes(bytes),
                            appContext?.getString(R.string.cached_song_partial)?.takeUnless { complete },
                        ).joinToString(" · "),
                        localDateAddedSeconds = lastUsed / 1000,
                    ),
                ),
                origin = origin,
                bytes = bytes,
                lastUsedMs = lastUsed,
                complete = complete,
            )
        }.sortedByDescending { it.lastUsedMs }
    }

    /** Every cache key holding a rendition of [mediaId]; see [keyFactory]. */
    private fun keysOf(mediaId: String): List<String> {
        val base = cacheKeyBaseOf(mediaId)
        return cache.keys.filter { key ->
            key == base || key.startsWith("$base#") ||
                runCatching { cache.getContentMetadata(key).get(META_MEDIA_ID, null as String?) }
                    .getOrNull() == mediaId
        }
    }

    /**
     * Whether the cache holds any bytes of [mediaId] — what decides whether a
     * song's menu offers to remove it from the cache. Reads the index, so call
     * it off the main thread.
     */
    fun holds(mediaId: String): Boolean {
        if (openedCache == null || mediaId.isBlank()) return false
        return keysOf(mediaId).any { key -> cache.getCachedSpans(key).any { it.isCached } }
    }

    /**
     * Takes every rendition of [mediaId] off disk, and with it the track's row
     * in the Cached songs folder. The listener asked, from a song's menu or
     * the folder itself.
     *
     * A track that is playing right now keeps playing: the reader already has
     * its file open, and whatever it fetches after this is written back. It is
     * forgotten as played, though, so those bytes come back as ordinary cache
     * the folder does not list rather than undoing the removal in front of the
     * listener.
     *
     * @return how many entries went.
     */
    suspend fun remove(mediaId: String): Int = withContext(Dispatchers.IO) {
        if (openedCache == null || mediaId.isBlank()) return@withContext 0
        playedIds.remove(mediaId)
        analysisHeads.remove(mediaId)
        analysisHeadsInFlight.remove(mediaId)
        analysisHeadDeferredLogged.remove(mediaId)
        analysisHeadsHeldElsewhere.remove(mediaId)
        analysisHeadWant.remove(mediaId)
        renditionKeys.remove(mediaId)
        var removed = 0
        keysOf(mediaId).forEach { key ->
            runCatching { cache.removeResource(key) }
                .onSuccess {
                    forgetPurgeCandidate(key)
                    removed++
                }
                .onFailure { TrackLog.d(TAG, "cache entry $key still in use: ${it.message}", about = mediaId) }
        }
        TrackLog.d(TAG, "removed $removed cache entries at the listener's request", about = mediaId)
        _contentsChanged.value++
        removed
    }

    /**
     * One rendition of a track that is on disk in full, ready to be copied out
     * by [copyOut] — see [completeCopyOf].
     */
    class CompleteCopy(
        internal val key: String,
        val length: Long,
        /** The file extension its container is saved under: `webm`, `m4a`, `flac` or `wav`. */
        val extension: String,
        val mimeType: String,
    )

    /**
     * The best complete copy of [mediaId] the cache holds, or null when none
     * is whole or its container is not one a download can be filed as.
     *
     * This is what lets the Cached songs folder save a track to Downloads
     * without the network — the bytes are already here, and fetching them
     * again would spend the listener's data on a file they have. The largest
     * complete rendition is taken, which across one track's renditions is the
     * highest quality. A copy made for the watch is never offered: it is
     * capped below what the phone would keep.
     *
     * The container is read off the file's own first bytes rather than
     * inferred from where it came from: a substituted rendition can be any of
     * several, and a manifest cached by mistake must not become a `.flac`.
     */
    fun completeCopyOf(mediaId: String): CompleteCopy? {
        if (openedCache == null || mediaId.isBlank()) return null
        return keysOf(mediaId)
            .filterNot { it.endsWith("#watch") }
            // Never an addon's own file. Those are kept to be *played* — see
            // [keepsAddonCopy] — and an addon whose manifest says
            // `allowDownloads: 0` plays but does not download. Copying its file
            // out of the cache would be a download it was never asked about,
            // so the network route decides instead, where that rule is applied.
            .filterNot { key ->
                runCatching { cache.getContentMetadata(key).get(META_ORIGIN, null as String?) }
                    .getOrNull() == Origin.OTHER.name
            }
            .mapNotNull { key ->
                val length = runCatching { ContentMetadata.getContentLength(cache.getContentMetadata(key)) }
                    .getOrDefault(C.LENGTH_UNSET.toLong())
                if (length <= 0 || !cache.isCached(key, 0, length)) return@mapNotNull null
                val (extension, mime) = containerOf(key) ?: return@mapNotNull null
                CompleteCopy(key, length, extension, mime)
            }
            .maxByOrNull { it.length }
    }

    /**
     * Whether [mediaId] already has a whole lossless rendition on disk.
     *
     * The automatic high-quality pass leaves such a song alone: the copy
     * answers the request, and fetching the verified pair again would only
     * spend network and battery on bytes that are already here. A copy made
     * for the watch is excluded, exactly as in [completeCopyOf].
     */
    /** [KO] hq-lossless */
    fun hasCompleteLosslessCopy(mediaId: String): Boolean = koLossless.hasCompleteLosslessCopy(mediaId) // [KO] hq-lossless

    /** The container of the entry [key], from the magic at its very start. */
    private fun containerOf(key: String): Pair<String, String>? =
        headOf(key)?.let(::cachedContainerOf)

    /**
     * The opening of the entry [key], read from the span that starts the file —
     * null when nothing is cached from position 0, or when the read failed.
     * Null is not evidence of anything.
     *
     * [StreamContainerSniff.HEAD_BYTES] is read rather than the twelve bytes
     * [cachedContainerOf] needs, because a FLAC can carry an ID3 tag in front
     * of its marker. Twelve bytes saw only the tag and called the file lossy;
     * [StreamContainerSniff.headForRefusal] reads on past it when the tag says
     * there is more, exactly as the stream probe does.
     */
    private fun headOf(key: String): ByteArray? {
        val file = cache.getCachedSpans(key)
            .firstOrNull { it.position == 0L && it.isCached }
            ?.file
            ?.takeIf { it.exists() }
            ?: return null
        val opening = ByteArray(StreamContainerSniff.HEAD_BYTES)
        val read = runCatching { file.inputStream().use { it.read(opening) } }.getOrDefault(-1)
        if (read <= 0) return null
        val first = opening.copyOf(read)
        return StreamContainerSniff.headForRefusal(first) { wanted ->
            if (wanted > MAX_HEAD_BYTES) return@headForRefusal null
            val extended = ByteArray(wanted)
            val readMore = runCatching { file.inputStream().use { it.read(extended) } }.getOrDefault(-1)
            extended.takeIf { readMore >= wanted }
        }
    }

    /**
     * Why the rendition [uri] names may not be played as it is, or null when it
     * may — the cache's half of the bar a fresh stream clears before the player
     * starts on it (see [com.music.bitchord.ko.KoStreamProbe]).
     *
     * Nothing else asks this. A cached rendition is served by
     * [CacheDataSource] without ever reaching the resolver, so no check that
     * inspects a *stream* ever sees these bytes, and one written by an earlier
     * play of a lying row plays its wrong audio to the end of the track.
     *
     * Call it off the main thread: it reads the cache index and the file's head.
     *
     * Only half of that bar reaches a `#alt` copy. The LOSSY_BYTES half needs
     * [isLosslessRendition], a tag an upgrade's whole-file fetch writes and an
     * addon's `#alt` fill does not carry, so what is checked there is the
     * runtime alone; a copy that claimed lossless, is really lossy and has the
     * right length is not caught. Likewise [invalidateAddonRendition] never
     * touches a copy written before [META_SERVED_SOURCE] existed. Both are
     * deliberate: a deletion decided on a guess is worse than a lossy copy of
     * the right song. YouTube's own bytes under `#alt` (see
     * `VersionAudioAligner.isYouTubeUnderAltKey`) are tagged with a YouTube
     * origin, so the invalidation never takes them.
     *
     * @param rowSeconds the runtime the catalogue row states.
     * @param renditionSeconds the runtime measured off these bytes, when the
     *   decoder has said what it is — null leaves that half of the question
     *   unanswered rather than answered "fine".
     */
    fun refusalForCachedRendition(
        uri: Uri,
        rowSeconds: Int?,
        renditionSeconds: Int?,
    ): CachedRenditionBar.Refusal? {
        if (openedCache == null || uri.scheme != "bitchord") return null
        val key = keyFactory.buildCacheKey(DataSpec(uri))
        return CachedRenditionBar.refusal(
            // Only the tag written when a whole rendition was fetched from a
            // stream the ladder called lossless. The key's `#hifi` suffix is not
            // read as a claim: a rendition can also be filled by a swap, and a
            // deletion decided on a suffix is one decided on a name.
            claimsLossless = isLosslessRendition(key),
            head = headOf(key),
            rowSeconds = rowSeconds,
            renditionSeconds = renditionSeconds,
        )
    }

    /**
     * Throws away the copy an addon filled for [mediaId] because the file that
     * addon serves for this track was just refused for not being what its own
     * row claimed — see [com.music.bitchord.ko.KoStreamProbe].
     *
     * Without this the refusal bought one play: the same bad bytes sat under
     * `#alt`, [CacheDataSource] served them on the next play without a resolve,
     * and nothing that checks a stream ever looked at them again.
     *
     * Only the copy the refused stream itself wrote goes. The substitute
     * bucket can also hold a normal copy from another addon, a complete copy
     * kept for offline use, or a normal Atmos copy; none of those is the file
     * that was just refused. The entry's own [META_ORIGIN] and
     * [META_SERVED_SOURCE] tags are the only evidence, and an entry without
     * them is left alone rather than guessed at.
     *
     * Runs on the caller's thread; call it off the main one.
     *
     * @return true when the refused copy was actually removed.
     */
    fun invalidateAddonRendition(mediaId: String, refused: SourceStream): Boolean {
        if (openedCache == null || mediaId.isBlank()) return false
        val refusedSource = sourceIdentity(refused.sourceConfigId, refused.trackId, refused.format.codec)
        if (refusedSource == null) {
            TrackLog.d(
                TAG,
                "kept cached renditions for $mediaId: the refused stream names no source",
                about = mediaId,
            )
            return false
        }
        var removed = false
        CachedRenditionBar.candidateKeys(mediaId).forEach { key ->
            if (cache.getCachedSpans(key).isEmpty()) return@forEach
            val meta = runCatching { cache.getContentMetadata(key) }.getOrNull() ?: return@forEach
            val entrySource = meta.get(META_SERVED_SOURCE, null as String?)
            val isAddon = meta.get(META_ORIGIN, null as String?) == Origin.OTHER.name
            if (!CachedRenditionBar.wroteRefusedCopy(isAddon, entrySource, refusedSource)) {
                TrackLog.d(
                    TAG,
                    "kept cached rendition $key: not the refused stream's copy",
                    about = mediaId,
                )
                return@forEach
            }
            runCatching { cache.removeResource(key) }
                .onSuccess {
                    removed = true
                    forgetPurgeCandidate(key)
                    renditionKeys.remove(mediaId)
                    TrackLog.w(
                        TAG,
                        "dropped cached rendition $key: the addon's file for this track does not match its own claim",
                        about = mediaId,
                    )
                }
                .onFailure { TrackLog.d(TAG, "rendition $key still in use: ${it.message}", about = mediaId) }
        }
        return removed
    }

    /**
     * Writes [copy] to [sink] from disk alone, never the network.
     *
     * Read through a [CacheDataSource] with no upstream at all, so a span that
     * has gone missing since [completeCopyOf] looked fails the copy instead of
     * being quietly filled from a stream that may be a different file.
     */
    suspend fun copyOut(
        copy: CompleteCopy,
        sink: java.io.OutputStream,
        onProgress: (written: Long, total: Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        // No upstream factory, so anything not on disk fails rather than streams.
        val source = CacheDataSource.Factory().setCache(cache).createDataSource()
        val spec = DataSpec.Builder()
            .setUri(Uri.parse("bitchord://cache"))
            .setKey(copy.key)
            .setPosition(0)
            .setLength(copy.length)
            .build()
        try {
            source.open(spec)
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            var written = 0L
            while (written < copy.length) {
                ensureActive()
                val read = source.read(buffer, 0, buffer.size)
                if (read == C.RESULT_END_OF_INPUT) break
                sink.write(buffer, 0, read)
                written += read
                onProgress(written, copy.length)
            }
            if (written < copy.length) {
                throw IOException("cached copy ended at $written of ${copy.length} bytes")
            }
        } finally {
            source.close()
        }
    }

    /**
     * [KO] dupdl: the player's in-flight fill of [videoId] from [url], once the
     * player lets go of it, as a copy a download can take instead of fetching
     * the same file again; see [com.music.bitchord.ko.KoPlayersFill]. Null: fetch.
     */
    /** [playersFillOf]'s longest wait for the player to let go: about one song. */
    private const val PLAYERS_FILL_WAIT_MS = 6 * 60_000L

    suspend fun playersFillOf(videoId: String, url: String, extension: String): CompleteCopy? {
        if (openedCache == null || videoId.isBlank()) return null
        val key = cacheKeyOf(Uri.parse("bitchord://watch?v=$videoId"))
        return com.music.bitchord.ko.KoPlayersFill.copyOf(
            url = url,
            extension = extension,
            pinnedUrl = { StreamChoice.of(videoId)?.url },
            playerHolds = { koTracker.playerHoldsKey(key) },
            whole = {
                withContext(Dispatchers.IO) {
                    if (!isComplete(key)) return@withContext null
                    val length = runCatching { ContentMetadata.getContentLength(cache.getContentMetadata(key)) }.getOrDefault(-1L)
                    val (ext, mime) = containerOf(key) ?: return@withContext null
                    CompleteCopy(key, length, ext, mime)
                }
            },
            extensionOf = { it.extension },
            // A paused player can hold the entry for hours: the wait is bounded, and an
            // entry still not whole after it is fetched as before (KoPlayersFill).
            awaitRelease = { kotlinx.coroutines.withTimeoutOrNull(PLAYERS_FILL_WAIT_MS) { koTracker.awaitRelease(key) } },
            log = { TrackLog.d(TAG, "$it ($videoId)", about = videoId) },
        )
    }

    /**
     * [KO] w1120-battery: a whole entry of [videoId] that the same source file
     * filled (source row, codec and the probed length all agree), so a download
     * copies it off disk instead of fetching it again; see
     * [com.music.bitchord.ko.KoSourceCopy]. Null: fetch.
     */
    suspend fun sourceCopyOf(
        videoId: String,
        configId: String?,
        trackId: String?,
        codec: String?,
        totalBytes: Long?,
    ): CompleteCopy? {
        if (openedCache == null || videoId.isBlank()) return null
        val identity = sourceIdentity(configId, trackId, codec) ?: return null
        if (totalBytes == null || totalBytes <= 0L) return null
        return withContext(Dispatchers.IO) {
            val entries = keysOf(videoId).mapNotNull { key ->
                runCatching {
                    val meta = cache.getContentMetadata(key)
                    com.music.bitchord.ko.KoSourceCopy.Entry(
                        key = key,
                        servedSource = meta.get(META_SERVED_SOURCE, null as String?),
                        length = ContentMetadata.getContentLength(meta),
                        complete = isComplete(key),
                        refused = isRefusedCopy(key),
                    )
                }.getOrNull()
            }
            val key = com.music.bitchord.ko.KoSourceCopy.pick(entries, identity, totalBytes)
                ?: return@withContext null
            val (extension, mime) = containerOf(key) ?: return@withContext null
            CompleteCopy(key, totalBytes, extension, mime)
        }
    }

    /**
     * Drops every entry an addon or module filled ([Origin.OTHER]), and every
     * copy Automix downloaded for analysis alone that playback never read,
     * except the ones belonging to [keep] — the tracks around the playhead,
     * whose bytes are still being read, seeked through and analysed.
     *
     * A complete addon copy stays, and plays straight off disk next time —
     * after a restart, or with no connection at all. What goes is what cannot
     * be finished safely: a partial addon file has nobody left to finish it
     * once its signed URL and its [StreamChoice] are gone, and the next
     * resolve may land on a different file and stream it into the middle.
     * Analysis results are kept in their own store, so the analysis-only
     * audio has done its job by then.
     *
     * @param keepAnalysis leaves the analysis-only copies alone, for a caller
     *   that is only after the addon entries — a lowered quality ceiling, which
     *   says nothing about Automix's YouTube Opus heads for the tracks ahead.
     */
    fun dropForeignEntries(keep: Set<String>, keepAnalysis: Boolean = false) {
        if (openedCache == null) return
        koRetention.dropForeignEntries(
            cache = cache,
            keep = keep,
            keepAnalysis = keepAnalysis,
            keepsAddonCopy = ::keepsAddonCopy,
            scope = scope,
            onDropped = { id ->
                analysisHeads.remove(id)
                analysisHeadDeferredLogged.remove(id)
                analysisHeadsHeldElsewhere.remove(id)
                analysisHeadWant.remove(id)
                stalledAnalysisHeads.remove(id)
                renditionKeys.remove(id)
            },
            isRefusedCopy = ::isRefusedCopy, // [KO] LEFT-4
            playerHoldsKey = ::playerHoldsKey, // [KO] LEFT-4
        )
    }

    /**
     * Whether the addon or module file under [key] is worth keeping once the
     * queue has moved past it. Three things, each ruling out a copy that would
     * do harm if it were read again:
     *
     *  - **Complete.** A whole entry is never written to again, so it can't
     *    become the mixed-file seam a partial one is.
     *  - **Not an upgrade's rendition**, unless it is a lossless one whose
     *    clock is still known. [KO] In this fork a plain play opens a complete
     *    `#hifi` copy ([completeUpgradeRendition]) and the lower copies were
     *    deleted for it, so that one is kept; any other `#hifi` entry still
     *    goes, see [com.music.bitchord.ko.koKeepsUpgradeRendition].
     *  - **Audio, by its first bytes.** Tidal answers with a DASH manifest, and
     *    the XML lands under the track's own key; kept, the next play would
     *    read a manifest of expired segment URLs off disk as if it were the
     *    song. WebM, MP4 and FLAC pass, as [cachedContainerOf] reads them.
     */
    private fun keepsAddonCopy(key: String): Boolean =
        com.music.bitchord.ko.koKeepsAddonCopy(key, ::isComplete, { containerOf(it) != null }) { koRetention.keepsUpgradeRendition(cache, it) } && // [KO] AHEAD-1
            // [KO] A refused row's whole copy is another recording: once the queue lets go of it, it goes.
            !isRefusedCopy(key)

    private val koRetention = KoCacheRetention() // [KO] purge-index

    /** [KO] timing-keep */
    fun keepForTiming(videoId: String) = koRetention.keepForTiming(videoId) // [KO] purge-index

    /** [KO] purge-index */
    private fun purgeCandidate(meta: ContentMetadata): Boolean = koRetention.purgeCandidate(meta) // [KO] purge-index

    /** [KO] purge-index */
    private fun updatePurgeCandidate(key: String, candidate: Boolean) = koRetention.update(key, candidate) // [KO] purge-index

    /** [KO] purge-index */
    private fun forgetPurgeCandidate(key: String) = koRetention.forget(key) // [KO] purge-index

    /** The part of a cache key that names the track, before any `#rendition`; see [keyFactory]. */
    private fun cacheKeyBaseOf(mediaId: String): String =
        SourceRegistry.parseTrackKey(mediaId)?.let { (source, track) -> "$source|$track" } ?: mediaId

    private val Origin.label: String
        get() = when (this) {
            Origin.YOUTUBE -> SourceKind.YOUTUBE.label
            Origin.JIOSAAVN -> SourceKind.JIOSAAVN.label
            Origin.OTHER -> "Addon"
        }

    private fun formatBytes(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024) "%.1f GB".format(Locale.ROOT, mb / 1024) else "%.1f MB".format(Locale.ROOT, mb)
    }

    private const val META_ORIGIN = "bc_origin"
    private const val META_MEDIA_ID = "bc_media_id"

    /** The source and rendition that filled the entry, for [invalidateAddonRendition]. */
    private const val META_SERVED_SOURCE = "bc_served_source"
    private const val META_TITLE = "bc_title"
    private const val META_ARTIST = "bc_artist"
    private const val META_ALBUM = "bc_album"
    private const val META_DURATION = "bc_duration"
    private const val META_ART = "bc_art"

    /** Set once a non-analysis request — the player or its read-ahead — has read this entry. */
    private const val META_PLAYBACK = "bc_playback"

    /** Set on an entry Automix's analysis-only YouTube Opus fetch filled. */
    private const val META_ANALYSIS = "bc_analysis"

    /** Set once the player has played the track from this entry. */
    private const val META_PLAYED = "bc_played"

    /**
     * Set on a rendition filled from a stream the quality ladder calls lossless.
     * Read when a plain play request picks between several complete renditions
     * — see [CacheRenditionChoice] — and when the lower-quality copy is dropped.
     */
    private const val META_HQ_LOSSLESS = "bc_hq_lossless"

    private const val MAX_NOTED_SONGS = 256
    private const val COPY_BUFFER_BYTES = 64 * 1024

    /** The most of an ID3 tag [headOf] will read past its first look. */
    private const val MAX_HEAD_BYTES = 64 * 1024

    private const val CACHE_DIR_NAME = "audio_cache"
    private const val LEGACY_CACHE_DIR_NAME = "audio"
    private const val CACHE_STATE_PREFS = "audio_cache_state"
    private const val KEY_CACHE_FORMAT = "cache_format"

    /**
     * Bumped only by a build whose keys or bytes the previous one's cache
     * cannot be read under. Bumping it empties the Cached songs folder for
     * everyone who updates, so it is not for ordinary releases.
     */
    private const val CACHE_FORMAT = 1
    private const val KEY_MATCHING_SCHEMA = "matching_schema"
    private const val MATCHING_SCHEMA = 2
    private const val ALT_SUFFIX = CachedRenditionBar.SUBSTITUTE_SUFFIX

    /**
     * Wraps [upstream] so everything played is written to disk on the way
     * through, and anything already there is served without a request.
     * Local file and content URIs bypass disk caching to prevent redundant writes.
     */
    fun playbackFactory(upstream: DataSource.Factory, awaitingFirstSound: (String) -> Boolean = { false }): DataSource.Factory = DataSource.Factory {
        // [KO] reader-lock
        KoCachingDataSource( // [KO] reader-lock
            cacheDs = cacheFactory(upstream, awaitingFirstSound).createDataSource(),
            upstreamDs = upstream.createDataSource(),
            cacheKeyOf = ::cacheKeyOf,
            notePlayedBytes = ::notePlayedBytes,
            tracker = koTracker, // [KO] reader-lock
            onReaderReleased = ::retryAnalysisHeadIfReaderReleased,
        )
    }

    /**
     * Direct Source Stream's half of [heldByYouTube]: a track whose entry holds
     * YouTube's Opus from an earlier play — one made before the setting was
     * on, or one that started on YouTube and swapped up mid-song — goes to the
     * addon that has it rather than being played from that entry.
     *
     * Direct mode is decided in the resolver, and [CacheDataSource] never
     * calls the resolver for bytes it already holds. So the Opus played
     * instead, and nothing said so: until something pins YouTube, Direct Source
     * Stream also holds the second look off (see
     * [QualityUpgrade.couldStillUpgrade]), so there was no badge and no upgrade,
     * and only clearing the song from the cache brought the addon's copy back.
     *
     * Asked here, before the cache is read, and once per track: an addon
     * answer is pinned in [StreamChoice] and the Opus dropped, so the open that
     * follows misses and resolves to that pin. No answer pins YouTube instead
     * — what the direct resolve falls back to anyway — so the entry is
     * finished by the stream that started it, and the addon's late answer swaps
     * in under it. Either pin ends this check for every later open of the track.
     *
     * Runs on the loader thread, which the resolver blocks in exactly the same
     * way on a direct-mode miss.
     */
    private fun settleDirectEntry(uri: Uri, position: Long, awaitingFirstSound: (String) -> Boolean) {
        if (uri.scheme != "bitchord" || uri.authority != "watch") return
        val videoId = uri.getQueryParameter("v") ?: return
        // A rendition of its own (an upgrade, a revert), the watch's capped
        // copy and Automix's Opus are none of this: each has its own entry.
        if (QualityUpgrade.cacheTag(uri) != null ||
            uri.getQueryParameter(WATCH_READ_PARAM) != null ||
            AutomixAnalysisSource.requestsYouTubeOpus(
                uri.getQueryParameter(AutomixAnalysisSource.OPUS_QUERY_PARAMETER),
            )
        ) {
            return
        }
        if (!DirectSourceGate.isActive() || StreamChoice.of(videoId) != null) return
        val key = keyFactory.buildCacheKey(DataSpec(uri))
        if (!heldByYouTube(key) || isOffline()) return
        // [KO] cold2: the row the listener waits on plays YouTube's cached bytes now; the settle runs behind it.
        if (com.music.bitchord.ko.KoCachedPrefixStart.takesOver(videoId, SourceResolver.targetIn(uri), runCatching { cache.getCachedLength(key, position, com.music.bitchord.ko.KoCachedPrefixStart.MIN_AHEAD_BYTES) }.getOrDefault(0L), isComplete(key))) return
        try {
            runBlocking<Unit>(TrackLog.about(videoId)) {
                // The same hold the resolver applies, so a track prepared early
                // for a gapless start is not searched for before its window.
                DirectSourceGate.awaitOpen(videoId)
                val current = awaitingFirstSound(videoId)
                fun silentStart() = current && awaitingFirstSound(videoId)
                // A substitution that already broke this track is refused for the
                // rest of this play — [StreamChoice.refuseSubstitutes] — so the
                // resolver will not take an addon's copy of it. Searching the
                // addons here anyway is a walk in front of the first note whose
                // answer is already thrown away, and pinning one would hand the
                // resolver the very stream that was just refused. The YouTube
                // half below is still worth doing.
                val settle = com.music.bitchord.ko.KoFirstSound.settleDirect(videoId, SourceResolver.targetIn(uri), StreamChoice.substitutesRefused(videoId), ::silentStart) // [KO] first-sound
                val addon = settle.addon
                // Read-ahead may have settled it while this waited.
                if (StreamChoice.of(videoId) != null) return@runBlocking
                if (addon != null) {
                    dropYouTubeEntry(key, videoId)
                    // Pinned only once the Opus is really gone. Otherwise the
                    // addon's file would continue it, and YouTube finishing its
                    // own entry is the lesser loss.
                    if (!heldByYouTube(key)) {
                        StreamChoice.remember(videoId, addon, substituted = true)
                        return@runBlocking
                    }
                }
                settle.youTube.await() // [KO] first-sound: walked beside the lookup
                    .onFailure {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        // With no cached bytes to play, another resolve in this open would repeat both walks.
                        if (silentStart() && cache.getCachedLength(key, position, 1) <= 0) throw it
                    }
                    .getOrNull()
                    ?.let { url ->
                        StreamChoice.remember(
                            videoId,
                            SourceStream(url, headers = StreamResolver.mediaHeadersFor(url)),
                            substituted = false,
                        )
                        DirectSourceGate.startedOnYouTube(videoId, SourceResolver.targetIn(uri))
                    }
            }
        } catch (e: InterruptedException) {
            // A released media period interrupts its loader; that is a skip.
            throw java.io.InterruptedIOException("direct lookup for $videoId interrupted")
        }
    }

    /** Clears [key]'s YouTube bytes so an addon's file can fill it from the top. */
    private fun dropYouTubeEntry(key: String, videoId: String) {
        runCatching { cache.removeResource(key) }
            .onSuccess { TrackLog.d(TAG, "dropped cached YouTube copy $key for the addon's", about = videoId) }
            .onFailure { TrackLog.d(TAG, "cache entry $key still in use: ${it.message}", about = videoId) }
    }

    /** Commits every [FRAGMENT_BYTES], so what one reader writes another can read soon after. */
    private fun cacheSink() = CacheDataSink.Factory().setCache(cache).setFragmentSize(FRAGMENT_BYTES)

    private fun cacheFactory(upstream: DataSource.Factory, awaitingFirstSound: (String) -> Boolean): DataSource.Factory = DataSource.Factory {
        val inner = CacheDataSource.Factory()
            .setCache(cache)
            .setCacheWriteDataSinkFactory(cacheSink())
            .setUpstreamDataSourceFactory(upstream)
            .setCacheKeyFactory(keyFactory)
            // A cache write that fails (full disk, evicted mid-write) should drop
            // to streaming, not surface as a playback error.
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .createDataSource()
        // [KO] first-audio: the player takes the entry back before reading it.
        object : DataSource {
            private var koOpened: Uri? = null // [KO] dupdl

            override fun addTransferListener(transferListener: TransferListener) =
                inner.addTransferListener(transferListener)

            override fun open(dataSpec: DataSpec): Long {
                settleDirectEntry(dataSpec.uri, dataSpec.position, awaitingFirstSound) // [KO] cold2: where the read starts
                yieldAnalysisHeadToPlayback(cacheKeyOf(dataSpec.uri), dataSpec.uri.getQueryParameter("v"))
                koOpened = dataSpec.uri; koLossless.seedForPlayer(dataSpec.uri) // [KO] dupdl: the verify head, not byte 0 again
                return inner.open(dataSpec)
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                inner.read(buffer, offset, length)

            override fun getUri(): Uri? = inner.uri

            override fun close() = try { inner.close() } finally { koOpened?.let(koLossless::checkPlayerSeed) } // [KO] dupdl
        }
    }

    /**
     * As [cacheFactory], minus [CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR] —
     * for [fetch] alone, never for playback.
     *
     * That flag exists so a playback read whose *write* fails still serves
     * the listener their audio; a read-ahead fetch has no listener to serve,
     * so hiding the same failure just spends their data reading bytes onto
     * the floor. Measured: read-ahead for a track the player had already
     * reached — its cache entry locked by the real reader, exactly the "lost
     * race" [fetchWhole] is meant to give up on cheaply — instead read a
     * full [CHUNK_BYTES] from the network on every one of [MAX_ATTEMPTS]
     * retries, because the flag turned the lock exception into a silent,
     * uncached pass-through rather than the failure [fetch]'s own
     * `runCatching` is written to catch. Nine megabytes on one ordinary,
     * unskipped track change, for a fetch that cached nothing and was always
     * going to. Without the flag, losing the race throws before a byte is
     * read, and every attempt past the first costs nothing.
     */
    private fun readAheadCacheFactory(upstream: DataSource.Factory) = CacheDataSource.Factory()
        .setCache(cache)
        .setCacheWriteDataSinkFactory(cacheSink())
        .setUpstreamDataSourceFactory(upstream)
        .setCacheKeyFactory(keyFactory)

    private val koTracker = KoPlaybackReadTracker() // [KO] reader-lock

    private val koLossless = KoLosslessCache( // [KO] hq-lossless
        cache = { openedCache },
        keyFactory = keyFactory,
        scope = scope,
        upstreamFactory = { upstreamFactory },
        readAheadCacheFactory = ::readAheadCacheFactory,
        renditionKeysFor = ::renditionKeysFor,
        renditionKeysClear = { renditionKeys.remove(it) },
        keysOf = ::keysOf,
        isComplete = ::isComplete,
        isLosslessRendition = ::isLosslessRendition,
        isKeptOrigin = ::isKeptOrigin,
        isRefused = ::isRefusedCopy,
        containerOf = ::containerOf,
        forgetPurgeCandidate = ::forgetPurgeCandidate,
        discardRendition = { discardRendition(it) },
        tracker = koTracker, // [KO] reader-lock
    )

    /**
     * [KO] Whether the source row recorded on [key] has been refused for this
     * song since the copy was written (sound or words check).
     *
     * The entry's own [META_SERVED_SOURCE] tag is the only evidence; a copy
     * without one is not guessed at. Reads the cache index and the verdict
     * store's loaded copy, nothing on the network.
     */
    private fun isRefusedCopy(key: String): Boolean = runCatching {
        val context = appContext ?: return@runCatching false
        val meta = cache.getContentMetadata(key)
        val served = meta.get(META_SERVED_SOURCE, null as String?) ?: return@runCatching false
        val mediaId = meta.get(META_MEDIA_ID, null as String?) ?: key.substringBefore('#')
        com.music.bitchord.playback.smart.HqVerificationStore.rejectedRows(context, mediaId)
            .any { (source, track) -> CachedRenditionBar.servedBy(served, source, track) }
    }.getOrDefault(false)

    /**
     * [KO] Removes every cached copy of [mediaId] that the source row
     * [sourceConfigId]/[trackId] wrote, because that row was just refused as
     * another recording of the song.
     *
     * A copy the player is reading right now cannot be removed; it stops being
     * chosen all the same ([isRefusedCopy]) and goes with the next cleanup.
     * Runs on the caller's thread; call it off the main one.
     */
    fun dropRefusedRenditions(mediaId: String, sourceConfigId: String, trackId: String) {
        if (openedCache == null || mediaId.isBlank()) return
        renditionKeys.remove(mediaId)
        renditionKeysFor(mediaId).forEach { key ->
            if (key.endsWith("#watch")) return@forEach
            val meta = runCatching { cache.getContentMetadata(key) }.getOrNull() ?: return@forEach
            val served = meta.get(META_SERVED_SOURCE, null as String?)
            if (!CachedRenditionBar.servedBy(served, sourceConfigId, trackId)) return@forEach
            // The play that proved the refusal is usually the one reading this copy
            // (HqAudioVerify.auditCachedCopy). A whole copy read off the disk holds no
            // cache lock, so asking would delete the bytes under the player; they
            // stay for this play and go on the next one that finds them refused.
            if (playerHoldsKey(key)) {
                TrackLog.d(TAG, "refused rendition $key is the one playing; kept until it is let go", about = mediaId)
                koRetention.deferRefusedDrop(key) // [KO] LEFT-4: the next drop pass removes it once let go
                return@forEach
            }
            runCatching { cache.removeResource(key) }
                .onSuccess {
                    forgetPurgeCandidate(key)
                    TrackLog.w(
                        TAG,
                        "dropped cached rendition $key: its source row was refused as another recording",
                        about = mediaId,
                    )
                }
                .onFailure { TrackLog.d(TAG, "rendition $key still in use: ${it.message}", about = mediaId) }
        }
        renditionKeys.remove(mediaId)
    }

    /**
     * [KO] The copy [uri] opens from the cache, when the source row
     * [sourceConfigId]/[trackId] wrote it; null for any other copy or none.
     *
     * For the words check a copy swapped in before that check existed still
     * owes ([com.music.bitchord.playback.smart.HqAudioVerify.auditCachedCopy]).
     * Reads the cache index only; call it off the main thread.
     */
    fun playedCopyWrittenBy(uri: Uri, sourceConfigId: String, trackId: String): Rendition? {
        if (openedCache == null || uri.scheme != "bitchord") return null
        val key = keyFactory.buildCacheKey(DataSpec(uri))
        val served = runCatching { cache.getContentMetadata(key).get(META_SERVED_SOURCE, null as String?) }.getOrNull()
        if (!CachedRenditionBar.servedBy(served, sourceConfigId, trackId)) return null
        return runCatching { renditionFor(key) }.getOrNull()
    }

    /** [KO] reader-lock */
    private fun playerHoldsKey(cacheKey: String): Boolean = koTracker.playerHoldsKey(cacheKey) // [KO] reader-lock

    /** [KO] reader-lock */
    private fun playerHoldsVideo(videoId: String): Boolean = koTracker.playerHoldsVideo(videoId) // [KO] reader-lock

    /** [KO] reader-lock */
    private fun anotherWriterHas(videoId: String): Boolean = koTracker.anotherWriterHas(videoId) // [KO] reader-lock

    /**
     * A reader just let go of [videoId]; if a head round was waiting on that
     * lock, hand the claim back and ask again now.
     *
     * Called from the player's and read-ahead's own close paths, so the retry
     * is driven by the release event rather than by the idle tick. If another
     * holder remains, the claim and the marker stay where they are and the next
     * release event tries again.
     */
    /** [KO] analysis-head */
    private fun retryAnalysisHeadIfReaderReleased(videoId: String) =
        koAnalysis.retryAnalysisHeadIfReaderReleased(videoId) // [KO] analysis-head

    /**
     * Stops an analysis round that is holding the entry playback is about to
     * read. Playback always wins: the player's first byte is on the audible
     * path, while the analysis fetch is only measurement and may wait or fetch
     * again once the reader has let go.
     *
     * The claim is kept as [analysisHeadsHeldElsewhere] so the retry is the
     * same event-driven one a round deferred at its start gets — the reader's
     * release, never a poll.
     */
    private fun yieldAnalysisHeadToPlayback(key: String, videoId: String?) {
        val id = videoId ?: return
        if (!analysisHeadMustYieldToPlayback(
                analysisWriteKey = id,
                playbackReadKey = key,
                roundInFlight = id in analysisHeadsInFlight,
                playerHoldsVideo = playerHoldsVideo(id),
            )
        ) {
            return
        }
        if (analysisHeads.containsKey(id)) analysisHeadsHeldElsewhere.add(id)
        analysisHeadDeferredLogged.remove(id)
        analysisHeadJobs.remove(id)?.cancel(CancellationException("playback needs the cache entry"))
        TrackLog.d(TAG, "analysis head for $id yielded to playback", about = id)
    }

    /** Set once the player exists; read-ahead resolves streams the same way. */
    private var upstreamFactory: DataSource.Factory? = null

    fun setUpstream(factory: DataSource.Factory) {
        upstreamFactory = factory
    }

    /**
     * A reader over [videoId]'s YouTube Opus, for the lyrics share video to
     * cut the song's audio from — and the URI to open it with.
     *
     * Always the Opus, whatever playback is using: Direct Source Stream, a
     * source ranked above YouTube, JioSaavn or a lossless upgrade. The key is
     * pinned to the plain `videoId` entry — the one reserved for YouTube's
     * Opus, filled by Automix's analysis and by any play that wasn't
     * substituted — rather than derived by [keyFactory], which would name the
     * `#alt` entry an addon's file lives in whenever a source is ranked first.
     * The URI carries [AutomixAnalysisSource]'s marker, so a gap the cache
     * doesn't hold is resolved straight to YouTube: no Direct Source hold, no
     * [StreamChoice] pin, no upgrade swapped in. What it fetches stays on disk
     * under that entry, tagged as a non-playback read.
     *
     * Null until the cache and the player's upstream exist.
     */
    fun opusShareSource(videoId: String): Pair<DataSource.Factory, Uri>? {
        val opened = openedCache ?: return null // [KO] cache-open
        val upstream = upstreamFactory ?: return null
        val factory = CacheDataSource.Factory()
            .setCache(opened)
            .setCacheWriteDataSinkFactory(cacheSink())
            .setUpstreamDataSourceFactory(upstream)
            .setCacheKeyFactory { videoId }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        return factory to Uri.parse(AutomixAnalysisSource.opusUri(videoId))
    }

    private var job: Job? = null
    private var pendingQueue: List<String> = emptyList()

    private val koPrefetch = KoPrefetchQueue( // [KO] prefetch-queue
        scope = scope,
        appContext = { appContext },
        pendingQueue = { pendingQueue },
        setPendingQueue = { pendingQueue = it },
        job = { job },
        setJob = { job = it },
        fetchRange = { id, position, length -> fetch(id, position, length) },
        fetchWhole = { id -> fetchWhole(id) },
        // The entry read-ahead's own fetch will write, so the analysis head
        // defers only on a real collision (see KoPlaybackReadTracker).
        readAheadKeyOf = { id ->
            keyFactory.buildCacheKey(DataSpec(Uri.parse("bitchord://watch?v=$id")))
        },
        logHqTier = { id, title, candidate, current -> logHqTier(id, title, candidate, current) },
        tracker = koTracker, // [KO] reader-lock
        retryAnalysisHead = ::retryAnalysisHeadIfReaderReleased,
    )

    /** Waits for read-ahead's high-quality answer for [videoId], or null when it is not running. */
    /** [KO] prefetch-queue */
    suspend fun awaitHqHead(videoId: String, timeoutMs: Long): SourceStream? =
        koPrefetch.awaitHqHead(videoId, timeoutMs) // [KO] prefetch-queue

    /**
     * Gets the queue ahead of the one playing warmed up, in play order.
     *
     * The first id gets the full treatment: its opening onto disk first, so
     * it can start the moment it's reached, then the rest of it, so that
     * seeking around it is a disk read from the first second it plays. Only
     * that one track — never the one playing, and never bytes for anything
     * further out. Media3 locks a cache entry to a single writer and the
     * player holds that lock for as long as it is streaming the track — a
     * fetch aimed at the same entry is quietly served from the network and
     * written nowhere, spending the listener's data to cache precisely
     * nothing. Caching a track before it is reached gets the same result
     * without the contention. And full-track bytes for tracks that may never
     * be reached would spend real mobile data on nothing.
     *
     * The next [QUEUE_LOOKAHEAD] ids past that one get a lighter treatment:
     * just their stream URL resolved and held in [StreamResolver]'s own
     * cache, not their bytes. That's the gap a fast run of skips actually
     * falls into — the queue moving faster than a single-track read-ahead can
     * follow it — and a resolve is cheap enough that warming several at once
     * costs nothing worth guarding.
     *
     * Called freely; a call naming the same queue as the one already running
     * is left alone, and a different one replaces it outright, since on a run
     * of skips only wherever the listener actually lands is worth chasing.
     */
    fun prefetchQueue(upcoming: List<Upcoming>) {
        // [KO] prefetch-queue
        koPrefetch.prefetchQueue(upcoming) // [KO] prefetch-queue
    }

    private var directJob: Job? = null

    /**
     * Direct Source Stream's read-ahead: one track, the next, started once the
     * playing one is inside [DirectSourceGate.WINDOW_MS] of its transition.
     *
     * Resolves the track the way playback will — the addon first, YouTube when
     * no addon has it — pins the answer in [StreamChoice] so the player's own
     * open lands on the same stream, and caches the first [PRELOAD_BYTES] of
     * it. Only the head: the player reads the rest itself a few seconds later,
     * so fetching more here would only download it twice.
     *
     * The pin is skipped when something is already pinned. The player may
     * have got there first and settled on YouTube after the addon timed out,
     * and an addon answer arriving late must not be written over that half-
     * filled entry — see [StreamChoice].
     */
    fun prefetchDirect(upcoming: Upcoming) {
        directJob?.cancel()
        val id = upcoming.mediaId
        // A source-backed row resolves through its own source when opened, and
        // a downloaded or reverted track never reads this entry at all.
        if (SourceRegistry.parseTrackKey(id) != null || id in Downloads.saved.value || OriginalVersion.isPinned(id)) {
            directJob = null
            return
        }
        directJob = scope.launch(TrackLog.about(id)) {
            com.music.bitchord.ko.KoWindowClock.step(id, "read-ahead") // [KO] window clock
            if (StreamChoice.of(id) == null) {
                val addon = runCatching { DirectSourceGate.lookup(id, upcoming.target) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .getOrNull()
                val stream = addon ?: runCatching {
                    val url = StreamResolver.resolve(id)
                    SourceStream(url, headers = StreamResolver.mediaHeadersFor(url))
                }
                    .onFailure {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        TrackLog.d(TAG, "direct read-ahead could not resolve $id: ${it.message}", about = id)
                    }
                    .getOrNull()
                    ?: return@launch
                if (StreamChoice.of(id) == null) {
                    // An addon pinned over YouTube's Opus from an earlier play
                    // would have its head read straight off that Opus and its
                    // rest streamed after it — see [settleDirectEntry]. The
                    // Opus goes first, or the addon is not pinned at all and
                    // playback's own open settles it.
                    val key = cacheKeyOf(Uri.parse("bitchord://watch?v=$id"))
                    if (addon != null && heldByYouTube(key)) dropYouTubeEntry(key, id)
                    if (addon != null && heldByYouTube(key)) return@launch
                    StreamChoice.remember(id, stream, substituted = addon != null)
                    if (addon == null) DirectSourceGate.startedOnYouTube(id, upcoming.target)
                }
            } else com.music.bitchord.ko.KoReplayAhead.start(id, upcoming.target) // [KO] replay-ahead: still pinned to YouTube from an earlier play
            val chosen = StreamChoice.of(id)
            if (chosen == null || !com.music.bitchord.playback.StreamContainer.isManifest(chosen.url)) {
                fetch(id, 0, PRELOAD_BYTES)
            }
        }
    }

    /** Drops [prefetchDirect]'s work for a track the queue has moved away from. */
    fun cancelDirect() {
        directJob?.cancel()
        directJob = null
    }

    /**
     * One line when the copy prepared for the next play is on a different rung
     * from the one already remembered — the user's ladder, not a raw bitrate.
     *
     * The current rung is the stream serving this id right now, or the best
     * verified copy from an earlier play, or YouTube's own normal rung when
     * neither is known. A higher rung is kept through [StreamChoice] and is
     * what the next play opens; nothing is swapped mid-song.
     */
    private fun logHqTier(
        youtubeId: String,
        title: String,
        candidate: SourceStream,
        current: HqTier,
    ) {
        val next = HqQuality.tierOf(candidate.format)
        if (current == next) return
        val source = candidate.sourceConfigId
            ?.let { SourceRegistry.config(it)?.displayName }
            ?: "source"
        TrackLog.i(TAG, "hq-tier: $title ${current.label} -> ${next.label} from $source", youtubeId)
    }

    /**
     * A queued track as read-ahead needs it.
     *
     * [target] is what a cross-source match is made on, and read-ahead cannot
     * reach it any other way: it runs for tracks that are not the current item,
     * so the session's metadata is the wrong track's, and the plain
     * `bitchord://watch?v=…` URI it builds for itself carries an id and nothing
     * else. It rides along from the queue instead — see
     * [PlaybackService.prefetchAround][com.music.bitchord.playback.PlaybackService].
     */
    data class Upcoming(val mediaId: String, val target: TrackMatcher.Target)

    /**
     * Nothing to read ahead for once playback stops. The queue is cleared with
     * the job, so resuming starts the fetch again rather than being mistaken
     * for one already in hand.
     */
    fun cancel() {
        pendingQueue = emptyList()
        job?.cancel()
        job = null
    }

    /**
     * Gets the whole of [videoId] onto disk, a range at a time.
     *
     * Progress is measured rather than assumed: a pass that caches nothing
     * means the entry is held by another writer — the listener has skipped
     * ahead and the player now owns this track — so there is no point hammering
     * it. A few spaced retries cover the hand-over, and then it is left alone.
     */
    private suspend fun fetchWhole(videoId: String) {
        repeat(MAX_ATTEMPTS) {
            // The player may have reached this item while the read-ahead was
            // walking it — ExoPlayer buffers the next playlist entry as soon as
            // its buffer allows. The player's copy is the one that will play,
            // so the rest of this track is its work, not read-ahead's.
            if (playerHoldsVideo(videoId)) {
                TrackLog.d(TAG, "$videoId is being read by the player; read-ahead stops", about = videoId)
                return
            }
            // The race this retry loop exists to cover is the *queue's own*:
            // cancelling [job] tells a blocking network read to stop, but that
            // takes until its next checkpoint, not instantly — so the walk
            // that lost the entry to the player can still be a retry or two
            // into asking for it again by the time [prefetchQueue] has moved
            // this track's job on to a different one. Re-checking here is
            // what makes that overlap cost one interrupted read instead of
            // up to four full ones: once this videoId is no longer the track
            // [pendingQueue] actually wants read ahead, every further attempt
            // is spent on a track something else now owns, and asking again
            // in five seconds would only be wrong for longer.
            if (pendingQueue.firstOrNull() != videoId) {
                TrackLog.d(TAG, "$videoId is no longer the read-ahead target; stopping", about = videoId)
                return
            }
            if (cacheWholeOnce(videoId)) return
            delay(RETRY_DELAY_MS)
        }
        TrackLog.d(TAG, "stopped short of caching $videoId in full", about = videoId)
    }

    /** @return true once every range of [videoId] is on disk. */
    private suspend fun cacheWholeOnce(videoId: String): Boolean {
        val total = runCatching { StreamResolver.contentLength(videoId) }.getOrNull()
            ?: return false
        // [KO] LEFT-5: the entry [fetch] writes (`videoId#alt` when a source ranks above
        // YouTube); checking the bare id stopped every pass after its first chunk.
        val key = readAheadKey(videoId)

        var position = 0L
        while (position < total) {
            // Checked per chunk, not just once per pass: a track long enough
            // to need several chunks can lose the race partway through one,
            // and a queue change mid-pass is exactly the "the player has it
            // now" case the guard in [fetchWhole] exists for.
            if (pendingQueue.firstOrNull() != videoId) return false
            if (playerHoldsVideo(videoId)) return true
            val length = minOf(CHUNK_BYTES, total - position)
            if (cache.getCachedBytes(key, position, length) < length) {
                fetch(videoId, position, length)
                // Written nowhere means the entry is held elsewhere; the rest
                // of this pass would be just as wasted. See [fetch] for why
                // this can be true even though the fetch just above returned
                // without error. When the holder is the player, the bytes will
                // arrive through its own read and there is nothing left for
                // read-ahead to do.
                if (cache.getCachedBytes(key, position, length) < length) {
                    return playerHoldsVideo(videoId)
                }
            }
            position += length
        }
        return true
    }

    /** [KO] LEFT-5: the entry read-ahead's [fetch] of [videoId] writes; see [keyFactory]. */
    private fun readAheadKey(videoId: String): String =
        keyFactory.buildCacheKey(DataSpec(Uri.parse("bitchord://watch?v=$videoId")))

    /**
     * What is actually on disk for [uri]'s rendition, as a log line.
     *
     * Here because "the audition cached it" is an assumption that has already
     * been wrong once, and the only place it can be checked is against the
     * cache itself: a swap that lands on bytes the audition was supposed to
     * have fetched looks, from the player's side, exactly like one that lands
     * on bytes it never reached.
     */
    fun cachedSummary(uri: Uri): String {
        val key = keyFactory.buildCacheKey(DataSpec(uri))
        val spans = cache.getCachedSpans(key).filter { it.isCached }
        if (spans.isEmpty()) return "$key holds nothing"
        val total = spans.sumOf { it.length }
        val ranges = spans.sortedBy { it.position }
            .joinToString(" ") { "[${it.position},${it.position + it.length})" }
        return "$key holds ${total / 1024}kB in ${spans.size} spans: $ranges"
    }

    /**
     * Pulls [length] bytes at [position] into [uri]'s cache entry, under
     * [uri]'s own key rather than the plain videoId.
     *
     * For the opening of a rendition that is about to be swapped in — see
     * [PlaybackService][com.music.bitchord.playback.PlaybackService]'s audition.
     * A player preparing a progressive source has to parse the container from
     * byte zero before it can seek anywhere, and for a FLAC that is not a few
     * bytes: STREAMINFO, the seek table, the tags and an embedded cover can run
     * to hundreds of kilobytes. Measured here, the audition itself cached only
     * `[0, 8192)` before seeking away to the playing position, so the real
     * player's very first read after the swap — the one nothing can start
     * without — was a cache miss and a round trip to the CDN, in silence.
     *
     * Call it *before* the audition rather than alongside: Media3 locks a cache
     * entry to one writer, and two writers on the same rendition means one of
     * them spends the listener's data caching nothing.
     *
     * [probeLock] false skips the small "is another writer holding this entry"
     * probe [fetch] otherwise makes first. The audition is the one caller that
     * can say so for free: it has just discarded the entry (or knows the bytes
     * under it came from this very URL) and no player is reading the marked
     * rendition yet, so the probe would only add a range request and a round
     * trip ahead of the header the audition cannot start without. See
     * `auditionUpgrade`.
     */
    suspend fun warmRange(uri: Uri, position: Long, length: Long, probeLock: Boolean = true) {
        val key = keyFactory.buildCacheKey(DataSpec(uri))
        fetch(key, uri, position, length, probeLock = probeLock)
    }

    /**
     * Pulls the whole of an upgraded rendition onto disk, sequentially.
     *
     * The listener's own playback has priority on the entry, so this waits for
     * the player to let go of it rather than fighting for Media3's single
     * writer slot. When the player has closed the entry — after a buffer fill,
     * a pause, or the track ending — the rest is fetched in one pass and stays
     * cached, so a host that starts refusing bytes later cannot take back what
     * has already arrived.
     *
     * Called after a high-quality swap. The host stays marked as downloading
     * until this finishes, which is what keeps the next track's read-ahead off
     * the same server until the current track is complete.
     */
    /** [KO] hq-lossless */
    suspend fun cacheWholeRendition(uri: Uri, title: String?, releasesHost: Boolean = true) =
        koLossless.cacheWholeRendition(uri, title, releasesHost) // [KO] hq-lossless

    /** [KO] hq-lossless */
    fun prefetchVerifiedRendition(uri: Uri, title: String?, stream: SourceStream): Boolean =
        koLossless.prefetchVerifiedRendition(uri, title, stream) // [KO] hq-lossless

    /** [KO] hq-lossless */
    fun cancelLosslessPrefetchFor(mediaId: String?) = koLossless.cancelLosslessPrefetchFor(mediaId) // [KO] hq-lossless

    /** [KO] hq-lossless */
    suspend fun downloadVerifiedRendition(
        uri: Uri,
        title: String?,
        stream: SourceStream,
        takesLossy: Boolean = false,
        parkedBefore: SourceStream? = null,
    ): Boolean = koLossless.downloadVerifiedRendition(uri, title, stream, takesLossy, parkedBefore) // [KO] hq-lossless

    /** [KO] Review 11-20 (swap, missed 3) */
    fun cancelWholeRenditionOf(uri: Uri) = koLossless.cancelWholeRenditionOf(uri) // [KO] hq-lossless

    /** [KO] hq-lossless */
    fun dropLowerQualityAfterLosslessSwap(mediaId: String, keepKey: String) =
        koLossless.dropLowerQualityAfterLosslessSwap(mediaId, keepKey) // [KO] hq-lossless

    /** [KO] hq-lossless */
    fun onTrackBecameCurrent(mediaId: String?) {
        koLossless.onTrackBecameCurrent(mediaId) // [KO] hq-lossless
        com.music.bitchord.ko.KoMuzo.onTrackBecameCurrent(mediaId) // [KO] muzo: only the playing row may spend the reserve
        StreamChoice.onTrackBecameCurrent(mediaId) // [KO] RG1-2: a refused row's lapsed clock goes with its play
    }

    /** [KO] hq-lossless */
    fun cancelWholeRenditionsExcept(mediaId: String?) = koLossless.cancelWholeRenditionsExcept(mediaId) // [KO] hq-lossless

    /**
     * Video ids whose analysis copy has already been asked for this session.
     *
     * A set, not a size: the fetch is sized once from the track's real length
     * rather than grown into over several rounds — see [analysisHeadSize].
     * Cleared for a track whose copy turns out to be undecodable, so discarding
     * it leads to a fresh pull rather than to nothing.
     */
    private val analysisHeads = ConcurrentHashMap<String, Boolean>()

    /**
     * Tracks whose head round was deferred because another writer held the
     * entry, so the per-tick retry does not repeat the same log line. Cleared
     * when the round finally starts or the entry is forgotten.
     */
    private val analysisHeadDeferredLogged = ConcurrentHashMap.newKeySet<String>()

    /**
     * Tracks whose head claim is kept while a live reader holds a partial
     * entry. The claim is not dropped (dropping it made the idle tick retry
     * every 250 ms, re-resolving the length and hitting the same cache lock for
     * the minutes the player or read-ahead held the entry). It is released by
     * the reader's own release event, or by the next request once
     * [anotherWriterHas] is false — never by a timer.
     */
    private val analysisHeadsHeldElsewhere = ConcurrentHashMap.newKeySet<String>()

    /** Video ids with a head fetch in the air, so a tick cannot stack another on top. */
    private val analysisHeadsInFlight = ConcurrentHashMap.newKeySet<String>()

    /**
     * The round writing each id's analysis head, so playback can take the
     * entry back the moment it needs it. Media3 grants one writer per cache
     * entry, so a round that started first would otherwise make the player's
     * open wait until the whole file had been written — measured as 3s of
     * silence after the YouTube URL was already resolved.
     */
    private val analysisHeadJobs = ConcurrentHashMap<String, Job>()

    /**
     * Video ids whose last round ended without adding a byte. The round is
     * sized from the real length and fetches one range of one resolve, so the
     * next attempt would be the same request against the same refusal — see
     * [analysisHeadShouldRetry]. Kept for the session; a discarded rendition
     * or a wipe clears it, and playback growing the copy makes
     * [alignmentHeadComplete] true regardless.
     */
    private val stalledAnalysisHeads = ConcurrentHashMap.newKeySet<String>()

    /**
     * How many bytes each track's last round asked for — the only way for
     * [awaitAnalysisHead] to tell a finished head from one the round left
     * part-written. See [alignmentHeadComplete].
     */
    private val analysisHeadWant = ConcurrentHashMap<String, Long>()

    /**
     * Pulls [uri]'s recording onto disk under the plain YouTube key, so Smart
     * Fade has something to measure; sized by [analysisHeadSize].
     *
     * ## Why the analyzer has to ask for this
     *
     * Nothing else fetches a track's opening early enough. The analyzer can only
     * read bytes some other part of the app happened to write, at the offsets it
     * happened to need, and neither of the two writers produces a head in time:
     *
     *  - Read-ahead's *byte* half is switched off outright whenever source
     *    substitution is on — see [prefetchQueue] — so a track that has never
     *    been played holds nothing at all until it starts playing. Measured, the
     *    next track's analysis then lands eleven to forty seconds late, which is
     *    after the transition it was meant to inform and sometimes after the
     *    track has started.
     *  - A quality upgrade fetches its rendition from the swap point onward, so
     *    the upgraded copy's first seconds are a region nothing downloads on its
     *    own, and the copy it replaced is discarded. A track that plays lossless
     *    from the start is therefore permanently unmeasurable however long it
     *    sits in the cache.
     *
     * ## Why this one is safe when [prefetchQueue]'s bytes are not
     *
     * The hazard read-ahead was disabled over is a key that disagrees with its
     * contents. [keyFactory] decides between `videoId` and `videoId#alt` from
     * the *global* substitution setting rather than from what a request actually
     * resolved to, so a fetch built from an id alone — which always resolves to
     * YouTube, carrying none of the title and artist a substitution is matched
     * on — wrote Opus bytes into the entry playback was filling from another
     * source. That is what produced `No valid varint length mask found` at the
     * seam.
     *
     * Here the key is pinned to the plain videoId rather than derived, so the
     * bytes and the entry they land in are both unambiguously YouTube's, and the
     * `#alt` and `#<rendition>` entries are untouched. The analyzer reaches this
     * copy through [renditionsOf] and cross-checks its container duration before
     * borrowing a beat grid across renditions, so a substituted source that
     * turns out to be a different cut is caught there.
     *
     * ## Why it fetches once, at full size
     *
     * An earlier version started at a megabyte and grew the request on each
     * later call, so that a track whose first attempt did not decode was not
     * stuck forever. That cured the dead end and caused a worse fault: every
     * round resolves the stream again, and the second round skips what is
     * already cached and writes the *remainder of a different rendition* into the
     * same entry. See [analysisHeadSize].
     *
     * The dead end it was solving is now answered from the other side. A copy
     * that cannot be decoded is deleted rather than remembered — see
     * [discardBadRendition] — which both frees the entry and re-arms this, so the
     * retry is a clean pull instead of a larger read of the same bad bytes.
     *
     * A no-op for anything that isn't a YouTube-backed track.
     */
    /**
     * Enough of a YouTube Opus head to decode the opening window
     * [com.music.bitchord.playback.smart.VersionAudioAligner] measures.
     */
    const val MIN_ALIGNMENT_PREFIX_BYTES = 800L * 1024

    /**
     * How many passes [awaitAnalysisHead] may start at a head. One is the
     * normal case; the rest exist for a round that ends part-written, which is
     * the failure worth spending a fetch on again.
     */
    private const val MAX_ALIGNMENT_HEAD_ROUNDS = 3

    /**
     * Gap kept before a retry claims the track again. Claiming and registering
     * the claim are two statements in [requestAnalysisHead]; without a gap, a
     * wait that looked between them could take the claim away and set off a
     * second fetch alongside the one it was trying to join.
     */
    private const val HEAD_ROUND_SETTLE_MS = 500L

    /**
     * Pulls the analysis head for [uri] if needed and waits until enough of
     * the opening is on disk to align two versions of a track.
     *
     * "Enough" is the whole opening a round asked for, or
     * [MIN_ALIGNMENT_PREFIX_BYTES] for a head that was grown elsewhere. What it
     * deliberately does *not* accept is part of a round that gave up halfway —
     * a head that decodes for a handful of seconds caps how far the two cuts
     * may be slid against each other, so a thirty-second difference comes back
     * as an eight-second search reporting whatever noise it found. Handing
     * that over as a measurement is how a swap ends up landing near the wrong
     * second while looking like it worked, so the wait pulls again instead.
     *
     * @return whether the opening is fully on disk, `false` once no further
     *   round can improve on it — the deadline passed,
     *   [MAX_ALIGNMENT_HEAD_ROUNDS] rounds all came up short, or a round added
     *   no bytes (the next identical request would fail the same way).
     */
    /** [KO] analysis-head */
    suspend fun awaitAnalysisHead(uri: Uri, timeoutMs: Long = 20_000L): Boolean =
        koAnalysis.awaitAnalysisHead(uri, timeoutMs) // [KO] analysis-head

    /**
     * As [awaitAnalysisHead], then on until the round that pulls the rest of
     * the track — [requestAnalysisHead] asks for the whole file when it knows
     * its size — has finished writing, or [timeoutMs] has passed since the
     * call. For a pass that reads a whole song rather than its opening.
     *
     * A track some rendition of which is already complete on disk returns at
     * once and fetches nothing.
     *
     * @return whether at least an opening worth measuring is on disk.
     */
    /** [KO] analysis-waits */
    suspend fun awaitAnalysisTrack(uri: Uri, timeoutMs: Long = 60_000L): Boolean =
        koAnalysisWaits.awaitAnalysisTrack(uri, timeoutMs) // [KO] analysis-waits

    /** [KO] analysis-waits */
    suspend fun awaitRenditionPrefix(videoId: String, minBytes: Long, timeoutMs: Long): Boolean =
        koAnalysisWaits.awaitRenditionPrefix(videoId, minBytes, timeoutMs) // [KO] analysis-waits

    /** Drops the rendition-key memo so the next read sees a newly written key. */
    private fun refreshRenditionKeys(videoId: String) {
        renditionKeys.remove(videoId)
    }

    private val koAnalysis = KoAnalysisHeadEngine(
        cache = { openedCache },
        scope = scope,
        upstreamAvailable = { upstreamFactory != null },
        keyFactory = keyFactory,
        analysisHeads = analysisHeads,
        deferredLogged = analysisHeadDeferredLogged,
        heldElsewhere = analysisHeadsHeldElsewhere,
        inFlight = analysisHeadsInFlight,
        stalled = stalledAnalysisHeads,
        wantMap = analysisHeadWant,
        anotherWriterHas = ::anotherWriterHas,
        alignmentPrefixBytes = ::alignmentPrefixBytes,
        alignmentHeadComplete = ::alignmentHeadComplete,
        analysisHeadSize = ::analysisHeadSize,
        fetchRange = { cacheKey, uri, position, length, pinKey ->
            fetch(cacheKey, uri, position, length, pinKey)
        },
        recordContentLength = ::recordContentLength,
        invalidateRenditionKeys = { renditionKeys.remove(it) },
        forgetPurgeCandidate = ::forgetPurgeCandidate,
        waitKeys = { videoId -> analysisWaitKeys(videoId, ALT_SUFFIX, renditionKeysFor(videoId)) },
        onWanted = { koRetention.keepForAnalysis(it) }, // [KO] analysis-keep
    )

    private val koAnalysisWaits = KoAnalysisWaits( // [KO] analysis-waits
        cache = { openedCache },
        hasCompleteNonAltRendition = { videoId ->
            renditionsOf(Uri.parse("bitchord://watch?v=$videoId"))
                .any { it.isComplete && !it.key.endsWith(ALT_SUFFIX) }
        },
        awaitAnalysisHead = { videoId, timeoutMs ->
            awaitAnalysisHead(Uri.parse("bitchord://watch?v=$videoId"), timeoutMs)
        },
        awaitAnalysisRound = { videoId, timeoutMs -> koAnalysis.awaitRoundDone(videoId, timeoutMs) },
        alignmentPrefixBytes = ::alignmentPrefixBytes,
        renditionKeysFor = ::renditionKeysFor,
        refreshRenditionKeys = ::refreshRenditionKeys,
        altSuffix = ALT_SUFFIX,
    )

    /**
     * Whether [videoId]'s opening is as complete as it is ever going to be:
     * past [MIN_ALIGNMENT_PREFIX_BYTES], or as much as the round asked for once
     * that round has stopped writing.
     *
     * [analysisHeadWant] is what was actually asked for, recorded when it was
     * asked, because the wait cannot otherwise tell "finished" from "stopped
     * early" — both look like bytes on disk.
     */
    private fun alignmentHeadComplete(videoId: String): Boolean {
        val held = alignmentPrefixBytes(videoId)
        if (held >= MIN_ALIGNMENT_PREFIX_BYTES) return true
        val want = analysisHeadWant[videoId] ?: return false
        if (videoId in analysisHeadsInFlight) return false
        return held >= want
    }

    /**
     * The figure [VersionAudioAligner] opens by: the largest same-source
     * (non-`#alt`) copy when it is big enough to measure, and the largest copy
     * of any kind otherwise. A substitute can be a different cut of the same
     * song, so it is only worth waiting on when nothing else is on disk — and
     * asking the same question here as there is what makes "ready" mean
     * "openable with exactly these bytes".
     */
    private fun alignmentPrefixBytes(videoId: String): Long {
        val watch = Uri.parse("bitchord://watch?v=$videoId")
        val opus = Uri.parse(AutomixAnalysisSource.opusUri(videoId))
        val renditions = renditionsOf(watch)
        val sameSource = renditions
            .filter { !AutomixAnalysisSource.isSubstituteRendition(it.key) }
            .maxOfOrNull { it.cachedPrefix } ?: 0L
        if (sameSource >= MIN_ALIGNMENT_PREFIX_BYTES) return sameSource
        return maxOf(
            cachedPrefixBytes(opus),
            cachedPrefixBytes(watch),
            renditions.maxOfOrNull { it.cachedPrefix } ?: 0L,
        )
    }

    /** [KO] analysis-head */
    fun requestAnalysisHead(uri: Uri) = koAnalysis.requestAnalysisHead(uri) // [KO] analysis-head

    /**
     * How much of a track to pull for the analyzer, decided once from its real
     * size.
     *
     * This used to start at a megabyte and grow by [HEAD_ESCALATION] on each
     * later call, which was the wrong shape for a reason this file documents
     * elsewhere — see [discardRendition]. Each round resolves the stream again,
     * and YouTube does not promise the same rendition twice. Round one wrote a
     * megabyte of one encoding; round two skipped what was already cached and
     * wrote the *remainder of a different one* into the same entry. The result is
     * a contiguous, correctly sized, complete-looking file that decodes for a few
     * seconds and then stops at the seam — which is exactly what two tracks were
     * observed doing, one decoding 14.4s of a 153s container and another 35.5s of
     * 211.5s, both while the cache called them complete.
     *
     * One resolve, one range, one encoding. [StreamResolver] has the length
     * already, from resolving the stream, so asking first costs nothing.
     */
    private fun analysisHeadSize(total: Long): Long =
        if (total > 0) minOf(total, MAX_ANALYSIS_TRACK_BYTES) else MAX_ANALYSIS_HEAD_BYTES

    /**
     * Writes [videoId]'s real size into its cache metadata, which a bounded
     * fetch does not.
     *
     * Media3 records a resource's length from a response that describes the
     * whole resource. [requestAnalysisHead] asks for a megabyte, so the response
     * describes a megabyte, and the entry is left with no length at all — which
     * is not a cosmetic gap. Everything downstream divides by it: the analyzer
     * ranks renditions by how much *audio* each holds, so a length of zero makes
     * a freshly fetched head score zero seconds and lose to any sibling holding
     * a sliver of an unusable one. That is how a track whose opening had just
     * been downloaded went on reading as having nothing.
     *
     * Cheap because [StreamResolver] has the number already: it was read to
     * resolve the stream this fetch just pulled from.
     */
    private fun recordContentLength(videoId: String, total: Long) {
        if (ContentMetadata.getContentLength(cache.getContentMetadata(videoId)) > 0) return
        if (total <= 0) return
        runCatching {
            cache.applyContentMetadataMutations(
                videoId,
                ContentMetadataMutations().apply { ContentMetadataMutations.setContentLength(this, total) },
            )
        }.onFailure { TrackLog.d(TAG, "could not record length for $videoId: ${it.message}", about = videoId) }
    }

    /**
     * True once every byte of [uri]'s rendition is on disk.
     *
     * Automix's analyzer needs this before it can safely decode a track: a
     * partially fetched file may not even have a parsable container, and
     * analysing the head of a track whose tail hasn't arrived would produce a
     * grid for audio the listener will never reach through that transition.
     *
     * Reads the content length Media3 already recorded against this cache key
     * (from the upstream response, the first time anything read this rendition)
     * rather than re-deriving it per source type — unlike [cacheWholeOnce],
     * which only knows how to ask [StreamResolver] for a YouTube videoId's
     * length, this works for anything that has ever been opened through
     * [cacheFactory], YouTube or not.
     */
    fun isFullyCached(uri: Uri): Boolean {
        val contentLength = contentLengthOf(uri)
        if (contentLength <= 0) return false
        // [Cache.getCachedLength], not [Cache.getCachedBytes]. The latter counts
        // every cached byte in the span *however it is scattered*, so a
        // rendition with holes in it — which is the normal result of seeking
        // around a track while read-ahead fills the rest in behind you — reports
        // the same total as a complete one. The decoder does not skip holes: it
        // stops at the first, and the analyzer then reads the entire missing
        // remainder as trailing silence and places the mix-out anchor there.
        // That is how a four-minute track came to be analysed as ending at
        // 61 seconds and transitioned out of at 56. Contiguous-from-zero is what
        // "fully cached" was always meant to mean.
        return cachedPrefixBytes(uri) >= contentLength
    }

    /**
     * The full size of [uri]'s rendition in bytes, or 0 when it isn't known yet.
     *
     * Read from the content metadata Media3 recorded from the upstream response
     * the first time anything opened this rendition, so it is available well
     * before the bytes are.
     */
    fun contentLengthOf(uri: Uri): Long {
        if (openedCache == null) return 0L
        val key = keyFactory.buildCacheKey(DataSpec(uri))
        return ContentMetadata.getContentLength(cache.getContentMetadata(key)).coerceAtLeast(0L)
    }

    /**
     * How many bytes of [uri]'s rendition are on disk *contiguously from the
     * start*, which is the only measure a head-only decode can act on: a
     * rendition holding its last megabyte and nothing else has plenty of cached
     * bytes and no parsable beginning.
     *
     * Zero when the rendition's length isn't known yet, when nothing is cached,
     * or when the cached region doesn't start at byte 0.
     */
    fun cachedPrefixBytes(uri: Uri): Long {
        if (openedCache == null) return 0L
        val key = keyFactory.buildCacheKey(DataSpec(uri))
        // Probed over a fixed span rather than the content length. The length is
        // only recorded once something has *opened* the rendition, and the whole
        // point of this measurement is a track nothing has opened yet — read-
        // ahead has written its opening bytes and nothing else has touched it.
        // Requiring the length here made this return zero for exactly the
        // tracks it exists to describe.
        val probe = contentLengthOf(uri).takeIf { it > 0 } ?: HEAD_PROBE_BYTES
        // Negative means "this many bytes of hole", i.e. position 0 isn't cached at all.
        return cache.getCachedLength(key, 0, probe).coerceAtLeast(0L)
    }

    /**
     * One rendition of a recording, as Automix's analyzer sees it.
     *
     * [key] is a cache key, not a URI: the point of this type is to name a
     * rendition the *player* is not using, which no URI in hand refers to.
     */
    data class Rendition(
        val key: String,
        val contentLength: Long,
        val cachedPrefix: Long,
        /** Who filled this entry, as [recordServed] tagged it; null when untagged. */
        val origin: Origin? = null,
    ) {
        val isComplete: Boolean get() = contentLength > 0 && cachedPrefix >= contentLength
    }

    /**
     * Every rendition of [uri]'s recording that is on disk, cheapest first.
     *
     * One videoId owns up to three cache entries — the Opus stream YouTube
     * serves, a substituted source's copy (`#alt`), and a quality upgrade
     * (`#<rendition>`); see [keyFactory]. They hold the same *music*, so an
     * analysis of any of them describes all of them, and analysing the smallest
     * one costs a fraction of what the largest does. This is what lets a track
     * be analysed off a 3 MB Opus stream that finished downloading a minute ago
     * instead of waiting on the 40 MB FLAC that replaced it.
     *
     * Ordered by size because decode time tracks bytes, and because the
     * lightest complete rendition is the one that was available earliest.
     *
     * Callers must still check the durations agree before treating two
     * renditions as interchangeable — see [TrackAnalyzer]. A `#alt` entry comes
     * from a different source and can be a different cut of the same song,
     * where a shared beat grid would put every anchor seconds off.
     */
    fun renditionsOf(uri: Uri): List<Rendition> {
        if (openedCache == null) return emptyList()
        val videoId = uri.getQueryParameter("v")
            ?: return listOfNotNull(renditionFor(keyFactory.buildCacheKey(DataSpec(uri))))
        return renditionKeysFor(videoId)
            .mapNotNull(::renditionFor)
            .sortedBy { it.contentLength }
    }

    /**
     * Which cache keys belong to [videoId], memoized.
     *
     * [SimpleCache.getKeys] copies the entire key set on every call, and this
     * runs on the main thread twice per crossfade tick — four times a second,
     * against a cache holding every track ever played. Which *renditions* exist
     * changes only when a new one starts downloading, so it is safe to hold for
     * a few seconds; how much of each is on disk is not memoized and is still
     * read fresh every time.
     */
    private fun renditionKeysFor(videoId: String): List<String> {
        val now = SystemClock.elapsedRealtime()
        renditionKeys[videoId]?.let { (at, keys) ->
            if (now - at < RENDITION_KEYS_TTL_MS) return keys
        }
        val keys = cache.keys.filter { it == videoId || it.startsWith("$videoId#") }
        // An empty answer is never remembered. The head round asks this
        // question a moment before it starts writing — to log `held=` — and
        // a five-second "no keys" memo taken then hides the very bytes it is
        // about to write from [renditionsOf], while [alignmentPrefixBytes]'s
        // direct reads see them the moment they land and open the gate. The
        // aligner, which goes only through this list, would then measure an
        // empty disk for the rest of the memo's life: the switch fails, the
        // retap five seconds later succeeds, and the wait in between is this
        // entry. Cold is the one state where the list is guaranteed to change
        // next, so cold is the one state that cannot be cached.
        if (keys.isNotEmpty()) {
            renditionKeys[videoId] = now to keys
            // A rendition key can appear after the watch started (a quality
            // upgrade is the common one); watch it as soon as the refreshed
            // list names it, so its completion is not missed.
            keys.forEach(koEvents::watchKey) // [KO] rendition-completion
        } else {
            renditionKeys.remove(videoId)
        }
        return keys
    }

    private val renditionKeys = ConcurrentHashMap<String, Pair<Long, List<String>>>()

    /** The cache key [uri] itself resolves to right now — the rendition the player is using. */
    fun cacheKeyOf(uri: Uri): String = keyFactory.buildCacheKey(DataSpec(uri))

    private fun renditionFor(key: String): Rendition? {
        val meta = cache.getContentMetadata(key)
        val contentLength = ContentMetadata.getContentLength(meta).coerceAtLeast(0L)
        val probe = contentLength.takeIf { it > 0 } ?: HEAD_PROBE_BYTES
        val prefix = cache.getCachedLength(key, 0, probe).coerceAtLeast(0L)
        val origin = meta.get(META_ORIGIN, null as String?)
            ?.let { name -> Origin.values().firstOrNull { it.name == name } }
        return if (prefix <= 0L) null else Rendition(key, contentLength, prefix, origin)
    }

    /**
     * A reader over one named [Rendition], whatever the player is currently
     * using.
     *
     * The key is pinned rather than derived, because [keyFactory] resolves a
     * YouTube URI to whichever rendition is live *now* — which is precisely the
     * heavy one this exists to avoid reading. Only committed spans are read,
     * directly from their files: going through [CacheDataSource] made every
     * decoder open touch the span and store the index under SimpleCache's
     * monitor, which stalled the player's next cache open.
     */
    fun renditionDataSource(uri: Uri, rendition: Rendition): MediaDataSource =
        CommittedSpanMediaDataSource(
            CommittedSpanReader(
                spans = runCatching { cache.getCachedSpans(rendition.key) }
                    .getOrDefault(emptySet())
                    .mapNotNull { span ->
                        val file = span.file
                        if (!span.isCached || file == null) {
                            null
                        } else {
                            CommittedSpan(span.position, span.length, file)
                        }
                    }
                    .sortedBy { it.position },
                contentLength = rendition.contentLength,
            ),
        )

    /** The [MediaDataSource] view [android.media.MediaExtractor] needs. */
    private class CommittedSpanMediaDataSource(
        private val reader: CommittedSpanReader,
    ) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
            reader.read(position, buffer, offset, size)

        override fun getSize(): Long = reader.size()

        override fun close() = reader.close()
    }

    /**
     * Pulls [length] bytes of [videoId] from [position] into the cache.
     * [CacheWriter] fetches only the gaps, so a range already partly on disk —
     * from a track played earlier, or skipped back to — costs only the rest.
     */
    private suspend fun fetch(videoId: String, position: Long, length: Long) =
        fetch(videoId, Uri.parse("bitchord://watch?v=$videoId"), position, length)

    /**
     * [pinKey] forces the write to land under [cacheKey] instead of wherever
     * [keyFactory] would put it.
     *
     * Worth spelling out because the two are not otherwise the same thing:
     * [cacheKey] is only consulted for the "is this already here" check below,
     * while the entry actually written is chosen by [keyFactory] from the spec —
     * and [keyFactory] answers partly from the global substitution setting, not
     * from what this request resolves to. A caller that knows exactly what it is
     * fetching, as [requestAnalysisHead] does, is better off saying so than
     * letting a global decide on its behalf.
     */
    private suspend fun fetch(
        cacheKey: String,
        uri: Uri,
        position: Long,
        length: Long,
        pinKey: Boolean = false,
        probeLock: Boolean = true,
    ) {
        if (upstreamFactory == null) return

        val about = mediaIdIn(uri)
        val label = about ?: cacheKey
        // The entry this fetch would actually write, which is not always the
        // [cacheKey] used for the "already here" check: without [pinKey],
        // [keyFactory] chooses it from the URI and settings. If the player is
        // reading that entry, there is nothing to win — Media3 grants one
        // writer, and the read-ahead that tried anyway was observed fetching
        // 0.1 MB at a time onto the floor 226 times in one run.
        val writeKey = if (pinKey) cacheKey else keyFactory.buildCacheKey(DataSpec(uri))
        if (playerHoldsKey(writeKey)) {
            TrackLog.d(TAG, "read-ahead $label: skipped (player is reading it)", about = about)
            return
        }
        if (cache.getCachedBytes(cacheKey, position, length) >= length) return

        val fetchStart = SystemClock.elapsedRealtime()
        var probes = 0
        var bytes = 0L
        var failure: String? = null

        suspend fun pullTracked(at: Long, size: Long): Pair<Long, String?> {
            probes++
            val outcome = pull(cacheKey, uri, at, size, pinKey)
            bytes += outcome.first
            failure = outcome.second
            return outcome
        }

        // [KO] first-audio: let playback take the entry back mid-round. The
        // round's own job is what stops the CacheWriter; the claim stays held
        // for the reader's release event to retry.
        if (pinKey && about != null) {
            if (about in analysisHeadsHeldElsewhere) {
                throw CancellationException("playback needs the cache entry")
            }
            analysisHeadJobs[about] = coroutineContext.job
        }
        try {
        // A cheap first knock rather than the whole range on the door.
        // Losing this entry to another writer isn't something
        // [CacheDataSource] surfaces as a failure — it quietly falls through
        // to the network and hands the bytes to nobody, which looks exactly
        // like a real fetch until the write is checked afterwards, because
        // that check has always been the only way to tell "nobody's home"
        // from "got it". Measured without this: a read-ahead fetch that had
        // lost that race read a full [CHUNK_BYTES] from the network, found
        // nothing had landed, and paid that again on every one of
        // [MAX_ATTEMPTS] retries — nine megabytes for a track that was never
        // going to cache, because whoever held the entry held it the whole
        // time. A small probe reaches the same verdict for a fraction of
        // the cost, and only a probe that actually lands is worth following
        // with the rest of the range.
        //
        // The probe goes where the first missing byte is, not at [position]: a
        // range whose start is already on disk — written by the player, which
        // holds the entry while it streams — passed a probe at [position]
        // without writing anything, and the whole track was then read onto the
        // floor. Watched on a playing video: three head rounds, 5.3 MB each,
        // nothing kept.
        if (probeLock && length > LOCK_PROBE_BYTES) {
            val ready = cache.getCachedLength(cacheKey, position, length).coerceAtLeast(0L)
            val hole = position + ready
            val probe = minOf(LOCK_PROBE_BYTES, position + length - hole)
            if (probe > 0) {
                pullTracked(hole, probe)
                if (cache.getCachedBytes(cacheKey, hole, probe) < probe) {
                    TrackLog.d(
                        TAG,
                        "read-ahead $label: $probes probes, ${formatBytes(bytes)} not kept (entry in use)",
                        about = about,
                    )
                    return
                }
            }
        }
        pullTracked(position, length)
        } finally {
            if (pinKey && about != null) analysisHeadJobs.remove(about, coroutineContext.job)
        }
        // One summary for the whole operation, where there used to be a line
        // before and after every probe. The duration is what makes a
        // read-ahead overlapping a resolve visible; the byte count is what
        // makes it expensive.
        val elapsed = SystemClock.elapsedRealtime() - fetchStart
        TrackLog.d(
            TAG,
            "read-ahead $label: $probes probes, ${formatBytes(bytes)} in ${elapsed}ms" +
                (failure?.let { " (failed: ${it.substringBefore("?").take(60)})" } ?: ""),
            about = about,
        )
        val transferHost = mediaIdIn(uri)
            ?.let(StreamChoice::of)
            ?.url
            ?.let(HqHostTracker::hostOf)
            ?: HqHostTracker.hostOf(uri.toString())
        HqHostTracker.noteTransfer(
            transferHost,
            bytes,
            elapsed,
            ok = failure == null,
        )
    }

    /** The actual network pull behind [fetch], unconditional and unchecked. */
    private suspend fun pull(
        cacheKey: String,
        uri: Uri,
        position: Long,
        length: Long,
        pinKey: Boolean,
    ): Pair<Long, String?> {
        val upstream = upstreamFactory ?: return 0L to null

        var rangeTotal = 0L // [KO] AUD-LEN
        val source = readAheadCacheFactory(com.music.bitchord.ko.KoRangeTotal.noting(upstream) { rangeTotal = it }) // [KO] AUD-LEN
            .apply { if (pinKey) setCacheKeyFactory { cacheKey } }
            .createDataSource()
        val spec = DataSpec.Builder()
            .setUri(uri)
            .setPosition(position)
            .setLength(length)
            .build()
        val writer = CacheWriter(source, spec, /* temporaryBuffer = */ null, /* listener = */ null)

        // Expected failures here are a skip or losing the entry to the player;
        // neither is worth failing playback over, and both are reported by the
        // caller's one summary line — see [fetch].
        val failure = runCatching {
            withContext(Dispatchers.IO) {
                // CacheWriter blocks in a read loop and checks this flag between
                // reads; cancelling the coroutine alone would leave it running.
                val handle = coroutineContext.job.invokeOnCompletion { writer.cancel() }
                try {
                    writer.cache()
                } finally {
                    handle.dispose()
                }
            }
        }.exceptionOrNull()
        // [KO] AUD-LEN: a bounded warm leaves no length; the server's own 206 total does.
        if (rangeTotal > 0 && uri.scheme.let { it == "https" || it == "http" }) {
            recordContentLength(if (pinKey) cacheKey else keyFactory.buildCacheKey(DataSpec(uri)), rangeTotal)
        }
        return length to failure?.message
    }
}

/** How many leading bytes [cachedContainerOf] needs to tell the containers apart. */
internal const val CONTAINER_MAGIC_BYTES = 12

/**
 * The file extension and MIME type a download of a cached file is filed under,
 * from the file's first [CONTAINER_MAGIC_BYTES] — or null for anything that is
 * not WebM, MP4, FLAC or WAV, which a download made from the cache refuses
 * rather than misnames. See [AudioCache.completeCopyOf].
 */
internal fun cachedContainerOf(magic: ByteArray): Pair<String, String>? {
    if (magic.size < CONTAINER_MAGIC_BYTES) return null
    fun ascii(from: Int, to: Int) = String(magic, from, to - from, Charsets.US_ASCII)
    return when {
        magic[0] == 0x1A.toByte() && magic[1] == 0x45.toByte() &&
            magic[2] == 0xDF.toByte() && magic[3] == 0xA3.toByte() -> "webm" to "audio/webm"
        ascii(4, 8) == "ftyp" -> "m4a" to "audio/mp4"
        ascii(0, 4) == "fLaC" -> "flac" to "audio/flac"
        // [KO] hq-lossless: a RIFF/WAVE copy is lossless too, and
        // [KO_LOSSLESS_CONTAINERS] names it.
        ascii(0, 4) == "RIFF" && ascii(8, 12) == "WAVE" -> "wav" to "audio/wav"
        else -> null
    }
}

/**
 * Offline decision from the capabilities of the active network.
 *
 * [hasCapabilities] is false when the platform has no active network at all.
 * That is offline, not unknown: reporting it as online skipped cached playback
 * and sent lookups into timeouts.
 */
internal fun offlineFromCapabilities(
    hasCapabilities: Boolean,
    hasInternet: Boolean,
    captivePortal: Boolean,
): Boolean = com.music.bitchord.ko.offlineFromCapabilities(
    hasCapabilities = hasCapabilities,
    hasInternet = hasInternet,
    captivePortal = captivePortal,
)
