package com.music.bitchord.playback.smart

import android.content.Context
import android.media.MediaDataSource
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.net.HqRetryPolicy
import com.music.bitchord.data.net.ProxyPlayback
import com.music.bitchord.download.HqLibraryUpgrade
import com.music.bitchord.ko.KoEarlyHearing
import com.music.bitchord.ko.KoHqWarp
import com.music.bitchord.ko.KoManifestHead
import com.music.bitchord.ko.KoOpeningClip
import com.music.bitchord.ko.KoRecordingPrint
import com.music.bitchord.ko.KoThinRendition
import com.music.bitchord.ko.KoUnverifiedRows
import com.music.bitchord.ko.KoVerifiedHead
import com.music.bitchord.ko.KoVersionGuard
import com.music.bitchord.ko.KoVerifyHeadUse
import com.music.bitchord.ko.isTimeoutFailure
import com.music.bitchord.data.lyrics.ChromaAlignment
import com.music.bitchord.data.lyrics.Deepgram
import com.music.bitchord.data.lyrics.GroqWhisper
import com.music.bitchord.data.lyrics.LyricsWordAlign
import com.music.bitchord.data.lyrics.WavAudio
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.AddonSource
import com.music.bitchord.data.sources.DownloadHealthPolicy
import com.music.bitchord.data.sources.HqMatchPolicy
import com.music.bitchord.data.sources.HqQuality
import com.music.bitchord.data.sources.HqReferenceCache
import com.music.bitchord.data.sources.HqTier
import com.music.bitchord.data.sources.HqVerifyPolicy
import com.music.bitchord.data.sources.ModuleSource
import com.music.bitchord.data.sources.MusicSource
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.SourceTrackKeys
import com.music.bitchord.data.sources.StreamRequest
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.playback.HqHostTracker
import com.music.bitchord.playback.StreamContainer
import com.music.bitchord.telegram.TelegramAudioReader
import com.music.bitchord.telegram.TelegramClientManager
import com.music.bitchord.telegram.TelegramStreamUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Proves that a high-quality candidate is the same recording as the YouTube
 * song version before anything is allowed to play it.
 *
 * The comparison is the one the app already owns: ninety seconds of both
 * recordings become chroma profiles ([ChromaAlignment]), the profiles are
 * aligned, and the answer gives a match percentage, a start offset and a
 * speed ratio. The alignment maths is untouched; [HqMatchPolicy] decides
 * whether the answer is good enough.
 *
 * The reference is always the YouTube song version ??the sound the lyrics
 * were timed against. A candidate that is a cover, a live take, a remix or a
 * different arrangement is refused, and the refusal is remembered per
 * (YouTube id, source track id) so the same search does not pay for it twice.
 *
 * Runs once, at next-song preparation. Nothing here polls or schedules
 * itself; callers are the read-ahead, the search prefetch and the upgrade
 * path, each already doing that work once for the track in hand.
 */
@OptIn(UnstableApi::class)
object HqAudioVerify {

    private const val TAG = "BitChord"

    /** How much of each recording is compared. */
    const val COMPARE_SECONDS = 90.0

    /**
     * How much of the candidate is fetched and decoded.
     *
     * One second past [COMPARE_SECONDS] is what [featuresOf] already decoded:
     * a decoded chunk that starts inside the window may run past its end. The
     * fetch used to ask for two seconds, so every candidate downloaded a
     * second of audio the comparison never read.
     */
    const val FETCH_SECONDS = COMPARE_SECONDS + 1.0

    /** [KO] How much of a risky candidate's opening Groq hears (about 1.9 MB of 16 kHz WAV). */
    private const val WORDS_SECONDS = 60.0

    /** One verification per pair at a time while that verification is running. */
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** Serialises candidate downloads per host; see [downloadCandidate]. */
    private val candidateHostLocks = ConcurrentHashMap<String, Mutex>()

    /**
     * Songs whose candidate download was refused with a 429 and whose host is
     * resting. The next playback event, or the next verification request for
     * the same song, checks whether that rest has passed and asks once more.
     * Nothing here polls: an entry is read only when one of those events
     * happens.
     */
    private data class PendingRateLimit(
        val context: Context,
        val youtubeId: String,
        val target: TrackMatcher.Target,
        val stream: SourceStream,
        val host: String?,
        val manual: Boolean,
        /**
         * How many retries this entry has already spent on a transient
         * reference/decode failure. A genuinely permanent reference failure
         * arrives here as [NoReferenceReason.DECODE_FAILED] (the WAV path
         * cannot tell "no source" apart), so without a bound the entry would
         * download and decode the candidate on every playback event forever.
         */
        val transientAttempts: Int = 0,
    )

    private val pendingRateLimits = ConcurrentHashMap<String, PendingRateLimit>()

    /**
     * Transient reference/decode failures tolerated for one pending 429 entry.
     * Only playback events drive these attempts, never a timer; three is
     * enough for a screen-off or busy-decoder spell without turning a truly
     * missing source into a download on every later event.
     */
    internal const val MAX_PENDING_TRANSIENT_ATTEMPTS = 3

    /** One queue's worth is enough; an old refusal is not worth unbounded memory. */
    private const val MAX_PENDING_RATE_LIMITS = 64

    /** The retry itself is started by an event, never by a timer. */
    private val pendingRetryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingRetryRunning = AtomicBoolean(false)

    /**
     * References whose opening could not be had during this playback, and why.
     *
     * Several candidates are tried in one race; without this every one of them
     * would wait the full head timeout for the same missing bytes. It is
     * cleared on the next playback event and ignored by manual requests: a
     * failure now is not a verdict about the next attempt.
     */
    private val noReference = ConcurrentHashMap<String, NoReferenceReason>()

    /** A session can still reach many tracks; the map never needs to outgrow one queue. */
    private const val MAX_NO_REFERENCE = 256

    /**
     * [KO] Review 11-17 (RG1-4): by pair, the plays in this run whose words check
     * accepted a doubted pair without settling it. See [KoVersionGuard.storedVerdictStands].
     */
    private val riskyUnsettledHearings = ConcurrentHashMap<String, Int>()

    /** [KO] RG1-4: two such hearings a run; the kept words rarely grow between plays. */
    private const val MAX_UNSETTLED_HEARINGS = 2

    /**
     * [KO] Review 11-17 (RG2-1): pairs nobody doubted whose words were heard to
     * differ, skipped for the rest of this run and stored nowhere
     * ([KoVersionGuard.persistsRefusal]).
     */
    private val unaskedDifferent = ConcurrentHashMap.newKeySet<String>()

    /**
     * The play a verification belongs to.
     *
     * [onPlaybackStarted] replaces this object and completes [changed], which
     * wakes a rate-limit wait at once instead of letting it outlive the track
     * it was started for. Identity is the generation; no counter is needed.
     */
    private class PlaybackEpoch {
        val changed = CompletableDeferred<Unit>()
    }

    private val playbackEpoch = AtomicReference(PlaybackEpoch())

    /** Why the YouTube reference could not be compared this time. */
    enum class NoReferenceReason(val wire: String) {
        HEAD_TIMEOUT("head-timeout"),
        NO_SOURCE("no-source"),
        DECODE_FAILED("decode-failed"),
        CANCELLED("cancelled"),

        /** The opening is not on disk yet, so the comparison did not start. */
        NO_WAV("no-wav"),

        /** The read never got the decoder: it waited at the one-at-a-time gate. */
        GATE_TIMEOUT("gate-timeout"),

        /** Less than ten seconds of the opening came back. */
        TOO_SHORT("too-short"),

        /** [KO] U1121 VERIFY-1: the opening in hand is the substitute that plays, not YouTube's. */
        NOT_YOUTUBE("not-youtube");

        /**
         * Whether this is a failure of the moment rather than of the recording.
         * A screen-off head timeout, a busy decoder or a cancelled play says
         * nothing about the song, so a pending 429 retry stays for the next
         * event. A missing source is the one reason that cannot fix itself.
         */
        val transient: Boolean
            get() = this != NO_SOURCE
    }

    /** The full answer of a verification, including why it could not be measured. */
    sealed interface Outcome {
        data class Verified(val value: HqVerificationStore.Verified) : Outcome

        /** A real measurement that did not match the YouTube recording. */
        data object Mismatch : Outcome

        /** The play changed before this attempt could measure anything. */
        data object Abandoned : Outcome

        /**
         * The host is still resting from an earlier 429, so this request was
         * not attempted at all. Unlike a measured failure it must not consume
         * the one retry a pending entry grants.
         */
        data object Deferred : Outcome

        /** The YouTube reference itself could not be opened, decoded or reached. */
        data class NoReference(val reason: NoReferenceReason) : Outcome

        /**
         * The candidate could not be measured, or the request was not
         * verifiable. [transient] marks a network/decode/alignment failure that
         * says nothing about the candidate and may succeed on the next event;
         * only a permanent refusal settles a pending 429 retry.
         */
        data class Unavailable(
            val transient: Boolean = false,
            val waitingForYouTubeWords: Boolean = false,
            val downloadTimedOut: Boolean = false,
        ) : Outcome
    }

    private sealed interface Reference {
        data class Ready(val features: ChromaAlignment.Features) : Reference
        data class Missing(val reason: NoReferenceReason) : Reference
    }

    /**
     * The candidate's opening as a profile, how many bytes were fetched for
     * it, and the milliseconds each stage spent.
     *
     * The download and decode overlap by design, so the two figures are each
     * stage's own wall time rather than a partition of one total.
     */
    internal data class Candidate(
        val features: ChromaAlignment.Features,
        val bytes: Long,
        val downloadMs: Long = 0L,
        val decodeMs: Long = 0L,
        val chromaMs: Long = 0L,
        val headMs: Long = -1L,
        /** How the profile was read, for the timing line — see [readLabel]. */
        val read: String = "-",
        /** The opening kept for the words check; only when one was asked for. */
        val opening: KoOpeningClip? = null,
        /** [KO] UPG-8: furthest byte the decoder read (-1 off a complete file), and the audio it decoded. */
        val maxRead: Long = -1L,
        val audioMs: Long = -1L,
        /** [KO] UPG-7: this head, kept for the swap if the check accepts it. */
        val held: KoVerifiedHead.Entry? = null,
        /** [KO] violin: the whole file's size as its server stated it; 0 when unknown or a lighter tier was read. */
        val totalBytes: Long = 0L,
    )

    /** Chroma construction time inside one decode, so it can be told apart from the codec. */
    private class DecodeTiming {
        var decodeNanos: Long = 0L
        var chromaNanos: Long = 0L
        /** [KO] UPG-8: furthest byte the extractor read (growing decode only), and the audio decoded. */
        var maxReadEnd: Long = -1L
        var audioEndMs: Long = -1L
    }

    /** What a streaming decode produced, read by [candidateFetch] once the copy is done. */
    private class StreamSlot {
        @Volatile
        var features: ChromaAlignment.Features? = null
        @Volatile
        var decodeMs: Long = 0L
        @Volatile
        var chromaMs: Long = 0L
        @Volatile
        var progress: DownloadProgress? = null
        /** Bytes on disk when the growing decode finished, and the head it was reading towards. */
        @Volatile
        var onDiskAtEnd: Long = -1L
        @Volatile
        var expected: Long = -1L
        @Volatile
        var opening: KoOpeningClip? = null
        @Volatile
        var maxRead: Long = -1L // [KO] UPG-8
        @Volatile
        var audioMs: Long = -1L // [KO] UPG-8
        /** [KO] UPG-7: the whole file's length, as the head response stated it (-1: unknown). */
        @Volatile
        var headTotal: Long = -1L
    }

    /**
     * `growing:<on disk when the decode ended>/<head size>` or `file`.
     *
     * Two Telegram heads on 11-08 (19.3 MB at 16/44, 62.9 MB at 24/96) finished
     * decoding within 0.3 s of their last byte although ninety seconds of FLAC
     * is about 60% of either. Either the growing read waited for the whole head
     * or it gave up and the finished file was decoded; this says which, so the
     * head can be sized on evidence rather than on a guess.
     */
    internal fun readLabel(streamed: Boolean, onDiskAtEnd: Long, expected: Long): String =
        if (streamed) "growing:$onDiskAtEnd/$expected" else "file"

    private typealias StreamDecode =
        suspend (File, Long, DownloadProgress) -> Boolean

    /** Temporary candidate heads live here and are deleted after every attempt. */
    private const val CANDIDATE_DIR = "hq_verify"

    /** One read at a time while copying the response into the cache file. */
    private const val DOWNLOAD_BUFFER_BYTES = 64 * 1024

    /** Response headers worth keeping on a rate-limit line; nothing URL- or key-bearing. */
    private val RATE_LIMIT_LOG_HEADERS = listOf(
        "Retry-After",
        "Date",
        "Server",
        "X-RateLimit-Limit",
        "X-RateLimit-Remaining",
        "X-RateLimit-Reset",
        "X-RateLimit-Retry-After",
    )

    /** A response that a single later attempt could still get past. */
    private class RateLimitedDownload(
        val code: Int,
        val retryAfter: String?,
        val headerFields: Map<String, List<String>>,
    ) : IOException("HTTP $code")

    /** A definitive refusal (403/410), which a fresh URL may get past. */
    private class DownloadRefused(val code: Int) : IOException("HTTP $code")

    /**
     * A fresh-URL retry failed after it was already logged.
     *
     * The retry's own answer is carried rather than flattened to 403: a
     * timeout, a 404 or a 500 against the fresh URL says nothing definitive
     * about the source row and must not suppress it for the rest of the run.
     */
    private class FreshRetryFailed(
        val code: Int?,
        val reason: String,
    ) : IOException("HTTP ${code ?: reason}")

    /** The candidate head's download answer, keeping the 429 apart from other failures. */
    private sealed interface DownloadFetch {
        data class Bytes(val value: Long) : DownloadFetch
        data class RateLimited(val host: String?, val restMs: Long) : DownloadFetch
        data object Abandoned : DownloadFetch
    }

    /** The candidate's answer, keeping a rate-limited download from looking like a decode failure. */
    private sealed interface CandidateFetch {
        data class Ready(val value: Candidate) : CandidateFetch
        data class RateLimited(val host: String?, val restMs: Long) : CandidateFetch
        data object Abandoned : CandidateFetch
        data object Failed : CandidateFetch
        data object TimedOut : CandidateFetch
    }

    /**
     * The reference profiles already measured in this session, by YouTube id.
     *
     * The reference is the same song version for every candidate of a track, so
     * a second candidate (a different source in the same race, or the same
     * track reached again from the upgrade path) does not have to decode the
     * same ninety seconds over. Only a complete-enough profile is stored; see
     * [HqReferenceCache].
     */
    private val referenceCache = HqReferenceCache()

    /**
     * The same profiles across app restarts, in a few dozen kilobytes each.
     *
     * The memory cache only helps within one run. A candidate first seen in a
     * later session — a source added since, or a search that found a different
     * row — would otherwise decode the same ninety seconds of the YouTube
     * reference again. The answer is a property of that recording and cannot
     * change, so it is worth the small file. Bounded and oldest-first; a
     * partial profile is never written, for the same reason it is not kept in
     * memory (see [HqReferenceCache]).
     */
    private const val REFERENCE_DIR = "hq_reference3" // [KO] rebuilt once: the profile now carries the recording print

    /** Profiles from before a substitute's opening was refused as the reference, and from before the print. */
    private val OLD_REFERENCE_DIRS = listOf("hq_reference", "hq_reference2")

    /**
     * A kept profile is the 4.7 s reference decode of a track's next first play
     * of a new candidate (11-07 'Stressed Out'), for a few dozen kilobytes of a
     * terabyte. Sixty-four was under one evening's listening.
     */
    private const val MAX_REFERENCE_FILES = 1024

    /**
     * One reference decode per YouTube id at a time.
     *
     * The read-ahead asks every source at once, and every candidate needs the
     * same reference. Without this, candidates that started before the first
     * profile landed each decoded the same ninety seconds; the cache only
     * helped the ones that arrived after it. The second candidate now waits for
     * the first's profile instead of paying for it again. Pair locks are always
     * taken before this one, so the two cannot deadlock.
     */
    private val referenceLocks = ConcurrentHashMap<String, Mutex>()

    /**
     * The verified answer for [stream] against [youtubeId], or null when the
     * candidate must not be used.
     *
     * A previously accepted pair returns its stored answer without decoding
     * anything. A previously rejected one returns null immediately.
     */
    suspend fun verify(
        context: Context,
        youtubeId: String,
        target: TrackMatcher.Target,
        stream: SourceStream,
        waitForOpening: Boolean = true,
    ): HqVerificationStore.Verified? =
        verifyOutcome(context, youtubeId, target, stream, waitForOpening = waitForOpening).verifiedOrNull()

    /**
     * As [verify], with the reason when the candidate cannot be used.
     *
     * [manual] is a listener waiting on the answer: it ignores a missing
     * reference remembered earlier in this play and asks the song check for
     * the opening again. It never turns a missing reference into a rejection.
     */
    suspend fun verifyOutcome(
        context: Context,
        youtubeId: String,
        target: TrackMatcher.Target,
        stream: SourceStream,
        manual: Boolean = false,
        waitForOpening: Boolean = true,
    ): Outcome {
        // A verification request is another event that may find a host's rest
        // over. The song being asked about here is handled below, so leave it
        // out to avoid two attempts for one pair.
        retryPendingRateLimits(exceptYoutubeId = youtubeId)
        return verifyOutcome(
            context,
            youtubeId,
            target,
            stream,
            manual,
            recordRateLimit = true,
            waitForOpening = waitForOpening,
        )
    }

    private suspend fun verifyOutcome(
        context: Context,
        youtubeId: String,
        target: TrackMatcher.Target,
        stream: SourceStream,
        manual: Boolean,
        recordRateLimit: Boolean,
        waitForOpening: Boolean = true,
    ): Outcome = withContext(Dispatchers.IO) {
        val epoch = playbackEpoch.get()
        if (youtubeId.isBlank() || stream.url.isBlank()) return@withContext Outcome.Unavailable()
        // A source-backed row has no YouTube song version to compare with;
        // its own source is the reference, so there is nothing to verify here.
        if (SourceTrackKeys.parse(youtubeId) != null) {
            return@withContext Outcome.Verified(
                HqVerificationStore.Verified(0L, 1.0, 100, HqTier.NORMAL),
            )
        }
        val sourceId = stream.sourceConfigId
        // YouTube's own copy is the reference, not a candidate to verify.
        if (sourceId == null || SourceRegistry.config(sourceId)?.kind == SourceKind.YOUTUBE) {
            return@withContext Outcome.Verified(
                HqVerificationStore.Verified(0L, 1.0, 100, HqTier.NORMAL),
            )
        }
        val trackId = stream.trackId
        val sourceName = SourceRegistry.config(sourceId)?.displayName ?: "source"
        // A pair already proved unmeasurable in this run is not fetched again.
        // The reported upgrade tried the same Deezer row that had returned 403
        // two minutes earlier, and the same 30-second LastWave preview for
        // every candidate after it.
        UnmeasuredMemory.reason(sourceId, trackId)?.let { reason ->
            TrackLog.d(
                TAG,
                "decode: hq-verify '${target.title}' skipped; this $sourceName row stayed unmeasured ($reason)",
                youtubeId,
            )
            return@withContext Outcome.Unavailable()
        }
        // A preview shorter than half the track cannot be the recording. The
        // catalogue states its length, so this is known before a byte is
        // fetched — LastWave's 30s clips were downloaded and decoded only to
        // be discarded as unmeasured.
        if (isPreview(stream.durationSec, target.durationSec)) {
            UnmeasuredMemory.note(sourceId, trackId, "preview ${stream.durationSec}s/${target.durationSec}s")
            logVerdict(target.title, sourceName, 0, 0L, accepted = false, about = youtubeId, measured = false, why = "preview")
            return@withContext Outcome.Unavailable()
        }
        // A source row that names an arrangement the song itself does not is
        // refused before the expensive decode. The same vocabulary decides the
        // download health check, so a piano cover cannot enter through one
        // path after being kept out of the other.
        if (DownloadHealthPolicy.isArrangement(
                sourceTitle = stream.trackTitle,
                sourceArtist = stream.trackArtist,
                songTitle = target.title,
                songArtist = target.artist,
            )
        ) {
            reject(context, youtubeId, sourceId, trackId)
            logVerdict(target.title, sourceName, 0, 0L, accepted = false, about = youtubeId)
            return@withContext Outcome.Mismatch
        }
        // [KO] The search that found this row also held another version of the song
        // (11-13 Despacito: the Bieber remix, mislabelled, scored 96% on chroma). Its
        // words decide; a verdict stored before they were heard is measured again.
        // The search's mark lives in memory; it is kept with the pair so a play after a
        // restart that reaches here without a search still asks for the words.
        // [KO] violin: a row credited to nobody (Various Artists) is asked its words like a risky one.
        val nameless = KoVersionGuard.namesNobody(stream.trackArtist) && !KoVersionGuard.namesNobody(target.artist)
        val needsWords = if (nameless || KoVersionGuard.risky(sourceId, trackId)) {
            HqVerificationStore.markRisky(context, youtubeId, sourceId, trackId)
            true
        } else {
            HqVerificationStore.isRisky(context, youtubeId, sourceId, trackId)
        }
        val key = "$youtubeId\u0001$sourceId\u0001${trackId.orEmpty()}"
        // [KO] RG1-4: a doubted pair heard twice this run on too few words is not downloaded a third time.
        // [KO] A verdict from before the recording print is measured once more.
        fun storedStands(stored: HqVerificationStore.Verified) = stored.printChecked && KoVersionGuard.storedVerdictStands(
            wordsChecked = stored.wordsChecked,
            needsWords = needsWords,
            unsettledHearings = riskyUnsettledHearings[key] ?: 0,
            maxHearings = MAX_UNSETTLED_HEARINGS,
        )
        HqVerificationStore.get(context, youtubeId, sourceId, trackId)?.takeIf { storedStands(it) }?.let {
            pendingRateLimits.remove(youtubeId)
            return@withContext Outcome.Verified(it)
        }
        // Only a measured mismatch is stored here; a missing reference never is.
        if (HqVerificationStore.isRejected(context, youtubeId, sourceId, trackId)) {
            return@withContext Outcome.Mismatch
        }
        // [KO] RG2-1: words heard to differ on a row nobody doubted, this run only.
        if (key in unaskedDifferent) return@withContext Outcome.Mismatch
        // [KO] manifest-verify: a manifest is measured on its rejoined opening
        // (downloadPrefix -> KoManifestHead); one that cannot be read stays
        // unmeasured there, so it is still never swapped in blind.

        // A song whose last attempt was refused is not asked again while its
        // host is still resting. A different, healthy candidate is allowed
        // through at once: that is the point of trying the other addon first.
        val incomingHost = HqHostTracker.hostOf(stream.url)
        pendingRateLimits[youtubeId]?.let { pending ->
            val restMs = HqHostTracker.restRemainingMs(pending.host)
            if (!manual && restMs > 0L &&
                (incomingHost == null || incomingHost == pending.host ||
                    HqHostTracker.isResting(incomingHost))
            ) {
                TrackLog.d(
                    TAG,
                    "decode: hq-verify '${target.title}' deferred ${restMs}ms; " +
                        "${pending.host ?: "host"} is resting",
                    youtubeId,
                )
                return@withContext Outcome.Deferred
            }
        }

        var earlyHearing: KoEarlyHearing<EngineAnswer?>? = null // [KO] UPG-5: closed in the finally below
        val lock = locks.getOrPut(key) { Mutex() }
        try {
            return@withContext lock.withLock {
                coroutineScope {
                    HqVerificationStore.get(context, youtubeId, sourceId, trackId)
                        ?.takeIf { storedStands(it) }
                        ?.let { return@coroutineScope Outcome.Verified(it) }
                    if (HqVerificationStore.isRejected(context, youtubeId, sourceId, trackId)) {
                        return@coroutineScope Outcome.Mismatch
                    }
                    if (key in unaskedDifferent) return@coroutineScope Outcome.Mismatch // [KO] RG2-1
                    // [KO] OPT1: a caller queued on this lock while the row was found unmeasurable.
                    if (UnmeasuredMemory.reason(sourceId, trackId) != null) return@coroutineScope Outcome.Unavailable()
                    // [KO] The words check needs the YouTube copy's words, which the song
                    // check keeps once it has heard them, and an engine to hear the
                    // candidate. Without either nothing is fetched: the YouTube copy plays
                    // on, nothing is stored, and a later event asks again.
                    //
                    // A search that showed no other version asks for no words, but a
                    // remix filed alone under the original's name shows none either
                    // and passes on its sound. When the words and the engine are
                    // already at hand the candidate is heard all the same; when they
                    // are not, the sound decides alone, as it always did.
                    val hearer = wordsHearer()
                    val doubt = if (nameless) "credited to nobody" else "another version in the search"
                    val keptWords = SongHearing.keptYouTubeWords(context, youtubeId)
                        ?.takeIf { hearer != KoVersionGuard.Hearer.NONE }
                    val youtubeWords = if (needsWords) {
                        keptWords ?: run {
                            if (hearer == KoVersionGuard.Hearer.NONE) {
                                // Not the words' absence: no key can hear the candidate. Once per song.
                                if (noHearerLogged.add(youtubeId)) {
                                    TrackLog.i(
                                        TAG,
                                        "hq-verify: '${target.title}' $sourceName $doubt; " +
                                            "no Groq or Deepgram key to hear it, stays on YouTube",
                                        youtubeId,
                                    )
                                }
                                return@coroutineScope Outcome.Unavailable(transient = true)
                            }
                            TrackLog.d(
                                TAG,
                                "hq-verify: '${target.title}' $sourceName $doubt; " +
                                    "words check waits for the YouTube copy's words",
                                youtubeId,
                            )
                            return@coroutineScope Outcome.Unavailable(transient = true, waitingForYouTubeWords = true)
                        }
                    } else {
                        // Unasked hearings stay Groq's: Deepgram may sit on a request for a
                        // minute, and an upgrade nobody doubted would wait behind it.
                        keptWords?.takeIf { KoVersionGuard.hearsKeptWords(needsWords = false, it.seconds, hearer) }
                    }
                    // [KO] unaligned-words: a doubted row's opening is kept too, for a null alignment to hear.
                    val unalignedWords = youtubeWords ?: keptWords?.takeIf { KoUnverifiedRows.contains(sourceId, trackId) && KoVersionGuard.worthHearingUnasked(it.seconds) }
                    // [KO] UPG-5: a doubted row's opening is sent once it is held, while the decode goes on;
                    // the answer is only read where the old order heard the clip, and dropped everywhere else.
                    val early = youtubeWords?.takeIf { KoEarlyHearing.wanted(needsWords, hearer) }?.let { words ->
                        KoEarlyHearing(CoroutineScope(currentCoroutineContext() + Job())) { clip: KoOpeningClip ->
                            clip.wav()?.let { askEngine(words, it) }
                        }
                    }
                    earlyHearing = early
                    val onOpeningFull: ((KoOpeningClip) -> Unit)? = early?.let { it::start }
                    // The two ninety-second reads do not depend on each other:
                    // the reference comes from the WAV the song check already
                    // decodes and the candidate from a cache file holding its
                    // own opening. Started together, a cold verification costs
                    // the slower of the two rather than their sum — the
                    // verification in front of the reported 2.2–8.4 s prove
                    // times had the same sequential shape. A missing reference
                    // cancels the candidate read before anything waits on it.
                    // [KO] OPT1: a read-ahead with no opening, profile or kept reference in hand can only
                    // learn NO_WAV; its candidate (a source API call and a head request) is not started for it.
                    // [KO] U1121: a missing reference this play remembers (a substitute's opening) answers before any fetch too.
                    val referenceFirst = !waitForOpening && !referenceInHand(context, youtubeId, target.title) ||
                        noReferenceRemembered(youtubeId, manual)
                    val candidateDeferred = if (referenceFirst) null else async { candidateFetch(context, stream, epoch, keepOpening = unalignedWords != null, onOpeningFull = onOpeningFull) }
                    val reference = referenceFeatures(
                        context,
                        youtubeId,
                        target.title,
                        manual,
                        waitForOpening,
                    )
                    if (reference is Reference.Missing) {
                        candidateDeferred?.cancel()
                        if (referenceFirst) TrackLog.d(TAG, "hq-verify: $youtubeId skipped fetch, no reference yet", youtubeId)
                        return@coroutineScope Outcome.NoReference(reference.reason)
                    }
                    val candidate = when (val fetched = (candidateDeferred ?: async { candidateFetch(context, stream, epoch, keepOpening = unalignedWords != null, onOpeningFull = onOpeningFull) }).await()) {
                        is CandidateFetch.Ready -> fetched.value
                        is CandidateFetch.RateLimited -> {
                            if (recordRateLimit) {
                                notePendingRateLimit(
                                    context,
                                    youtubeId,
                                    target,
                                    stream,
                                    fetched,
                                    manual,
                                )
                            }
                            logVerdict(target.title, sourceName, 0, 0L, accepted = false, about = youtubeId, measured = false, why = "rate-limited")
                            return@coroutineScope Outcome.Unavailable()
                        }
                        CandidateFetch.Abandoned -> {
                            return@coroutineScope Outcome.Abandoned
                        }
                        CandidateFetch.Failed, CandidateFetch.TimedOut -> {
                            logVerdict(target.title, sourceName, 0, 0L, accepted = false, about = youtubeId, measured = false, why = "fetch-failed")
                            return@coroutineScope Outcome.Unavailable(transient = true, downloadTimedOut = fetched == CandidateFetch.TimedOut)
                        }
                    }
                    // A head that stops short of the window while the reference
                    // has the full one is not a shorter answer: comparing it
                    // would read as a poor match and could be stored as a
                    // rejection. It is merely unmeasurable. When both are short
                    // (a genuinely short track), they are still comparable.
                    val referenceFeatures = (reference as Reference.Ready).features
                    val referenceComplete =
                        HqReferenceCache.completeEnough(referenceFeatures, COMPARE_SECONDS)
                    val candidateComplete =
                        HqReferenceCache.completeEnough(candidate.features, COMPARE_SECONDS)
                    if (referenceComplete && !candidateComplete) {
                        logVerdict(
                            target.title,
                            sourceName,
                            0,
                            0L,
                            accepted = false,
                            about = youtubeId,
                            reference = "wav",
                            candidate = "file",
                            bytes = candidate.bytes,
                            measured = false,
                        )
                        // [KO] OPT1: a stall throws before here, so a short head is this row's own
                        // end; the +61 s retry would download the same bytes again.
                        UnmeasuredMemory.note(sourceId, trackId, "incomplete head", restSource = false)
                        return@coroutineScope Outcome.Unavailable(transient = true)
                    }
                    // [KO] violin: a "320 kbps" row whose file is a 96 kbps one is a downgrade wearing a badge.
                    if (KoThinRendition.thin(stream.format, stream.durationSec ?: target.durationSec, candidate.totalBytes)) {
                        logVerdict(target.title, sourceName, 0, 0L, accepted = false, about = youtubeId, measured = false, why = "thin file ${candidate.totalBytes} B")
                        UnmeasuredMemory.note(sourceId, trackId, "thin file", restSource = false)
                        return@coroutineScope Outcome.Unavailable()
                    }
                    val alignStarted = System.nanoTime()
                    val aligned = runCatching {
                        ChromaAlignment.align(
                            referenceFeatures,
                            candidate.features,
                            videoComplete = false,
                        )
                    }
                    val result = aligned.getOrNull()
                    val alignMs = millisSince(alignStarted)
                    if (result == null) {
                        // The aligner failed rather than finding a poor match;
                        // that says nothing about the candidate, so it must not
                        // become a stored rejection.
                        logVerdict(target.title, sourceName, 0, 0L, accepted = false, about = youtubeId, measured = false)
                        // [KO] HQ6: say why the aligner gave no answer (too short, silent, no path, chance).
                        TrackLog.i(TAG, "hq-verify: '${target.title}' $sourceName no alignment (${ChromaAlignment.lastVerdict})", youtubeId)
                        logTiming(youtubeId, candidate, alignMs)
                        // [KO] OPT2: a row offered on a doubted name, refused on the figures of two
                        // full openings, is measured as another song: stored so no later run fetches it.
                        if (KoUnverifiedRows.refusalStands(
                                unverified = KoUnverifiedRows.contains(sourceId, trackId),
                                referenceComplete = referenceComplete,
                                candidateComplete = candidateComplete,
                                alignerRan = aligned.isSuccess,
                                alignerVerdict = ChromaAlignment.lastVerdict,
                            ) && !trackId.isNullOrBlank()
                        ) {
                            TrackLog.i(TAG, "hq-verify: '${target.title}' $sourceName doubted row refused by sound; stored", youtubeId)
                            reject(context, youtubeId, sourceId, trackId)
                            return@coroutineScope Outcome.Mismatch
                        }
                        // [KO] unaligned-words: no figures to refuse on; a doubted row's full opening is asked its words.
                        if (unalignedWords != null && !trackId.isNullOrBlank() &&
                            KoUnverifiedRows.wordsDecide(KoUnverifiedRows.contains(sourceId, trackId), referenceComplete, candidateComplete)
                        ) {
                            val heard = heardWords(youtubeId, unalignedWords, candidate.opening, offsetMs = 0L, rate = 1.0, unaligned = true, ahead = early?.take(candidate.opening))
                            if (heard?.verdict == KoVersionGuard.Words.DIFFERENT) {
                                TrackLog.i(TAG, "hq-verify: '${target.title}' $sourceName doubted row with no alignment refused by words; stored", youtubeId)
                                reject(context, youtubeId, sourceId, trackId)
                                return@coroutineScope Outcome.Mismatch
                            }
                        }
                        // [KO] OPT1: only two full openings give the same null again; a partial
                        // reference may still fill in, so that pair is asked again.
                        if (referenceComplete && candidateComplete) {
                            UnmeasuredMemory.note(sourceId, trackId, "no alignment", restSource = false)
                        }
                        return@coroutineScope Outcome.Unavailable(transient = true)
                    }
                    val match = result.matchPercent
                    val offset = result.map.map(0L)
                    val rate = result.rate
                    val verdict = HqMatchPolicy.verdict(match, offset, rate)
                    // [KO] NR2b-1: a bent match is another edit that one offset cannot carry. Left
                    // unmeasured for this run (no swap, nothing stored, no words asked), never refused.
                    if (KoHqWarp.bent(verdict.accepted, result)) {
                        logVerdict(
                            target.title, sourceName, match, offset, accepted = false, about = youtubeId,
                            reference = "wav", candidate = "file", bytes = candidate.bytes, measured = false,
                        )
                        logTiming(youtubeId, candidate, alignMs)
                        TrackLog.i(TAG, "hq-verify: '${target.title}' $sourceName bent match (${ChromaAlignment.lastVerdict}); not stored", youtubeId)
                        sourceId?.let(SourceResolver.SourceCooldown::measured)
                        UnmeasuredMemory.note(sourceId, trackId, "bent match", restSource = false)
                        return@coroutineScope Outcome.Unavailable()
                    }
                    // [KO] The same chords and the same lyrics by someone else: another recording.
                    if (verdict.accepted && otherRecording(referenceFeatures, candidate.features, HqQuality.tierOf(stream.format), youtubeId, sourceName)) {
                        logVerdict(
                            target.title, sourceName, match, offset, accepted = false, about = youtubeId,
                            reference = "wav", candidate = "file", bytes = candidate.bytes, why = "another recording",
                        )
                        sourceId?.let(SourceResolver.SourceCooldown::measured)
                        if (HqVerifyPolicy.shouldPersistRejection(referenceAvailable = referenceComplete && candidateComplete, accepted = false)) {
                            reject(context, youtubeId, sourceId, trackId)
                        }
                        return@coroutineScope Outcome.Mismatch
                    }
                    // [KO] Only a chroma match is worth hearing; a refusal stands without it.
                    val words = if (youtubeWords != null && verdict.accepted) {
                        heardWords(youtubeId, youtubeWords, candidate.opening, offset, rate, ahead = early?.take(candidate.opening))
                    } else {
                        null
                    }
                    val decision = KoVersionGuard.decide(verdict.accepted, needsWords, words)
                    logVerdict(
                        target.title,
                        sourceName,
                        match,
                        offset,
                        decision == KoVersionGuard.Decision.ACCEPT,
                        about = youtubeId,
                        reference = "wav",
                        candidate = "file",
                        bytes = candidate.bytes,
                        measured = decision != KoVersionGuard.Decision.UNMEASURED,
                    )
                    logTiming(youtubeId, candidate, alignMs)
                    // Downloaded and compared: the source is measurable, whatever the verdict.
                    sourceId?.let(SourceResolver.SourceCooldown::measured)
                    // The words could not be heard this time: says nothing about the candidate.
                    if (decision == KoVersionGuard.Decision.UNMEASURED) {
                        return@coroutineScope Outcome.Unavailable(transient = true)
                    }
                    // [KO] violin: accepted on the sound, yet its words were not heard to be the song's.
                    if (nameless && decision == KoVersionGuard.Decision.ACCEPT && !KoVersionGuard.namelessStands(words)) {
                        TrackLog.i(TAG, "hq-verify: '${target.title}' $sourceName credited to nobody, words not settled; stays on YouTube", youtubeId)
                        UnmeasuredMemory.note(sourceId, trackId, "nameless words", restSource = false)
                        return@coroutineScope Outcome.Unavailable()
                    }
                    if (decision == KoVersionGuard.Decision.REJECT) {
                        // [KO] RG2-1: an unasked "different" skips the swap for this run and
                        // stores nothing; a false one must not delete a good lossless copy.
                        if (!KoVersionGuard.persistsRefusal(verdict.accepted, needsWords, words)) {
                            if (unaskedDifferent.size >= MAX_NO_REFERENCE) unaskedDifferent.clear()
                            unaskedDifferent.add(key)
                            TrackLog.i(
                                TAG,
                                "hq-verify words: different (unasked) '${target.title}' $sourceName " +
                                    "shared=${words?.shared}/${words?.referenceWords}:${words?.candidateWords} " +
                                    "window=${words?.windowMs}ms; skipped this run, nothing stored",
                                youtubeId,
                            )
                            return@coroutineScope Outcome.Mismatch
                        }
                        if (HqVerifyPolicy.shouldPersistRejection(
                                referenceAvailable = referenceComplete && candidateComplete,
                                accepted = false,
                            )
                        ) {
                            reject(context, youtubeId, sourceId, trackId)
                        }
                        return@coroutineScope Outcome.Mismatch
                    }
                    val tier = HqQuality.tierOf(stream.format)
                    val verified = HqVerificationStore.Verified(
                        offsetMs = offset,
                        rate = rate,
                        matchPercent = match,
                        tier = tier,
                        sourceTitle = stream.trackTitle,
                        sourceArtist = stream.trackArtist,
                        // Only a comparison that settled it; a few seconds of
                        // words accept this play and are asked again.
                        wordsChecked = KoVersionGuard.settles(words),
                        // [KO] No other version in this row's search: a cached copy of it owes no hearing.
                        // [KO] violin: a row admitted on a doubted credit still owes its words before the library may fetch it.
                        guardSeen = !needsWords && !KoUnverifiedRows.contains(sourceId, trackId),
                        printChecked = true,
                    )
                    HqVerificationStore.put(context, youtubeId, sourceId, trackId, verified)
                    // [KO] RG1-4: count a doubted pair's hearing that did not settle it.
                    if (needsWords && !verified.wordsChecked) {
                        if (riskyUnsettledHearings.size >= MAX_NO_REFERENCE) riskyUnsettledHearings.clear()
                        riskyUnsettledHearings.merge(key, 1) { was, added -> was + added }
                    } else {
                        riskyUnsettledHearings.remove(key)
                    }
                    pendingRateLimits.remove(youtubeId)
                    // A downloaded or pre-saved copy may now be replaceable with
                    // this newly proved rung, even if it was already high quality.
                    HqLibraryUpgrade.onVerified(context)
                    // [KO] UPG-7: the swap of this exact stream may now start from this head.
                    val heldHead = candidate.held
                    if (heldHead != null && KoVerifiedHead.accept(heldHead, youtubeId)) {
                        TrackLog.d(TAG, "hq-verify: kept head ${heldHead.bytes}/${heldHead.totalBytes} bytes for the swap", youtubeId)
                    }
                    Outcome.Verified(verified)
                }
            }
        } finally {
            // The entry only has to live as long as the work it serialises.
            // Keeping every pair for the session was a slow leak on a long
            // queue; a caller already waiting keeps its reference, so removing
            // it cannot let a second decode of this pair start alongside that
            // one. At worst a third caller arriving after the wait starts a
            // fresh lock, and the verdict cache still answers it.
            locks.remove(key, lock)
            earlyHearing?.close() // [KO] UPG-5: an answer the verify did not read is dropped
            KoVerifiedHead.dropPending(stream.url) // [KO] UPG-7: a head this check did not accept is deleted
        }
    }

    private fun Outcome.verifiedOrNull(): HqVerificationStore.Verified? =
        (this as? Outcome.Verified)?.value

    /**
     * Whether this attempt has used the one retry a pending entry grants.
     *
     * A retry is only consumed by an answer that actually settles the question:
     * a measured verdict, a second 429, or a refusal that cannot fix itself.
     * The play changing ([Outcome.Abandoned]), a host still resting
     * ([Outcome.Deferred]) and a transient reference/decode/alignment failure
     * all leave the entry for the next event — otherwise a screen-off head
     * timeout or a busy decoder would silently cancel the one retry without the
     * candidate ever being measured.
     *
     * [transientAttempts] is the number of transient attempts spent including
     * this one. A permanent reference failure can look transient forever (the
     * WAV path reports every null as [NoReferenceReason.DECODE_FAILED]), so
     * after [MAX_PENDING_TRANSIENT_ATTEMPTS] the entry is settled rather than
     * downloading and decoding the same candidate on every playback event.
     */
    internal fun Outcome?.settlesPendingRetry(transientAttempts: Int = 0): Boolean = when (this) {
        null -> true
        is Outcome.Abandoned, is Outcome.Deferred -> false
        is Outcome.NoReference ->
            !reason.transient || transientAttempts >= MAX_PENDING_TRANSIENT_ATTEMPTS
        is Outcome.Unavailable ->
            !transient || transientAttempts >= MAX_PENDING_TRANSIENT_ATTEMPTS
        else -> true
    }

    /** Whether this outcome spends one of the bounded transient retries. */
    internal fun Outcome?.countsTowardsTransientRetryBudget(): Boolean = when (this) {
        is Outcome.NoReference -> reason.transient
        is Outcome.Unavailable -> transient
        else -> false
    }

    /** Remembers a 429-unmeasured song so a later event can ask once more. */
    private fun notePendingRateLimit(
        context: Context,
        youtubeId: String,
        target: TrackMatcher.Target,
        stream: SourceStream,
        limited: CandidateFetch.RateLimited,
        manual: Boolean,
    ) {
        if (pendingRateLimits.size >= MAX_PENDING_RATE_LIMITS) {
            pendingRateLimits.keys.firstOrNull()?.let { pendingRateLimits.remove(it) }
        }
        pendingRateLimits[youtubeId] = PendingRateLimit(
            context = context.applicationContext ?: context,
            youtubeId = youtubeId,
            target = target,
            stream = stream,
            host = limited.host,
            manual = manual,
        )
        TrackLog.d(
            TAG,
            "decode: hq-verify '${target.title}' will be retried after " +
                "${limited.restMs / 1_000}s rest",
            youtubeId,
        )
    }

    /**
     * Re-asks every pending song whose host has finished resting.
     *
     * Called only from playback events and verification requests, never from a
     * timer. The entry is kept when the attempt was abandoned because the play
     * changed, when the host is still resting, or when the reference/candidate
     * failed for a transient reason; a verified answer, a measured mismatch, a
     * permanent refusal or a second 429 all consume the one retry. The host's
     * rest is re-checked before every attempt because the previous song in this
     * loop may have just been refused and rested it.
     */
    private fun retryPendingRateLimits(exceptYoutubeId: String? = null) {
        val due = pendingRateLimits.values.filter {
            it.youtubeId != exceptYoutubeId &&
                HqHostTracker.restRemainingMs(it.host) <= 0L
        }
        if (due.isEmpty()) return
        if (!pendingRetryRunning.compareAndSet(false, true)) return
        pendingRetryScope.launch {
            try {
                for (pending in due) {
                    // The snapshot above is one moment in time. A retry earlier
                    // in this loop can have just got 429 and extended the host's
                    // rest, so check again before asking the same server.
                    if (HqHostTracker.restRemainingMs(pending.host) > 0L) continue
                    // A concurrent success may already have answered this song.
                    if (pendingRateLimits[pending.youtubeId] !== pending) continue
                    TrackLog.d(
                        TAG,
                        "decode: hq-verify retrying '${pending.target.title}' after host rest",
                        pending.youtubeId,
                    )
                    val outcome = try {
                        verifyOutcome(
                            pending.context,
                            pending.youtubeId,
                            pending.target,
                            pending.stream,
                            pending.manual,
                            recordRateLimit = false,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failed: Exception) {
                        TrackLog.d(
                            TAG,
                            "decode: hq-verify retry failed for ${pending.youtubeId}: ${failed.message}",
                            pending.youtubeId,
                        )
                        null
                    }
                    // An abandoned play, a still-resting host and a transient
                    // reference/decode failure keep the entry: none of them
                    // actually got the one retry. A second 429, a measured
                    // answer or a permanent refusal settles it and must not be
                    // downloaded and decoded again on every later event.
                    // Transient failures are bounded, because a permanent
                    // missing reference also arrives as DECODE_FAILED.
                    val transientAttempts = pending.transientAttempts +
                        if (outcome.countsTowardsTransientRetryBudget()) 1 else 0
                    if (outcome.settlesPendingRetry(transientAttempts)) {
                        if (!outcome.settlesPendingRetry()) {
                            TrackLog.d(
                                TAG,
                                "decode: hq-verify giving up on '${pending.target.title}' " +
                                    "after $transientAttempts transient attempts",
                                pending.youtubeId,
                            )
                        }
                        pendingRateLimits.remove(pending.youtubeId, pending)
                    } else if (transientAttempts != pending.transientAttempts) {
                        pendingRateLimits.replace(
                            pending.youtubeId,
                            pending,
                            pending.copy(transientAttempts = transientAttempts),
                        )
                    }
                }
            } finally {
                pendingRetryRunning.set(false)
            }
        }
    }

    /**
     * The next playback event makes every remembered missing reference stale.
     *
     * A failure belongs to the attempt that met it — a slow head, a decoder
     * that was busy — not to the recording or to the next time the track is
     * played. Clearing here is what makes the next play try again without a
     * ten-minute timer. It is also the event that wakes a song left unmeasured
     * by a 429 once its host has rested.
     */
    fun onPlaybackStarted(startingIds: Set<String>? = null) {
        noReference.clear()
        playbackEpoch.getAndSet(PlaybackEpoch()).changed.complete(Unit)
        KoVerifiedHead.detachAll(startingIds).takeIf { it.isNotEmpty() }?.let { stale -> // [KO] UPG-7: the old track's heads; one proved ahead for the starting song stays
            pendingRetryScope.launch { stale.forEach { it.delete() } }
        }
        retryPendingRateLimits()
    }

    /** What the sound comparison says about a file already on the device. */
    sealed interface DownloadedSound {
        /**
         * [cached] is true when this is the stored verdict for the source/track
         * pair rather than a fresh decode of the file in hand. The health check
         * still runs its runtime and arrangement checks for a cached answer:
         * the pair may be right while the bytes on disk are not.
         */
        data class Accepted(
            val verified: HqVerificationStore.Verified,
            val cached: Boolean = false,
        ) : DownloadedSound
        data object Rejected : DownloadedSound
        data object Unavailable : DownloadedSound
    }

    /**
     * Compares a downloaded file with the YouTube song version.
     *
     * The reference is the same opening [verify] uses, so a downloaded file is
     * held to the same standard as a stream candidate: a cover, a live take or
     * another arrangement is refused. A verdict already stored for the pair is
     * returned without decoding when [allowCached] is true, and a rejection is
     * remembered for the same reason. [Unavailable] means the question could not
     * be answered — no reference, screen off, unreadable file — and must never
     * be treated as a rejection: deleting a file because the network was down
     * would be worse than leaving it alone.
     *
     * The file is decoded as a stream, ninety seconds at a time, never loaded
     * whole. Nothing here polls or schedules itself; the playback health check
     * calls it once for the file it is about to play.
     */
    suspend fun verifyDownloaded(
        context: Context,
        youtubeId: String,
        uri: String,
        sourceConfigId: String?,
        trackId: String?,
        tier: HqTier?,
        /**
         * Whether a stored source/track verdict may answer without decoding.
         * True only for a file already known to be the recording; an
         * unverified file must be heard before it can be promoted.
         */
        allowCached: Boolean = true,
        /** [KO] False for a file whose sound is another id's by design: its recording is not this one's. */
        sameRecording: Boolean = true,
    ): DownloadedSound = withContext(Dispatchers.IO) {
        if (youtubeId.isBlank() || uri.isBlank()) return@withContext DownloadedSound.Unavailable
        if (SourceTrackKeys.parse(youtubeId) != null) {
            return@withContext DownloadedSound.Accepted(
                HqVerificationStore.Verified(0L, 1.0, 100, HqTier.NORMAL),
            )
        }
        if (allowCached) {
            HqVerificationStore.get(context, youtubeId, sourceConfigId, trackId)?.takeIf { it.printChecked }?.let {
                return@withContext DownloadedSound.Accepted(it, cached = true)
            }
        }
        if (sourceConfigId != null && HqVerificationStore.isRejected(context, youtubeId, sourceConfigId, trackId)) {
            return@withContext DownloadedSound.Rejected
        }
        if (KoHqWarp.fileNoted(youtubeId, uri)) return@withContext DownloadedSound.Unavailable // [KO] NR2b-1: measured bent this run
        val key = "download\u0001$youtubeId\u0001${sourceConfigId.orEmpty()}\u0001${trackId.orEmpty()}"
        val lock = locks.getOrPut(key) { Mutex() }
        try {
            return@withContext lock.withLock {
                coroutineScope {
                    if (allowCached) {
                        HqVerificationStore.get(context, youtubeId, sourceConfigId, trackId)?.takeIf { it.printChecked }?.let {
                            return@coroutineScope DownloadedSound.Accepted(it, cached = true)
                        }
                    }
                    if (sourceConfigId != null &&
                        HqVerificationStore.isRejected(context, youtubeId, sourceConfigId, trackId)
                    ) {
                        return@coroutineScope DownloadedSound.Rejected
                    }
                    val candidateDeferred = async { localCandidateFeatures(context, uri) }
                    val reference = (referenceFeatures(context, youtubeId, "downloaded file", manual = false)
                        as? Reference.Ready)?.features
                    if (reference == null) {
                        candidateDeferred.cancel()
                        return@coroutineScope DownloadedSound.Unavailable
                    }
                    val candidate = candidateDeferred.await()
                        ?: return@coroutineScope DownloadedSound.Unavailable
                    // The same bar the stream path applies: a head that stopped
                    // short of the window is not a shorter recording, and a low
                    // match from it must not become a stored rejection. Only a
                    // measured, complete pair can condemn a file on disk.
                    val referenceComplete =
                        HqReferenceCache.completeEnough(reference, COMPARE_SECONDS)
                    val candidateComplete =
                        HqReferenceCache.completeEnough(candidate, COMPARE_SECONDS)
                    if (referenceComplete && !candidateComplete) {
                        logVerdict(
                            title = "downloaded file",
                            sourceName = "download",
                            match = 0,
                            offset = 0L,
                            accepted = false,
                            about = youtubeId,
                            measured = false,
                        )
                        return@coroutineScope DownloadedSound.Unavailable
                    }
                    val result = runCatching {
                        ChromaAlignment.align(reference, candidate, videoComplete = false)
                    }.getOrNull()
                    // [KO] Full openings of two recordings: a cover on the same chords, or a file the aligner could not even place.
                    if (sameRecording && referenceComplete && candidateComplete &&
                        otherRecording(reference, candidate, tier, youtubeId, "download")
                    ) {
                        logVerdict(
                            "downloaded file", "download", result?.matchPercent ?: 0, 0L, accepted = false,
                            about = youtubeId, why = "another recording",
                        )
                        if (!sourceConfigId.isNullOrBlank() && !trackId.isNullOrBlank()) {
                            HqVerificationStore.reject(context, youtubeId, sourceConfigId, trackId)
                        }
                        return@coroutineScope DownloadedSound.Rejected
                    }
                    if (result == null) return@coroutineScope DownloadedSound.Unavailable
                    val match = result.matchPercent ?: 0
                    val offset = result.map?.map(0L) ?: 0L
                    val rate = result.rate ?: 1.0
                    val verdict = HqMatchPolicy.verdict(match, offset, rate)
                    // [KO] NR2b-1: bent — no verdict to store and nothing to condemn; the file's
                    // length and names still face the health check as for any unheard file.
                    if (KoHqWarp.bent(verdict.accepted, result)) {
                        logVerdict("downloaded file", "download", match, offset, accepted = false, about = youtubeId, measured = false)
                        TrackLog.i(TAG, "hq-verify: downloaded file bent match (${ChromaAlignment.lastVerdict}); not stored", youtubeId)
                        KoHqWarp.noteFile(youtubeId, uri)
                        return@coroutineScope DownloadedSound.Unavailable
                    }
                    logVerdict(
                        title = "downloaded file",
                        sourceName = "download",
                        match = match,
                        offset = offset,
                        accepted = verdict.accepted,
                        about = youtubeId,
                    )
                    if (!verdict.accepted) {
                        if (!sourceConfigId.isNullOrBlank() && !trackId.isNullOrBlank() &&
                            HqVerifyPolicy.shouldPersistRejection(
                                referenceAvailable = referenceComplete && candidateComplete,
                                accepted = verdict.accepted,
                            )
                        ) {
                            HqVerificationStore.reject(context, youtubeId, sourceConfigId, trackId)
                        }
                        return@coroutineScope DownloadedSound.Rejected
                    }
                    val measured = HqVerificationStore.Verified(
                        offsetMs = offset,
                        rate = rate,
                        matchPercent = match,
                        tier = tier ?: HqTier.NORMAL,
                        printChecked = true,
                    )
                    // The only map between this file's clock and YouTube's; a kept verdict
                    // stays for its source names (11-06 MUny_GDYIDM: measured, then no map).
                    if (!sourceConfigId.isNullOrBlank() && !trackId.isNullOrBlank()) {
                        val kept = HqVerificationStore.get(context, youtubeId, sourceConfigId, trackId)
                        if (kept == null || !kept.printChecked) {
                            HqVerificationStore.put(context, youtubeId, sourceConfigId, trackId, kept?.copy(printChecked = true) ?: measured)
                        }
                    }
                    DownloadedSound.Accepted(measured)
                }
            }
        } finally {
            locks.remove(key, lock)
        }
    }

    /**
     * [KO] Whether two full openings are two recordings of the song ([KoRecordingPrint]).
     * An Atmos mix is the same performance mixed again, and is not asked.
     */
    private fun otherRecording(
        reference: ChromaAlignment.Features,
        candidate: ChromaAlignment.Features,
        tier: HqTier?,
        youtubeId: String,
        what: String,
    ): Boolean {
        if (tier == HqTier.DOLBY_ATMOS) return false
        val (sound, figures) = KoRecordingPrint.measure(reference.print, candidate.print)
        TrackLog.i(TAG, "hq-verify recording: $what ${sound.name.lowercase()} differs=$figures", youtubeId)
        return sound == KoRecordingPrint.Sound.DIFFERENT
    }

    /** The downloaded file's opening, read through the same extractor as a stream. */
    private suspend fun localCandidateFeatures(
        context: Context,
        uri: String,
    ): ChromaAlignment.Features? {
        val song = Song(
            videoId = "",
            title = "",
            artist = "",
            thumbnailUrl = null,
            localUri = uri,
        )
        val source = VersionAudioAligner.openDataSource(context, song) ?: return null
        return try {
            val coroutine = currentCoroutineContext()
            featuresOf(source, abort = { !coroutine.isActive })
        } finally {
            runCatching { source.close() }
        }
    }

    /**
     * [KO] The candidate's opening heard once by Groq (Deepgram's Whisper when Groq has no key), in the language the YouTube
     * copy was heard in, and compared word for word with it ([KoVersionGuard.compareWords]).
     * Null when nothing usable came back: the caller then leaves the pair unmeasured.
     * Counts only on the log line, never the words.
     */
    private suspend fun heardWords(
        youtubeId: String,
        youtube: SongHearing.Saved,
        opening: KoOpeningClip?,
        offsetMs: Long,
        rate: Double,
        /** [KO] unaligned-words: no measured offset; [KoUnverifiedRows.unalignedWords] tries the shifts. */
        unaligned: Boolean = false,
        /** [KO] UPG-5: this very clip's answer, asked while the decode ran; null hears it now. */
        ahead: Deferred<EngineAnswer?>? = null,
    ): KoVersionGuard.WordsCheck? {
        val clip = opening ?: return null
        val waitStarted = System.currentTimeMillis()
        val reply = (
            if (ahead != null) {
                ahead.await()
            } else {
                val wav = clip.wav() ?: return null
                askEngine(youtube, wav)
            }
            ) ?: return null
        val answer = reply.answer
        val engine = reply.engine
        // [KO] UPG-5: an early answer says how long the verify still waited for it.
        val early = if (ahead != null) " early=yes waited=${System.currentTimeMillis() - waitStarted}ms" else ""
        val heard = answer.words
        val http = answer.httpCode
        if (heard == null || http == null || http !in 200..299) {
            TrackLog.i(
                TAG,
                "hq-verify words: no answer http=${http ?: "-"} kb=${reply.kb} " +
                    "send=${reply.sendMs}ms engine=${engine.name.lowercase()}$early",
                youtubeId,
            )
            return null
        }
        val reference = youtube.words.map { LyricsWordAlign.Heard(it.t, it.s, it.e) }
        fun compare(shiftMs: Long, pace: Double) = KoVersionGuard.compareWords(
            reference = reference,
            referenceUntilMs = (youtube.seconds * 1000).toLong(),
            candidate = heard,
            candidateUntilMs = clip.durationMs,
            offsetMs = shiftMs,
            rate = pace,
        )
        val check = if (unaligned) KoUnverifiedRows.unalignedWords { compare(it, 1.0) } else compare(offsetMs, rate).let(KoVersionGuard::judged)
        TrackLog.i(
            TAG,
            "hq-verify words: ${check.verdict.name.lowercase()} youtube=${check.referenceWords} " +
                "candidate=${check.candidateWords} shared=${check.shared} window=${check.windowMs}ms " +
                "lang=${youtube.language} kb=${reply.kb} send=${reply.sendMs}ms " +
                "engine=${engine.name.lowercase()}" + (if (unaligned) " aligned=no" else "") + early,
            youtubeId,
        )
        return check
    }

    /** [KO] UPG-5: one engine answer for a clip, and what the log line says about the send. */
    private class EngineAnswer(
        val answer: Deepgram.Answer,
        val engine: KoVersionGuard.Hearer,
        val kb: Int,
        val sendMs: Long,
    )

    /** [KO] UPG-5: the clip sent once to [wordsHearer], in the language the YouTube copy was heard in. */
    private suspend fun askEngine(youtube: SongHearing.Saved, wav: ByteArray): EngineAnswer? {
        val asked = System.currentTimeMillis()
        val engine = wordsHearer()
        val answer = when (engine) {
            KoVersionGuard.Hearer.GROQ ->
                SongHearing.groqWithResend { GroqWhisper.listen(wav, youtube.language, "audio/wav") }
            // The model and language the song check heard the YouTube copy with.
            KoVersionGuard.Hearer.DEEPGRAM ->
                Deepgram.listen(wav, youtube.language, Deepgram.MODEL_WHISPER, "audio/wav")
            KoVersionGuard.Hearer.NONE -> return null
        }
        return EngineAnswer(answer, engine, wav.size / 1024, System.currentTimeMillis() - asked)
    }

    /** [KO] Who hears a candidate for the words check right now (keys can change in settings). */
    private fun wordsHearer(): KoVersionGuard.Hearer =
        KoVersionGuard.hearer(GroqWhisper.apiKey, Deepgram.usable)

    /** [KO] Songs whose "no engine to hear the candidate" line was written in this run: once each. */
    private val noHearerLogged = ConcurrentHashMap.newKeySet<String>()

    /** [KO] Hearings of one cached copy spent in this run without an answer, by pair key. */
    private val cachedCopyAttempts = ConcurrentHashMap<String, Int>()

    /** [KO] The row [auditCachedCopy] was last asked about: one play asks once, however often it is called. */
    @Volatile
    private var auditedCopyOf: String? = null

    private fun owesCachedWords(verified: HqVerificationStore.Verified, key: String): Boolean =
        KoVersionGuard.cachedCopyOwesWords(
            wordsChecked = verified.wordsChecked,
            guardSeen = verified.guardSeen,
            attempts = cachedCopyAttempts[key] ?: 0,
            maxAttempts = MAX_PENDING_TRANSIENT_ATTEMPTS,
        )

    /**
     * [KO] The words check a copy already in the cache still owes.
     *
     * A swap made before the words were compared (11-13 Despacito, the remix at
     * match=96%) left a whole copy under the upgrade key and a stored verdict
     * nothing questions: a plain play opens the copy with no search, so its row
     * is never marked risky and [verifyOutcome] is never asked. Called for the
     * sounding row every time a better copy is looked for (first sound, every
     * progress sample); only the first call of a play does anything, and it
     * returns at once. Off the
     * caller's thread it finds the stored pair that wrote the copy; a pair with
     * either mark ends there. Otherwise the copy's own opening is read off the
     * disk, heard once and compared with the words kept of the YouTube copy
     * through the stored offset and rate. Other words refuse the row ([reject]
     * drops the copy, so the next open is YouTube's); settled words mark the
     * verdict and no later play asks. Without an engine key or kept words
     * nothing is read; a hearing that brought no answer is repeated on a later
     * play, [MAX_PENDING_TRANSIENT_ATTEMPTS] times a run at most.
     */
    fun auditCachedCopy(context: Context, youtubeId: String, uri: android.net.Uri) {
        if (youtubeId.isBlank() || auditedCopyOf == youtubeId) return
        auditedCopyOf = youtubeId
        if (uri.scheme != "bitchord" || SourceTrackKeys.parse(youtubeId) != null) return
        val app = context.applicationContext ?: context
        pendingRetryScope.launch {
            try {
                hearCachedCopy(app, youtubeId, uri)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Exception) {
                TrackLog.d(TAG, "hq-verify cached copy: check failed for $youtubeId: ${failed.message}", youtubeId)
            }
        }
    }

    private suspend fun hearCachedCopy(context: Context, youtubeId: String, uri: android.net.Uri) {
        // A copy refused while it was the one playing could not be dropped then; this play no longer holds it.
        HqVerificationStore.rejectedRows(context, youtubeId).forEach { (source, track) ->
            runCatching { com.music.bitchord.playback.AudioCache.dropRefusedRenditions(youtubeId, source, track) }
        }
        for (entry in HqVerificationStore.entries(context)) {
            if (entry.youtubeId != youtubeId) continue
            val key = "$youtubeId\u0001${entry.sourceConfigId}\u0001${entry.trackId}"
            val owesWords = owesCachedWords(entry.verified, key)
            val owesPrint = !entry.verified.printChecked && key !in cachedCopyPrinted
            if (!owesWords && !owesPrint) continue
            val rendition = com.music.bitchord.playback.AudioCache
                .playedCopyWrittenBy(uri, entry.sourceConfigId, entry.trackId) ?: continue
            // A saved download is what sounds, not this copy; its own check is the download's.
            if (com.music.bitchord.download.Downloads.savedUri(context, youtubeId) != null) return
            // [KO] The copy's recording before its words: no engine, and other words are another recording anyway.
            if (owesPrint && !com.music.bitchord.data.settings.AppSettings.lowPower.value &&
                cachedCopyIsOtherRecording(context, entry, key) { com.music.bitchord.playback.AudioCache.renditionDataSource(uri, rendition) }
            ) return
            if (!owesWords) return
            // Neither costs anything to find missing, so neither spends a hearing.
            if (wordsHearer() == KoVersionGuard.Hearer.NONE) return
            val youtubeWords = SongHearing.keptYouTubeWords(context, youtubeId) ?: return
            // The verification's own lock for this pair: the two never write over each other.
            val lock = locks.getOrPut(key) { Mutex() }
            try {
                lock.withLock {
                    hearCachedCopyLocked(
                        context, youtubeId, entry.sourceConfigId, entry.trackId, key, youtubeWords, "cached copy",
                    ) { com.music.bitchord.playback.AudioCache.renditionDataSource(uri, rendition) }
                }
            } finally {
                locks.remove(key, lock)
            }
            return
        }
    }

    /** [KO] The pairs whose cached copy was asked its recording this run: once each, answered or not. */
    private val cachedCopyPrinted: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * [KO] The recording check a copy cached before it existed still owes
     * ([KoRecordingPrint]). True when the copy is another recording: its row is
     * refused and the copy dropped, as [hearCachedCopyLocked] does for other words.
     */
    private suspend fun cachedCopyIsOtherRecording(
        context: Context,
        entry: HqVerificationStore.Entry,
        key: String,
        open: () -> android.media.MediaDataSource?,
    ): Boolean {
        cachedCopyPrinted.add(key)
        val youtubeId = entry.youtubeId
        val lock = locks.getOrPut(key) { Mutex() }
        try {
            return lock.withLock {
                val reference = (referenceFeatures(context, youtubeId, "cached copy", manual = false) as? Reference.Ready)
                    ?.features ?: return@withLock false
                // Before the copy is decoded: a short reference answers nothing.
                if (!HqReferenceCache.completeEnough(reference, COMPARE_SECONDS)) return@withLock false
                val source = runCatching(open).getOrNull() ?: return@withLock false
                val coroutine = currentCoroutineContext()
                val candidate = try {
                    featuresOf(source, abort = { !coroutine.isActive })
                } finally {
                    runCatching { source.close() }
                } ?: return@withLock false
                if (!HqReferenceCache.completeEnough(candidate, COMPARE_SECONDS)) return@withLock false
                // Read again under the lock: a verification of this pair may have just answered.
                val stored = HqVerificationStore.get(context, youtubeId, entry.sourceConfigId, entry.trackId)
                if (stored == null || stored.printChecked) return@withLock false
                if (otherRecording(reference, candidate, stored.tier, youtubeId, "cached copy")) {
                    reject(context, youtubeId, entry.sourceConfigId, entry.trackId)
                    TrackLog.i(TAG, "hq-verify cached copy: another recording; row refused, cached copy dropped", youtubeId)
                    return@withLock true
                }
                HqVerificationStore.put(context, youtubeId, entry.sourceConfigId, entry.trackId, stored.copy(printChecked = true))
                false
            }
        } finally {
            locks.remove(key, lock)
        }
    }

    /**
     * [KO] The words check a saved download still owes. True when its words are
     * another recording's: the row is refused here and the caller condemns the file.
     *
     * [hearCachedCopy] leaves a saved file to the download's own check, and that
     * check answered from the stored pair verdict or from the chroma alone, so a
     * remix saved before the words were compared (11-13 Despacito, match=96%)
     * went on playing from the library. Asked by the download health check on
     * every play of the file, before its once-per-file answer: a pair with
     * either mark, or with no stored verdict, returns after one store read.
     * Otherwise the file's opening is heard once and judged as a cached copy's
     * is, under the same bound per run.
     */
    suspend fun savedCopyHasOtherWords(
        context: Context,
        youtubeId: String,
        uri: String,
        sourceConfigId: String?,
        trackId: String?,
    ): Boolean {
        if (sourceConfigId.isNullOrBlank() || trackId.isNullOrBlank() || uri.isBlank()) return false
        val key = "$youtubeId\u0001$sourceConfigId\u0001$trackId"
        val stored = HqVerificationStore.get(context, youtubeId, sourceConfigId, trackId) ?: return false
        if (!owesCachedWords(stored, key)) return false
        // Neither costs anything to find missing, so neither spends a hearing.
        if (wordsHearer() == KoVersionGuard.Hearer.NONE) return false
        val youtubeWords = SongHearing.keptYouTubeWords(context, youtubeId) ?: return false
        val file = Song(videoId = "", title = "", artist = "", thumbnailUrl = null, localUri = uri)
        val lock = locks.getOrPut(key) { Mutex() }
        return try {
            lock.withLock {
                hearCachedCopyLocked(
                    context, youtubeId, sourceConfigId, trackId, key, youtubeWords, "saved copy",
                ) { VersionAudioAligner.openDataSource(context, file) }
            } == KoVersionGuard.CachedCopy.REFUSE
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            // Not heard is not refused: the file stays and a later play asks again.
            TrackLog.d(TAG, "hq-verify saved copy: check failed for $youtubeId: ${failed.message}", youtubeId)
            false
        } finally {
            locks.remove(key, lock)
        }
    }

    /** One hearing of the copy [open] reads; null when the pair owed none. [what] names the copy on the log. */
    private suspend fun hearCachedCopyLocked(
        context: Context,
        youtubeId: String,
        sourceConfigId: String,
        trackId: String,
        key: String,
        youtubeWords: SongHearing.Saved,
        what: String,
        open: () -> android.media.MediaDataSource?,
    ): KoVersionGuard.CachedCopy? {
        // Read again under the lock: a verification of this pair may have just answered.
        val stored = HqVerificationStore.get(context, youtubeId, sourceConfigId, trackId) ?: return null
        if (!owesCachedWords(stored, key)) return null
        cachedCopyAttempts[key] = (cachedCopyAttempts[key] ?: 0) + 1
        val clip = KoOpeningClip(WORDS_SECONDS)
        val source = runCatching(open).getOrNull()
        val decoded = if (source == null) null else try {
            val coroutine = currentCoroutineContext()
            AudioDecoder.decodeMonoStream(
                source,
                0.0,
                WORDS_SECONDS,
                abort = { !coroutine.isActive },
                label = "hq-verify",
            ) { samples, rate, _ -> clip.push(samples, rate) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            TrackLog.d(TAG, "hq-verify $what: could not read it: ${e.message}", youtubeId)
            null
        } finally {
            runCatching { source.close() }
        }
        val words = if (decoded != null) {
            heardWords(youtubeId, youtubeWords, clip, stored.offsetMs, stored.rate)
        } else {
            null
        }
        // [KO] violin: a copy credited to nobody is settled only by the song's own words.
        val verdict = KoVersionGuard.cachedCopyVerdict(words).let {
            val unsettled = it == KoVersionGuard.CachedCopy.SETTLED && KoVersionGuard.namesNobody(stored.sourceArtist) &&
                !KoVersionGuard.namelessStands(words)
            if (unsettled) KoVersionGuard.CachedCopy.ASK_AGAIN else it
        }
        when (verdict) {
            KoVersionGuard.CachedCopy.REFUSE -> {
                cachedCopyAttempts.remove(key)
                reject(context, youtubeId, sourceConfigId, trackId)
                TrackLog.i(
                    TAG,
                    "hq-verify $what: other words than the YouTube copy; row refused, cached copy dropped",
                    youtubeId,
                )
            }
            KoVersionGuard.CachedCopy.SETTLED -> {
                cachedCopyAttempts.remove(key)
                HqVerificationStore.put(context, youtubeId, sourceConfigId, trackId, stored.copy(wordsChecked = true))
                TrackLog.i(TAG, "hq-verify $what: words settled; not asked again", youtubeId)
            }
            KoVersionGuard.CachedCopy.ASK_AGAIN ->
                TrackLog.d(TAG, "hq-verify $what: no words verdict; a later play asks again", youtubeId)
        }
        return verdict
    }

    /** The one line a verification leaves: the figure and the verdict, never lyrics text. */
    private fun logVerdict(
        title: String,
        sourceName: String,
        match: Int,
        offset: Long,
        accepted: Boolean,
        about: String? = null,
        reference: String? = null,
        candidate: String? = null,
        bytes: Long? = null,
        measured: Boolean = true,
        /** [KO] manifest-verify: why an exit before the comparison left it unmeasured. */
        why: String? = null,
    ) {
        TrackLog.i(
            TAG,
            "hq-verify: $title $sourceName match=$match% offset=$offset -> " +
                (if (accepted) "accepted" else if (measured) "rejected" else "unmeasured") +
                (reference?.let { " reference=$it" } ?: "") +
                (candidate?.let { " candidate=$it" } ?: "") +
                (bytes?.let { " bytes=$it" } ?: "") +
                (why?.let { " why=$it" } ?: ""),
            about,
        )
    }

    /**
     * The stage costs of one measured candidate, in milliseconds.
     *
     * Download and decode overlap, so the first two are each stage's own wall
     * time rather than a split of one total; chroma is the part of decode spent
     * building profiles. This is the line used to tell a slow edge from a slow
     * codec or aligner without guessing from the verdict.
     */
    private fun logTiming(youtubeId: String, candidate: Candidate, alignMs: Long) {
        TrackLog.i(
            TAG,
            "hq-verify timing: download=${candidate.downloadMs} head=${candidate.headMs} " +
                "decode=${candidate.decodeMs} chroma=${candidate.chromaMs} " +
                "align=$alignMs bytes=${candidate.bytes} read=${candidate.read}" +
                KoVerifyHeadUse.suffix(candidate.maxRead, candidate.audioMs), // [KO] UPG-8
            youtubeId,
        )
    }

    private fun reject(
        context: Context,
        youtubeId: String,
        sourceId: String,
        trackId: String?,
    ) {
        if (trackId.isNullOrBlank()) return
        HqVerificationStore.reject(context, youtubeId, sourceId, trackId)
        // [KO] The refusal used to be a line in the store only. A copy this row
        // had already filled (a swap made before the words were heard) stayed
        // whole under its upgrade key and was opened by every later play
        // without a resolve: the refused recording kept playing.
        runCatching { com.music.bitchord.playback.AudioCache.dropRefusedRenditions(youtubeId, sourceId, trackId) }
        // [KO] RG1-2: nor may its lapsed choice keep the lyrics on its clock after this play.
        runCatching { com.music.bitchord.playback.StreamChoice.onRowRefused(youtubeId, sourceId, trackId) }
    }

    /** Remembers a missing reference for the rest of this playback, with its cause. */
    private fun noteNoReference(youtubeId: String, reason: NoReferenceReason) {
        if (noReference.size >= MAX_NO_REFERENCE) noReference.clear()
        noReference[youtubeId] = reason
    }

    /** [KO] U1121: whether [referenceFeaturesUncached] will answer from [noReference] without reading anything. */
    private fun noReferenceRemembered(youtubeId: String, manual: Boolean): Boolean =
        !HqVerifyPolicy.shouldRetryMissingReference(manual) && noReference.containsKey(youtubeId)

    private fun logNoReference(title: String, youtubeId: String, reason: NoReferenceReason) {
        TrackLog.d(
            TAG,
            "hq-verify: '$title' no reference reason=${reason.wire}",
            youtubeId,
        )
    }

    /** The read's own refusal, as the reason this comparison reports. */
    private fun VideoAudio.SongWavRefusal.toNoReference(): NoReferenceReason = when (this) {
        VideoAudio.SongWavRefusal.NO_WAV -> NoReferenceReason.NO_WAV
        VideoAudio.SongWavRefusal.GATE_TIMEOUT -> NoReferenceReason.GATE_TIMEOUT
        VideoAudio.SongWavRefusal.DECODE -> NoReferenceReason.DECODE_FAILED
        VideoAudio.SongWavRefusal.TOO_SHORT -> NoReferenceReason.TOO_SHORT
    }

    /** A stored reference profile for [youtubeId], or null when there is none usable. */
    private fun diskReference(context: Context, youtubeId: String): ChromaAlignment.Features? {
        val file = referenceFile(context, youtubeId)
        if (!file.exists()) return null
        val features = runCatching {
            ChromaAlignment.Features.fromBytes(file.readBytes())
        }.getOrNull()
        if (features == null || !HqReferenceCache.completeEnough(features, COMPARE_SECONDS)) {
            runCatching { file.delete() }
            return null
        }
        file.setLastModified(System.currentTimeMillis())
        return features
    }

    /** Keeps [features] for the next session; a failed write is not worth failing the verification over. */
    private fun storeReference(context: Context, youtubeId: String, features: ChromaAlignment.Features) {
        runCatching {
            val dir = File(context.filesDir, REFERENCE_DIR)
            // [KO] U1121: true only the once the new directory is made; the old one goes with it.
            if (dir.mkdirs()) OLD_REFERENCE_DIRS.forEach { File(context.filesDir, it).deleteRecursively() }
            val file = referenceFile(context, youtubeId)
            val temporary = File(dir, file.name + ".tmp")
            temporary.writeBytes(features.toBytes())
            try {
                if (!temporary.renameTo(file)) {
                    file.delete()
                    temporary.renameTo(file)
                }
            } finally {
                temporary.delete()
            }
            val files = dir.listFiles { candidate -> candidate.name.endsWith(".bin") }.orEmpty()
            if (files.size > MAX_REFERENCE_FILES) {
                files.sortedBy { it.lastModified() }
                    .take(files.size - MAX_REFERENCE_FILES)
                    .forEach { it.delete() }
            }
        }.onFailure {
            TrackLog.d(TAG, "hq-verify: could not keep reference for $youtubeId: ${it.message}", youtubeId)
        }
    }

    private fun referenceFile(context: Context, youtubeId: String): File {
        val safe = youtubeId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            .ifBlank { "id" }
        return File(
            File(context.filesDir, REFERENCE_DIR),
            "$safe-${youtubeId.hashCode().toUInt()}.bin",
        )
    }

    /**
     * [KO] OPT1: whether [referenceFeatures] could answer without waiting for an opening:
     * a profile in memory or on disk, or a decoded opening at hand (the same test as
     * [referenceFeaturesUncached]'s no-wait refusal). Only a cheap pre-check; the
     * locked read still decides.
     */
    private fun referenceInHand(context: Context, youtubeId: String, title: String): Boolean =
        referenceCache.get(youtubeId) != null ||
            referenceFile(context, youtubeId).exists() ||
            VideoAudio.referenceReady(
                Song(videoId = youtubeId, title = title, artist = "", thumbnailUrl = null, isVideo = false),
                COMPARE_SECONDS,
            )

    /**
     * [KO] UPG-4: the next row's reference profile, made while the current
     * track plays so the verify at its first sound finds it in memory instead
     * of decoding ninety seconds at the gate first.
     *
     * The same [referenceFeatures] the verify asks (same window, same memory
     * and disk caches, same lock), at the decode gate's background priority.
     * Only from bytes already in hand ([referenceInHand]): nothing is fetched
     * for it, and with no opening on disk it does nothing. True when a profile
     * is in hand afterwards.
     */
    suspend fun prepareReferenceAhead(context: Context, youtubeId: String, title: String): Boolean {
        if (youtubeId.isBlank()) return false
        if (referenceCache.get(youtubeId) != null) return true
        if (!referenceInHand(context, youtubeId, title)) return false
        return withContext(Dispatchers.IO + AudioDecoder.aheadOfTime.asContextElement(true)) {
            referenceFeatures(context, youtubeId, title, manual = false, waitForOpening = false) is Reference.Ready
        }
    }

    /**
     * The YouTube song version's opening, from memory, disk or a local file.
     *
     * The memory cache answers a repeat within this run, the disk cache one
     * from an earlier run, and [referenceLocks] makes the first decode answer
     * for every candidate racing beside it. Only the wrapper touches the
     * caches; [referenceFeaturesUncached] is the one decode.
     */
    private suspend fun referenceFeatures(
        context: Context,
        youtubeId: String,
        title: String,
        manual: Boolean,
        waitForOpening: Boolean = true,
    ): Reference {
        referenceCache.get(youtubeId)?.let { return Reference.Ready(it) }
        val lock = referenceLocks.getOrPut(youtubeId) { Mutex() }
        try {
            return lock.withLock {
                referenceCache.get(youtubeId)?.let { return@withLock Reference.Ready(it) }
                diskReference(context, youtubeId)?.let { cached ->
                    referenceCache.put(youtubeId, cached)
                    noReference.remove(youtubeId)
                    return@withLock Reference.Ready(cached)
                }
                referenceFeaturesUncached(context, youtubeId, title, manual, waitForOpening)
            }
        } finally {
            referenceLocks.remove(youtubeId, lock)
        }
    }

    private suspend fun referenceFeaturesUncached(
        context: Context,
        youtubeId: String,
        title: String,
        manual: Boolean,
        waitForOpening: Boolean = true,
    ): Reference {
        if (HqVerifyPolicy.shouldRetryMissingReference(manual)) {
            noReference.remove(youtubeId)
        } else {
            noReference[youtubeId]?.let { remembered ->
                logNoReference(title, youtubeId, remembered)
                return Reference.Missing(remembered)
            }
        }
        // The song check already knows how to open this track and decode its
        // opening to a small WAV; using the same path avoids a second decoder
        // reading a container the extractor may only have a truncated head of.
        // [VideoAudio] keeps the WAV by song, so the lyrics check and this
        // measurement share one decode rather than paying for two.
        val song = Song(
            videoId = youtubeId,
            title = title,
            artist = "",
            thumbnailUrl = null,
            isVideo = false,
        )
        // A comparison that runs ahead of the play must not wait for its
        // opening: the wait spends the analysis head's whole timeout on bytes
        // that are not coming, then queues at the one-at-a-time gate, and the
        // play change kills it with nothing heard — 11-05 auto8b waited 24 s,
        // decoded zero audio, and reported "no reference reason=cancelled".
        // Waiting for the opening is the song check's job; a caller that can be
        // asked again (the read-ahead prefetch) only uses what is in hand.
        // Nothing is remembered here, so the next event asks again.
        if (!waitForOpening && !VideoAudio.referenceReady(song, COMPARE_SECONDS)) {
            logNoReference(title, youtubeId, NoReferenceReason.NO_WAV)
            return Reference.Missing(NoReferenceReason.NO_WAV)
        }
        var refusal: VideoAudio.SongWavRefusal? = null
        val opening = try {
            // [KO] U1121 VERIFY-2: the whole window only. The shorter opening an abandoned
            // read left let an acceptance measured on 15-80 s be stored for good, and a
            // 10-15 s one ended every attempt "too short" after the candidate head was
            // fetched. Asked this way the read decodes the window once; the no-wait path
            // never gets here with only a partial ([VideoAudio.referenceReady]).
            VideoAudio.songWavCopy(context, song, COMPARE_SECONDS, acceptPartial = false) { refusal = it }
        } catch (cancelled: CancellationException) {
            logNoReference(title, youtubeId, NoReferenceReason.CANCELLED)
            return Reference.Missing(NoReferenceReason.CANCELLED)
        }
        if (opening == null) {
            // A read the play abandoned is not a recording that failed to
            // decode: naming it the same hid that the reference was never asked
            // to finish, and sent every later attempt looking for a missing
            // source. Only a real failure is remembered for this play, and the
            // read's own refusal names the cause when it has one.
            val reason = refusal?.toNoReference() ?: if (!currentCoroutineContext().isActive) {
                NoReferenceReason.CANCELLED
            } else {
                NoReferenceReason.DECODE_FAILED
            }
            if (reason == NoReferenceReason.DECODE_FAILED) noteNoReference(youtubeId, reason)
            logNoReference(title, youtubeId, reason)
            return Reference.Missing(reason)
        }
        // [KO] U1121 VERIFY-1: the song check listens to the copy that plays when no YouTube
        // opening can be pulled (its words carry that clock). Here that copy would be measured
        // as YouTube's: a blocked start compared its addon stream with itself (match 100,
        // offset 0, stored verified). No profile, no verdict; remembered for this play only.
        if (!VideoAudio.isYouTubeOpening(song, opening)) {
            noteNoReference(youtubeId, NoReferenceReason.NOT_YOUTUBE)
            TrackLog.d(
                TAG,
                "hq-verify: '$title' no reference reason=${NoReferenceReason.NOT_YOUTUBE.wire} (heard ${opening.renditionKey})",
                youtubeId,
            )
            return Reference.Missing(NoReferenceReason.NOT_YOUTUBE)
        }
        val features = featuresOfWav(opening.bytes)
        if (features == null) {
            noteNoReference(youtubeId, NoReferenceReason.DECODE_FAILED)
            logNoReference(title, youtubeId, NoReferenceReason.DECODE_FAILED)
            return Reference.Missing(NoReferenceReason.DECODE_FAILED)
        }
        // A partial opening is returned for this comparison but not kept: the
        // rest of the WAV may still arrive, and freezing a short profile would
        // make every later candidate compare against it.
        if (HqReferenceCache.completeEnough(features, COMPARE_SECONDS)) {
            referenceCache.put(youtubeId, features)
            storeReference(context, youtubeId, features)
        }
        noReference.remove(youtubeId)
        return Reference.Ready(features)
    }

    /**
     * The WAV the song check already decoded, turned into a chroma profile.
     *
     * The header is parsed rather than handed to MediaExtractor: the samples
     * are 16-bit PCM the app itself wrote, so the container question that
     * made the stream reference fail does not arise here.
     */
    private fun featuresOfWav(wav: ByteArray): ChromaAlignment.Features? {
        val pcm = WavAudio.monoFloat(wav) ?: return null
        if (pcm.samples.isEmpty() || pcm.sampleRate <= 0) return null
        val extractor = ChromaAlignment.Extractor(pcm.sampleRate, print = true)
        extractor.push(pcm.samples)
        return extractor.finish(startSeconds = 0.0).takeIf { it.frames > 0 }
    }

    /**
     * The candidate's opening, downloaded to a cache file before decoding.
     *
     * The extractor cannot read this from a network [MediaDataSource]: its size
     * is unknown and each ranged reopen starts another request, which is what
     * left a 44.1 kHz stereo candidate with no first sample. A head-only file
     * on disk is what the platform extractor handles best, and a FLAC whose
     * tail is missing still opens. The file is deleted on every exit.
     *
     * B is not implemented here: starting this only after the current track's
     * ExoPlayer loader goes idle needs a loading event from PlaybackService and
     * a gate for ordinary streams ([HqHostGate][com.music.bitchord.playback.HqHostGate]
     * tracks upgrade, whole-rendition and automatic library downloads). The
     * bounded retry below fixes the observed 429s without changing when
     * verification starts.
     */
    private suspend fun candidateFetch(
        context: Context,
        stream: SourceStream,
        epoch: PlaybackEpoch,
        keepOpening: Boolean = false,
        onOpeningFull: ((KoOpeningClip) -> Unit)? = null, // [KO] UPG-5
    ): CandidateFetch = candidateFetch(
        File(context.cacheDir, CANDIDATE_DIR),
        stream,
        ProxyPlayback.mediaClientFor(stream.url),
        epoch,
        ::freshStream,
        keepOpening,
        onOpeningFull,
        holdHead = true, // [KO] UPG-7: only [verifyOutcome] comes here, and it accepts or drops the head
    )

    internal suspend fun candidateFeatures(
        directory: File,
        stream: SourceStream,
        client: OkHttpClient = ProxyPlayback.mediaClientFor(stream.url),
        refreshStream: (suspend (SourceStream) -> SourceStream?)? = null,
    ): Candidate? = candidateFetch(directory, stream, client, playbackEpoch.get(), refreshStream).readyOrNull()

    private fun CandidateFetch.readyOrNull(): Candidate? =
        (this as? CandidateFetch.Ready)?.value

    private suspend fun candidateFetch(
        directory: File,
        original: SourceStream,
        client: OkHttpClient,
        epoch: PlaybackEpoch,
        refreshStream: (suspend (SourceStream) -> SourceStream?)?,
        /** [KO] Also keep the opening for the words check; see [KoOpeningClip]. */
        keepOpening: Boolean = false,
        /** [KO] UPG-5: told (decoder thread) when the kept opening is full. */
        onOpeningFull: ((KoOpeningClip) -> Unit)? = null,
        /** [KO] UPG-7: keep the head of [original] for the swap (see [KoVerifiedHead]). */
        holdHead: Boolean = false,
    ): CandidateFetch {
        // The comparison only needs the recording, not its resolution: the
        // same source row at a lossy tier is a fraction of a 24-bit head, and
        // a 24/96 head took ~30 s on the listener's 2 MB/s link. Playback and
        // the stored verdict still use [original].
        val stream = lighterForComparison(original) ?: original
        val needed = HqVerifyPolicy.bytesToFetch(stream.format, FETCH_SECONDS)
        if (needed <= 0L) {
            TrackLog.w(TAG, "decode: hq-verify failed at=bytes format=${stream.format.summary}") // [KO] manifest-verify
            return CandidateFetch.Failed
        }
        if (!ensureCandidateDirectory(directory)) {
            TrackLog.w(TAG, "decode: hq-verify failed at=cache-dir")
            return CandidateFetch.Failed
        }
        val file = try {
            File.createTempFile("candidate-", ".bin", directory)
        } catch (e: Exception) {
            TrackLog.w(TAG, "decode: hq-verify failed at=cache-file ${e.message}")
            return CandidateFetch.Failed
        }
        return try {
            val slot = StreamSlot()
            // The same head, decoded as it arrives instead of after it has all
            // landed. Nothing about the bytes handed to the decoder changes:
            // it reads the file from position 0, blocking only when it reaches
            // the current end. A decode that cannot use the growing file still
            // falls back to the complete file below, so this can only save
            // time, not change the answer.
            val decode: StreamDecode = { source, expected, progress ->
                slot.progress = progress
                slot.expected = expected
                val started = System.nanoTime()
                val timing = DecodeTiming()
                val coroutine = currentCoroutineContext()
                val clip = if (keepOpening) KoOpeningClip(WORDS_SECONDS).also { it.onFull = onOpeningFull } else null
                val features = featuresOfGrowing(
                    source,
                    expected,
                    progress,
                    { !coroutine.isActive },
                    timing,
                    clip,
                )
                coroutine.ensureActive()
                if (features != null) {
                    slot.onDiskAtEnd = source.length()
                    slot.opening = clip
                    slot.features = features
                    slot.decodeMs = millisSince(started)
                    slot.chromaMs = timing.chromaNanos / 1_000_000L
                    slot.maxRead = timing.maxReadEnd // [KO] UPG-8
                    slot.audioMs = timing.audioEndMs // [KO] UPG-8
                }
                features != null
            }
            val downloadStarted = System.nanoTime()
            val download = try {
                // [KO] UPG-7: only this first URL's head is ever kept; a fresh-URL retry is another file.
                downloadCandidate(stream, file, needed, client, epoch, decode, onHead = { slot.headTotal = it })
            } catch (refused: DownloadRefused) {
                if (refused.code != 403 && refused.code != 410) throw refused
                retryWithFreshStream(stream, refused, file, needed, epoch, refreshStream, decode)
            }
            val downloadMs = millisSince(downloadStarted)
            val bytes = when (download) {
                is DownloadFetch.Bytes -> download.value
                is DownloadFetch.RateLimited ->
                    return CandidateFetch.RateLimited(download.host, download.restMs)
                DownloadFetch.Abandoned -> return CandidateFetch.Abandoned
            }
            if (bytes <= 0L) {
                TrackLog.w(TAG, "decode: hq-verify failed at=download bytes=0")
                return CandidateFetch.Failed
            }
            // A streamed profile is the same decode; only fall back to the
            // finished file when the growing source could not be read (an
            // extractor that insists on the whole file, or a codec that needs
            // the tail). The file has all the fetched bytes by then.
            val streamed = slot.features != null
            val features = slot.features ?: run {
                val coroutine = currentCoroutineContext()
                val started = System.nanoTime()
                val timing = DecodeTiming()
                // abort answers "stop now?", so it is the inverse of isActive. Passing
                // isActive itself stopped every decode on its first pass, which is why
                // no candidate ever reached the comparison.
                val clip = if (keepOpening) KoOpeningClip(WORDS_SECONDS).also { it.onFull = onOpeningFull } else null
                val decoded = featuresOf(file, { !coroutine.isActive }, timing, clip)
                // The decoder stops on abort without throwing; confirm here that
                // the verification itself was not abandoned while it ran, before a
                // null is reported as a decode failure.
                coroutine.ensureActive()
                if (decoded != null) {
                    slot.opening = clip
                    slot.decodeMs = millisSince(started)
                    slot.chromaMs = timing.chromaNanos / 1_000_000L
                    slot.maxRead = -1L // [KO] UPG-8: a complete file's reads are not tracked
                    slot.audioMs = timing.audioEndMs // [KO] UPG-8
                }
                decoded
            }
            if (features == null) {
                TrackLog.w(TAG, "decode: hq-verify failed at=candidate-decode bytes=$bytes")
                return CandidateFetch.Failed
            }
            // Sync-test mode only (no-op otherwise): this head, under the id the
            // substitute plays as. A lighter tier of the same row is the same
            // recording, so its clock is the one the listener hears.
            SyncTestMode.keepCandidate(original.sourceConfigId, original.trackId, file)
            // [KO] UPG-7: the head of the very stream the swap plays (never a lighter tier's),
            // moved out of the delete below; [verifyOutcome] accepts it or drops it.
            val held = if (holdHead && stream === original && slot.headTotal > 0L) {
                KoVerifiedHead.offer(file, original.url, original.sourceConfigId, original.trackId, slot.headTotal)
            } else {
                null
            }
            CandidateFetch.Ready(
                Candidate(
                    features = features,
                    bytes = bytes,
                    downloadMs = downloadMs,
                    decodeMs = slot.decodeMs,
                    chromaMs = slot.chromaMs,
                    headMs = slot.progress?.headMs ?: -1L,
                    read = readLabel(streamed, slot.onDiskAtEnd, slot.expected),
                    opening = slot.opening,
                    maxRead = slot.maxRead,
                    audioMs = slot.audioMs,
                    held = held,
                    // A manifest's own size is smaller than the segments read through it.
                    totalBytes = if (stream === original && slot.headTotal >= bytes) slot.headTotal else 0L,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            // A cancelled call surfaces as an IOException; only report it
            // as a download failure when the coroutine is still wanted.
            currentCoroutineContext().ensureActive()
            // 403/410 is a definitive refusal, not a slow edge: remember it
            // for this source row so the next candidate does not re-download
            // the same dead URL during this run. The fresh-URL retry carries
            // its own outcome — a timeout or a 5xx is not evidence that the
            // row is permanently unmeasurable, so only a definitive code is
            // memoized.
            val refusal = (e as? DownloadRefused)?.code?.takeIf { it == 403 || it == 410 }
                ?: (e as? FreshRetryFailed)?.code?.takeIf { it == 403 || it == 410 }
            if (refusal != null && !(refusal == 410 && com.music.bitchord.ko.KoMuzo.isMuzo(stream))) {
                UnmeasuredMemory.note(stream.sourceConfigId, stream.trackId, "HTTP $refusal")
            }
            com.music.bitchord.ko.KoMuzo.onCdnRefused(stream, (e as? DownloadRefused)?.code?.takeUnless { it == 410 })
            if (e !is FreshRetryFailed) {
                // The candidate server failed this time. Recorded so the next
                // candidate choice can prefer a host that actually answered,
                // rather than retrying the same dead edge for every track.
                HqHostTracker.noteFailure(HqHostTracker.hostOf(stream.url))
                TrackLog.w(TAG, "decode: hq-verify failed at=download ${e.message}")
            }
            if (e.isTimeoutFailure()) CandidateFetch.TimedOut else CandidateFetch.Failed
        } finally {
            runCatching { file.delete() }
        }
    }

    /**
     * Re-asks the addon for a new URL and tries the head once more.
     *
     * Only a 403/410 reaches here: the URL was refused outright, and the one
     * thing that can change is which URL is asked for. A 429 has its own
     * waiting retry in [downloadCandidate] and is not treated as a dead link.
     * The second attempt is the only one; if it is refused too the candidate
     * stays unmeasured rather than becoming a stored rejection.
     */
    private suspend fun retryWithFreshStream(
        stream: SourceStream,
        refused: DownloadRefused,
        file: File,
        limit: Long,
        epoch: PlaybackEpoch,
        refreshStream: (suspend (SourceStream) -> SourceStream?)?,
        decode: StreamDecode? = null,
    ): DownloadFetch {
        val fresh = refreshStream?.invoke(stream)
        if (fresh == null || fresh.url.isBlank()) {
            // Say why the one retry did not happen. This used to throw the
            // original refusal silently, which is why the failed Deezer row
            // had no '(retried with fresh url…)' line to explain itself.
            TrackLog.w(
                TAG,
                "decode: hq-verify failed at=download HTTP ${refused.code} " +
                    "(no fresh url: source=${stream.sourceConfigId ?: "?"} row=${stream.trackId ?: "?"})",
            )
            throw refused
        }
        // A freshly asked addon can legitimately hand back the same URL — its
        // backend may hold one permanent link. Refusing that here meant the
        // retry never reached the server at all; one more request is the only
        // way to tell a transient refusal from a dead row.
        val sameUrl = fresh.url == stream.url
        // A new answer may state a different rate; fetching the old byte count
        // could cut a lossless head short or read far more than the new one
        // needs.
        val freshLimit = HqVerifyPolicy.bytesToFetch(fresh.format, FETCH_SECONDS)
            .takeIf { it > 0L } ?: limit
        val retried = try {
            downloadCandidate(
                fresh,
                file,
                freshLimit,
                ProxyPlayback.mediaClientFor(fresh.url),
                epoch,
                decode,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (second: Exception) {
            currentCoroutineContext().ensureActive()
            HqHostTracker.noteFailure(HqHostTracker.hostOf(fresh.url))
            val secondCode = (second as? DownloadRefused)?.code
            com.music.bitchord.ko.KoMuzo.onCdnRefused(fresh, secondCode?.takeUnless { it == 410 })
            val outcome = secondCode?.toString()
                ?: second.message
                ?: "failed"
            TrackLog.w(
                TAG,
                "decode: hq-verify failed at=download HTTP ${refused.code} " +
                    "(retried with fresh url: $outcome)",
            )
            // Carry the retry's real answer. A transient timeout or a 5xx on
            // the fresh URL is not a definitive refusal and must not be
            // remembered as one.
            throw FreshRetryFailed(secondCode, outcome)
        }
        val outcome = when (retried) {
            is DownloadFetch.Bytes -> "ok"
            is DownloadFetch.RateLimited -> "rate-limited"
            DownloadFetch.Abandoned -> "abandoned"
        }
        // Named "retried", not "failed": this line is reached only when the
        // second attempt answered something (bytes, a rate limit, an abandon).
        // Calling it a failure made a working fresh-URL retry read in the log
        // exactly like a dead row, which is how a 403 report was chased twice.
        TrackLog.d(
            TAG,
            "decode: hq-verify retried after HTTP ${refused.code} " +
                "(${if (sameUrl) "the same url, re-asked" else "fresh url"}: $outcome)",
        )
        return retried
    }

    /**
     * A fresh URL for the same addon row, bypassing a completed `/stream` cache.
     *
     * Only an addon has a `/stream` endpoint to ask again. Other sources either
     * serve a stable URL or have their own recovery; asking them here would
     * spend a request without a way to mint a new link.
     */
    private suspend fun freshStream(stream: SourceStream): SourceStream? =
        freshStream(stream) { SourceRegistry.instance(it) }

    /**
     * A new URL for the same row, from whichever source supplied it.
     *
     * This used to be addon-only. Deezer rows here are served through an addon
     * whose `/stream` answer is cached, and a module-backed row is not an
     * [AddonSource] at all — so the cast returned null, the retry never
     * reached the source, and the 403 was reported as final. An addon still
     * gets its forced `/stream` refresh; every other source is simply asked
     * for the row again, which is where a module's backend mints a new link.
     */
    private suspend fun freshStream(
        stream: SourceStream,
        sourceOf: (String) -> MusicSource?,
    ): SourceStream? {
        val sourceId = stream.sourceConfigId ?: return null
        val trackId = stream.trackId?.takeIf { it.isNotBlank() } ?: return null
        val source = sourceOf(sourceId) ?: return null
        if (source.kind == SourceKind.YOUTUBE) return null
        val request = freshRequestFor(stream)
        return when (source) {
            is AddonSource -> source.streamFresh(trackId, request, stream.stereoOnly)
            // A module caches its `/stream` answer the same way an addon does.
            // Calling plain [MusicSource.stream] handed back the very URL that
            // had just been refused, so the retry never reached the module.
            is ModuleSource -> source.streamFresh(trackId, request)
            is com.music.bitchord.ko.KoMuzoSource -> source.streamFresh(stream, request) // [KO] muzo: next origin, else one fresh lookup
            else -> source.stream(trackId, request)
        }
    }

    /**
     * The same row at a lossy tier, for the sound comparison only.
     *
     * Asked only for a hi-res candidate from a non-Telegram source; anything
     * that is not clearly smaller (a source ignoring the cap, a failure, a
     * different row) is dropped and the original head is fetched as before.
     */
    private suspend fun lighterForComparison(
        stream: SourceStream,
        sourceOf: (String) -> MusicSource? = { SourceRegistry.instance(it) },
    ): SourceStream? {
        if (!worthLighterComparison(stream)) return null
        val sourceId = stream.sourceConfigId ?: return null
        val trackId = stream.trackId?.takeIf { it.isNotBlank() } ?: return null
        val source = sourceOf(sourceId) ?: return null
        if (source.kind == SourceKind.YOUTUBE || source.kind == SourceKind.TELEGRAM) return null
        val lighter = try {
            withTimeoutOrNull(LIGHTER_LOOKUP_MS) { source.stream(trackId, StreamRequest.Capped(LIGHTER_KBPS)) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return null
        if (!lighterIsUsable(stream, lighter)) return null
        TrackLog.d(
            TAG,
            "hq-verify: comparing on ${HqQuality.tierOf(lighter.format)} (play=${HqQuality.tierOf(stream.format)})",
        )
        return lighter.copy(sourceConfigId = stream.sourceConfigId, trackId = stream.trackId)
    }

    /** Hi-res heads are the slow ones; a 16-bit head is already small enough. */
    internal fun worthLighterComparison(stream: SourceStream): Boolean =
        !stream.url.startsWith("${TelegramStreamUri.SCHEME}:") &&
            HqQuality.tierOf(stream.format).rank <= HqTier.HI_RES_24_44.rank &&
            stream.format.isDolbyAtmos != true

    /** A lighter stream counts only when it is really a lower, lossy tier at another URL. */
    internal fun lighterIsUsable(original: SourceStream, lighter: SourceStream): Boolean =
        lighter.url.isNotBlank() &&
            lighter.url != original.url &&
            HqQuality.tierOf(lighter.format).rank > HqTier.LOSSLESS_16.rank

    /** Kept for callers and tests that name the addon path explicitly. */
    internal suspend fun freshAddonStream(
        stream: SourceStream,
        sourceOf: (String) -> MusicSource?,
    ): SourceStream? = freshStream(stream, sourceOf)

    /**
     * The tier a fresh URL is asked for: the one the refused stream was
     * resolved at, not one guessed back from what it happened to serve.
     *
     * A capped request that came back lossless (a catalogue ignoring the cap)
     * must still be re-asked capped, or the retry spends the listener's data
     * on the very tier the cap was there to avoid. Older streams that predate
     * the carried request keep the old best-effort reconstruction.
     */
    internal fun freshRequestFor(stream: SourceStream): StreamRequest =
        stream.request ?: when {
            HqQuality.isLosslessTier(stream.format) -> StreamRequest.Lossless
            else -> stream.format.kbps?.takeIf { it > 0 }
                ?.let { StreamRequest.Capped(it) }
                ?: StreamRequest.Best
        }

    /**
     * Whether playback would range-chunk this URL.
     *
     * Mirrors [com.music.bitchord.playback.ChunkedDataSource.open]: the
     * decision is the presence of a numeric `clen`, not the host. Deciding by
     * host made verification omit the Range header that playback sent for an
     * addon/proxied URL carrying `clen`, and the edge refused the un-ranged
     * head with 403 while the same URL played.
     */
    internal fun rangeChunked(url: String): Boolean =
        url.toHttpUrlOrNull()?.queryParameter("clen")?.toLongOrNull() != null

    /**
     * Whether [directory] is ready for a candidate head.
     *
     * Several candidates can start together and race to create the same cache
     * folder. A failed `mkdirs` therefore does not fail the attempt when the
     * other job has already made the folder.
     */
    internal fun ensureCandidateDirectory(directory: File): Boolean {
        if (directory.isDirectory) return true
        directory.mkdirs()
        return directory.isDirectory
    }

    /**
     * Downloads the candidate head, waiting out one rate-limit refusal.
     *
     * The wait follows the server's `Retry-After` when it sends one, capped at
     * [HqVerifyPolicy.MAX_CANDIDATE_RETRY_WAIT_MS], and is woken by the next
     * playback event. A second refusal is not retried: the candidate stays
     * unmeasured instead of becoming a stored rejection.
     */
    private suspend fun downloadCandidate(
        stream: SourceStream,
        file: File,
        limit: Long,
        client: OkHttpClient,
        epoch: PlaybackEpoch,
        decode: StreamDecode? = null,
        onHead: ((Long) -> Unit)? = null, // [KO] UPG-7
    ): DownloadFetch {
        var attempt = 0
        // One candidate download per host at a time. With AutoPlay filling the
        // queue, the read-ahead verified the current track and the next ones
        // together against the same Cloudflare edge, and the phone run of
        // 10-26 22:23-22:30 got 429 on every second request; the pairs of
        // refusals were always within a second of each other.
        val host = HqHostTracker.hostOf(stream.url).orEmpty()
        while (true) {
            try {
                val bytes = withCandidateHost(host) {
                    if (com.music.bitchord.ko.KoMuzo.isGone(stream)) throw DownloadRefused(410)
                    try {
                        downloadPrefix(stream, file, limit, client, decode, onHead)
                    } catch (refused: DownloadRefused) {
                        if (refused.code == 410) com.music.bitchord.ko.KoMuzo.onCdnRefused(stream, 410)
                        throw refused
                    }
                }
                HqHostTracker.noteSuccess(host)
                return DownloadFetch.Bytes(bytes)
            } catch (limited: RateLimitedDownload) {
                val retry = HqVerifyPolicy.retryCandidateDownload(
                    retryAfterHeader = limited.retryAfter,
                    attempt = attempt,
                    nowMs = System.currentTimeMillis(),
                    code = limited.code,
                )
                val restMs = HqHostTracker.noteRateLimited(host, limited.retryAfter, limited.code)
                logRateLimited(limited, retry)
                if (!retry.retry) {
                    return DownloadFetch.RateLimited(host, restMs)
                }
                if (!samePlaybackAfter(retry.waitMs, epoch)) {
                    TrackLog.d(TAG, "decode: hq-verify retry abandoned at=download track-changed")
                    return DownloadFetch.Abandoned
                }
                attempt++
            }
        }
    }

    /**
     * Runs [block] while holding the one slot for [host] that a candidate
     * download and an automatic library download share.
     *
     * The library pass used to open its own request to a catalogue whose edge
     * was already serving a verification; both are reads of the same server,
     * so they queue here rather than racing for its rate limit.
     */
    internal suspend fun <T> withCandidateHost(host: String?, block: suspend () -> T): T {
        val key = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: return block()
        return candidateHostLocks.getOrPut(key) { Mutex() }.withLock { block() }
    }

    /** Waits [waitMs], returning false as soon as the play this attempt belongs to ends. */
    private suspend fun samePlaybackAfter(waitMs: Long, epoch: PlaybackEpoch): Boolean {
        if (playbackEpoch.get() !== epoch) return false
        if (waitMs > 0L) {
            val changed = withTimeoutOrNull(waitMs) { epoch.changed.await() }
            if (changed != null) return false
        }
        return playbackEpoch.get() === epoch
    }

    /**
     * One line for a 429/503: status and only the rate-limit headers that are
     * safe to keep. The URL and any credential headers are never printed.
     */
    private fun logRateLimited(
        limited: RateLimitedDownload,
        retry: HqVerifyPolicy.CandidateRetry,
    ) {
        val headers = RATE_LIMIT_LOG_HEADERS.mapNotNull { name ->
            limited.headerFields.entries
                .firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.value
                ?.firstOrNull()
                ?.let { "$name=${it.take(80)}" }
        }.joinToString(",")
        val action = if (retry.retry) "retry in ${retry.waitMs}ms" else "giving up"
        TrackLog.w(
            TAG,
            "decode: hq-verify rate limited at=download code=${limited.code} " +
                "headers=[$headers] $action",
        )
    }

    /**
     * Fetches the first [limit] bytes of [stream] into [file], using the same
     * client, headers, range style and proxy route as HQ playback.
     *
     * A googlevideo URL is asked for as a range, as playback does; every other
     * source is opened as one continuous read, which is what playback's
     * passthrough does when the URL carries no length. The copy stops as soon
     * as [limit] is reached, so a server that ignores the end cannot make this
     * read the whole track. The call is cancelled as soon as the calling
     * coroutine is, including while a read is blocked: cancelling the call
     * closes the connection, which is what lets the blocked read return
     * instead of waiting for the socket timeout.
     */
    /**
     * Reads the head of a Telegram file through the same TDLib reader the
     * player uses, at the lower verify priority. The stream lease keeps the
     * client open only while this read runs; cancelling interrupts the read.
     *
     * Decoded as it arrives, as an HTTP candidate is. The head is sized for a
     * file as big as raw PCM, and a FLAC is a little over half of that, so
     * waiting for all of it spent 7.0 s of an 8.5 s proof on bytes the comparison
     * never read (11-07, 28.9 MB at 5.5 MB/s, nineteen of twenty-eight upgrades).
     *
     * TDLib keeps what it has fetched, so for as long as the decode runs the read
     * carries on past the head: those bytes are what the whole-file read needs next
     * if this candidate passes, and data is the one thing that is free here.
     */
    private suspend fun downloadTelegramPrefix(
        url: String,
        file: File,
        limit: Long,
        decode: StreamDecode?,
    ): Long = withContext(Dispatchers.IO) {
        val id = TelegramStreamUri.trackId(android.net.Uri.parse(url))
            ?: throw DownloadRefused(404)
        // [KO] fix1120: a cancel during beginStream still leaves its lease queued on the
        // worker; the release must follow it, or one lease keeps the client open for good.
        var began = false
        try {
            runInterruptible { began = true; TelegramClientManager.beginStream(id) }
            val reader = runInterruptible {
                TelegramAudioReader.open(id, 0L, -1L, TelegramAudioReader.REASON_VERIFY)
            }
            reader.use {
                if (decode == null) {
                    runInterruptible { copyTelegramHead(reader, file, limit) }
                } else {
                    copyBesideDecode(
                        file,
                        expected = if (reader.total > 0L) minOf(reader.total, limit) else limit,
                        decode = decode,
                        copy = { runInterruptible { copyTelegramHead(reader, file, limit) } },
                        afterHead = { warmTelegramTail(reader) },
                        // Before the cancel takes effect: a synchronous TDLib
                        // download only answers once it is cancelled, and an
                        // interrupt alone is read there as a failed download
                        // and retried.
                        stop = { reader.close() },
                    )
                }
            }
        } finally {
            if (began) TelegramClientManager.endStream(id)
        }
        file.length()
    }

    private fun copyTelegramHead(reader: TelegramAudioReader, file: File, limit: Long) {
        FileOutputStream(file).use { output ->
            val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
            var remaining = limit
            while (remaining > 0L) {
                val want = minOf(buffer.size.toLong(), remaining).toInt()
                val read = reader.read(buffer, 0, want)
                if (read < 0) break
                output.write(buffer, 0, read)
                remaining -= read
            }
            output.flush()
        }
    }

    /** Reads on and discards, for what it leaves on TDLib's disk. Its failure costs the proof nothing. */
    private suspend fun warmTelegramTail(reader: TelegramAudioReader) {
        try {
            runInterruptible {
                val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                while (reader.read(buffer, 0, buffer.size) >= 0) Unit
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            TrackLog.d(TAG, "hq-verify: stopped reading ahead: ${failed.javaClass.simpleName}")
        }
    }

    /**
     * Runs [copy] and [decode] together on the same growing [file], and stops
     * the transfer as soon as the decoder has all it needs. [afterHead] goes on
     * from where [copy] ended, past the point the decoder needs anything, until
     * the decode is over.
     *
     * A decode that cannot use the growing file waits for the head to land, so
     * the caller can decode the complete file instead.
     *
     * A transfer broken by being stopped is not a failed transfer. It used to
     * reach the parent as one, so a decode that finished ahead of the network
     * would have turned its own success into a failed candidate; no HTTP head on
     * 11-07 was slow enough to show it, and a Telegram head is.
     */
    internal suspend fun copyBesideDecode(
        file: File,
        expected: Long,
        decode: suspend (File, Long, DownloadProgress) -> Boolean,
        copy: suspend () -> Unit,
        afterHead: suspend () -> Unit = {},
        stop: () -> Unit = {},
    ) {
        val progress = DownloadProgress()
        val headDone = CompletableDeferred<Unit>()
        val stopping = AtomicBoolean(false)
        coroutineScope {
            val transfer = async(Dispatchers.IO) {
                try {
                    copy()
                    progress.markFinished()
                    headDone.complete(Unit)
                    afterHead()
                } catch (failed: Throwable) {
                    if (!stopping.get()) {
                        progress.markFinished(failed)
                        throw failed
                    }
                    Unit
                } finally {
                    if (!progress.finished) progress.markFinished()
                    headDone.complete(Unit)
                }
            }
            val decoded = try {
                decode(file, expected, progress)
            } catch (cancelled: CancellationException) {
                stopping.set(true)
                stop()
                transfer.cancel()
                throw cancelled
            } catch (_: Exception) {
                false
            }
            // The decoder gave up on the growing file: the complete head is
            // what it falls back on, so the head has to land first.
            if (!decoded) headDone.await()
            stopping.set(true)
            // Closing the transfer is what lets a blocked read return at once.
            stop()
            transfer.cancel()
            runCatching { transfer.await() }
        }
    }

    private suspend fun downloadPrefix(
        stream: SourceStream,
        file: File,
        limit: Long,
        client: OkHttpClient,
        decode: StreamDecode? = null,
        /** [KO] UPG-7: told the whole file's length (plain HTTP heads only; a rejoined manifest or Telegram head is not a prefix). */
        onHead: ((Long) -> Unit)? = null,
    ): Long {
        // A Telegram candidate is not an HTTP URL: OkHttp rejected the internal
        // scheme, so no Telegram row could ever be measured or chosen.
        if (stream.url.startsWith("${TelegramStreamUri.SCHEME}:")) {
            return downloadTelegramPrefix(stream.url, file, limit, decode)
        }
        // [KO] manifest-verify: an index is not the audio; its opening segments are rejoined instead.
        if (StreamContainer.isManifest(stream.url)) {
            return try {
                KoManifestHead.fetchOpening(stream.url, stream.headers, file, limit, FETCH_SECONDS, client)
            } catch (refused: KoManifestHead.Refused) {
                // The same two refusals a single-file head raises, so the 429 wait and the fresh-URL retry apply.
                if (HqRetryPolicy.isRateLimited(refused.code) || HqRetryPolicy.isSleepingGateway(refused.code)) {
                    throw RateLimitedDownload(refused.code, HqRetryPolicy.retryAfterHeader(refused.headers), refused.headers)
                }
                throw DownloadRefused(refused.code)
            }
        }
        val request = Request.Builder()
            .url(stream.url)
            .apply { stream.headers.forEach { (name, value) -> header(name, value) } }
            .also { builder ->
                // Ask for the range exactly when playback does. ChunkedDataSource
                // range-chunks a URL carrying a numeric `clen` and passes every
                // other URL through as one continuous read; keying off the host
                // instead sent no Range for an addon URL with `clen`, which is
                // how verification 403ed while the same URL played.
                if (rangeChunked(stream.url)) {
                    builder.header("Range", "bytes=0-")
                }
            }
            .build()
        val call = client.newCall(request)
        // Cancelling the call closes the connection, which is what lets a
        // blocked execute/read return instead of waiting for the socket
        // timeout. The copy runs on the IO dispatcher the verifier already
        // uses, so the caller's finally deletes the file only after the stream
        // is closed.
        return withContext(Dispatchers.IO) {
            // The blocking read below cannot check cancellation itself. A
            // child that only waits for cancellation closes the connection as
            // soon as the verification is abandoned, which is what lets the
            // blocked call return instead of waiting for the socket timeout.
            val watchdog = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    call.cancel()
                }
            }
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        val headerFields = response.headers.toMultimap()
                        // 502/504 mean the free-tier instance is asleep, not a
                        // generic I/O fault. They must reach the same branch as
                        // 503 so the one wake request is not retried and the
                        // host is rested; otherwise this verifier kept hitting
                        // a cold container while playback's own gate never saw
                        // the refusal.
                        if (HqRetryPolicy.isRateLimited(response.code) ||
                            HqRetryPolicy.isSleepingGateway(response.code)
                        ) {
                            throw RateLimitedDownload(
                                code = response.code,
                                retryAfter = HqRetryPolicy.retryAfterHeader(headerFields),
                                headerFields = headerFields,
                            )
                        }
                        throw DownloadRefused(response.code)
                    }
                    val body = response.body ?: throw IOException("no body")
                    // Never claim more bytes than this fetch will write: the
                    // extractor uses the size to decide where the file ends.
                    val contentLength = body.contentLength()
                    onHead?.invoke(
                        KoVerifiedHead.totalOf(
                            response.code,
                            contentLength,
                            response.header("Content-Range"),
                            response.header("Content-Encoding"),
                        ),
                    )
                    val expected = if (contentLength > 0L) minOf(contentLength, limit) else limit
                    body.byteStream().use { input ->
                        if (decode == null) {
                            copyPrefix(input, file, limit)
                            file.length()
                        } else {
                            copyBesideDecode(
                                file,
                                expected = expected,
                                decode = decode,
                                copy = { copyPrefix(input, file, limit) },
                                // Cancelling the call closes the socket.
                                stop = { call.cancel() },
                            )
                            file.length()
                        }
                    }
                }
            } finally {
                watchdog.cancel()
            }
        }
    }

    /**
     * Copies at most [limit] bytes from [input] into [file], stopping as soon
     * as the caller is cancelled.
     */
    private suspend fun copyPrefix(input: java.io.InputStream, file: File, limit: Long) {
        val coroutine = currentCoroutineContext()
        FileOutputStream(file).use { output ->
            val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
            var remaining = limit
            while (remaining > 0L) {
                coroutine.ensureActive()
                val want = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, want)
                if (read < 0) break
                output.write(buffer, 0, read)
                remaining -= read
            }
            output.flush()
        }
    }

    /**
     * The first [COMPARE_SECONDS] of [file] as a chroma profile, using the
     * same extractor and decoder as the lyrics measurement.
     *
     * [abort] is polled by the decoder loop, so a verification the caller has
     * given up on (the queue moved, or the reference turned out to be missing)
     * stops reading instead of finishing ninety seconds of work nobody wants.
     */
    private fun featuresOf(
        file: File,
        abort: () -> Boolean = { false },
        timing: DecodeTiming? = null,
        clip: KoOpeningClip? = null,
    ): ChromaAlignment.Features? = featuresFrom(timing, clip) { onChunk ->
        AudioDecoder.decodeMonoStream(file, 0.0, FETCH_SECONDS, abort = abort, label = "hq-verify", onChunk = onChunk)
    }

    /** The same profile from a downloaded file opened as a data source (a `content://` file has no path). */
    private fun featuresOf(
        source: MediaDataSource,
        abort: () -> Boolean = { false },
        timing: DecodeTiming? = null,
        clip: KoOpeningClip? = null,
    ): ChromaAlignment.Features? = featuresFrom(timing, clip) { onChunk ->
        AudioDecoder.decodeMonoStream(source, 0.0, FETCH_SECONDS, abort = abort, label = "hq-verify", onChunk = onChunk)
    }

    /**
     * The profile of a candidate that is still being written.
     *
     * The extractor reads the same growing file the copy loop is filling; a
     * read at the end waits for the next bytes instead of treating them as
     * EOF. A null here means the growing source could not be read, and the
     * caller decodes the complete file instead.
     */
    private fun featuresOfGrowing(
        file: File,
        expectedSize: Long,
        progress: DownloadProgress,
        abort: () -> Boolean,
        timing: DecodeTiming?,
        clip: KoOpeningClip? = null,
    ): ChromaAlignment.Features? {
        val reader = runCatching {
            GrowingFileReader(file, expectedSize, progress, abandoned = abort)
        }.getOrNull() ?: return null
        val source = GrowingFileDataSource(reader)
        return try {
            featuresOf(source, abort, timing, clip)
        } finally {
            timing?.maxReadEnd = reader.maxReadEnd // [KO] UPG-8
            runCatching { source.close() }
        }
    }

    private fun featuresFrom(
        timing: DecodeTiming? = null,
        /** [KO] Fed the same samples, for the words check; null for every other candidate. */
        clip: KoOpeningClip? = null,
        decode: ((FloatArray, Int, Double) -> Unit) -> Double?,
    ): ChromaAlignment.Features? {
        val started = System.nanoTime()
        var extractor: ChromaAlignment.Extractor? = null
        var sampleRate = 0
        var startSeconds = 0.0
        try {
            val decoded = decode { samples, rate, at ->
                val pushStarted = System.nanoTime()
                try {
                    val current = extractor
                    if (current == null) {
                        sampleRate = rate
                        startSeconds = at
                        extractor = ChromaAlignment.Extractor(rate, print = true).also { it.push(samples) }
                    } else if (rate == sampleRate) {
                        current.push(samples)
                    }
                    if (rate == sampleRate) clip?.push(samples, rate)
                    if (rate > 0) timing?.audioEndMs = ((at + samples.size.toDouble() / rate) * 1000.0).toLong() // [KO] UPG-8
                } finally {
                    timing?.let { it.chromaNanos += System.nanoTime() - pushStarted }
                }
            }
            // Null means the decode was aborted or produced nothing. A partial
            // profile is not a shorter answer: it would be compared as if the
            // recording were that short.
            if (decoded == null) return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            TrackLog.w(TAG, "hq-verify: could not read candidate audio: ${e.message}")
            return null
        } finally {
            timing?.decodeNanos = System.nanoTime() - started
        }
        // A container that never states its rate would make the chroma clock
        // infinite; it cannot be compared, so it is refused here rather than
        // carried into the aligner as a bogus profile.
        if (sampleRate <= 0) return null
        val finishStarted = System.nanoTime()
        val features = extractor?.finish(startSeconds = startSeconds)?.takeIf { it.frames > 0 }
        timing?.let { it.chromaNanos += System.nanoTime() - finishStarted }
        return features
    }

    /**
     * Whether a stated runtime is a preview rather than the recording.
     *
     * Less than half the song is the bar: a 30-second clip under a 3-minute
     * track is unambiguous, while an edited radio version that is a few
     * seconds shorter is not. Unknown lengths are not previews.
     */
    internal fun isPreview(streamDurationSec: Int?, targetDurationSec: Int?): Boolean {
        val stream = streamDurationSec ?: return false
        val target = targetDurationSec ?: return false
        return stream > 0 && target > 0 && stream.toLong() * 2L < target.toLong()
    }

    /**
     * Source rows that could not be measured during this app run.
     *
     * Process-lifetime and memory only, by design: the report's repeated 403s
     * and 30-second previews are properties of these rows right now, and a
     * disk-backed rejection would outlive the outage that caused them. The
     * pair is the source config and the source's own track id, exactly what a
     * repeated candidate would carry.
     */
    internal object UnmeasuredMemory {
        private val rows = ConcurrentHashMap<String, String>()

        private fun key(sourceId: String?, trackId: String?): String? {
            val source = sourceId?.takeIf { it.isNotBlank() } ?: return null
            val track = trackId?.takeIf { it.isNotBlank() } ?: return null
            return source + '\u0001' + track
        }

        /** [restSource] false ([KO] NR2b-1): a property of this row's audio, not of the source. */
        fun note(sourceId: String?, trackId: String?, reason: String, restSource: Boolean = true) {
            val key = key(sourceId, trackId) ?: return
            if (rows.size >= MAX_UNMEASURED_ROWS) rows.keys.firstOrNull()?.let(rows::remove)
            rows[key] = reason
            // Several different tracks in a row means the source, not the row.
            if (restSource) SourceResolver.SourceCooldown.unmeasured(sourceId!!, trackId!!, reason)
        }

        fun reason(sourceId: String?, trackId: String?): String? =
            key(sourceId, trackId)?.let(rows::get)

        internal fun clearForTest() = rows.clear()
    }

    private const val MAX_UNMEASURED_ROWS = 256

    /** The lossy tier the comparison asks for; 91 s of it is about 3.6 MB. */
    private const val LIGHTER_KBPS = 320

    /** One `/stream` answer; longer than that and the original head is the faster path. */
    private const val LIGHTER_LOOKUP_MS = 3_000L

    private fun millisSince(startedNanos: Long): Long =
        (System.nanoTime() - startedNanos) / 1_000_000L
}

