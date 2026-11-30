package com.music.bitchord.download

import android.os.SystemClock
import android.content.Context
import android.content.SharedPreferences
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.StoredSongDisplay
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.net.HqAutoDownloadPolicy
import com.music.bitchord.data.net.SongVersionPolicy
import com.music.bitchord.playback.HqHostTracker
import com.music.bitchord.playback.TranslationAhead
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.DownloadQuality
import com.music.bitchord.data.sources.DownloadedRecordingPolicy
import com.music.bitchord.data.sources.HqQuality
import com.music.bitchord.data.sources.HqTier
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.StreamFormat
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.ko.downloads.isCoverRecording
import com.music.bitchord.ko.downloads.preservingUploadTypeFrom
import com.music.bitchord.ko.downloads.wasVideoRow
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.ui.FriendlyError
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.OutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Where a track is between "not on this device" and "on it". */
sealed interface DownloadState {

    /** Accepted, waiting for the one in front of it. */
    data object Queued : DownloadState

    /** [fraction] is 0f until the length is known, which is the first thing asked for. */
    data class Running(val fraction: Float) : DownloadState

    data class Failed(val reason: String) : DownloadState
}

// [KO] download-types — see com.music.bitchord.ko.downloads.KoDownloadTypes
internal typealias DownloadFailure = com.music.bitchord.ko.downloads.DownloadFailure
typealias HqDownloadSource = com.music.bitchord.ko.downloads.HqDownloadSource

// [KO] retry-plan — see com.music.bitchord.ko.downloads.KoDownloadTypes
typealias DownloadRetryPlan = com.music.bitchord.ko.downloads.DownloadRetryPlan

/**
 * The download queue, and the record of what came out of it.
 *
 * Split deliberately into two pieces of state that look similar and behave
 * nothing alike:
 *
 *  - [active] is what is happening now — queued, running, just failed. It lives
 *    in memory, is driven by [DownloadService], and is empty on a cold start
 *    because a download interrupted by the process dying did not happen.
 *  - [saved] is what exists on disk, keyed by videoId and remembered across
 *    launches. It is the only way the app can answer "do I already have this?"
 *    without a media-store query per row, and the only way it knows *which*
 *    file a track corresponds to when asked to delete it.
 *
 * [saved] is a claim about a folder this app does not own. The user is expected
 * to manage Downloads with a file manager, so an entry here can outlive the
 * file it names — which is why every read of it goes through [savedUri], and
 * why that verifies before it answers.
 */
object Downloads {

    private const val TAG = "BitChord"
    private const val KEY_SAVED_METADATA = "downloaded_tracks_metadata"
    private const val KEY_SAVED_COLLECTIONS = "downloaded_collections"
    private const val KEY_PENDING_JOBS = "pending_download_jobs_v1"
    private const val RECOVERY_WORK = "download-recovery"
    private const val RECOVERY_PERIODIC_WORK = "download-recovery-periodic"

    /**
     * [KO] up1101: the journal's own small preferences file. Upstream keeps it
     * in `bitchord_settings`, which in the fork also holds the download records
     * (thousands of rows), and SharedPreferences rewrites the whole file on
     * every write: one journal write per queued track of a 500-track playlist
     * would have rewritten that file 500 times.
     */
    internal const val JOURNAL_PREFS = "bitchord_download_jobs"

    internal lateinit var prefs: SharedPreferences

    internal val json = Json { ignoreUnknownKeys = true }
    internal val serializer = MapSerializer(String.serializer(), String.serializer())
    internal val metadataSerializer = MapSerializer(String.serializer(), SavedSongMetadata.serializer())
    internal val collectionSerializer = MapSerializer(String.serializer(), SavedCollection.serializer())

    // [KO] records-access — the Korean fork's record helpers live in KoDownloadRecords.
    internal fun savedValue(): Map<String, String> = _saved.value
    internal fun savedMetadataValue(): Map<String, SavedSongMetadata> = _savedMetadata.value
    internal fun setSaved(value: Map<String, String>) { _saved.value = value }
    internal fun setSavedMetadata(value: Map<String, SavedSongMetadata>) { _savedMetadata.value = value }
    internal fun setCollections(value: Map<String, SavedCollection>) { _collections.value = value }
    internal fun prefsReady(): Boolean = ::prefs.isInitialized
    internal fun openPrefs(context: Context) {
        prefs = context.getSharedPreferences("bitchord_settings", Context.MODE_PRIVATE)
    }
    internal fun decodeSaved(prefs: SharedPreferences): Map<String, String> =
        json.decodeFromString(serializer, prefs.getString(KEY_SAVED, null) ?: "{}")
    internal fun decodeMetadata(prefs: SharedPreferences): Map<String, SavedSongMetadata> =
        json.decodeFromString(metadataSerializer, prefs.getString(KEY_SAVED_METADATA, null) ?: "{}")
    internal fun decodeCollections(prefs: SharedPreferences): Map<String, SavedCollection> =
        json.decodeFromString(collectionSerializer, prefs.getString(KEY_SAVED_COLLECTIONS, null) ?: "{}")

    internal val _active = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val active: StateFlow<Map<String, DownloadState>> = _active.asStateFlow()

    /**
     * Ids asked for as part of a release's own download tap, by the browseId
     * that was tapped.
     *
     * [active] is one flat map for the whole app — a track queued from one
     * release is still the same row if it happens to sit in another release
     * too, and correctly so. But that means a release page can't tell "one of
     * my tracks is queued" apart from "one of my tracks is queued *because I
     * was asked for*" just by scanning [active] for its own ids: two releases
     * that happen to share a track would both read as downloading the moment
     * either one is. This is what lets a release's header ask the narrower
     * question instead — never pruned explicitly, since a stale id here is
     * harmless once it drops out of [active].
     */
    private val _requested = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val requested: StateFlow<Map<String, Set<String>>> = _requested.asStateFlow()

    /** Record that [videoIds] were asked for as [browseId]'s own release. */
    fun markRequested(browseId: String, videoIds: Collection<String>) {
        if (videoIds.isEmpty()) return
        _requested.update { it + (browseId to (it[browseId].orEmpty() + videoIds)) }
    }

    /**
     * The durable journal of ordinary queued downloads (upstream DAT-06), by
     * id, in the order asked for. Guarded by [lock]. [KO] Read in lazily by
     * [ensureJournalLoaded]; see [persistPendingLocked].
     */
    private val pendingJobs = LinkedHashMap<String, PendingDownload>()

    internal val _saved = MutableStateFlow<Map<String, String>>(emptyMap())

    /** videoId to the uri of the file saved for it. */
    val saved: StateFlow<Map<String, String>> = _saved.asStateFlow()

    internal val _savedMetadata = MutableStateFlow<Map<String, SavedSongMetadata>>(emptyMap())

    /** [KO] mv-sound — see com.music.bitchord.ko.downloads.KoDownloadRecords */
    val mvSoundSuspects: StateFlow<Map<String, Long>>
        get() = com.music.bitchord.ko.downloads.KoDownloadRecords.mvSoundSuspects

    internal val _collections = MutableStateFlow<Map<String, SavedCollection>>(emptyMap())

    /**
     * The releases that were downloaded *as* releases, by the id they were asked
     * for under.
     *
     * Read by the Downloads page so a batch download reads back as the thing
     * that was tapped. Exposed rather than kept private because the page is a
     * snapshot and has to be retaken when this changes — see
     * [collectionsAmong], which is what turns it into something drawable.
     */
    val collections: StateFlow<Map<String, SavedCollection>> = _collections.asStateFlow()

    /** Waiting, in the order asked for. Guarded by [lock]. */
    internal val pending = LinkedHashMap<String, Song>()

    internal val lock = Any()

    /** [KO] queue-state — the fork's per-download state lives in KoDownloadQueue. */
    internal fun workVersion(): Long = com.music.bitchord.ko.downloads.KoDownloadQueue.workVersion()

    /** Wake every waiting worker after [pending] or [running] changes. */
    internal fun signalWork() {
        com.music.bitchord.ko.downloads.KoDownloadQueue.wakeWorkers()
    }

    /**
     * The tracks taken off the queue and not yet finished, to the job fetching
     * each — null in the gap between a worker claiming a track and its job
     * existing.
     *
     * A map rather than the single slot this used to be, because several
     * downloads run at once now. That plurality is the only reason it is here:
     * [cancel] has to find *this* track's job among several, and a worker
     * claiming the next track must not be able to step on another worker's.
     * Guarded by [lock].
     */
    internal val running = LinkedHashMap<String, Job?>()

    /** The application context [init] was given, for metadata built off the main thread. */
    internal fun applicationContext(): Context? =
        com.music.bitchord.ko.downloads.KoDownloadRecords.applicationContext() // [KO] downloads-records

    /**
     * Where the decision to accept a download is made.
     *
     * Deliberately not the caller's thread, which is the UI thread for every
     * tap. Accepting a track asks the saved record whether the file is still
     * there, and that question is a `stat()` for a file URI or a MediaStore
     * round trip for a content URI — per track, in a loop of forty when an
     * album is downloaded. Doing that between the tap and the frame that
     * acknowledges it is what made a batch feel like a freeze.
     */
    // [KO] up1101: one at a time, so a 40-track album tap is queued (and
    // downloaded) in album order, as the fork's synchronous enqueue did;
    // plain Dispatchers.IO ran the launches in any order.
    private val enqueueScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    /** Exposed so a regression test can prove enqueue never moves work back to Main. */
    internal val enqueueDispatcher: CoroutineDispatcher
        get() = enqueueScope.coroutineContext[ContinuationInterceptor] as CoroutineDispatcher

    fun init(context: Context) {
        appContext = context.applicationContext
        com.music.bitchord.ko.downloads.KoDownloadRecords.init(context) // [KO] downloads-records
        // [KO] up1101: upstream read the pending-download journal back here, on
        // the main thread, after decoding the records synchronously. The fork
        // keeps init free of disk reads, so the journal is restored on
        // [enqueueScope] instead; [hasPersistedJobs] and every journal write
        // load it first, so nothing can read or overwrite it before it is in.
        enqueueScope.launch { ensureJournalLoaded() }
    }

    /**
     * Opens the record now if the startup thread has not got to it yet.
     *
     * Only needed by callers that read [saved] or [collections] as a value
     * rather than collecting them: a collector picks the loaded map up when it
     * arrives, a one-off read would keep the empty one it saw first.
     */
    fun ensureOpen() = open()

    /**
     * Opens the record and publishes what it held, once per process.
     *
     * The flows are the normal way to read it, and go on serving an empty map
     * only until this has run. Callers that read the maps directly go through
     * here first so a menu opened in the first moments of a cold start does not
     * show a downloaded track as "Download" and, worse, so a write cannot land
     * while the record is still being read in and then be overwritten by it.
     */
    private fun open() {
        com.music.bitchord.ko.downloads.KoDownloadRecords.open() // [KO] downloads-records
    }

    /** Where [pendingJobs] is kept; null until [ensureJournalLoaded] had a context. */
    private var journalPrefs: SharedPreferences? = null

    /** Whether [pendingJobs] holds what was persisted. Written under [lock]. */
    @Volatile
    private var journalLoaded = false

    /**
     * Tracks put back from the journal of an earlier process, until a worker
     * takes them. Guarded by [lock]. See [refusedAfterRestore].
     */
    private val restoredIds = HashSet<String>()

    /**
     * Read the journal back in, once per process.
     *
     * The restored tracks join the queue ahead of anything this process queued
     * before the read finished, in the order they were first asked for; one
     * that is already queued or running here keeps its place.
     */
    private fun ensureJournalLoaded() {
        if (journalLoaded) return
        val context = appContext ?: return
        val restored = synchronized(lock) {
            if (journalLoaded) return
            val prefs = context.getSharedPreferences(JOURNAL_PREFS, Context.MODE_PRIVATE)
            journalPrefs = prefs
            val persisted = DownloadJobCodec.decode(prefs.getString(KEY_PENDING_JOBS, null))
                .filter { it.videoId !in pending && it.videoId !in running }
            val fresh = LinkedHashMap(pendingJobs)
            pendingJobs.clear()
            persisted.forEach { job -> pendingJobs[job.videoId] = job }
            fresh.forEach { (id, job) -> if (id !in pendingJobs) pendingJobs[id] = job }
            if (persisted.isNotEmpty()) {
                val queued = LinkedHashMap(pending)
                pending.clear()
                persisted.forEach { job ->
                    pending[job.videoId] = job.toSong()
                    restoredIds += job.videoId
                    com.music.bitchord.ko.downloads.KoDownloadQueue.rememberPlain(job.videoId) // [KO] plain terms
                }
                pending.putAll(queued)
            }
            journalLoaded = true
            // Jobs queued while the read was outstanding were held back from the
            // file (see persistPendingLocked); write them now.
            if (fresh.isNotEmpty()) persistPendingLocked(durable = true)
            persisted
        }
        if (restored.isNotEmpty()) {
            _active.update { active -> active + restored.associate { it.videoId to DownloadState.Queued } }
            restored.forEach {
                DownloadSession.queued(
                    it.toSong(),
                    it.from,
                    com.music.bitchord.ko.downloads.KoDownloadQueue.plainRetryPlan(), // [KO] plain terms
                )
            }
            wakeWorkers()
            scheduleRecovery(context)
            Log.d(TAG, "restored ${restored.size} pending download job(s)")
        }
    }

    internal fun hasPersistedJobs(): Boolean {
        ensureJournalLoaded()
        return synchronized(lock) { pendingJobs.isNotEmpty() }
    }

    /** Set by [DownloadService] for its lifetime. */
    @Volatile
    internal var serviceAlive = false

    /** When this process last asked for the service; 0 when that ask failed. */
    @Volatile
    private var serviceStartRequestedAtMs = 0L

    /**
     * [KO] up1101: every start request goes through KoDownloadQueue.startService
     * or DownloadService.restartIfBusy, so those mark it here rather than
     * [enqueue] doing it inline as upstream did.
     */
    internal fun noteServiceStartRequested() {
        serviceStartRequestedAtMs = SystemClock.elapsedRealtime()
    }

    /** A start request was refused: it must never suppress recovery. */
    internal fun noteServiceStartFailed() {
        serviceStartRequestedAtMs = 0L
    }

    /**
     * Whether this process is already draining the queue, or has just asked to.
     *
     * The recovery worker exists for a queue that outlived its process. Every
     * enqueue also schedules it (so a death right after a tap is recoverable),
     * and without this it would promote itself with its own notification and
     * start the service a second time on every ordinary download.
     */
    internal fun serviceDrainingHere(now: Long = SystemClock.elapsedRealtime()): Boolean =
        shouldSkipRecovery(serviceAlive, serviceStartRequestedAtMs, now)

    /** The service is going away: nothing in this process drains the queue now. */
    internal fun onServiceGone() {
        serviceAlive = false
        serviceStartRequestedAtMs = 0L
    }

    private var appContext: Context? = null

    /**
     * Whether a download is asked for with nothing but the standing download
     * setting: the only kind the journal can restore.
     *
     * [KO] up1101: a replacement, an hq-library upgrade or a repair carries terms
     * that live in KoDownloadQueue and are not part of [PendingDownload]; resumed
     * without them it would become an ordinary download that adopts the old
     * file, or lose its floor. Those are not journaled, and their own passes ask
     * again after a restart, as before the merge.
     */
    private fun journalable(
        allowMetered: Boolean,
        quality: DownloadQuality?,
        hq: HqDownloadSource?,
        avoidSourceConfigId: String?,
        forceReplace: Boolean,
        youtubeOnly: Boolean,
        minimumTier: HqTier?,
        automatic: Boolean,
        mvSoundRepair: Boolean,
    ): Boolean = !allowMetered && quality == null && hq == null && avoidSourceConfigId == null &&
        !forceReplace && !youtubeOnly && minimumTier == null && !automatic && !mvSoundRepair

    /** Drop [videoId]'s journal entry: it finished, failed or was called off. */
    private fun forgetPendingJob(videoId: String) {
        synchronized(lock) {
            restoredIds.remove(videoId)
            if (pendingJobs.remove(videoId) != null) persistPendingLocked(durable = false)
        }
    }

    /**
     * [KO] up1101: a journaled track the stopping service put back in the queue
     * (see [onStopped]) keeps its row and journal entry when its cancelled job
     * unwinds; everything else is cleared as before.
     */
    private fun keptForRecovery(videoId: String): Boolean = synchronized(lock) {
        videoId in pendingJobs && (videoId in pending || videoId in running)
    }

    /**
     * [KO] up1101: a track restored from an earlier process was accepted on a
     * connection that allowed it, but this one may not (the recovery worker
     * waits for one, a foreground drain does not). Refused like a fresh tap
     * on a connection the Wi-Fi-only setting rules out.
     */
    private fun refusedAfterRestore(videoId: String): Boolean {
        val restored = synchronized(lock) { restoredIds.remove(videoId) }
        return restored && !AppSettings.downloadsAllowedNow && !servableFromCache(videoId)
    }

    /**
     * Write the journal. Called under [lock].
     *
     * @param durable an entry was added: written with `commit`, so a process
     *   death right after the tap still finds it. [KO] up1101: a removal only
     *   needs `apply` (losing it at worst restores a finished track, which is
     *   then adopted as already saved), and that keeps a cancel on the main
     *   thread off the disk.
     */
    private fun persistPendingLocked(durable: Boolean = true) {
        // [KO] Not before the persisted journal has been read in: writing the
        // in-memory map first would erase the jobs of the process that died.
        if (!journalLoaded) return
        val prefs = journalPrefs ?: return
        val edit = prefs.edit().putString(KEY_PENDING_JOBS, DownloadJobCodec.encode(pendingJobs.values))
        if (durable) edit.commit() else edit.apply()
        journalDirty = false // [KO] DL-1: every write carries the whole map
        // Nothing left to recover: stop the 15-minute safety net, or it would
        // wake the app for the rest of the install after the first download.
        if (pendingJobs.isEmpty()) {
            appContext?.let { context ->
                runCatching { WorkManager.getInstance(context).cancelUniqueWork(RECOVERY_PERIODIC_WORK) }
            }
        }
    }

    private fun scheduleRecovery(context: Context) {
        runCatching {
            val work = WorkManager.getInstance(context)
            // [KO] up1101: the Wi-Fi-only download setting is a constraint of
            // the recovery itself, so a resumed queue never starts on mobile
            // data and the periodic wake-up does not run without a usable network.
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(
                    if (AppSettings.wifiOnlyDownloads.value) NetworkType.UNMETERED else NetworkType.CONNECTED,
                )
                .build()
            work.enqueueUniqueWork(
                RECOVERY_WORK,
                // REPLACE resets a stale backoff left by a previous process.
                // KEEP would let a background start that Android refused keep
                // the work delayed after the app is visible and able to start
                // the download service again.
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<DownloadRecoveryWorker>()
                    // Recovery starts a foreground service. Expedited work is
                    // allowed to do that on Android 12+; ordinary background
                    // work is not. If the expedited quota is exhausted, the
                    // OS falls back rather than dropping the job.
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                    .setConstraints(constraints)
                    .build(),
            )
            work.enqueueUniquePeriodicWork(
                RECOVERY_PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<DownloadRecoveryWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .build(),
            )
        }.onFailure { Log.w(TAG, "could not schedule download recovery: ${it.message}") }
    }

    // ---- Asking -------------------------------------------------------------

    /**
     * Queue [song], and make sure something is draining the queue.
     *
     * A track already saved, queued or running is left alone rather than
     * doubled — the menu row shows which of those it is, but a second tap
     * before the sheet updates should still be a no-op.
     *
     * The Wi-Fi-only check is here rather than only at the tap because this is
     * the one door into the queue, and a setting that can be bypassed by a
     * caller that forgot about it is not a setting. Callers that can say
     * something better than a failed row — a single toast for a whole album, say
     * — check [AppSettings.downloadsAllowedNow] themselves first; this is what
     * catches the rest.
     *
     * @param from what release this track was asked for as part of, when it was
     *   one of many. Carried no further than [DownloadSession], which is the
     *   only thing that has to say *why* forty tracks are in the queue.
     * @param allowMetered a replacement the listener asked for: data is not
     *   the constraint, so the Wi-Fi-only rule does not apply. Automatic
     *   repairs pass false and wait for a connection that allows downloads.
     * @param quality the rung this particular replacement should fetch, when it
     *   is a deliberate upgrade rather than the standing download setting. It
     *   stays with the track across a failed retry and is dropped once the
     *   download succeeds or is cancelled.
     * @param hq the exact verified pair the automatic high-quality pass wants,
     *   or null for an ordinary download. When present the search is skipped:
     *   only that source's that track is opened.
     * @param minimumTier a repair's floor: the served rendition must be at
     *   least this good, or the download fails and the old file stays. Used
     *   when the replacement itself could not be verified first.
     * @param automatic the high-quality pass asked, not a listener. Its
     *   failures are retried by that pass and never become a user-facing
     *   failure row.
     * @param mvSoundRepair this is the music-video-sound repair. If no different
     *   song version can be found, the download fails and the suspect stays
     *   instead of fetching the same MV stream again.
     */
    fun enqueue(
        context: Context,
        song: Song,
        from: String? = null,
        allowMetered: Boolean = false,
        quality: DownloadQuality? = null,
        hq: HqDownloadSource? = null,
        avoidSourceConfigId: String? = null,
        forceReplace: Boolean = false,
        youtubeOnly: Boolean = false,
        minimumTier: HqTier? = null,
        automatic: Boolean = false,
        mvSoundRepair: Boolean = false,
    ) {
        val app = context.applicationContext
        if (journalable(allowMetered, quality, hq, avoidSourceConfigId, forceReplace, youtubeOnly, minimumTier, automatic, mvSoundRepair)) {
            // Returns before anything is decided, so a tap can never wait on the
            // disk. Everything that decides is below, on [enqueueScope]; the queue
            // itself is still mutated under [lock], so two fast taps for one track
            // still resolve to one download.
            queuedEnqueues.incrementAndGet()
            enqueueScope.launch {
                try {
                    enqueueNow(app, song, from, durable = true)
                } finally {
                    if (queuedEnqueues.decrementAndGet() == 0) flushJournalBurst(app)
                }
            }
            return
        }
        // [KO] up1101: a download with fork terms stays synchronous, as before
        // the merge. HqLibraryUpgrade reads [active] right after this call to
        // see a Wi-Fi or service-start refusal, which an enqueue that returned
        // first would hide.
        enqueueNow(
            app, song, from,
            durable = false,
            allowMetered = allowMetered,
            quality = quality,
            hq = hq,
            avoidSourceConfigId = avoidSourceConfigId,
            forceReplace = forceReplace,
            youtubeOnly = youtubeOnly,
            minimumTier = minimumTier,
            automatic = automatic,
            mvSoundRepair = mvSoundRepair,
        )
    }

    /**
     * @param durable an ordinary download (see [journalable]): checked against
     *   the saved record and written to the journal, so it survives the
     *   process. [KO] Everything else is queued exactly as the fork did.
     */
    private fun enqueueNow(
        app: Context,
        song: Song,
        from: String?,
        durable: Boolean,
        allowMetered: Boolean = false,
        quality: DownloadQuality? = null,
        hq: HqDownloadSource? = null,
        avoidSourceConfigId: String? = null,
        forceReplace: Boolean = false,
        youtubeOnly: Boolean = false,
        minimumTier: HqTier? = null,
        automatic: Boolean = false,
        mvSoundRepair: Boolean = false,
    ) {
        val id = song.videoId
        if (durable) {
            // The journal must be in before this track is added to it, and the
            // record before it is asked about.
            ensureJournalLoaded()
            open()
            // A track already on disk is never re-queued: re-tapping Download is a
            // no-op, not a second file with a second format or a second row.
            // [KO] Only when the saved file is this song's verified recording
            // (savedFileIsRecording): a file judged the wrong recording or a
            // music video's sound is exactly what a new tap is meant to replace,
            // and prepare() still decides that case as before.
            if (alreadyDownloaded(_saved.value, id) { uri ->
                    savedFileIsRecording(id, uri) && DownloadStore.exists(app, uri.toUri())
                }
            ) {
                return
            }
        }
        val retryPlan = com.music.bitchord.ko.downloads.KoDownloadQueue.retryPlanFor(
            allowMetered, quality, hq, avoidSourceConfigId, forceReplace, youtubeOnly, minimumTier, mvSoundRepair,
        ) // [KO] retry-plan
        // A copy straight out of the song cache spends no data, so the Wi-Fi
        // rule has nothing to say about it.
        if (!allowMetered && !AppSettings.downloadsAllowedNow && !servableFromCache(id)) {
            // Distinct from the duplicate-tap no-op below: nothing is in flight
            // here to leave alone, and a refusal nobody is told about reads as a
            // dead button. A download already queued or running started on a
            // connection that allowed it and is none of this check's business.
            val inFlight = _active.value[id]
            if (inFlight !is DownloadState.Queued && inFlight !is DownloadState.Running) {
                if (HqAutoDownloadPolicy.countsAsUserFailure(automatic)) {
                    DownloadSession.queued(song, from, retryPlan)
                }
                fail(id, WIFI_ONLY_REFUSAL)
            }
            return
        }
        synchronized(lock) {
            if (id in pending || id in running) return
            pending[id] = song
            com.music.bitchord.ko.downloads.KoDownloadQueue.remember(
                id = id,
                quality = quality,
                hq = hq,
                avoidSourceConfigId = avoidSourceConfigId,
                forceReplace = forceReplace,
                youtubeOnly = youtubeOnly,
                minimumTier = minimumTier,
                automatic = automatic,
                mvSoundRepair = mvSoundRepair,
            ) // [KO] queue-state
            if (durable) {
                // Persist before scheduling. A process death between these two
                // operations leaves recoverable work, never an invisible queued row.
                pendingJobs[id] = PendingDownload.from(song, from)
                // [KO] up1101 (DL-1): inside a burst (an album or playlist tap)
                // only the last enqueue writes; flushJournalBurst covers a burst
                // whose last track returned early.
                if (moreEnqueuesQueued()) journalDirty = true else persistPendingLocked(durable = true)
            }
            // Publish while the row is still ours: a worker can only claim it
            // through [takeNext], which needs this same lock. Publishing after
            // the lock is what let a claimed row finish first and then be
            // overwritten back to Queued.
            publishQueuedIfPending(
                song = song,
                from = from,
                publishSession = HqAutoDownloadPolicy.countsAsUserFailure(automatic),
                retryPlan = retryPlan,
            )
        }
        wakeWorkers()

        com.music.bitchord.ko.downloads.KoDownloadQueue.startAfterEnqueue(app, id) // [KO] queue-state
        // Recovery is scheduled after the start request, which marks
        // [serviceStartRequestedAtMs] (see [noteServiceStartRequested]), so the
        // worker sees this process already starting the service instead of
        // racing onCreate with a second, "Resuming downloads" foreground
        // notification on every tap. [KO] Only for a track still in the
        // journal: a refused start has already taken it back out.
        if (durable && !moreEnqueuesQueued() && synchronized(lock) { id in pendingJobs }) scheduleRecovery(app)
    }

    /**
     * [KO] up1101 (DL-1): plain enqueues launched on [enqueueScope] and not yet
     * finished. A 500-track playlist tap used to commit the whole journal (up
     * to ~200 KB) and re-enqueue the recovery work 500 times on the enqueue
     * thread; now a burst writes once and schedules once.
     */
    private val queuedEnqueues = java.util.concurrent.atomic.AtomicInteger(0)

    /** A journal entry was added but not yet written. Guarded by [lock]. */
    private var journalDirty = false

    /** Called from an enqueue still counted in [queuedEnqueues]. */
    private fun moreEnqueuesQueued(): Boolean = queuedEnqueues.get() > 1

    /** End of a burst: write what its enqueues deferred, then schedule recovery once. */
    private fun flushJournalBurst(app: Context) {
        val schedule = synchronized(lock) {
            if (!journalDirty) return
            persistPendingLocked(durable = true)
            pendingJobs.isNotEmpty()
        }
        if (schedule) scheduleRecovery(app)
    }

    /** As `DownloadService.WORKERS`: how many of one playlist sync's rows are fetched at once. */
    private const val BATCH_WORKERS = 4

    internal suspend fun downloadNow(context: Context, songs: List<Song>, from: String?): Set<String> {
        val handled = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val claimed = synchronized(lock) {
            songs.filter { song ->
                val id = song.videoId
                if (id in pending || id in running) {
                    handled += id
                    false
                } else {
                    running[id] = null
                    com.music.bitchord.ko.downloads.KoDownloadQueue.rememberPlain(id) // [KO] plain terms
                    true
                }
            }
        }
        claimed.forEach { song ->
            _active.update { it + (song.videoId to DownloadState.Queued) }
            DownloadSession.queued(song, from, com.music.bitchord.ko.downloads.KoDownloadQueue.plainRetryPlan()) // [KO] plain terms
        }
        val slots = Semaphore(BATCH_WORKERS)
        try {
            coroutineScope {
                claimed.forEach { song ->
                    launch {
                        slots.withPermit {
                            val id = song.videoId
                            if (synchronized(lock) { id !in running }) {
                                handled += id
                                return@withPermit
                            }
                            if (!AppSettings.downloadsAllowedNow) return@withPermit
                            val job = launch { run(context, song) }
                            onRunning(id, job)
                            job.join()
                            val calledOff = synchronized(lock) { id !in running }
                            if (calledOff || id in _saved.value) handled += id
                        }
                    }
                }
            }
        } finally {
            claimed.forEach { song ->
                val id = song.videoId
                onIdle(id)
                val state = _active.value[id]
                if (state is DownloadState.Queued || state is DownloadState.Running) {
                    clear(id)
                    DownloadSession.forget(id)
                }
            }
        }
        return handled
    }

    /**
     * Ask again for a failed row, with the terms it originally asked for.
     *
     * The manager only has a [DownloadSession.Item]; calling [enqueue] with the
     * song alone would turn a verified high-quality replacement into an
     * ordinary download, which can adopt the old lower-rung file and report
     * Done. The plan recorded at enqueue time keeps the quality, pinned pair
     * and replace intent.
     */
    fun retry(context: Context, item: DownloadSession.Item) =
        com.music.bitchord.ko.downloads.KoDownloadQueue.retry(context, item) // [KO] retry-plan

    /**
     * Publish Queued only while [song]'s id is still waiting or was claimed by
     * the service.
     *
     * [onForeground] can take the row back after the enqueue inserted it but
     * before this publish; writing Queued then would overwrite the refusal
     * while no pending row remains. Conversely, [takeNext] can claim the row
     * for an already-running service before this publish; the session row must
     * still be created, or the later running/done writes have nothing to
     * update and the track silently disappears from the manager. Both the
     * `active` row and the download manager's row are published under the same
     * lock as the pending/running check, so a refusal that wins the race
     * cannot be followed by a stray Queued in either place.
     * [publishSession] is false for an automatic pass, whose rows are not
     * shown in the manager.
     */
    private fun publishQueuedIfPending(
        song: Song,
        from: String?,
        publishSession: Boolean,
        retryPlan: DownloadRetryPlan? = null,
    ) = com.music.bitchord.ko.downloads.KoDownloadQueue.publishQueuedIfPending(
        song,
        from,
        publishSession,
        retryPlan,
    ) // [KO] queue-state

    /**
     * The app has a window again: drain anything queued while Android would
     * not let this process start the download service.
     */
    fun onForeground(context: Context) =
        com.music.bitchord.ko.downloads.KoDownloadQueue.onForeground(context) // [KO] queue-state

    /**
     * Take a track back out of the queue when its service could not start.
     *
     * Returns whether it was still waiting: a cancel that won the race must not
     * be turned back into a failure row.
     */
    private fun abandonPending(videoId: String): Boolean =
        com.music.bitchord.ko.downloads.KoDownloadQueue.abandonPending(videoId) // [KO] queue-state

    private fun startService(context: Context): Throwable? =
        com.music.bitchord.ko.downloads.KoDownloadQueue.startService(context) // [KO] queue-state

    /**
     * Tracks asked for from the Cached songs folder, which are saved from the
     * cache's own complete copy when it holds one — see [AudioCache.completeCopyOf].
     *
     * Kept apart from every other download on purpose. Anywhere else the
     * listener is asking for the Download quality setting, which can be a
     * lossless file a source holds; from the folder they are asking for the
     * song they already have, and taking that copy is instant and works
     * offline. Any download still falls back to the cache when the network
     * route fails — see [prepare].
     */
    private val fromCache = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Marks [videoIds] as wanted from the song cache; see [fromCache]. Call before [enqueue]. */
    fun preferCachedCopy(videoIds: Collection<String>) {
        fromCache += videoIds
    }

    /**
     * Whether [videoId] was asked for from the cache and the cache can serve
     * it whole — a download that needs no network at all. Reads the cache's
     * index and the first bytes of one file.
     */
    fun servableFromCache(videoId: String): Boolean =
        videoId in fromCache && AudioCache.completeCopyOf(videoId)?.let(::cachedRoute) != null

    /**
     * Drop [videoId] from the queue, or stop it if it is one of the ones
     * running.
     *
     * Dropping it from [running] is what makes this safe in the gap between a
     * track being dequeued and its job existing: a cancel landing in that
     * window finds no job to stop, but [onRunning] then finds the id it was
     * told to run is no longer wanted, and stops it on arrival.
     */
    fun cancel(videoId: String) {
        val job = synchronized(lock) {
            pending.remove(videoId)
            com.music.bitchord.ko.downloads.KoDownloadQueue.forgetGenerations(videoId)
            if (videoId !in running) return@synchronized null
            running.remove(videoId)
        }
        job?.cancel()
        wakeWorkers()
        clear(videoId)
        // A download the user called off is not something they need reminding to
        // check on, so it leaves the manager rather than sitting in it as a
        // permanent "cancelled" row.
        DownloadSession.forget(videoId)
    }

    // ---- The record ---------------------------------------------------------

    /**
     * The file saved for [videoId], or null — pruning the record if the file
     * has been deleted from under it.
     *
     * Touches the filesystem, so call it off the main thread.
     */
    suspend fun savedUri(context: Context, videoId: String): Uri? = withContext(Dispatchers.IO) {
        open()
        val recorded = _saved.value[videoId] ?: return@withContext null
        if (isWrongRecording(videoId)) return@withContext null
        val uri = recorded.toUri()
        if (DownloadStore.exists(context, uri)) return@withContext uri
        Log.d(TAG, "$videoId was downloaded but the file is gone; forgetting it")
        forget(videoId)
        null
    }

    /**
     * True when [uriString] names a `file://` path that is not there.
     *
     * Deliberately answers only for `file://`, and deliberately cheaply: this is
     * called from [Song.toMediaItem], which runs on the main thread once per
     * item for a whole queue. A `stat` is a few microseconds and safe at that
     * rate; the `openFileDescriptor` a `content://` uri would need is a binder
     * round trip, and three hundred of those while building a queue is a frame
     * budget gone. Stale `content://` records are left to
     * [PlaybackService.recoverFrom], which catches every scheme at the moment a
     * read actually fails and costs nothing until then.
     *
     * False for anything unparseable, which keeps "I could not tell" out of the
     * "the file is missing" answer — the caller drops a uri on a true here.
     */
    fun isMissingLocalFile(uriString: String): Boolean {
        if (!uriString.startsWith("file://")) return false
        val path = runCatching { uriString.toUri().path }.getOrNull() ?: return false
        return !File(path).exists()
    }

    /**
     * As [savedUri], but synchronous and without a [Context] parameter — for
     * [Song.toMediaItem], which builds a [MediaItem] on whatever thread that
     * happens to run on and has neither a suspend context nor a [Context] in
     * hand to reach [DownloadStore.exists] with.
     *
     * Without this, a record surviving the file it names — deleted by a file
     * manager, or a folder wiped out from under the app — sent the player a
     * `file://` uri to a path that is simply not there. Nothing downstream
     * checks that either: [AudioCache.playbackFactory] hands `file://` and
     * `content://` uris straight to [androidx.media3.datasource.FileDataSource],
     * which fails with `ERROR_CODE_IO_FILE_NOT_FOUND` — retried a handful of
     * times and then given up on, so the track just refuses to play, with
     * nothing to say why.
     *
     * Prunes the record on the way past, the same as [savedUri]: a claim that
     * has just been shown to be false is not worth keeping to be shown false
     * again on the next play.
     */
    fun verifiedSavedUri(videoId: String): String? {
        open()
        val recorded = _saved.value[videoId] ?: return null
        if (isWrongRecording(videoId)) return null
        if (!isMissingLocalFile(recorded)) return recorded
        Log.d(TAG, "$videoId was downloaded but the file is gone; forgetting it")
        forget(videoId)
        return null
    }

    /**
     * The other id that names the same downloaded file as [videoId], when one
     * was recorded — see [remember], which files a music video and the
     * catalogue release it resolved to under both ids.
     *
     * Null for an ordinary download, which is recorded under its own id only.
     * Cheaper than looking the file up again, and enough for a caller to build
     * the release row without a network request.
     */
    fun savedAliasFor(videoId: String): String? =
        com.music.bitchord.ko.downloads.KoDownloadRecords.savedAliasFor(videoId) // [KO] downloads-records

    /** The metadata recorded for a downloaded id, without touching its file. */
    internal fun savedMetadataFor(videoId: String): SavedSongMetadata? =
        com.music.bitchord.ko.downloads.KoDownloadRecords.savedMetadataFor(videoId) // [KO] downloads-records

    /** A snapshot of every recorded download, without a disk check per row. */
    internal fun savedMetadataSnapshot(): Map<String, SavedSongMetadata> =
        com.music.bitchord.ko.downloads.KoDownloadRecords.savedMetadataSnapshot() // [KO] downloads-records

    /** A downloaded row as a playable [Song], or null when it was never saved. */
    internal fun savedSongFor(videoId: String): Song? =
        com.music.bitchord.ko.downloads.KoDownloadRecords.savedSongFor(videoId) // [KO] downloads-records

    /** Whether [videoId]'s recorded file carries the provenance of [hq]. */
    internal fun hqApplied(videoId: String, hq: HqDownloadSource): Boolean =
        com.music.bitchord.ko.downloads.KoDownloadRecords.hqApplied(videoId, hq) // [KO] downloads-records

    /** Whether [videoId]'s recorded file passed the recording check. */
    internal fun isRecordingVerified(videoId: String): Boolean =
        com.music.bitchord.ko.downloads.KoDownloadRecords.isRecordingVerified(videoId) // [KO] downloads-records

    /** Records that the file at [inspectedUri] passed the recording check. */
    internal fun markRecordingVerified(
        videoId: String,
        inspectedUri: String,
        inspectedVersion: String? = null,
    ): Boolean = com.music.bitchord.ko.downloads.KoDownloadRecords.markRecordingVerified(
        videoId,
        inspectedUri,
        inspectedVersion,
    ) // [KO] downloads-records

    /**
     * Whether [videoId]'s file was proved to be another recording.
     *
     * The flag survives until a replacement lands, so a wrong file is neither
     * served to the player nor adopted as the answer to a repair download.
     */
    internal fun isWrongRecording(videoId: String): Boolean =
        com.music.bitchord.ko.downloads.KoDownloadRecords.isWrongRecording(videoId) // [KO] downloads-records

    /**
     * Marks [videoId]'s file as the wrong recording without touching its bytes.
     *
     * Called by the playback health check once the sound comparison or the
     * arrangement evidence has condemned it. The file stays where it is until
     * the repair download commits, so a failed repair leaves something to
     * inspect rather than silently losing the listener's data.
     */
    internal fun markWrongRecording(
        videoId: String,
        inspectedUri: String,
        inspectedVersion: String? = null,
    ): Boolean = com.music.bitchord.ko.downloads.KoDownloadRecords.markWrongRecording(
        videoId,
        inspectedUri,
        inspectedVersion,
    ) // [KO] downloads-records

    /** The verified rung a downloaded file was saved at, when the download recorded one. */
    fun storedTier(videoId: String): HqTier? =
        com.music.bitchord.ko.downloads.KoDownloadRecords.storedTier(videoId) // [KO] downloads-records
    /**
     * The file's own length and modified time, as one value.
     *
     * The health check compares this before and after its multi-second
     * verification so a repair that commits in the window is not mistaken for
     * the file that was inspected. A `content://` uri has no modified time,
     * but a replacement there gets a new uri anyway.
     */
    internal fun fileVersion(context: Context, uriString: String): String =
        com.music.bitchord.ko.downloads.KoDownloadRecords.fileVersion(context, uriString) // [KO] downloads-records

    /** Whether [videoId] is one of this app's downloads, rather than a local file. */
    fun isDownloaded(videoId: String): Boolean =
        com.music.bitchord.ko.downloads.KoDownloadRecords.isDownloaded(videoId) // [KO] downloads-records

    private fun existingDownload(context: Context, track: Song, extension: String): Uri? =
        com.music.bitchord.ko.downloads.KoDownloadRecords.existingDownload(context, track, extension) // [KO] hq-staging

    /**
     * The id whose stream produced the file saved for [videoId], when it was
     * recorded. Null for a download made before provenance was kept.
     *
     * A music video is filed under both its own id and the catalogue release it
     * resolved to, so this is the only way to tell the two apart afterwards:
     * the ids name two uploads, the file can only be the sound of one of them.
     */
    internal fun savedSoundSourceFor(videoId: String): String? =
        com.music.bitchord.ko.downloads.KoDownloadRecords.savedSoundSourceFor(videoId) // [KO] downloads-records

    /**
     * The recorded upload type, or null for a record written before the field
     * existed. Null is not the same as false: an old own-id record may still be
     * a music video's sound.
     */
    internal fun savedIsVideoFor(videoId: String): Boolean? =
        com.music.bitchord.ko.downloads.KoDownloadRecords.savedIsVideoFor(videoId) // [KO] downloads-records

    /** Whether the saved row's upload type was still unknown, false if unrecorded. */
    internal fun savedTypeUnknownFor(videoId: String): Boolean =
        com.music.bitchord.ko.downloads.KoDownloadRecords.savedTypeUnknownFor(videoId) // [KO] downloads-records

    /**
     * Fills in the upload type of a pre-field record once it has been verified
     * against the catalogue, so the same file is not looked up on every play.
     * Does nothing when the record already states a type, or has no record.
     */
    internal fun backfillUploadType(videoId: String, isVideo: Boolean, typeUnknown: Boolean) =
        com.music.bitchord.ko.downloads.KoDownloadRecords.backfillUploadType(videoId, isVideo, typeUnknown) // [KO] downloads-records

    /** How much longer than the song this file was judged to be, or null. */
    fun mvSoundSuspectMs(videoId: String): Long? =
        com.music.bitchord.ko.downloads.KoDownloadRecords.mvSoundSuspectMs(videoId) // [KO] mv-sound

    /** Keeps the length verdict for [videoId] across launches. */
    fun markMvSoundSuspect(videoId: String, deltaMs: Long) =
        com.music.bitchord.ko.downloads.KoDownloadRecords.markMvSoundSuspect(videoId, deltaMs) // [KO] mv-sound

    private fun clearMvSoundSuspects(videoIds: Collection<String>) =
        com.music.bitchord.ko.downloads.KoDownloadRecords.clearMvSoundSuspects(videoIds) // [KO] mv-sound

    /**
     * The song id for the file [videoId] names: the shortest of the ids filed
     * against it.
     *
     * A music video and the catalogue release it resolved to share one file,
     * and only the shorter row is the recording the app plays as the song.
     * [videoId] itself when there is no second id.
     */
    fun songIdForFile(videoId: String): String =
        com.music.bitchord.ko.downloads.KoDownloadRecords.songIdForFile(videoId) // [KO] mv-sound

    /**
     * The shortest duration known for [videoId]'s song: the row's own catalogue
     * length, or a shorter length recorded against the same file (the song
     * version the video was resolved to).
     */
    fun catalogDurationMs(videoId: String, rowDurationMs: Long?): Long? =
        com.music.bitchord.ko.downloads.KoDownloadRecords.catalogDurationMs(videoId, rowDurationMs) // [KO] mv-sound

    /**
     * Scans the downloads for files that are the music video's sound, using
     * the recognition already on each record before measuring anything.
     *
     * A record that names its own stream as the song version is left alone. A
     * record that says video/unknown, or whose bytes came from another upload,
     * is kept even when provenance is known. Only a legacy record with no
     * answer is measured by length. No network; the file's own metadata is read
     * only for records that have a catalogue length to compare it with.
     */
    suspend fun scanForMvSoundSuspects(context: Context) =
        com.music.bitchord.ko.downloads.KoDownloadRecords.scanForMvSoundSuspects(context) // [KO] mv-sound

    /** The file's own length from its container metadata, or null if it cannot be read. */
    internal fun localDurationMs(context: Context, uriString: String): Long? =
        com.music.bitchord.ko.downloads.KoDownloadRecords.localDurationMs(context, uriString) // [KO] mv-sound

    /** [localDurationMs] on the IO dispatcher, so the queue look-ahead never blocks the main thread. */
    internal suspend fun localDurationMsOffMain(context: Context, uriString: String): Long? =
        com.music.bitchord.ko.downloads.KoDownloadRecords.localDurationMsOffMain(context, uriString) // [KO] mv-sound
    /** The downloaded rows still on disk that are remembered as the video's sound. */
    suspend fun suspectedSongs(context: Context): List<Song> =
        com.music.bitchord.ko.downloads.KoDownloadRecords.suspectedSongs(context) // [KO] mv-sound

    /**
     * Queues every remembered suspect as its song version. The old file is
     * replaced once the new recording is on disk; until then the banner stays,
     * so a failure is visible rather than silently forgotten.
     *
     * A suspect that failed recently is skipped until its cooldown passes;
     * [manual] is the banner tap, which is allowed to try again immediately.
     */
    suspend fun redownloadSuspected(context: Context, manual: Boolean = false): Int =
        com.music.bitchord.ko.downloads.KoDownloadRecords.redownloadSuspected(context, manual) // [KO] mv-sound

    /** Whether any suspect may be repaired now, rather than waiting out a failure. */
    fun hasRepairableMvSuspects(context: Context, nowMs: Long): Boolean =
        com.music.bitchord.ko.downloads.KoDownloadRecords.hasRepairableMvSuspects(context, nowMs) // [KO] mv-sound

    /**
     * Whether the file [uri] is recorded as [videoId]'s own downloaded
     * recording, rather than a same-named file that merely happens to be there.
     *
     * Download adoption asks this before treating an existing file as the
     * answer: the file manager's folder is not ours, and the old bug was a
     * music video's sound being adopted under the catalogue song's id.
     */
    internal fun savedFileIsRecording(videoId: String, uri: String): Boolean =
        com.music.bitchord.ko.downloads.KoDownloadRecords.savedFileIsRecording(videoId, uri) // [KO] mv-sound

    /**
     * Delete the file saved for [videoId] and forget it.
     *
     * The record is dropped only once the file is really gone. Forgetting it
     * regardless — which is what this used to do — left a file on the device
     * that nothing could reach through the app any more, while the Downloads
     * page said it had been removed.
     *
     * A record whose file has already disappeared counts as deleted: there is
     * nothing left to remove, and keeping the claim would make every later
     * delete fail.
     */
    suspend fun delete(context: Context, videoId: String): Boolean = withContext(Dispatchers.IO) {
        open()
        val uriString = _saved.value[videoId] ?: return@withContext false
        val uri = uriString.toUri()
        // [KO] review R2: an MV download is filed under the video and its song;
        // forgetting only the asked id left the other one saying "downloaded",
        // so playlist sync and liked auto-download never fetched it again.
        val ids = idsSharingFile(_saved.value, videoId)
        val suspects = ids.filter { mvSoundSuspectMs(it) != null }
        suspend fun forgetAll() {
            ids.forEach(::forget)
            suspects.forEach { id ->
                runCatching {
                    com.music.bitchord.ko.downloads.KoDownloadPipeline.forgetAlignment(id) // [KO] align-revision
                    com.music.bitchord.playback.smart.LyricsTiming.resetSongCheck(context, id)
                }
            }
        }
        if (!DownloadStore.exists(context, uri)) {
            Log.d(TAG, "$videoId was already gone; forgetting the record")
            forgetAll()
            return@withContext true
        }
        val deleted = DownloadStore.delete(context, uri)
        if (deleted) {
            forgetAll()
        } else {
            Log.w(TAG, "$videoId could not be deleted; keeping the record")
        }
        deleted
    }

    /** [videoId] and every other id whose record names the same file. */
    internal fun idsSharingFile(saved: Map<String, String>, videoId: String): Set<String> {
        val file = saved[videoId] ?: return setOf(videoId)
        return saved.filterValues { it == file }.keys + videoId
    }

    private fun forget(videoId: String) {
        record(saved = { it - videoId }, meta = { it - videoId })
        clearMvSoundSuspects(listOf(videoId))
    }

    /**
     * Drop the record for [videoId] because a read of the file it names has
     * just failed.
     *
     * The public counterpart to [forget], for [PlaybackService.recoverFrom] —
     * the one caller that does not need to check anything first, because the
     * player has already done better than a check: it opened the file and got
     * `ENOENT`. That covers the `content://` records [isMissingLocalFile]
     * deliberately declines to answer for, which is the whole reason this is
     * reachable from outside.
     *
     * Named for what it asserts rather than what it does, so a caller that has
     * *not* established the file is missing has no business calling it.
     *
     * [KO] u1121 LIBRARY-1: only while the record still names [failedUri]. A
     * replacement that landed elsewhere (lossy -> FLAC, a staged row) left a
     * queued item on the deleted old uri; forgetting by id dropped the record
     * of the new, valid file. True when the record was forgotten.
     */
    fun forgetMissing(videoId: String, failedUri: String?): Boolean {
        open()
        val recorded = _saved.value[videoId] ?: return false
        if (!forgetsMissing(recorded, failedUri)) {
            Log.d(TAG, "$videoId could not open $failedUri; its record names $recorded, keeping the download")
            return false
        }
        Log.d(TAG, "$videoId could not be opened; forgetting the download")
        forget(videoId)
        return true
    }

    /** [forgetMissing]'s rule: the failed read must be of the file the record names. */
    internal fun forgetsMissing(recorded: String, failedUri: String?): Boolean =
        failedUri != null && recorded == failedUri

    // ---- Releases -----------------------------------------------------------

    /**
     * Remember that [songs] were asked for as one release rather than one at a
     * time.
     *
     * The reason this exists at all: a batch download used to be indistinguishable
     * from forty separate ones the moment it finished. What reached the Downloads
     * page was forty rows, and the only thing that could group them back up was
     * whatever album tag each row happened to carry — which an album page's rows
     * don't carry at all (the release is billed once, in the header) and a
     * playlist's rows *never* can, because a playlist is not an album and its
     * tracks are off forty different ones. So the thing the user tapped was the
     * one thing not written down anywhere.
     *
     * Recorded at the tap rather than on completion, and keyed by the id that
     * was tapped, so re-downloading the same release updates one entry instead
     * of accumulating near-duplicates. The order is the running order the page
     * had, which is what makes the entry read back as the release rather than as
     * a bag of tracks.
     *
     * Nothing here asserts the files exist. That is deliberate and matches
     * [saved]: this is a record of what was *asked* for, and which of those
     * tracks is actually on disk is answered where it is read — see
     * [collectionsAmong].
     */
    fun rememberCollection(target: DownloadTarget, songs: List<Song>) {
        if (songs.isEmpty()) return
        val ids = songs.map { it.videoId }.distinct()
        recordCollections { current ->
            val existing = current[target.id]
            val record = SavedCollection(
                id = target.id,
                title = target.title,
                subtitle = target.subtitle,
                // Once the remote cover has been cached, do not replace it with
                // the YouTube URL when the same collection is downloaded again.
                // A missing sidecar is re-cached from [target.thumbnailUrl] by
                // the caller, which then replaces this record.
                thumbnailUrl = existing?.thumbnailUrl?.takeIf(::isLocalArtwork)
                    ?: target.thumbnailUrl
                    ?: existing?.thumbnailUrl,
                playlist = target.playlist,
                // A release fetched in pages can be downloaded twice from two
                // different depths of the same page, so the two asks are merged
                // rather than the second replacing the first — but the new order
                // leads, since it is the one just seen on screen.
                videoIds = (ids + (existing?.videoIds ?: emptyList())).distinct(),
            )
            current + (target.id to record)
        }
    }

    /** Replace a collection's remote artwork URL with its durable local copy. */
    fun rememberCollectionArtwork(id: String, thumbnailUrl: String) {
        recordCollections { current ->
            val existing = current[id] ?: return@recordCollections current
            if (existing.thumbnailUrl == thumbnailUrl) current
            else current + (id to existing.copy(thumbnailUrl = thumbnailUrl))
        }
    }

    private fun isLocalArtwork(url: String): Boolean =
        url.startsWith("file:") || url.startsWith("content:")

    /**
     * A local artwork URL that is still there.
     *
     * `content:` is assumed live — checking it needs a [Context] this record
     * does not hold — while a `file:` sidecar is a cheap `stat`. A record
     * naming a deleted sidecar is what made a re-download keep the dead path
     * instead of the remote cover it was given.
     */
    private fun isUsableLocalArtwork(url: String): Boolean =
        com.music.bitchord.ko.downloads.KoDownloadRecords.isUsableLocalArtwork(url) // [KO] artwork

    /** Drop a release from the record without touching the files under it. */
    fun forgetCollection(id: String) {
        open()
        if (id !in _collections.value) return
        recordCollections { it - id }
    }

    /**
     * Delete every file downloaded for release [id] and drop the record of it.
     *
     * The counterpart to [forgetCollection]: that one is for a record whose
     * files are already gone, this one is what actually takes them off the
     * device — the "delete download" a whole album or playlist card offers,
     * where a single track only ever offers [delete].
     *
     * A file another downloaded release also lists stays, since deleting it
     * would take it out of that release as well.
     *
     * Returns true only when every recorded file was deleted. The collection
     * record is kept when any of them could not be, because it is still the
     * only thing that knows those files belong to this release; the tracks
     * that did go are forgotten individually. A false here is the caller's
     * cue to say so rather than let the card disappear.
     */
    suspend fun deleteCollection(context: Context, id: String): Boolean {
        // Deleting the liked songs while they are kept downloaded would have
        // the next check fetch every one of them again. Taking them off the
        // device says the listener no longer wants that, so it ends here.
        if (id == com.music.bitchord.data.YtMusicRepository.LIKED_MUSIC) AppSettings.setDownloadLikedSongs(false)
        return deleteCollection(id) { videoId -> delete(context, videoId) }
    }

    /** [deleteCollection]'s decision, with the file removal supplied by the caller. */
    internal suspend fun deleteCollection(
        id: String,
        delete: suspend (String) -> Boolean,
    ): Boolean {
        open()
        if (id !in _collections.value) return false
        val saved = _saved.value
        val tracks = tracksOnlyIn(id, _collections.value, saved)
        var failedAny = false
        // A track with no saved file is already gone (a failed or individually
        // deleted download), not a deletion that failed.
        tracks.forEach { videoId -> if (!delete(videoId) && videoId in saved) failedAny = true }
        if (failedAny) {
            Log.w(TAG, "kept the record for $id: some of its downloads could not be deleted")
        } else {
            forgetCollection(id)
        }
        return !failedAny
    }

    /**
     * How one downloaded playlist is addressed as a page of its own.
     *
     * Under `local:` deliberately: that prefix is how the rest of the app asks
     * "is this already on the device?", and it is what keeps the download button
     * off such a page's header and out of its menu. What it must not be taken
     * for is one of the two device *folders* — `local:downloads` and `local:all`
     * open the tabbed Songs / Artists / Albums view, and this opens a plain
     * track listing — so it gets a segment of its own rather than an id in the
     * same namespace.
     *
     * Built for playlists, which is why the word is in the prefix: a playlist's
     * tracks are off forty different releases and no tag on any of them names
     * it, so it is the one that needs a page. A downloaded album opens through
     * it as well, from its card on the Library's On Device shelf — the record
     * is the same either way — though the Albums tab still groups one up on
     * its own.
     */
    const val PLAYLIST_PREFIX = "local:playlist:"

    /**
     * The tracks of release [id] whose file no other release lists.
     *
     * Compared by file as well as by id, because one file answers to two ids
     * when a music video was swapped for its catalogue track — see [remember].
     */
    internal fun tracksOnlyIn(
        id: String,
        collections: Map<String, SavedCollection>,
        saved: Map<String, String>,
    ): List<String> {
        val record = collections[id] ?: return emptyList()
        val others = collections.values.filter { it.id != id }.flatMapTo(HashSet()) { it.videoIds }
        val otherFiles = others.mapNotNullTo(HashSet()) { saved[it] }
        return record.videoIds.filter { it !in others && saved[it] !in otherFiles }
    }

    fun pageIdFor(id: String): String = PLAYLIST_PREFIX + id

    /** The release [pageIdFor] built [browseId] from, or null if it didn't. */
    fun recordIdOf(browseId: String): String? =
        browseId.removePrefix(PLAYLIST_PREFIX).takeIf { it != browseId && it.isNotEmpty() && !it.startsWith("sp_local_") }

    /**
     * The playlists and albums downloaded whole, in name order, without their
     * tracks.
     *
     * What the Library page's On Device shelf draws a card from. Unlike
     * [collectionsAmong] there is no track list here to prune against — that
     * page never reads the folder — so this prunes against [onDisk] instead,
     * which drops a playlist once the last file recorded for it has been deleted
     * *through this app* and keeps the rest. That is the same claim [saved] makes
     * everywhere else, and opening the card is what settles it either way.
     *
     * It is also what keeps a playlist off the shelf between the tap that queues
     * it and the first track landing: [rememberCollection] writes the record at
     * the tap, and a playlist with nothing downloaded yet is not on the device.
     *
     * [onDisk] is a parameter for the same reason [collectionsAmong] takes its
     * songs: the rule is worth stating on a known folder rather than only on
     * whatever this process happens to have recorded.
     */
    fun savedReleases(onDisk: Map<String, String>? = null): List<SavedCollection> {
        open()
        val current = onDisk ?: _saved.value
        if (_collections.value.isEmpty()) return emptyList()
        return _collections.value.values
            .filter { record -> record.videoIds.any { it in current } }
            .sortedBy { it.title.lowercase(Locale.ROOT) }
    }

    /**
     * The releases at least one of [songs] belongs to, each with its own tracks
     * picked out of that list.
     *
     * Given the page's own songs rather than reading the disk itself, because
     * the page has already done that work — every row in it is a file that was
     * there when it was taken — and a release is only worth drawing for the
     * tracks that survived. A release whose files have all been deleted from a
     * file manager therefore disappears from the page without anything having to
     * notice it went.
     *
     * The lookup goes through [saved] as well as by id because one file answers
     * to two of them: a music video is swapped for its catalogue track on the
     * way down (see [remember]) and the page keeps whichever of the pair it
     * listed first, which is not necessarily the id the release named.
     */
    fun collectionsAmong(songs: List<Song>): List<DownloadedCollection> {
        if (songs.isEmpty()) return emptyList()
        open()
        if (_collections.value.isEmpty()) return emptyList()
        val byId = songs.associateBy { it.videoId }
        val byUri = songs.mapNotNull { song -> song.localUri?.let { it to song } }.toMap()
        val uris = _saved.value
        return _collections.value.values
            .mapNotNull { record ->
                val tracks = record.videoIds
                    .mapNotNull { id -> byId[id] ?: uris[id]?.let(byUri::get) }
                    .distinctBy { it.localUri ?: it.videoId }
                if (tracks.isEmpty()) {
                    null
                } else {
                    DownloadedCollection(
                        id = record.id,
                        title = record.title,
                        subtitle = record.subtitle,
                        thumbnailUrl = record.thumbnailUrl ?: tracks.firstNotNullOfOrNull { it.thumbnailUrl },
                        playlist = record.playlist,
                        songs = tracks,
                    )
                }
            }
            .sortedBy { it.title.lowercase(Locale.ROOT) }
    }

    private fun recordCollections(update: (Map<String, SavedCollection>) -> Map<String, SavedCollection>) {
        open()
        synchronized(collectionLock) {
            val map = update(_collections.value)
            _collections.value = map
            if (::prefs.isInitialized) {
                prefs.edit()
                    .putString(KEY_SAVED_COLLECTIONS, json.encodeToString(collectionSerializer, map))
                    .apply()
            }
        }
    }

    private val collectionLock = Any()

    /**
     * What to write down as a track's picture after a download.
     *
     * A fresh sidecar wins. When there is none, a remote thumbnail is kept as
     * it is; a local path that no longer exists is replaced by YouTube's still
     * so the record does not keep promising a file the next reader cannot
     * open.
     */
    private fun recordedThumbnail(saved: String?, song: Song): String? =
        com.music.bitchord.ko.downloads.KoDownloadRecords.recordedThumbnail(saved, song, ::isLocalArtwork) // [KO] artwork

    /**
     * Record one file under every id it could be asked about.
     *
     * [asked] is the row the user tapped and [fetched] is what was actually
     * downloaded, and for a music video those are two different tracks. Filing
     * it under both is what lets the same song, found later through search,
     * still know it is already on the device. A stale id costs nothing: the
     * verification in [savedUri] prunes whichever one stops resolving.
     */
    private suspend fun remember(
        asked: Song,
        fetched: Song,
        uri: Uri,
        downloadFormat: String? = null,
        artworkUri: String? = null,
        soundSourceVideoId: String = fetched.videoId,
        hq: HqDownloadSource? = null,
        sourceTitle: String? = null,
        sourceArtist: String? = null,
        /**
         * Whether these bytes are proved to be the song. Null keeps the
         * previous record's answer when it named this same file.
         */
        recordingVerified: Boolean? = null,
        /** The real name a staged media-store replacement takes after the old row goes. */
        finalName: String? = null,
        /** The name the staged row was written under before the rename. */
        stagedName: String? = null,
        replacing: Boolean = false, // [KO] in-place replace drops old timing
    ) {
        open()
        val ids = setOf(asked.videoId, fetched.videoId)
        val previous = com.music.bitchord.ko.downloads.KoDownloadPipeline.previousStateFor(ids, uri)
        // MediaStore supplies this for exported downloads, but app-private and
        // legacy file:// downloads never pass through that index. Keep the
        // creation time in our own record so "Date added" remains stable if a
        // file is subsequently retagged or otherwise modified. An adopted file
        // predating this field falls back to its last-modified time.
        val fileModifiedMillis = uri.takeIf { it.scheme == "file" }
            ?.path
            ?.let(::File)
            ?.lastModified()
            ?.takeIf { it > 0 }
        val existingAdded = ids.firstNotNullOfOrNull { _savedMetadata.value[it]?.dateAddedSeconds }
        val dateAddedSeconds = resolvedDownloadDates(existingAdded, fileModifiedMillis).first
            ?: System.currentTimeMillis() / 1_000
        // HLS packages cannot carry MP4 tags. Point the app's own metadata at
        // the cover saved beside their playlist so Downloads remains fully
        // offline even though another player cannot open that package.
        val savedArtwork = uri.takeIf { it.scheme == "file" && it.lastPathSegment == "playlist.m3u8" }
            ?.path?.let(::File)?.parentFile
            ?.listFiles()?.firstOrNull { it.nameWithoutExtension == "cover" }
            ?.let(Uri::fromFile)?.toString()
        // Either row may be the one that knew the release: a music video is
        // swapped for the catalogue track before this, and it is the catalogue
        // row that usually carries the album — but a search hit tapped directly
        // is both, and an album page's rows are neither.
        val album = fetched.albumName?.takeIf { it.isNotBlank() }
            ?: asked.albumName?.takeIf { it.isNotBlank() }
        // A sidecar that failed to save must not leave the record naming a
        // path that is not there. Keep a remote thumbnail when there is one,
        // else YouTube's still for this id; the in-app ladder can still find
        // the file's own picture first.
        val askedThumbnail = recordedThumbnail(savedArtwork ?: artworkUri, asked)
        val fetchedThumbnail = recordedThumbnail(savedArtwork ?: artworkUri, fetched)
        // A record that already named this same file keeps its verification; a
        // replacement written to the same path must earn a fresh one.
        val verified = recordingVerified ?: ids.any { id ->
            val old = _savedMetadata.value[id]
            old != null && old.uri == uri.toString() && old.recordingVerified &&
                !old.wrongRecording
        }
        val metaAsked = com.music.bitchord.ko.downloads.KoDownloadPipeline.metadataFor(
            asked,
            askedThumbnail,
            album,
            uri,
            downloadFormat,
            dateAddedSeconds,
            soundSourceVideoId,
            hq,
            sourceTitle,
            sourceArtist,
            verified,
        ) // [KO] pipeline
        val metaFetched = com.music.bitchord.ko.downloads.KoDownloadPipeline.metadataFor(
            fetched,
            fetchedThumbnail,
            album,
            uri,
            downloadFormat,
            dateAddedSeconds,
            soundSourceVideoId,
            hq,
            sourceTitle,
            sourceArtist,
            verified,
        ) // [KO] pipeline
        record(
            saved = { it + ids.associateWith { id -> uri.toString() } },
            meta = { current ->
                current + mapOf(
                    asked.videoId to metaAsked.preservingUploadTypeFrom(current[asked.videoId]),
                    fetched.videoId to metaFetched.preservingUploadTypeFrom(current[fetched.videoId]),
                )
            },
        )
        com.music.bitchord.ko.downloads.KoDownloadPipeline.afterRemember(
            asked,
            fetched,
            uri,
            soundSourceVideoId,
            previous,
            savedArtwork != null || artworkUri != null,
            finalName,
            stagedName,
            replacing,
        ) // [KO] pipeline
    }

    /**
     * Apply [saved] and [meta] to the two records and write the result down.
     *
     * Takes transforms rather than finished maps because several downloads
     * finish at once now, and "read the map, add my track, store it back" run
     * from two threads loses one of the two tracks — silently, and permanently,
     * since this is the only record that a file was written. Both flows are
     * updated compare-and-set, and the persist is serialised so the copy that
     * reaches disk is never older than one already written.
     */
    internal fun record(
        saved: (Map<String, String>) -> Map<String, String>,
        meta: (Map<String, SavedSongMetadata>) -> Map<String, SavedSongMetadata>,
    ) {
        open()
        _saved.updateAndGet(saved)
        _savedMetadata.updateAndGet(meta)
        if (!::prefs.isInitialized) return
        synchronized(recordLock) {
            // [KO] persist-current: encode the values as they are now, inside the
            // lock. The maps this call produced can already be older than one
            // another worker wrote, and apply() keeps whichever came last.
            prefs.edit()
                .putString(KEY_SAVED, json.encodeToString(serializer, _saved.value))
                .putString(KEY_SAVED_METADATA, json.encodeToString(metadataSerializer, _savedMetadata.value))
                .apply()
        }
    }

    private val recordLock = Any()

    /** Returns all downloaded songs whose files still exist on disk. */
    suspend fun getDownloadedSongs(context: Context): List<Song> = withContext(Dispatchers.IO) {
        open()
        val metaMap = _savedMetadata.value
        val result = mutableListOf<Song>()
        val seenUris = mutableSetOf<String>()
        val migratedAddedByUri = mutableMapOf<String, Long>()
        val migratedFormatByUri = mutableMapOf<String, String>()

        for ((_, meta) in metaMap) {
            // A downloaded music video and the catalogue track it resolved to
            // are deliberately recorded as two ids for one file. Verify and
            // materialise that file once, not once per alias.
            if (!seenUris.add(meta.uri)) continue
            val uri = meta.uri.toUri()
            if (DownloadStore.exists(context, uri)) {
                val fileModifiedMillis = uri.takeIf { it.scheme == "file" }
                    ?.path
                    ?.let(::File)
                    ?.lastModified()
                    ?.takeIf { it > 0 }
                val (dateAddedSeconds, dateModifiedSeconds) = resolvedDownloadDates(
                    persistedAddedSeconds = meta.dateAddedSeconds,
                    fileModifiedMillis = fileModifiedMillis,
                )
                if (meta.dateAddedSeconds == null && dateAddedSeconds != null) {
                    migratedAddedByUri[meta.uri] = dateAddedSeconds
                }
                val downloadFormat = meta.downloadFormat
                    ?: legacyYoutubeDownloadBadge(context, uri)?.also {
                        migratedFormatByUri[meta.uri] = it
                    }
                result.add(
                    StoredSongDisplay.clean(
                        Song(
                            videoId = meta.videoId,
                            title = meta.title,
                            artist = meta.artist,
                            thumbnailUrl = meta.thumbnailUrl,
                            durationText = meta.durationText,
                            albumName = meta.albumName,
                            localUri = meta.uri,
                            downloadFormat = downloadFormat,
                            localDateAddedSeconds = dateAddedSeconds,
                            localDateModifiedSeconds = dateModifiedSeconds,
                            isVideo = meta.wasVideoRow(),
                            typeUnknown = meta.typeUnknown,
                            musicVideoType = meta.musicVideoType, // [KO] muzo
                        ),
                    )
                )
            } else {
                // Clear every id for the shared file. Leaving its second alias
                // behind would make a later menu claim the missing download
                // still exists.
                metaMap.filterValues { it.uri == meta.uri }.keys.forEach(::forget)
            }
        }
        if (migratedAddedByUri.isNotEmpty() || migratedFormatByUri.isNotEmpty()) {
            record(
                saved = { it },
                meta = { current ->
                    current.mapValues { (_, saved) ->
                        saved.copy(
                            dateAddedSeconds = saved.dateAddedSeconds
                                ?: migratedAddedByUri[saved.uri],
                            downloadFormat = saved.downloadFormat
                                ?: migratedFormatByUri[saved.uri],
                        )
                    }
                },
            )
        }
        result
    }

    /**
     * Returns the available files for one downloaded collection, in its saved
     * running order.
     *
     * Opening one downloaded playlist used to call [getDownloadedSongs] and
     * then build every saved collection merely to discard all but this one.
     * That makes the cost of opening a ten-track playlist proportional to the
     * listener's entire Downloads folder, including a ContentResolver open for
     * every recorded id.  The collection record already says exactly which
     * files can belong here, so only those files need to be verified.
     */
    suspend fun getCollectionSongs(context: Context, collectionId: String): List<Song> =
        withContext(Dispatchers.IO) {
            open()
            val record = _collections.value[collectionId] ?: return@withContext emptyList()
            val metadata = _savedMetadata.value
            val saved = _saved.value
            val metadataByUri = metadata.values.associateBy { it.uri }
            val seenUris = HashSet<String>()

            record.videoIds.mapNotNull { videoId ->
                val uriString = saved[videoId] ?: metadata[videoId]?.uri ?: return@mapNotNull null
                if (!seenUris.add(uriString)) return@mapNotNull null
                val uri = uriString.toUri()
                if (!DownloadStore.exists(context, uri)) {
                    // Both a video id and its catalogue replacement can name
                    // this file. Prune every alias now that the one disk check
                    // has established that the shared file is gone.
                    saved.filterValues { it == uriString }.keys.forEach(::forget)
                    return@mapNotNull null
                }

                val meta = metadata[videoId] ?: metadataByUri[uriString] ?: return@mapNotNull null
                val fileModifiedMillis = uri.takeIf { it.scheme == "file" }
                    ?.path
                    ?.let(::File)
                    ?.lastModified()
                    ?.takeIf { it > 0 }
                val (dateAddedSeconds, dateModifiedSeconds) = resolvedDownloadDates(
                    persistedAddedSeconds = meta.dateAddedSeconds,
                    fileModifiedMillis = fileModifiedMillis,
                )
                StoredSongDisplay.clean(
                    Song(
                        videoId = videoId,
                        title = meta.title,
                        artist = meta.artist,
                        thumbnailUrl = meta.thumbnailUrl,
                        durationText = meta.durationText,
                        albumName = meta.albumName,
                        localUri = uriString,
                        downloadFormat = meta.downloadFormat ?: legacyYoutubeDownloadBadge(context, uri),
                        localDateAddedSeconds = dateAddedSeconds,
                        localDateModifiedSeconds = dateModifiedSeconds,
                        isVideo = meta.wasVideoRow(),
                        typeUnknown = meta.typeUnknown,
                        musicVideoType = meta.musicVideoType, // [KO] muzo
                    ),
                )
            }
        }

    /**
     * The offline package directories the records point at.
     *
     * A saved uri for an HLS or DASH download is `…/offline-hls/<name>/playlist.m3u8`,
     * and its `<name>` is what must survive reclamation. Extracted from the
     * record rather than from the manifests, because the record is the only
     * thing that says a package is still wanted.
     */
    internal fun referencedPackageNames(saved: Map<String, String> = _saved.value): Set<String> {
        val names = HashSet<String>()
        for (uri in saved.values) {
            if (!uri.endsWith("/playlist.m3u8")) continue
            val name = uri.substringBeforeLast('/').substringAfterLast('/')
            if (name.isNotEmpty()) names += name
        }
        return names
    }

    /**
     * Delete packages nothing points at; see [DownloadStore.orphanedPackages].
     *
     * Touches the filesystem, so it is called from a background thread at
     * startup rather than from [init], which runs on the main thread.
     */
    internal suspend fun reclaimOrphanedPackages(context: Context) = withContext(Dispatchers.IO) {
        // [KO] up1101: the fork's record is read lazily, and an empty or
        // undecodable one would make every package look orphaned. Not called
        // in the fork (KoDownloadRecords' startup sweep covers offline-hls);
        // guarded for whoever calls it. Packages named only by the metadata
        // record (an alias row) count as referenced too.
        if (!com.music.bitchord.ko.downloads.KoDownloadRecords.readableForSweep()) return@withContext Unit
        runCatching {
            DownloadStore.reclaimOrphanedPackages(
                context,
                referencedPackageNames() + referencedPackageNames(_savedMetadata.value.mapValues { it.value.uri }),
            )
        }
            .onFailure { Log.w(TAG, "could not reclaim orphaned download packages: ${it.message}") }
        Unit
    }

    /** Artwork sidecars the track and collection records still name. */
    internal fun referencedArtworkNames(
        metadata: Map<String, SavedSongMetadata> = _savedMetadata.value,
        collections: Map<String, SavedCollection> = _collections.value,
    ): Set<String> = (metadata.values.mapNotNull { it.thumbnailUrl } +
        collections.values.mapNotNull { it.thumbnailUrl })
        .asSequence()
        .filter { it.startsWith("file:") }
        .map { it.substringAfterLast('/') }
        .filter { it.isNotBlank() }
        .toSet()

    internal suspend fun reclaimOrphanedArtwork(context: Context) = withContext(Dispatchers.IO) {
        reclaimOrphanedArtworkNow(context)
    }

    /**
     * [reclaimOrphanedArtwork] on the caller's thread, for the startup thread
     * that has just opened the record. [KO] up1101: skipped unless every record
     * was decoded; an empty or corrupt one would make every cover orphaned.
     */
    internal fun reclaimOrphanedArtworkNow(context: Context) {
        if (!com.music.bitchord.ko.downloads.KoDownloadRecords.readableForSweep()) return
        runCatching { MediaTagger.reclaimOrphanedArtwork(context, referencedArtworkNames()) }
            .onFailure { Log.w(TAG, "could not reclaim orphaned artwork: ${it.message}") }
    }

    private fun String.toUri(): Uri = Uri.parse(this)

    // ---- Driven by DownloadService -----------------------------------------

    /**
     * The next track to fetch, or null when the queue is empty.
     *
     * Claims it as running under the same lock that removed it, so there is no
     * instant where a track is in neither the queue nor the running slot and a
     * [cancel] for it would quietly do nothing.
     */
    internal fun takeNext(): Song? = synchronized(lock) {
        val entry = pending.entries.firstOrNull() ?: return null
        pending.remove(entry.key)
        running[entry.key] = null
        com.music.bitchord.ko.downloads.KoDownloadQueue.claim(entry.key) // [KO] queue-state
        entry.value
    }

    /** Attach the job fetching [videoId], unless it has been cancelled meanwhile. */
    internal fun onRunning(videoId: String, job: Job) {
        val cancelled = synchronized(lock) {
            if (videoId !in running) return@synchronized true
            running[videoId] = job
            false
        }
        if (cancelled) job.cancel()
    }

    /** [videoId] is finished, one way or another, and no longer holds a worker. */
    internal fun onIdle(videoId: String) {
        synchronized(lock) { running.remove(videoId) }
        wakeWorkers()
    }

    /** The current queue revision; read it before [takeNext] when waiting. */
    internal fun workRevision(): Long = com.music.bitchord.ko.downloads.KoDownloadQueue.workRevision() // [KO] queue-state

    /** Tell every idle worker that the queue or its running set changed. */
    internal fun wakeWorkers() =
        com.music.bitchord.ko.downloads.KoDownloadQueue.wakeWorkers() // [KO] queue-state

    /** Suspends until the queue changes, or [timeoutMs] passes. */
    internal suspend fun awaitWorkChange(seen: Long) =
        com.music.bitchord.ko.downloads.KoDownloadQueue.awaitWorkChange(seen) // [KO] queue-state

    internal suspend fun awaitWorkChange(seen: Long, timeoutMs: Long): Boolean =
        com.music.bitchord.ko.downloads.KoDownloadQueue.awaitWorkChange(seen, timeoutMs) // [KO] queue-state

    /** Whether anything is still queued or in flight — see [DownloadService]'s workers. */
    internal fun busy(): Boolean = synchronized(lock) { pending.isNotEmpty() || running.isNotEmpty() }

    /**
     * The service is gone, so nothing is running any more.
     *
     * Distinct from [onIdle], which is one worker reporting one finished track.
     * This is the whole drain going away at once — every claim in [running] is
     * void, and leaving one behind would have [enqueue] refuse that track
     * forever as already in flight.
     *
     * A track with a durable job is put back in the queue rather than declared
     * failed: a service can be destroyed by the system while the process stays
     * alive, and until the platform takes the process too the next start must
     * be able to drain that work. Its row stays queued and recovery is
     * scheduled; discarding the journal here would make a normal shutdown
     * indistinguishable from a completed download. Work without a durable job
     * (see [downloadNow]) has nowhere to be restored from and is reported as
     * interrupted as before.
     */
    internal fun onStopped(context: Context) {
        // [KO] up1101: only a claimed track with a journal entry is put back in
        // the queue. What was still waiting stays waiting, as the fork always
        // kept it (restartIfBusy or the next foreground event drains it), and a
        // claim with no journal entry (an hq-library upgrade, a repair, a
        // playlist sync) is dropped exactly as [onStopped] always did and
        // reported by its own run(). Upstream's "Download stopped — tap to
        // retry" failure for those is not taken: their passes ask again by
        // themselves, and a red row for work nobody tapped is what
        // HqAutoDownloadPolicy keeps out of the manager.
        val recovered = synchronized(lock) {
            val claimed = running.keys.toList()
            running.clear()
            // Restore the queue in the journal's order. pendingJobs is a
            // LinkedHashMap and survives both this call and process death, so
            // the restarted drain picks up where this one stopped rather than
            // in whatever order the old workers happened to be holding.
            val ids = LinkedHashSet(pending.keys)
            ids += claimed
            val durable = recoverableDownloads(ids, pendingJobs)
            val durableIds = durable.mapTo(HashSet()) { it.videoId }
            val waiting = LinkedHashMap(pending)
            pending.clear()
            durable.forEach { job -> pending[job.videoId] = waiting[job.videoId] ?: job.toSong() }
            waiting.forEach { (id, song) -> if (id !in durableIds) pending[id] = song }
            durable.filter { it.videoId in claimed }.onEach { job ->
                com.music.bitchord.ko.downloads.KoDownloadQueue.rememberPlain(job.videoId) // [KO] plain terms
            }
        }
        wakeWorkers()
        if (recovered.isNotEmpty()) {
            recovered.forEach { job ->
                _active.update { it + (job.videoId to DownloadState.Queued) }
                DownloadSession.queued(
                    job.toSong(),
                    job.from,
                    com.music.bitchord.ko.downloads.KoDownloadQueue.plainRetryPlan(), // [KO] plain terms
                )
            }
            scheduleRecovery(context.applicationContext)
            Log.d(TAG, "kept ${recovered.size} interrupted download(s) for recovery")
        }
    }

    /**
     * Every claim in [running] is void (the fork's shutdown, kept for callers
     * and tests that have no [Context]); waiting work stays queued.
     */
    internal fun onStopped() {
        synchronized(lock) { running.clear() }
        wakeWorkers()
    }

    /**
     * Fetch one track, start to finish.
     *
     * Two halves, and the split is what lets a queue go at any speed: [prepare]
     * decides where the bytes come from and [transfer] moves them. Everything
     * that can go wrong past the point of reserving a destination has to
     * unreserve it — a cancelled or failed download must not leave a partial
     * file behind pretending to be a whole one, which is what
     * [DownloadStore.Pending] exists to make hard to get wrong.
     *
     * Pinned to [Dispatchers.IO] here rather than trusted to arrive on it.
     * Resolving a stream blocks on HTTP and runs YouTube's player JavaScript
     * through Rhino, and [DownloadService] drives this from a main-thread scope
     * so its notification work stays where it belongs — inheriting that would
     * put every network call in the resolve on the main thread, where they
     * don't fail loudly so much as fail *uniformly*: `NetworkOnMainThreadException`
     * is caught by the same per-client `runCatching` that exists to tolerate a
     * client being turned away, so every client appears to be refused and the
     * whole thing reads as a network outage.
     *
     * Several of these run at once — see [DownloadService]. Nothing in here is
     * shared between them but the two state flows, and both are written through
     * atomic updates for exactly that reason.
     */
    internal suspend fun run(context: Context, song: Song) = withContext(Dispatchers.IO) {
        val id = song.videoId
        if (refusedAfterRestore(id)) {
            fail(id, WIFI_ONLY_REFUSAL)
            return@withContext
        }
        val automatic = com.music.bitchord.ko.downloads.KoDownloadQueue.takeAutomatic(id) // [KO] queue-state
        val mvRepair = com.music.bitchord.ko.downloads.KoDownloadQueue.takeMvRepair(id) // [KO] queue-state
        // Set before the lookup, not after it. Resolving where a lossless track
        // comes from is the long part of a download, and leaving the row on
        // "Queued" for all of it reads as a queue that has stopped rather than
        // one that is working.
        _active.update { it + (id to DownloadState.Running(0f)) }
        DownloadSession.running(id, 0f)

        var completed = false
        var cancelled = false
        var failure: DownloadFailure? = null
        var host: String? = null
        try {
            val plan = prepare(context, song, mvSoundRepair = mvRepair)
            // The manager is showing the row that was tapped, which for a music
            // video is the wrong title and the wrong cover for the file actually
            // being written. Corrected here rather than left to disagree with
            // the notification and with the Downloads page afterwards.
            DownloadSession.retitle(id, plan.track)
            if (automatic) {
                host = com.music.bitchord.ko.downloads.KoDownloadPipeline.beginAutomaticDownload(id, plan.route) // [KO] pipeline
            }
            val fetched = com.music.bitchord.ko.downloads.KoDownloadPipeline.transferAutomatic(automatic, host) {
                transfer(context, song, plan)
            } // [KO] pipeline
            // An adopted file made no request; calling that a success would
            // clear the host's 429 streak and send the next attempt straight
            // back into the edge that was still refusing.
            if (fetched) host?.let(HqHostTracker::noteSuccess)
            completed = true
        } catch (e: CancellationException) {
            cancelled = true
            if (!keptForRecovery(id)) clear(id)
            throw e
        } catch (e: Exception) {
            com.music.bitchord.ko.downloads.KoDownloadPipeline.logDownloadFailure(id, e) // [KO] pipeline
            if (automatic) {
                failure = e.automaticFailure()
                // No DownloadSession row: the pass reports its own wait, and a
                // server's 429 is not a failure the listener needs a badge for.
                DownloadSession.forget(id)
                clear(id)
            } else {
                // A connection failure is not a verdict about the verified
                // pair. Keep it so Retry resumes the upgrade instead of
                // falling back to an ordinary download that adopts the old
                // lower-rung file and reports Done. A permanent failure (the
                // source or track is gone) still drops it below.
                fail(id, e.friendly(), keepVerifiedPair = e.automaticFailure().transient)
            }
        } finally {
            com.music.bitchord.ko.downloads.KoDownloadPipeline.settleDownload(
                context,
                id,
                completed,
                cancelled,
                mvRepair,
                failure,
                host,
            ) // [KO] pipeline
        }
    }

    /** [KO] pipeline — the auto-download failure types live in KoDownloadPipeline. */
    private typealias AutoDownloadDeferred = com.music.bitchord.ko.downloads.KoDownloadPipeline.AutoDownloadDeferred

    private fun Exception.automaticFailure(): DownloadFailure =
        com.music.bitchord.ko.downloads.KoDownloadPipeline.automaticFailure(this) // [KO] pipeline

    /**
     * Everything that has to be known before a byte can be asked for, and
     * nothing that touches the destination.
     *
     * Split out of [run] so it *can* be done ahead of time. Nothing does yet —
     * [DownloadService] still calls it inline, and the overlap that used to be
     * the point of the split is bought by running four workers instead. Kept
     * apart anyway, because the split is what makes the expensive half
     * separately measurable and separately cancellable.
     *
     * On a lossless queue this is the expensive half by a wide margin: a module
     * search fans out across a whole index and then a stream endpoint is
     * opened, tens of seconds against the few the transfer itself takes on a
     * fast connection. Run between transfers, as it used to be, that time was
     * simply the connection standing idle once per track, which is what a long
     * queue spent most of its life doing.
     *
     * Nothing here writes to [_active] or to [DownloadSession]. It may be
     * running for a track that is still queued — or for one that gets cancelled
     * before its turn — and a preparation is not a download.
     */
    internal suspend fun prepare(
        context: Context,
        song: Song,
        mvSoundRepair: Boolean = false,
    ): Prepared = withContext(Dispatchers.IO) {
        val track = com.music.bitchord.ko.downloads.KoDownloadPipeline.resolveTrack(song, mvSoundRepair) // [KO] pipeline
        // Read once, here, for the whole of this track. Both routes below
        // and the re-resolve inside [Downloader.fetch] have to agree on
        // which rung they are fetching, and re-reading the setting per call
        // would let a change made mid-download splice two renditions into
        // one file. A replacement asked for at a specific rung keeps that
        // rung instead of the standing setting.
        val quality = com.music.bitchord.ko.downloads.KoDownloadQueue.qualityFor(song.videoId) // [KO] queue-state
            ?: AppSettings.downloadQuality.value
        // The automatic pass pins the exact verified pair. It must not adopt a
        // file already under the same name either: a FLAC replacement has the
        // same filename as the FLAC it is replacing, and adopting that would
        // answer a hi-res verdict with yesterday's lossless bytes.
        val hq = com.music.bitchord.ko.downloads.KoDownloadQueue.hqFor(song.videoId) // [KO] queue-state
        val avoidSource = com.music.bitchord.ko.downloads.KoDownloadQueue.avoidSourceFor(song.videoId) // [KO] queue-state
        val forceReplace = com.music.bitchord.ko.downloads.KoDownloadQueue.forceReplaceFor(song.videoId) // [KO] queue-state
        val youtubeOnly = com.music.bitchord.ko.downloads.KoDownloadQueue.youtubeOnlyFor(song.videoId) // [KO] queue-state
        val minimumTier = com.music.bitchord.ko.downloads.KoDownloadQueue.minimumTierFor(song.videoId) // [KO] queue-state

        // Asked before the lookup rather than after it, unlike the check on the
        // route's own filename below. A file already sitting in Music under a
        // lossless extension is the answer to the whole question, and spending
        // a twenty-second module search to arrive at a name we could have
        // guessed is the difference between re-running a 300-track queue in
        // seconds and re-running it in hours. Only the extensions that can only
        // be lossless are worth guessing at: an `.m4a` may be this app's ALAC
        // or its AAC, and adopting the wrong one would quietly answer a request
        // for lossless with a transcode.
        // Asked on every rung, not just Lossless: High keeps an addon's FLAC
        // when nothing lossy beats YouTube (see [SourceResolver.forDownload]),
        // and a FLAC already on disk is the song whatever the setting.
        if (hq == null && !forceReplace) {
            LOSSLESS_EXTENSIONS.firstNotNullOfOrNull { extension ->
                existingDownload(context, track, extension)
            }?.takeIf { Downloads.savedFileIsRecording(track.videoId, it.toString()) }?.let { uri ->
                return@withContext Prepared(
                    song.videoId,
                    track,
                    route = null,
                    alreadyAt = uri,
                    forceReplace = forceReplace,
                )
            }
        }

        // Asked for from the Cached songs folder: the copy already on disk is
        // the answer, if it is whole. See [fromCache]. A pinned high-quality
        // replacement is not asking for whatever the cache happens to hold.
        if (hq == null && minimumTier == null &&
            (fromCache.remove(song.videoId) || fromCache.remove(track.videoId))
        ) {
            AudioCache.completeCopyOf(track.videoId)?.let(::cachedRoute)?.let { route ->
                Log.d(TAG, "downloading ${track.videoId} from the song cache as .${route.extension}")
                return@withContext Prepared(
                    song.videoId,
                    track,
                    route = route,
                    alreadyAt = null,
                    forceReplace = forceReplace,
                )
            }
        }
        DownloadTestRoute.routeFor(context, track)?.let { route ->
            return@withContext Prepared(song.videoId, track, route = route, alreadyAt = null)
        }
        val route = try {
            if (hq != null) {
                routeForVerified(context, track, quality, hq)
            } else {
                routeFor(context, track, quality, avoidSource, youtubeOnly)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // No connection, or nothing would resolve. A complete copy in the
            // song cache is still the song, and better saved than refused.
            // A pinned replacement has no such fallback: the cache is not the
            // verified higher rung, so the old file stays instead.
            if (hq != null || minimumTier != null) throw e
            AudioCache.completeCopyOf(track.videoId)?.let(::cachedRoute)
                ?.also { Log.w(TAG, "${track.videoId} could not be fetched (${e.message}); saving the cached copy") }
                ?: throw e
        }
        // A repair that could not prove its replacement first must still not
        // leave a lower rendition in place of the file it is replacing. An
        // unknown rung (the song cache) cannot make that promise either.
        minimumTier?.let { com.music.bitchord.ko.downloads.KoDownloadPipeline.requireMinimumTier(route, it) } // [KO] pipeline
        Log.d(TAG, "downloading ${track.videoId} as .${route.extension} (${route.describe}, ${quality.label})")
        Prepared(
            song.videoId,
            track,
            route = route,
            alreadyAt = null,
            hq = hq,
            forceReplace = forceReplace,
        )
    }

    /**
     * What [prepare] worked out, ready for a transfer to be run against it.
     *
     * [videoId] rides along so a look-ahead can be checked against the track
     * actually taken off the queue: the two diverge whenever something is
     * cancelled while its route is being resolved, and a plan applied to the
     * wrong track would write one song's bytes under another's name.
     */
    internal class Prepared(
        val videoId: String,
        /** The catalogue track behind the row, which may not be the row. */
        val track: Song,
        /** Null when [alreadyAt] answered the question instead. */
        val route: Route?,
        /** A file already in Music that is this download, if there is one. */
        val alreadyAt: Uri?,
        /** The verified pair this download must carry, when the automatic pass asked. */
        val hq: HqDownloadSource? = null,
        /** A deliberate replacement: do not adopt a file already under this name. */
        val forceReplace: Boolean = false,
    )

    /**
     * Fetch the bytes [plan] points at and publish them.
     *
     * Owns the destination from end to end: every exit out of here either
     * commits or aborts, so a caller is free to call it a second time with a
     * freshly resolved plan without the first attempt leaving anything behind.
     */
    /**
     * How many bytes apart the mid-transfer storage check runs.
     *
     * Frequent enough that a doomed album fails after megabytes rather than
     * gigabytes, rare enough that a `StatFs` per write chunk is not the cost of
     * the download.
     */
    private const val SPACE_RECHECK_BYTES = 8L * 1024 * 1024

    private suspend fun transfer(context: Context, song: Song, plan: Prepared): Boolean {
        val id = song.videoId
        val track = plan.track

        // Already there from a previous run the record lost track of — adopt it
        // rather than writing a second copy beside it.
        plan.alreadyAt?.let { uri ->
            remember(song, track, uri, hq = plan.hq, recordingVerified = null)
            TranslationAhead.downloaded(context, track, uri.toString())
            DownloadSession.done(id)
            clear(id)
            return false
        }
        val route = plan.route ?: error("다운로드할 항목이 없습니다")
        com.music.bitchord.ko.downloads.KoFlacMeasure.keptBeforeTransfer(context, setOf(song.videoId, track.videoId), plan.hq)?.let { error(it) } // [KO] LIBRARY-5

        var pending: DownloadStore.Pending? = null
        var reservedName: String? = null
        var lyrics: Deferred<LyricsTag.Embeddable?>? = null
        var artwork: Deferred<MediaTagger.Artwork?>? = null
        return try {
            coroutineScope {
                val baseName = DownloadStore.fileNameFor(track, route.extension)
                // A media-store replacement cannot reserve the final name while
                // the old row still owns it: the store would rename the new row
                // to `… (1).ext`, and the next pass would look for a file that
                // is no longer under that name. Write it under a temporary name
                // and give it the real one after the old row is removed.
                val stageReplacement = (plan.hq != null || plan.forceReplace) &&
                    AppSettings.exportDownloads.value &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                val finalName = baseName.takeIf { stageReplacement }
                val alreadyThere = existingDownload(context, track, route.extension)
                val existingIsRecording = alreadyThere != null &&
                    savedFileIsRecording(track.videoId, alreadyThere.toString())
                if (plan.hq == null &&
                    !plan.forceReplace &&
                    alreadyThere != null &&
                    existingIsRecording
                ) {
                    Log.d(TAG, "$baseName is already in Music; adopting it")
                    remember(song, track, alreadyThere, recordingVerified = null)
                    TranslationAhead.downloaded(context, track, alreadyThere.toString())
                    DownloadSession.done(id)
                    clear(id)
                    return@coroutineScope false
                }
                // [KO] adopt-before-lookups: started only once the file is known not
                // to be adopted. coroutineScope waits for its children, and
                // [MediaTagger.artworkFor] blocks (cancel cannot stop it), so an
                // adopted track used to pay a full lyrics search + cover fetch.
                //
                // Started before the transfer rather than after it, so four lyric
                // services are being raced while the bytes are already moving. Done
                // after the commit instead, every download would pay the slowest of
                // them in dead time — and it is a *suspending* wait, so it would sit
                // in the one stretch of this function that has no way back: past the
                // commit, [pending] is null and a cancellation there would abandon a
                // finished file that nothing has recorded yet. Awaited below while
                // there is still a pending destination to abort.
                //
                // [LyricsTag.forTrack] is contracted not to throw for anything but
                // cancellation, and that contract is load-bearing here: this is a
                // plain child of the scope, so a failure inside it would cancel the
                // download it was only meant to decorate.
                // HLS has no tag container, but its private offline package has
                // sidecars for exactly the same lyrics and full-resolution cover.
                if (route.taggable && (route.offlineHls != null || MediaTagger.carriesTags(route.extension))) {
                    lyrics = async { LyricsTag.forTrack(track) }
                    artwork = async { MediaTagger.artworkFor(context, track) }
                }
                val name = com.music.bitchord.ko.downloads.KoDownloadPipeline.reserveFileName(
                    track = track,
                    extension = route.extension,
                    baseName = baseName,
                    alreadyThere = alreadyThere,
                    existingIsRecording = existingIsRecording,
                    replacing = plan.hq != null || plan.forceReplace,
                    existingIsOwn = com.music.bitchord.ko.downloads.KoDownloadPipeline.existingIsOwnFile(
                        setOf(song.videoId, track.videoId),
                        alreadyThere,
                    ), // [KO] SW7-1
                    stageReplacement = stageReplacement,
                ) // [KO] pipeline
                reservedName = name
                val manifest = route.offlineHls
                if (manifest != null) {
                    val segmentGate = com.music.bitchord.ko.downloads.KoPercentGate() // [KO] OPT2 F4
                    val onSegment: (Long, Long) -> Unit = onSegment@{ written, total ->
                        val fraction = segmentGate.next(written, total) ?: return@onSegment // [KO] OPT2 F4
                        _active.update { it + (id to DownloadState.Running(fraction)) }
                        DownloadSession.running(id, fraction)
                    }
                    val savedUri = if (manifest.dash) {
                        OfflineDash.save(
                            context = context,
                            id = id,
                            url = manifest.url,
                            headers = manifest.headers,
                            onProgress = onSegment,
                            lyrics = lyrics?.await(),
                            artwork = artwork?.await(),
                        )
                    } else {
                        OfflineHls.save(
                            context = context,
                            id = id,
                            url = manifest.url,
                            headers = manifest.headers,
                            onProgress = onSegment,
                            lyrics = lyrics?.await(),
                            artwork = artwork?.await(),
                        )
                    }
                    remember(
                        song,
                        track,
                        savedUri,
                        route.downloadFormat,
                        hq = plan.hq,
                        sourceTitle = route.sourceTitle,
                        sourceArtist = route.sourceArtist,
                        recordingVerified = plan.hq != null || route.recordingVerified,
                        replacing = plan.hq != null || plan.forceReplace, // [KO] in-place replace
                    )
                    TranslationAhead.downloaded(context, track, savedUri.toString())
                    DownloadSession.done(id)
                    clear(id)
                    Log.d(TAG, "saved offline ${if (manifest.dash) "DASH" else "HLS"} package for $name")
                    return@coroutineScope true
                }

                // [KO] The name was already reserved by KoDownloadPipeline.reserveFileName
                // (under Downloads.lock, with KoDownloadQueue.reserveName), and an
                // in-place replacement must write the very name it chose.
                // Upstream's DownloadStore.reserveAndBegin would add " (2)" to an
                // existing file's name and break that, so the fork's begin stays.
                val destination = DownloadStore.begin(context, name, route.mimeType)
                pending = destination
                destination.openStream().use { sink ->
                    val progressGate = com.music.bitchord.ko.downloads.KoPercentGate() // [KO] OPT2 F4
                    var checkedAt = 0L
                    route.write(sink) progress@{ written, total ->
                        // The length is known here, so the remainder is exact
                        // rather than estimated: this is the one place a doomed
                        // transfer can be stopped with a real number to report.
                        // [KO] Checked before the percent gate below, which drops
                        // callbacks that would not move the bar.
                        if (written - checkedAt >= SPACE_RECHECK_BYTES) {
                            checkedAt = written
                            DownloadStore.requireTransferSpace(
                                context,
                                (total - written).takeIf { it > 0 },
                            )
                        }
                        val fraction = progressGate.next(written, total) ?: return@progress // [KO] OPT2 F4
                        _active.update { it + (id to DownloadState.Running(fraction)) }
                        DownloadSession.running(id, fraction)
                    }
                }
                val words = lyrics?.await()
                val cover = artwork?.await()
                // Publish only after metadata is part of the file. This keeps
                // concurrent album workers from exposing untagged tracks.
                MediaTagger.embed(context, destination.tagUri, track, route.extension, words, cover)
                com.music.bitchord.ko.downloads.KoFlacMeasure.refusedLowerFile(context, setOf(song.videoId, track.videoId), destination.tagUri, route.downloadFormat, plan.hq)?.let { error(it) } // [KO] HQ-DOWN
                val artworkUri = MediaTagger.persistArtwork(context, track.thumbnailUrl, cover)
                val savedUri = destination.commit()
                pending = null
                remember(
                    song,
                    track,
                    savedUri,
                    route.downloadFormat,
                    artworkUri,
                    hq = plan.hq,
                    sourceTitle = route.sourceTitle,
                    sourceArtist = route.sourceArtist,
                    recordingVerified = plan.hq != null || route.recordingVerified,
                    finalName = finalName,
                    stagedName = name,
                    replacing = plan.hq != null || plan.forceReplace, // [KO] in-place replace
                )
                TranslationAhead.downloaded(context, track, savedUri.toString())
                DownloadSession.done(id)
                clear(id)
                Log.d(TAG, "saved $name")
                true
            }
        } catch (e: Throwable) {
            pending?.abort()
            throw e
        } finally {
            // Every exit needs this, not just the failing ones: the adopt-it
            // path above returns with the lookup still in flight, and
            // [coroutineScope] does not return while a child of it is running —
            // so an unwaited job would hold the whole queue up for the length of
            // a lyrics search per already-downloaded track.
            lyrics?.cancel()
            artwork?.cancel()
            reservedName?.let { claimed ->
                com.music.bitchord.ko.downloads.KoDownloadQueue.releaseName(claimed)
            }
        }
    }

    /**
     * One resolved download: what to call the file, what to tell the store it
     * is, and how to fill it.
     *
     * Exists so [run] has one linear body rather than two nearly-identical
     * ones. Everything after the bytes are chosen — the duplicate check, the
     * pending row, the commit, the tagging, the abort on failure — is the same
     * work whichever server the audio came from, and the two routes differ only
     * in these four answers.
     */
    internal class Route(
        val extension: String,
        val mimeType: String,
        /** For the log line, so a download's provenance is on the record. */
        val describe: String,
        /** The server these bytes come from, for the automatic pass's host slot. */
        val host: String? = null,
        /** Short premium-rendition badge shown only in BitChord's Downloads list. */
        val downloadFormat: String? = null,
        /** The rung these bytes are actually served at, when known. */
        val tier: HqTier? = null,
        /** These bytes are the YouTube recording itself or a proved pair. */
        val recordingVerified: Boolean = false,
        /** The source row's own names, when these bytes came from a catalogue. */
        val sourceTitle: String? = null,
        val sourceArtist: String? = null,
        val taggable: Boolean = true,
        val offlineHls: Manifest? = null,
        val write: suspend (OutputStream, (written: Long, total: Long) -> Unit) -> Unit,
        /** [KO] F2: a request-free wait the automatic pass runs before it takes [host]'s slot. */
        val beforeHostSlot: (suspend () -> Unit)? = null,
    )

    /**
     * A stream that arrived as an index rather than as audio, and which of the
     * two index formats it is. Both are saved into the same offline package —
     * see [OfflineDash] — so [dash] only decides who does the parsing.
     */
    internal class Manifest(
        val url: String,
        val headers: Map<String, String>,
        val dash: Boolean = false,
    )

    /**
     * Where this download's bytes are coming from.
     *
     * A configured source gets asked first, and YouTube is what happens when
     * none of them can serve it — see [SourceResolver.forDownload] for what
     * "can" means, which is narrower here than it is for playback.
     *
     * @param quality read once by the caller and passed down, so that a setting
     *   changed while this track is in the queue applies to the next one rather
     *   than to the middle of this one. [Downloader.fetch] resolves again after
     *   a mid-download refusal and has to ask for the same rung it started on.
     */
    private suspend fun routeFor(
        context: Context,
        track: Song,
        quality: DownloadQuality,
        avoidSourceConfigId: String? = null,
        youtubeOnly: Boolean = false,
    ): Route {
        if (!youtubeOnly) {
            val row = SourceRegistry.parseTrackKey(track.videoId)
            row?.takeIf { it.first != avoidSourceConfigId }?.let { (configId, trackId) ->
                fromRow(track, configId, trackId, quality)?.let { kept ->
                    routeFromSource(context, track, kept.stream, kept.storable, kept.probe)?.let { return it }
                }
            }
            fromSources(track, quality, avoidSourceConfigId)?.let { kept ->
                routeFromSource(context, track, kept.stream, kept.storable, kept.probe)?.let { return it }
            }
            if (row != null && row.first != avoidSourceConfigId) {
                val name = SourceRegistry.config(row.first)?.displayName ?: "its source"
                error("Couldn't download this song from $name — check that it's still connected")
            }
        }
        // MediaStore.Audio refuses audio/webm on affected Android versions.
        // Keep Opus for app-private downloads, but pin exported downloads to
        // AAC-in-MP4 for both the initial resolve and any mid-transfer retry.
        val requireM4a = AppSettings.exportDownloads.value
        val stream = StreamResolver.resolveForDownload(track.videoId, quality.maxKbps, requireM4a)
        return Route(
            extension = stream.downloadExtension,
            mimeType = stream.downloadMimeType,
            describe = "${stream.kbps}kbps ${stream.mimeType}",
            host = HqHostTracker.hostOf(stream.url),
            downloadFormat = youtubeDownloadBadge(stream.downloadExtension, stream.kbps),
            tier = HqQuality.tierOf(
                StreamFormat(
                    codec = if (stream.downloadExtension == "m4a") "aac" else "opus",
                    kbps = stream.kbps,
                ),
            ),
            recordingVerified = true,
            write = { sink, onProgress ->
                Downloader.fetch(track.videoId, stream, quality.maxKbps, requireM4a, sink, onProgress)
            },
        )
    }

    /**
     * The route for the exact pair a sound comparison accepted.
     *
     * Deliberately not [routeFor]: that searches the configured sources again
     * and can land on a different row under the same title. The verdict names
     * one source and one track id, and the replacement has to be that stream or
     * nothing. A source that now answers with a lower rung than was proved is
     * refused too, so a failed catalogue cannot quietly downgrade the file it
     * was meant to upgrade.
     */
    private suspend fun routeForVerified(
        context: Context,
        track: Song,
        quality: DownloadQuality,
        hq: HqDownloadSource,
    ): Route = com.music.bitchord.ko.downloads.KoDownloadPipeline.routeForVerified(
        context,
        track,
        quality,
        hq,
    ) // [KO] pipeline

    /**
     * Turn an open source stream into a file route, or null when it cannot be
     * filed where this download is going (an exported manifest, for instance).
     */
    private fun routeFromSource(
        context: Context,
        track: Song,
        stream: SourceStream,
        storable: DownloadStore.Storable,
        probe: Downloader.Probe? = null,
    ): Route? = com.music.bitchord.ko.downloads.KoDownloadPipeline.routeFromSource(
        context,
        track,
        stream,
        storable,
        probe,
    ) // [KO] pipeline

    /**
     * A route that copies [copy] out of the song cache instead of fetching
     * anything, or null when it cannot be filed where downloads go: exported
     * downloads are pinned away from WebM for the same MediaStore reason
     * [routeFor] gives.
     */
    private fun cachedRoute(copy: AudioCache.CompleteCopy): Route? {
        if (copy.extension == "webm" && AppSettings.exportDownloads.value) return null
        return Route(
            extension = copy.extension,
            mimeType = copy.mimeType,
            describe = "song cache, ${copy.length} bytes",
            downloadFormat = if (copy.extension == "flac") "FLAC" else null,
            write = { sink, onProgress -> AudioCache.copyOut(copy, sink, onProgress) },
        )
    }

    /**
     * [track] from the source it is a row of, as itself — see
     * [SourceResolver.forDownloadOfRow] — or null to match it elsewhere.
     */
    private suspend fun fromRow(
        track: Song,
        configId: String,
        trackId: String,
        quality: DownloadQuality,
    ): Kept? {
        val stream = try {
            SourceResolver.forDownloadOfRow(
                configId,
                trackId,
                track.sourceQuality,
                SourceResolver.requestForDownload(quality),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "row lookup failed for ${track.videoId}: ${e.message}")
            null
        } ?: run {
            Log.d(TAG, "${track.videoId}: its own source has nothing to download; matching it elsewhere")
            return null
        }
        val kept = keepable(stream, TrackMatcher.targetOf(track).durationSec) ?: return null
        // A lossless/m4a label was always enough; anything else (an unlabelled or
        // lossy answer filed from its bytes) must still beat YouTube's own AAC,
        // the same floor [SourceResolver.forDownload] applies to a lossy winner.
        val f = kept.stream.format
        if (DownloadStore.storable(stream.format.codec) == null &&
            !HqQuality.isLosslessTier(f) && !f.isDolbyAtmos && !SourceResolver.beatsYouTubeAac(f)
        ) {
            Log.d(TAG, "${f.summary} does not beat YouTube's AAC; taking YouTube for ${track.videoId}")
            return null
        }
        return kept
    }

    /** A source's stream with how it will be filed and what [Downloader.probe] found there. */
    internal class Kept(
        val stream: SourceStream,
        val storable: DownloadStore.Storable,
        val probe: Downloader.Probe,
    )

    /**
     * The v1.9 [SourceResolver.forDownload] gate, keeping the fork's file routing.
     *
     * The label only has to be right when it names a lossless/m4a rendition
     * (a [DownloadStore.storable]); a missing or lossy one is settled by the
     * file's opening bytes in [keptFor], as upstream does.
     */
    private suspend fun keepable(
        stream: SourceStream,
        durationSec: Int?,
    ): Kept? = keptFor(
        stream,
        DownloadStore.storable(stream.format.codec),
        Downloader.probe(stream.url, stream.headers, stream.format.codec),
        durationSec,
    )

    /** A file's average bitrate from its size and running time, when both are known. */
    internal fun estimatedKbps(totalBytes: Long?, durationSec: Int?): Int? {
        if (totalBytes == null || durationSec == null || durationSec <= 0) return null
        return (totalBytes * 8 / 1000 / durationSec).toInt().takeIf { it > 0 }
    }

    /**
     * [keepable]'s judgement, apart from the request so it can be tested on a probe alone.
     *
     * @param storable what the source's label files as, or null when the label
     *   is missing or lossy (`mp3`, `aac`, nothing): then the probed container
     *   names the file and, where the source stated no bitrate, the file's size
     *   over [durationSec] estimates one (marked inferred).
     */
    internal fun keptFor(
        stream: SourceStream,
        storable: DownloadStore.Storable?,
        probe: Downloader.Probe?,
        durationSec: Int? = null,
    ): Kept? = when (probe) {
        null -> {
            Log.d(TAG, "${stream.format.summary}: not a file a download can keep; passing")
            null
        }
        // A manifest's segments are joined back into one ordinary file by
        // KoDownloadPipeline, so it stays here rather than falling through to
        // YouTube. An export can only take one the assembler can file: keeping
        // an unfilable one would make [fromSources] lock onto it only for
        // [routeFromSource] to decline it, without trying the next candidate.
        is Downloader.Probe.Manifest -> {
            if (storable == null) {
                // The assembler needs a codec to name the joined file, and a
                // missing or lossy label gives none.
                Log.d(TAG, "${stream.format.summary}: a manifest with no codec to file it as; passing")
                null
            } else if (AppSettings.exportDownloads.value && storable.extension !in ManifestFile.EXTENSIONS) {
                Log.d(TAG, "${stream.format.summary}: a manifest an export can't file; passing")
                null
            } else {
                Kept(stream, storable, probe)
            }
        }
        is Downloader.Probe.File -> {
            val container = probe.container
            // The bytes decide what the file can be called. A source that
            // labels FLAC while serving AAC/MP4 must not lock onto this
            // candidate only to be filed under the wrong extension; passing
            // here lets the resolver try the next source.
            if (storable != null &&
                !DownloadedRecordingPolicy.containerMatches(storable.extension, container.extension)
            ) {
                Log.d(
                    TAG,
                    "${stream.format.summary}: bytes are .${container.extension}, " +
                        "not .${storable.extension}; passing",
                )
                null
            } else if (storable == null && container == Downloader.Container.WEBM &&
                AppSettings.exportDownloads.value
            ) {
                // MediaStore.Audio refuses audio/webm on affected Android versions.
                Log.d(TAG, "${stream.format.summary}: WebM can't be exported; passing")
                null
            } else {
                // Named from the bytes where the label could not name it, and
                // the codec/bitrate a source left unstated come from the file
                // (size over runtime), marked inferred like an addon's tier guess.
                val described = stream.format.copy(
                    codec = container.codec ?: stream.format.codec ?: container.extension,
                )
                val measured = estimatedKbps(probe.totalBytes, stream.durationSec ?: durationSec)
                    ?.takeIf { described.kbps == null && described.isLossless != true }
                val format = if (measured != null) described.copy(kbps = measured, kbpsInferred = true) else described
                Kept(
                    stream.copy(format = format),
                    storable ?: DownloadStore.Storable(container.extension, container.mimeType),
                    probe,
                )
            }
        }
    }

    /**
     * The stream to keep for [track] from a configured source, with how to file
     * it — or null, which is not a failure, just YouTube's turn.
     *
     * Usually a bit-exact one; not always. [SourceResolver.forDownload] falls
     * back to the best lossy copy any enabled source holds when nothing has the
     * recording losslessly, and only gives up on the sources entirely when what
     * they offer would not beat YouTube's own AAC. Which of those happened is
     * the resolver's business — from here it is a URL and a codec either way.
     *
     * Bounded, because a module search waits on every backend it has (see
     * `ModuleSource.SEARCH_PATIENT_MS`) and does that once per query the matcher
     * offers. For a track no module holds, that is the whole queue stopped for
     * the better part of a minute on the way to a download that was always
     * going to be YouTube's. `PlaybackService.SUBSTITUTE_TIMEOUT_MS` bounds the
     * same search for the same reason.
     *
     * The [DownloadStore.storable] check belongs here rather than inside the
     * resolver: the resolver's job is finding the best audio, and whether this
     * device will keep a file of that codec is a question about Android.
     *
     * @param quality pinned by [run] for the whole of this track. Passed on to
     *   the resolver rather than left to it, so that the twenty seconds this may
     *   spend searching cannot be a window in which the setting changes and the
     *   two halves of one decision disagree.
     */
    private suspend fun fromSources(
        track: Song,
        quality: DownloadQuality,
        avoidSourceConfigId: String? = null,
    ): Kept? {
        // Wrapped so the two ways this can come back empty stay apart in the
        // log. `withTimeoutOrNull` collapses them into one null, and the
        // difference is the whole diagnosis: "no enabled source holds this
        // recording" is a fact about the track, and "the clock ran out" is a
        // fact about [SOURCE_LOOKUP_MS] — which is what silently sent a whole
        // Lossless queue to YouTube's AAC while the log said nothing at all.
        // The outer bound adds [LOOKUP_BACKSTOP_MS] so it cannot cancel the
        // resolver at the instant its own budget expires, before it returns an
        // answer already in hand.
        val kept = java.util.concurrent.ConcurrentHashMap<String, Kept>()
        var timedOut = true
        val target = TrackMatcher.targetOf(track)
        val stream = withTimeoutOrNull(SOURCE_LOOKUP_MS + LOOKUP_BACKSTOP_MS) {
            try {
                SourceResolver.forDownload(
                    target,
                    SourceResolver.requestForDownload(quality),
                    keep = { candidate ->
                        keepable(candidate, target.durationSec)
                            ?.also { kept[it.stream.url] = it }
                            ?.stream
                    },
                    excludeSources = setOfNotNull(avoidSourceConfigId),
                    budgetMs = SOURCE_LOOKUP_MS,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "source lookup failed for ${track.videoId}: ${e.message}")
                null
            }.also { timedOut = false }
        }
        if (stream == null) {
            if (timedOut) {
                Log.w(
                    TAG,
                    "source lookup for ${track.videoId} ran past ${SOURCE_LOOKUP_MS + LOOKUP_BACKSTOP_MS}ms; " +
                        "downloading it from YouTube instead of ${quality.label}",
                )
            }
            return null
        }
        return kept[stream.url]
    }

    /** Back to "not downloaded" — used for success, where [saved] takes over, and for cancellation. */
    internal fun clear(videoId: String) {
        forgetPendingJob(videoId) // upstream DAT-06: the journal entry is done
        _active.update { it - videoId }
        com.music.bitchord.ko.downloads.KoDownloadQueue.clear(videoId) // [KO] queue-state
    }

    /**
     * A failure before the verified pair was tried — a Wi-Fi-only or
     * service-start refusal. The pair is still valid, so keeping it lets Retry
     * resume the upgrade; dropping it made Retry an ordinary download that
     * could adopt the old lower-rung file and report Done.
     *
     * Permanent source/track failures go through the [keepVerifiedPair]
     * overload with false, so the next tap can search again.
     */
    internal fun fail(videoId: String, reason: String) {
        fail(videoId, reason, keepVerifiedPair = reason.keepsVerifiedPairAfterRefusal())
    }

    /**
     * The refusals that happen before any source or track was contacted. Their
     * pinned pair was never tried, and a retry on an allowed connection or a
     * started service still needs it.
     */
    private fun String.keepsVerifiedPairAfterRefusal(): Boolean =
        com.music.bitchord.ko.downloads.KoDownloadQueue.keepsVerifiedPairAfterRefusal(this) // [KO] queue-state

    /**
     * A failed replacement leaves the old file in place, and a permanent
     * failure must free the next tap to try an ordinary download. Keeping the
     * pinned source/track pair then made every retry re-read the same dead
     * pair, even when the caller passed `hq = null`; the row failed again
     * before it could fall back to YouTube.
     *
     * [keepVerifiedPair] is true for a transient network failure or a refusal
     * that never contacted the pair. The pair is still the answer once the
     * connection returns, and dropping it made the retry go through `routeFor`
     * instead — where it could adopt the existing lower-rung file (see the
     * `already in Music` paths in [prepare] and [transfer]) and report Done
     * without the upgrade the listener asked for.
     */
    internal fun fail(videoId: String, reason: String, keepVerifiedPair: Boolean) {
        if (!keepVerifiedPair) {
            com.music.bitchord.ko.downloads.KoDownloadQueue.dropVerifiedPair(videoId) // [KO] queue-state
        }
        forgetPendingJob(videoId) // upstream DAT-06: a failed row is not resumed
        _active.update { it + (videoId to DownloadState.Failed(reason)) }
        DownloadSession.failed(videoId, reason)
    }

    /**
     * A failure a user can read. The technical text an exception carries is
     * replaced with one Korean sentence for the screen — `Unsupported MIME type
     * audio/webm` belongs in the log, not in a row next to the song it stopped.
     *
     * [run] already logged this failure exactly once (rate limits and deferred
     * hosts as a single line), so this must not log it again.
     */
    private fun Exception.friendly(): String =
        // [KO] upstream DAT-12: a full device is a storage problem, not a
        // connection one (upstream's storageFailureMessage, in Korean here).
        // DownloadStore's own free-space refusals (InsufficientSpaceException,
        // "Not enough free storage …") do not match isOutOfSpace's ENOSPC
        // wording; upstream showed their English text, the fork says it here.
        (storageFailureMessage(this) ?: insufficientSpace(this))?.let { STORAGE_FULL_MESSAGE }
            ?: applicationContext()?.let { FriendlyError.message(it, this) }
            ?: "다운로드 실패 — 연결 상태를 확인하십시오"

    /** [storageFailureMessage]'s sentence for the screen. */
    private const val STORAGE_FULL_MESSAGE = "저장 공간이 부족하여 다운로드를 완료할 수 없습니다"

    /** [KO] up1101: the message of a [DownloadStore.InsufficientSpaceException] in [failure]'s cause chain, or null. */
    private fun insufficientSpace(failure: Throwable): String? =
        generateSequence(failure) { it.cause }.take(8)
            .firstOrNull { it is DownloadStore.InsufficientSpaceException }?.message

    /** The 429/503 status behind this failure, when it is the server asking for time. */
    private fun Throwable.rateLimitCode(): Int? =
        com.music.bitchord.ko.downloads.KoDownloadPipeline.rateLimitCode(this) // [KO] pipeline

    /**
     * How long the source lookup may hold a download up before it goes to
     * YouTube regardless.
     *
     * **This has to clear `ModuleSource.SEARCH_PATIENT_MS`, and for a long time
     * it didn't.** It was 20s against a patient window of 25s, which made the
     * arithmetic decide the outcome: [SourceResolver.forDownload] asks every
     * source with `waitForAll = true`, that flag buys each module the full 25s
     * patient window, and this timeout fired five seconds before the window it
     * was waiting on could even close. Every track whose modules were not
     * unusually quick came back null — not "no source has it", but "nobody was
     * asked for long enough" — and null here means YouTube. So a Lossless
     * setting reliably produced YouTube's AAC, and it looked like a bulk-only
     * fault because it *was* one: a single download runs with the engines to
     * itself and lands inside 20s, while four workers sharing three interpreter
     * engines per module (`QuickJsExecutor.ENGINES_PER_MODULE`) do not.
     *
     * Sized off what it actually bounds, therefore, rather than off the playback
     * timeout it used to be matched to. One patient search is 25s, the matcher
     * offers up to three queries (`TrackMatcher.queries` — the third only for a
     * kana title, in the other script), and [streamBest] may then open up to
     * `STREAM_ATTEMPTS` stream endpoints on the winner. Eighty-five seconds
     * covers a slow-but-working index; it is still finite, because the
     * alternative is the queue stalled per track on modules that simply do not
     * have the recording.
     *
     * The comparison with playback is no longer the right one and is worth
     * stating plainly: `PlaybackService.SUBSTITUTE_TIMEOUT_MS` is short because
     * a listener is staring at a paused player. Nothing is waiting here, the
     * answer becomes a permanent file, and re-fetching it later costs the whole
     * download again.
     *
     * It bounds the lossy half of that lookup too, which is why
     * [SourceResolver.forDownload] runs both halves at once rather than in
     * turn: a fast source queued behind a slow one would spend this budget
     * waiting for a module and never be asked.
     */
    private const val SOURCE_LOOKUP_MS = 85_000L

    /** How far past [SOURCE_LOOKUP_MS] the outer backstop in [fromSources] waits. */
    private const val LOOKUP_BACKSTOP_MS = 15_000L

    /**
     * The extensions a file in Music can carry that say, on their own, that a
     * lossless request has already been answered.
     *
     * `m4a` is deliberately absent even though [DownloadStore.storable] files
     * ALAC as one: an `.m4a` in this folder is just as likely to be the AAC a
     * download at the High rung wrote, and there is nothing in the name to
     * separate them. Guessing wrong there would answer a request for lossless
     * with a transcode and never fetch the real thing.
     */
    private val LOSSLESS_EXTENSIONS = listOf("flac", "wav")

    /**
     * Why a download didn't start, when the reason is a setting rather than a
     * fault.
     *
     * Names the switch, because a refusal that only says no leaves the user
     * looking for a network problem that isn't there. Shared with the callers
     * that show it as a toast so the two cannot drift apart.
     */
    internal const val WIFI_ONLY_REFUSAL = "다운로드가 Wi-Fi 전용으로 설정되어 있습니다"

    /** The download service could not be started; the track never left the queue. */
    internal const val SERVICE_START_REFUSAL = "지금은 다운로드를 시작할 수 없습니다"

    /** Dropped when the sheet is reopened; a failure is worth showing once. */
    fun dismissFailure(videoId: String) {
        if (_active.value[videoId] is DownloadState.Failed) clear(videoId)
    }

    private const val KEY_SAVED = "downloaded_tracks"
}

/**
 * The badge of the stored offline package, not of the manifest it was fetched as.
 *
 * DASH is rewritten into the same `playlist.m3u8` + fMP4 package as HLS (see
 * [OfflineDash]), so calling that row "DASH" describes the origin rather than
 * the bytes on disk and contradicts what the app can actually open.
 */
internal fun offlinePackageBadge(dash: Boolean): String {
    @Suppress("UNUSED_PARAMETER")
    val sourceWasDash = dash
    return "HLS"
}

/** True when the id has a saved record whose file still exists. */
internal fun alreadyDownloaded(saved: Map<String, String>, id: String, exists: (String) -> Boolean): Boolean =
    saved[id]?.let(exists) == true

/**
 * True only when [uri] is the file already recorded for [videoId]. A file with
 * the same sanitised artist/title but no record for this id belongs to a
 * different recording until proven otherwise.
 */
internal fun isOwnedDownload(videoId: String, uri: String, saved: Map<String, String>): Boolean =
    saved[videoId] == uri

@kotlinx.serialization.Serializable
internal data class SavedSongMetadata(
    val videoId: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String? = null,
    val durationText: String? = null,
    /**
     * What release this track is off, when the row it was downloaded from knew.
     *
     * Added after the fact and defaulted, so a record written before it existed
     * still decodes — those entries come back with a null album and are filled
     * in from the file's own tags instead, see LocalMediaRepository.
     */
    val albumName: String? = null,
    val uri: String,
    /**
     * The name the media store actually kept, when a replacement could not take
     * its final one. Defaulted so older records still decode; lookups fall back
     * to [DownloadStore.fileNameFor] when it is absent.
     */
    val displayName: String? = null,
    val downloadFormat: String? = null,
    /** Stable creation time for downloads that MediaStore does not index. */
    val dateAddedSeconds: Long? = null,
    /**
     * The id whose stream produced the file's bytes.
     *
     * A music video is filed under its own id and the catalogue release it
     * resolved to, so the two ids alone cannot say which recording is on disk.
     * Defaulted for records written before this field existed: those are
     * verified online before their file is trusted, and kept offline — see
     * [SongVersionPolicy.verifiesUnknownDownload].
     */
    val soundSourceVideoId: String? = null,
    /**
     * Whether the row this record was written from was a music video.
     *
     * Tri-state on purpose: null means the record predates the field, so the
     * row's type is not known even when [soundSourceVideoId] names its own id.
     * Such an own-id record may be a legacy video downloaded as its own stream,
     * so it is verified online like any other unknown-provenance file — see
     * [SongVersionPolicy.verifiesUnknownDownload]. A record written by this
     * version always states true or false.
     */
    val isVideo: Boolean? = null,
    /** Whether the row's upload type was still unknown when it was saved. */
    val typeUnknown: Boolean = false,
    /**
     * [KO] muzo: the row's YouTube upload type ([KoMuzoRow.storedType]), so a row
     * rebuilt from this record keeps the one positive audio evidence. Null on
     * older records and on rows that never stated a type: such a row is
     * type-unknown to Muzo.
     */
    val musicVideoType: String? = null,
    /**
     * The verified high-quality pair this file was fetched from, when it was
     * replaced by the automatic pass. Defaulted so older records still decode.
     *
     * The ids are the ones the sound comparison stored, so a later pass can
     * tell that this exact candidate has already landed rather than fetching
     * it again. [hqOffsetMs] and [hqRate] are the alignment the lyrics clock
     * needs; [hqTier] is the rung that was proved at the time.
     */
    val hqSourceConfigId: String? = null,
    val hqTrackId: String? = null,
    val hqOffsetMs: Long? = null,
    val hqRate: Double? = null,
    val hqTier: String? = null,
    /** The source row's own title and uploader, for the arrangement check. */
    val hqSourceTitle: String? = null,
    val hqSourceArtist: String? = null,
    /**
     * The file's sound was compared with the YouTube song version and accepted.
     *
     * A download from an add-on source is only a claim until this is true; see
     * [com.music.bitchord.data.sources.DownloadedRecordingPolicy]. Defaulted so
     * older records decode as unverified and get their one check on next play.
     */
    val recordingVerified: Boolean = false,
    /**
     * This file's sound was proved not to be the song version.
     *
     * Kept until a replacement lands. A wrong file is never served again — see
     * [Downloads.verifiedSavedUri] — and [Downloads.savedFileIsRecording]
     * refuses to adopt it, which is what lets the repair download write over
     * the same name instead of being mistaken for an existing copy.
     */
    val wrongRecording: Boolean = false,
)

/**
 * Dates for a downloaded file-backed row.
 *
 * Old metadata has no persisted creation time, so the file timestamp is the
 * only honest migration value. From then on the persisted value stays fixed,
 * while modified time continues to follow the file on disk.
 */
internal fun resolvedDownloadDates(
    persistedAddedSeconds: Long?,
    fileModifiedMillis: Long?,
): Pair<Long?, Long?> {
    val modifiedSeconds = fileModifiedMillis?.takeIf { it > 0 }?.div(1_000)
    return (persistedAddedSeconds ?: modifiedSeconds) to modifiedSeconds
}

/** Premium source labels used in BitChord's Downloads list. */
internal fun StreamFormat.downloadBadge(): String? = when {
    isDolbyAtmos -> "DOLBY"
    codec.equals("flac", ignoreCase = true) || codec.equals("x-flac", ignoreCase = true) -> "FLAC"
    else -> null
}

/**
 * YouTube does not expose a named quality tier once the resolved file has been
 * saved, so retain the concrete codec/container choice and bitrate alongside
 * the download. This is display metadata only: the bytes are still the exact
 * WebM/Opus or MP4/AAC rendition returned by YouTube.
 */
internal fun youtubeDownloadBadge(extension: String, kbps: Int): String? {
    if (kbps <= 0) return null
    val codec = if (extension.equals("m4a", ignoreCase = true)) "AAC" else "OPUS"
    return "$codec · $kbps kbps"
}

/** Recover display metadata for private YouTube downloads made before it was persisted. */
private fun legacyYoutubeDownloadBadge(context: Context, uri: Uri): String? {
    if (!uri.lastPathSegment.orEmpty().substringBefore('?').endsWith(".webm", ignoreCase = true)) {
        return null
    }
    val bitsPerSecond = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
        } finally {
            retriever.release()
        }
    }.getOrNull() ?: return null
    val kbps = ((bitsPerSecond + 500L) / 1_000L).toInt()
    return youtubeDownloadBadge("webm", kbps)
}

/**
 * What a batch download was asked for as a whole.
 *
 * Built by whichever surface the tap came from — a release page's own download
 * button, a shelf card's menu — because that surface is the only thing that
 * knows the answer, and by the time the tracks reach the queue they are forty
 * unrelated rows. Null everywhere a single track is downloaded on its own,
 * which is the honest answer there: one song off an album is not the album.
 */
data class DownloadTarget(
    /**
     * What this release is filed under: its browse id where it has one, so the
     * same album downloaded twice is one entry rather than two.
     */
    val id: String,
    val title: String,
    val subtitle: String = "",
    val thumbnailUrl: String? = null,
    /** Playlists and albums are grouped alike but not billed alike. */
    val playlist: Boolean = false,
)

/**
 * A release the record says was downloaded whole, as it is written down.
 *
 * Only the tracks' ids, not the tracks: a [Song] is a wide row full of things
 * that go stale — like state, autoplay provenance, a resolved local path — and
 * a second copy of one per release is a second copy to keep in step. The songs
 * are looked up out of what the Downloads page already read off disk instead;
 * see [Downloads.collectionsAmong].
 */
@kotlinx.serialization.Serializable
data class SavedCollection(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val thumbnailUrl: String? = null,
    val playlist: Boolean = false,
    /** In the order the page listed them, which is the order to play them in. */
    val videoIds: List<String> = emptyList(),
)

/** A [SavedCollection] with its surviving tracks attached, ready to draw. */
data class DownloadedCollection(
    val id: String,
    val title: String,
    val subtitle: String,
    val thumbnailUrl: String?,
    val playlist: Boolean,
    val songs: List<Song>,
)


/**
 * Whether [this], or anything it was caused by, is the filesystem saying the
 * destination is full.
 *
 * Worth telling apart from every other download failure: a full device is not a
 * connection problem, and reporting it as one sends the listener to check their
 * Wi-Fi while the answer is a storage setting. The message text is the only
 * signal that survives the layers between `write` and here — `IOException` does
 * not carry the errno — so the cause chain is walked looking for the forms
 * Linux and Android actually produce.
 */
internal fun Throwable.isOutOfSpace(): Boolean {
    var cause: Throwable? = this
    val seen = HashSet<Throwable>()
    while (cause != null && seen.add(cause)) {
        val message = cause.message?.lowercase(Locale.ROOT).orEmpty()
        if (message.contains("enospc") ||
            message.contains("no space left") ||
            message.contains("not enough space")
        ) {
            return true
        }
        cause = cause.cause
    }
    return false
}

/** What to tell the listener about [failure], or null when it is not a storage fault. */
internal fun storageFailureMessage(failure: Throwable): String? =
    if (failure.isOutOfSpace()) "Not enough free storage to finish this download" else null

/** How long after asking for the service a recovery run still treats it as starting. */
internal const val SERVICE_START_GRACE_MS = 15_000L

/**
 * Whether a recovery run should stand down: the service is alive in this
 * process, or this process asked for it within [SERVICE_START_GRACE_MS] (its
 * onCreate may simply not have run yet). A failed ask clears the timestamp,
 * so a refused start never suppresses recovery.
 */
internal fun shouldSkipRecovery(serviceAlive: Boolean, requestedAtMs: Long, nowMs: Long): Boolean =
    serviceAlive || (requestedAtMs > 0L && nowMs - requestedAtMs in 0 until SERVICE_START_GRACE_MS)
