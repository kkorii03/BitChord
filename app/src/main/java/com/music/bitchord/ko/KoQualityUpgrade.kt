package com.music.bitchord.ko

import android.net.Uri
import com.music.bitchord.data.NerdStats
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.net.LogUrl
import com.music.bitchord.data.sources.HqQuality
import com.music.bitchord.data.sources.HqTier
import com.music.bitchord.data.sources.MusicSource
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.StreamFormat
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.playback.HqHostTracker
import com.music.bitchord.playback.QualityUpgrade
import com.music.bitchord.playback.StreamChoice
import com.music.bitchord.telegram.TelegramClientManager
import com.music.bitchord.telegram.TelegramStreamUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * The fork's second-look state and manual-search path, kept out of the
 * upstream [QualityUpgrade] file so an upstream merge has little to resolve.
 *
 * Upstream owns the queue, the search and the swap. This object owns the
 * additions around them: the candidate list from one manual search, the
 * bounded retry after an inconclusive answer, the sources and hosts that
 * failed an audition, and the answers the player menu gives a hand-made
 * request.
 */
internal object KoQualityUpgrade {

    private const val TAG = "BitChord"
    private const val UPGRADED = "hifi"

    /**
     * The candidates one manual search already found, waiting to be tried.
     *
     * A candidate that fails its proof used to send [QualityUpgrade.lookAgain]
     * back through every source, which on the reported device paid the same
     * twelve-second search again and re-asked the same refused Deezer row. The
     * first search already returned every copy worth trying; this keeps them
     * in hand.
     */
    private val candidateQueue = ConcurrentHashMap<String, MutableList<SourceStream>>()

    /** One manual request's identity, renewed when the listener presses again. */
    private val manualSessions = ConcurrentHashMap<String, Any>()

    /**
     * When an inconclusive second look may be tried again, keyed by media id.
     *
     * A search that came back empty only because a source failed, timed out or
     * was still resting is not a verdict. It must not enter
     * [QualityUpgrade.asked], but it also must not be retried on every
     * progress sample — that would be a timer by another name. The timestamp
     * lets the next ordinary event (a progress sample, a resume) ask again once
     * the window has passed, and the automatic path keeps its rest and cache
     * rules.
     */
    private val retryAfter = ConcurrentHashMap<String, Long>()

    /** How long an inconclusive "none" waits before an automatic retry. */
    private const val INCONCLUSIVE_RETRY_MS = 60_000L

    /**
     * The last pending question a second look was asked about, kept so a
     * candidate that fails its audition can hand the same question to the next
     * source without re-deriving what is playing.
     */
    private val lastPending = ConcurrentHashMap<String, QualityUpgrade.Pending>()

    /** Sources and hosts already refused by a failed audition for [mediaId]. */
    private val failedSources = ConcurrentHashMap<String, MutableSet<String>>()
    private val failedHosts = ConcurrentHashMap<String, MutableSet<String>>()

    /**
     * The part of [failedSources]/[failedHosts] earned only by an audition that
     * did not buffer in time, not by the sound check. 11-18 '체포하겠어': kkorii12's
     * FLAC passed hq-verify (match=100%), its audition was judged slow, and the
     * exclusion then kept it out of every later look in that play; the second
     * press found it at once.
     */
    private val auditionSources = ConcurrentHashMap<String, MutableSet<String>>()
    private val auditionHosts = ConcurrentHashMap<String, MutableSet<String>>()

    /** Whether this look is the listener's hand-made request. */
    fun isManual(mediaId: String): Boolean = mediaId in QualityUpgrade.handAsked

    /** The session identity of a hand-made request, or null for an automatic one. */
    fun sessionFor(mediaId: String, manual: Boolean): Any? =
        if (manual) manualSessions.getOrPut(mediaId) { Any() } else null

    fun rememberLastPending(mediaId: String, waiting: QualityUpgrade.Pending) {
        lastPending[mediaId] = waiting
    }

    /** Whether a still-running lookup is not one a failed audition already excluded. */
    fun allowsInFlight(mediaId: String, late: SourceStream): Boolean {
        val lateHost = late.url.let(HqHostTracker::hostOf)
        return late.sourceConfigId !in failedSources[mediaId].orEmpty() &&
            (lateHost == null || lateHost !in failedHosts[mediaId].orEmpty())
    }

    /**
     * A candidate that was chosen but failed its audition or verification.
     *
     * Its source and host are excluded from the next attempt, and the track is
     * put back in the state a fresh second look expects — without touching
     * [lastPending], which is what [retryNext] needs. This is the difference
     * between "this candidate was bad" and "this track has no better copy".
     */
    fun failedCandidate(mediaId: String, sourceConfigId: String?, host: String?) {
        sourceConfigId?.takeIf { it.isNotBlank() }?.let {
            failedSources.getOrPut(mediaId) { ConcurrentHashMap.newKeySet() } += it
        }
        host?.takeIf { it.isNotBlank() }?.let {
            failedHosts.getOrPut(mediaId) { ConcurrentHashMap.newKeySet() } += it
        }
        QualityUpgrade.forced.remove(mediaId)
        QualityUpgrade.shelved.remove(mediaId)
        QualityUpgrade.auditioning -= mediaId
        QualityUpgrade.pending.remove(mediaId)
        QualityUpgrade.asked -= mediaId
        HqHostTracker.endDownload(mediaId, host)
    }

    /**
     * [failedCandidate] for an audition that never buffered (too slow, timed
     * out): excluded for the rest of this walk, but [releaseAuditionExclusions]
     * may hand it to the play's one bounded retry. Only what this adds is
     * remembered, so an exclusion a mismatch earned is never released.
     */
    fun failedAudition(mediaId: String, sourceConfigId: String?, host: String?) {
        if (rejectedAuditions.remove(mediaId)) return failedCandidate(mediaId, sourceConfigId, host)
        sourceConfigId?.takeIf { it.isNotBlank() && it !in failedSources[mediaId].orEmpty() }?.let {
            auditionSources.getOrPut(mediaId) { ConcurrentHashMap.newKeySet() } += it
        }
        host?.takeIf { it.isNotBlank() && it !in failedHosts[mediaId].orEmpty() }?.let {
            auditionHosts.getOrPut(mediaId) { ConcurrentHashMap.newKeySet() } += it
        }
        failedCandidate(mediaId, sourceConfigId, host)
    }

    /**
     * Audition verdicts about the bytes themselves (ended at once, wrong length,
     * cannot seek, a transcode under a lossless label): [failedAudition] keeps
     * those excluded like any other failed candidate.
     */
    private val rejectedAuditions: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun noteAuditionRejected(mediaId: String) {
        rejectedAuditions += mediaId
    }

    /**
     * Lets the next look ask again the sources and hosts only a failed
     * audition excluded, with a fresh search (an addon may answer another
     * URL). False when there were none, so nothing is reopened for them.
     */
    fun releaseAuditionExclusions(mediaId: String): Boolean {
        val sources = auditionSources.remove(mediaId).orEmpty()
        val hosts = auditionHosts.remove(mediaId).orEmpty()
        if (sources.isEmpty() && hosts.isEmpty()) return false
        failedSources[mediaId]?.removeAll(sources)
        failedHosts[mediaId]?.removeAll(hosts)
        candidateQueue.remove(mediaId)
        return true
    }

    /**
     * Re-arms the second look after [failedCandidate], so the next source in
     * the same tier can be tried immediately. False when there is no previous
     * question to re-ask.
     */
    fun retryNext(mediaId: String): Boolean {
        val last = lastPending[mediaId] ?: return false
        QualityUpgrade.pending[mediaId] = last
        QualityUpgrade.asked -= mediaId
        return true
    }

    /** A bounded automatic retry after an answer no source could confirm. */
    fun suppressesRetry(mediaId: String): Boolean {
        val retryAt = retryAfter[mediaId] ?: 0L
        if (System.currentTimeMillis() < retryAt) return true
        if (retryAt != 0L) retryAfter.remove(mediaId)
        return false
    }

    fun recordAnswer(mediaId: String, waiting: QualityUpgrade.Pending, conclusive: Boolean) {
        if (conclusive) {
            QualityUpgrade.asked += mediaId
        } else {
            // Not a verdict: a source failed, timed out or was resting. Allow a
            // later event to ask again after a bounded wait instead of recording
            // the track as permanently answered.
            retryAfter[mediaId] = System.currentTimeMillis() + INCONCLUSIVE_RETRY_MS
            TrackLog.d(
                TAG,
                "'${waiting.target.title}' has no confirmed answer yet; a source was unavailable, will retry",
                about = mediaId,
            )
        }
    }

    /**
     * What one walk of the manual candidate list answered: the next stream, any
     * lossless follow-up to arm on it, and whether the walk was conclusive.
     */
    data class ManualLook(
        val stream: SourceStream?,
        val followUp: QualityUpgrade.Pending?,
        val conclusive: Boolean,
    )

    /**
     * A hand-made request asks every source once and keeps the whole candidate
     * list. Walking to the next source after one fails its proof is then a list
     * pop, not another search — the reported upgrade paid the same twelve-second
     * search once per candidate and re-asked a source that had already refused.
     */
    suspend fun manualLook(
        mediaId: String,
        waiting: QualityUpgrade.Pending,
        effectiveDurationSec: Int?,
        report: SourceResolver.SearchReport,
        measuredVerify: (suspend (TrackMatcher.Target, SourceStream) -> Boolean)?,
        excludedSources: Set<String>,
        excludedHosts: Set<String>,
        session: Any?,
    ): ManualLook {
        val queued = candidateQueue[mediaId]
        if (queued != null) {
            // The queue was built against the floor that was playing when it
            // was collected. A candidate popped after the floor moved on (a
            // lossy swap armed a lossless follow-up) must be weighed again, or
            // a copy that only beat the old stream can be swapped in as a
            // downgrade. The source already serving the track is out for the
            // same reason the first search leaves it out.
            val next = queued.firstOrNull {
                it.sourceConfigId !in excludedSources &&
                    it.sourceConfigId != waiting.servedBy &&
                    SourceResolver.worthSwapping(it.format, waiting.playing) &&
                    (it.url.let(HqHostTracker::hostOf)?.let { host -> host !in excludedHosts } ?: true)
            }
            if (next != null) {
                queued.remove(next)
                return ManualLook(next, null, true)
            }
            // Everything the one search found has been tried. That is a complete
            // answer to this request, not a reason to ask the same sources again.
            return ManualLook(null, null, true)
        }
        val effectiveTarget = waiting.target.copy(durationSec = effectiveDurationSec)
        val searched = SourceResolver.upgradeCandidatesFor(
            target = effectiveTarget,
            playing = waiting.playing,
            servedBy = waiting.servedBy,
            excludeSources = excludedSources,
            excludeHosts = excludedHosts,
            manual = true,
            report = report,
            manualSession = session,
            verify = measuredVerify?.let { check ->
                { _, stream -> check(effectiveTarget, stream) }
            },
        )
        val queue = searched.map { it.second }.toMutableList()
        candidateQueue[mediaId] = queue
        val next = queue.firstOrNull()
        if (next != null) queue.removeAt(0)
        val followUp = if (next != null && QualityUpgrade.needsLosslessFollowUp(next.format)) {
            waiting.copy(
                target = waiting.target.copy(durationSec = effectiveDurationSec),
                inFlight = null,
                playing = next.format,
                servedBy = next.sourceConfigId,
            )
        } else {
            null
        }
        return ManualLook(next, followUp, report.allConclusive)
    }

    /**
     * Opens the second look for a track the listener asked about by hand when
     * nothing left it pending.
     *
     * The automatic look empties [QualityUpgrade.pending] as it asks, and
     * [QualityUpgrade.askByHand] drops [lastPending], so a track whose automatic
     * search had already answered reached the manual pass with nothing to search
     * with. [QualityUpgrade.adoptUnresolved] only takes tracks played from the
     * cache, so a resolved track was turned away with "can't change the quality
     * right now" before any search ran (10-31, '체포하겠어' and 'Friction', no line
     * after "asked for by hand").
     */
    fun adoptByHand(mediaId: String, target: TrackMatcher.Target, playing: StreamFormat?): Boolean {
        if (target.title.isBlank() || target.isVideo || !isManual(mediaId)) return false // [KO] fix1208: a video row is never upgraded
        QualityUpgrade.pending[mediaId] = QualityUpgrade.Pending(
            target,
            inFlight = null,
            playing = playing,
        )
        retryAfter.remove(mediaId)
        NerdStats.onLosslessRaceStart(mediaId)
        TrackLog.d(
            TAG,
            "manual upgrade: searching again for '${target.title}' over ${playing?.summary ?: "an unmeasured stream"}",
            about = mediaId,
        )
        return true
    }

    /** The fork's additions after upstream has reopened the sets in [QualityUpgrade.askByHand]. */
    fun afterAskByHand(mediaId: String) {
        failedSources.remove(mediaId)
        failedHosts.remove(mediaId)
        auditionSources.remove(mediaId)
        auditionHosts.remove(mediaId)
        lastPending.remove(mediaId)
        retryAfter.remove(mediaId)
        // A new press is a new request: its resting-source probe budget and its
        // candidate list start empty, even if an earlier press left some.
        val session = Any()
        manualSessions.put(mediaId, session)?.let(SourceResolver::clearManualProbes)
        candidateQueue.remove(mediaId)
    }

    /**
     * Whether a running automatic pass must leave the manual request that joined
     * it unanswered, so the waiter can run the manual pass itself.
     *
     * The pass captured `manual = false` when it started, before the listener
     * pressed the button; its search therefore skipped resting sources and
     * replayed the memoised empty answer. A `none` from that pass is not the
     * answer to the manual request — the request was for a search under the
     * manual rules — and answering it would clear the player's
     * `manualUpgradeFor` before the waiter could run. See 10-31 'Flowers'.
     */
    fun defersAutomaticAnswerToManual(
        startedManual: Boolean,
        manualPending: Boolean,
        manualJoined: Boolean,
    ): Boolean = !startedManual && manualPending && manualJoined

    /** The fork state a fresh play clears in [QualityUpgrade.onPlaybackStarted]. */
    fun onPlaybackStarted(mediaId: String) {
        QualityUpgrade.refused -= mediaId
        lastPending.remove(mediaId)
        failedSources.remove(mediaId)
        failedHosts.remove(mediaId)
        auditionSources.remove(mediaId)
        auditionHosts.remove(mediaId)
        retryAfter.remove(mediaId)
        retriedThisPlay -= mediaId
        noLookSaid.removeAll { it.startsWith("$mediaId|") }
    }

    /** Tracks whose one retry for an inconclusive look has been armed this play. */
    private val retriedThisPlay: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Whether an inconclusive look may arm its retry: once a play, so a source
     * that stays down costs one more search rather than one a minute.
     */
    fun takeRetry(mediaId: String): Boolean = retriedThisPlay.add(mediaId)

    /** Takes back a recorded answer: the swap it led to did not happen. */
    fun reopen(mediaId: String) {
        QualityUpgrade.asked -= mediaId
    }

    /**
     * A proof that throws has failed for this candidate. Left to propagate it took
     * the whole race with it, every other source's answer included.
     */
    private suspend fun proofHolds(
        mediaId: String,
        target: TrackMatcher.Target,
        stream: SourceStream,
        verify: suspend (TrackMatcher.Target, SourceStream) -> Boolean,
    ): Boolean = try {
        verify(target, stream)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failed: Exception) {
        TrackLog.w(
            TAG,
            "automatic look for $mediaId: the proof of ${stream.format.summary} threw " +
                "${failed.javaClass.simpleName}; trying the next source",
            about = mediaId,
        )
        false
    }

    /** How far into the track the retry is armed, past the end of the bounded wait. */
    const val RETRY_AFTER_POSITION_MS = INCONCLUSIVE_RETRY_MS + 1_000L

    private val noLookSaid: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * [KO] fix1208: the video-row rule this path already uses ([noLookReason]'s
     * "video-row", [QualityUpgrade.couldStillUpgrade]): `&m=1` on the playback
     * URI, which is `Song.isVideo` and [TrackMatcher.Target.isVideo]. A video row
     * (MV, cover video, live upload) is never upgraded — user decision.
     */
    fun isVideoRow(uri: Uri?): Boolean = uri?.getQueryParameter("m") == "1"

    /**
     * [KO] fix1208: marks a lossless race for [mediaId] (the player's "Upgrading
     * quality" badge) unless [target] is a video row, which has no race to run.
     * Returns whether the mark was set; ending a race that was never marked is
     * a no-op ([NerdStats.onLosslessRaceEnd]).
     */
    fun startRace(mediaId: String, target: TrackMatcher.Target): Boolean {
        if (target.isVideo) return false
        NerdStats.onLosslessRaceStart(mediaId)
        return true
    }

    /**
     * Why [QualityUpgrade.couldStillUpgrade] said no, for the log. A play with no
     * look used to leave no line at all, so "never looked" and "never logged"
     * read the same (11-07: 33 of 91 songs).
     */
    fun noLookReason(
        hasUri: Boolean,
        hasVideoId: Boolean,
        musicVideo: Boolean,
        marked: Boolean,
        answered: Boolean,
        broke: Boolean,
        retryWindow: Boolean,
        canSubstitute: Boolean,
    ): String = when {
        !hasUri -> "no-item"
        !hasVideoId -> "plays-a-file"
        musicVideo -> "video-row"
        marked -> "already-upgraded"
        answered -> "already-answered"
        broke -> "broke-on-upgrade"
        retryWindow -> "retry-window"
        !canSubstitute -> "no-source"
        else -> "direct-source"
    }

    /** The reason [uri] gets no look, once per reason per play. */
    fun logNoLook(mediaId: String, uri: Uri?) {
        val reason = noLookReason(
            hasUri = uri != null,
            hasVideoId = uri?.getQueryParameter("v") != null,
            musicVideo = uri?.getQueryParameter("m") == "1",
            marked = uri?.getQueryParameter(QualityUpgrade.MARKER) != null,
            answered = mediaId in QualityUpgrade.asked,
            broke = mediaId in QualityUpgrade.refused,
            retryWindow = (retryAfter[mediaId] ?: 0L) > System.currentTimeMillis(),
            canSubstitute = SourceResolver.canSubstituteForYouTube(),
        )
        if (noLookSaid.add("$mediaId|$reason")) {
            TrackLog.d(TAG, "no upgrade look for $mediaId: $reason", about = mediaId)
        }
    }

    /**
     * The fork state [QualityUpgrade.forget] drops with the track.
     *
     * [retryAfter] is deliberately not one of them. The automatic pass forgets
     * the track as soon as it has decided what to do with what it found, which
     * is one statement after [recordAnswer] has armed the bounded retry for an
     * inconclusive answer — so forgetting it there deleted the window in the
     * same millisecond it was set, and the "will retry" line it logged was
     * never true. 11-04: a lossless request whose only find was a lossy copy,
     * while the lossless sources were timing out in that very race; nothing
     * asked them again. The three callers that must clear it — a fresh play
     * ([QualityUpgrade.onPlaybackStarted]), a new player session
     * ([forgetLastSession]) and a new hand-made request ([afterAskByHand]) —
     * still clear it, by name.
     */
    fun forget(mediaId: String) {
        lastPending.remove(mediaId)
        failedSources.remove(mediaId)
        failedHosts.remove(mediaId)
        auditionSources.remove(mediaId)
        auditionHosts.remove(mediaId)
        rejectedAuditions -= mediaId
        candidateQueue.remove(mediaId)
        manualSessions.remove(mediaId)?.let(SourceResolver::clearManualProbes)
    }

    /** The fork state a new player session must not inherit. */
    fun forgetLastSession() {
        manualSessions.clear()
        SourceResolver.clearManualProbes()
        retryAfter.clear()
        retriedThisPlay.clear()
        noLookSaid.clear()
    }

    /** A lossy swap landed, so candidates collected against the old floor are stale. */
    fun onLossySwapContinued(mediaId: String) {
        candidateQueue.remove(mediaId)
    }

    /**
     * Drops the forced stream serving [url] when only the URL is known.
     *
     * A swapped-in lossless/module rendition has no YouTube videoId in its URL,
     * so the resolver's rate-limit feedback cannot name the mediaId. Matching
     * the opened URL against the parked stream is what keeps the next open from
     * serving the URL the host just asked us to leave alone.
     */
    fun forgetUrl(url: String) {
        val key = canonicalUrl(url)
        val mediaId = QualityUpgrade.forced.entries.firstOrNull { canonicalUrl(it.value.url) == key }?.key
        if (mediaId == null) {
            // Not silent: the resolver reported this URL as rate-limited and the
            // forced stream is the only copy that would be served again. A
            // no-match means the keys differ (encoding, redirect) and the pin
            // survives, so the next open repeats the paused URL.
            TrackLog.w(TAG, "no forced stream to forget for rate-limited URL: ${LogUrl.of(url)}")
            return
        }
        QualityUpgrade.forget(mediaId)
        StreamChoice.forget(mediaId)
    }

    /** The same URL OkHttp opens, so `Uri` re-encoding cannot lose the match. */
    private fun canonicalUrl(url: String): String = url.toHttpUrlOrNull()?.toString() ?: url

    /**
     * Forgets a replacement that is being reverted, together with the choice
     * that still names it.
     *
     * [QualityUpgrade.forget] drops the forced stream, but [StreamChoice] keeps
     * the replacement recorded when the swap went out. Reopening the previous
     * URI with that choice in place resolves the replacement URL under the old
     * rendition key, which can append a different file to a partial cache entry.
     * The direct-YouTube path already releases both; this is the same hand-back
     * for a revert onto the previous stream.
     */
    fun forgetReverted(mediaId: String) {
        // Log 11-18 18:11 Pompeii: the reverted FLAC (216760ms against 214562ms) was
        // found again by the re-look 150ms later and by the retry a minute on. The
        // copy that just failed its proof stays out of this play's later looks, as a
        // failed audition's does; read before [QualityUpgrade.forget] drops it.
        val reverted = QualityUpgrade.forced[mediaId]
        QualityUpgrade.forget(mediaId)
        StreamChoice.forget(mediaId)
        reverted?.let { excludeReverted(mediaId, it.sourceConfigId, HqHostTracker.hostOf(it.url)) }
    }

    /** The exclusion half of [failedCandidate], for a copy a revert already took off the player. */
    private fun excludeReverted(mediaId: String, sourceConfigId: String?, host: String?) {
        sourceConfigId?.takeIf { it.isNotBlank() }?.let {
            failedSources.getOrPut(mediaId) { ConcurrentHashMap.newKeySet() } += it
        }
        host?.takeIf { it.isNotBlank() }?.let {
            failedHosts.getOrPut(mediaId) { ConcurrentHashMap.newKeySet() } += it
        }
    }

    /**
     * The upgrade generation a rendition key's suffix names: `hifi` is 1,
     * `hifi-2` is 2, and anything else is 0.
     *
     * Used when a plain play request picks among the renditions already on
     * disk. A later generation replaced an earlier one only because it was
     * better, so the newest complete upgrade is the one to open.
     */
    fun upgradeGeneration(tag: String?): Int {
        if (tag == null || !tag.startsWith(UPGRADED)) return 0
        return tag.removePrefix(UPGRADED)
            .removePrefix("-")
            .toIntOrNull()
            ?: 1
    }

    /**
     * Why [QualityUpgrade.couldStillUpgrade] said no, in the words a manual
     * request is answered with.
     */
    fun refusalFor(mediaId: String, uri: Uri?): QualityUpgrade.Refusal = refusalOf(
        hasStream = uri?.getQueryParameter("v") != null,
        musicVideo = uri?.getQueryParameter("m") == "1",
        canSubstitute = SourceResolver.canSubstituteForYouTube(),
    )

    fun refusalOf(hasStream: Boolean, musicVideo: Boolean, canSubstitute: Boolean): QualityUpgrade.Refusal = when {
        !hasStream -> QualityUpgrade.Refusal.NO_STREAM
        // Substitution never matches a music-video row against a catalogue
        // recording (SourceResolver refuses video targets): the listener's way
        // to lossless is the song version of the row, not this one.
        musicVideo -> QualityUpgrade.Refusal.MUSIC_VIDEO
        !canSubstitute -> QualityUpgrade.Refusal.NO_SOURCE
        else -> QualityUpgrade.Refusal.ALREADY_CHECKED
    }

    /**
     * The kind of source behind the stream the decoder is reading, when that is
     * known at all.
     *
     * The configured source is the identity: [NerdStats.Snapshot.sourceConfigId]
     * names the catalogue the bytes came from, and its kind says whether that
     * catalogue is YouTube. Nothing else here is an identity.
     *
     * This used to fall back to [NerdStats.Snapshot.sourceName], and that was
     * wrong in the direction the menu shows: `currentSourceName` ends with "an
     * eleven-character id is YouTube", so a *cached* stream — never resolved in
     * this process, so no config id and no [StreamChoice] — reported the
     * display name "YouTube" for whatever bytes happened to be on disk.
     * Measured (phone 11-05): NEON (rlYOsUfpi3M) played a 30s `audio/mpeg`
     * 128kbps substitute out of the cache, and the player menu offered "Upgrade
     * quality" — which then answered "no better copy found" — instead of the
     * "Revert to original" row that would have gone back to YouTube. A label is
     * a guess; only the source behind the stream is evidence.
     *
     * Null keeps the caller's existing [StreamChoice] and cache-origin answers.
     */
    fun decodedKindOf(mediaId: String): SourceKind? =
        NerdStats.current.value?.takeIf { it.mediaId == mediaId }
            ?.sourceConfigId
            ?.let { SourceRegistry.config(it)?.kind }

    /** The fork's lossless-tier test, kept beside the follow-up rule it feeds. */
    fun isLosslessTier(format: StreamFormat?): Boolean = HqQuality.isLosslessTier(format)

    /**
     * Each source's window on the automatic second look.
     *
     * The live path's four seconds is about a listener waiting on a first note.
     * Here music is already playing, and the first proved lossless copy now ends
     * the race (see `enough` in [SourceResolver.bestAcross]), so a slow source
     * only ever delays a track nothing faster has an answer for. On 11-07 two
     * addons missed the four seconds and answered within ten; missing it cost the
     * track a 60-second wait for [INCONCLUSIVE_RETRY_MS] (63 looks in that log).
     */
    const val AUTOMATIC_SOURCE_TIMEOUT_MS = 12_000L

    /** Sound comparisons one automatic look may spend before it gives up for this play. */
    private const val MAX_AUTOMATIC_PROOFS = 3

    /**
     * What a look can do with [format]. The automatic path only ever swaps in
     * a lossless copy, so anything else is passed over rather than allowed to
     * win; see [automaticProof].
     */
    fun usableByThisLook(manual: Boolean, format: StreamFormat?): Boolean =
        manual || HqQuality.worthProving(format)

    /**
     * What the automatic path swaps in once the race is over: a lossless rung, or
     * failing that a copy that states it is on the high lossy rung.
     *
     * A lossless label demoted to that rung is a transcode, and a rate guessed
     * from the tier asked for is not a rate, so neither counts. Atmos stays out.
     */
    fun automaticSwapTakes(format: StreamFormat?): Boolean =
        HqQuality.isLosslessTier(format) || (
            format != null && format.isLossless != true && !format.kbpsInferred &&
                HqQuality.tierOf(format) == HqTier.HIGH_LOSSY
            )

    /**
     * Whether the next-play prefetch would only fetch again what the saved file now
     * playing already is: a lossless file on the same rung or above (a lower one is
     * [refusesDowngrade]'s). A better rung is still fetched, as before.
     */
    fun nextPlayPrefetchRedundant(playsFile: Boolean, playing: StreamFormat?, candidate: StreamFormat): Boolean =
        playsFile && HqQuality.isLosslessTier(playing) &&
            HqQuality.tierOf(candidate).rank >= HqQuality.tierOf(playing).rank

    /**
     * [KO] HQ-DOWN: the automatic look's last gate before a swap or a next-play
     * prefetch. [playing] is what the decoder measures now (a saved file the look
     * outlived included), not the format the look began against; see
     * [HqQuality.isDowngradeFrom]. A refusal is the look's answer for this play
     * ([QualityUpgrade.asked]), so the same copy is not searched and refused again.
     */
    fun refusesDowngrade(mediaId: String, title: String, playing: StreamFormat?, candidate: StreamFormat): Boolean {
        if (!HqQuality.isDowngradeFrom(playing, candidate)) return false
        QualityUpgrade.asked += mediaId
        TrackLog.i(
            TAG,
            "hq-tier: $title refused downgrade ${playing?.summary} -> ${candidate.summary}; keeping what plays",
            mediaId,
        )
        return true
    }

    /**
     * The best lossy copy a look passed over while it waited for a lossless one.
     *
     * 11-07, twelve hours of the phone's logs: 16 of 91 songs played to their end
     * on YouTube's Opus with JioSaavn's matched 320 kbps in hand and no lossless
     * copy reachable (Telegram had none, Deezer matched and answered 403), the
     * look ending on "not lossless; nothing on this path takes it". The copy has
     * to clear the same sound comparison as any other before it is taken.
     */
    class LossyReserve {
        private var best: SourceStream? = null

        @Synchronized
        fun offer(stream: SourceStream) {
            if (HqQuality.isBetter(stream.format, best?.format)) best = stream
        }

        /** The reserve, once it has passed [verify]; null [verify] means there is no comparison to run. */
        suspend fun proved(
            mediaId: String,
            target: TrackMatcher.Target,
            verify: (suspend (TrackMatcher.Target, SourceStream) -> Boolean)?,
        ): SourceStream? {
            val stream = synchronized(this) { best } ?: return null
            val accepted = verify == null || proofHolds(mediaId, target, stream, verify)
            TrackLog.d(
                TAG,
                "automatic look for $mediaId: no lossless copy; ${stream.format.summary} " +
                    if (accepted) "taken" else "failed its proof",
                about = mediaId,
            )
            return stream.takeIf { accepted }
        }
    }

    /**
     * The gate every candidate of an automatic look clears before it can win:
     * lossless, and then the same sound comparison as ever, run as it arrives.
     *
     * Both halves are for the same reason. The race used to return its best
     * rung unproved, and only then ask whether the path could use it, so one
     * answer it could not use ended the look with the real copies in hand:
     *
     * ```
     *   14:10:58.274  텔레그램 results=8 best=Stressed Out verdict=match    (FLAC 24-bit)
     *   14:10:58.656  Lossless Bridge results=7 best=Stressed Out verdict=match  (FLAC 16-bit)
     *   14:10:58.656  upgrade found: 'Stressed Out' at Dolby Atmos from Trial
     *   14:10:58.657  upgrade for K1FlAphL2p8: Dolby Atmos is not lossless; nothing on this path takes it
     *   ——— nothing, until the listener asked by hand 38.9 seconds later ———
     * ```
     *
     * Proving here rather than after the race also means a candidate that fails
     * its proof hands over to the next one, instead of ending the look.
     *
     * [verify] null means the caller has no comparison, and the format is the
     * whole of the gate.
     *
     * @param reserve keeps a lossy copy this gate passes over; see [LossyReserve].
     */
    fun automaticProof(
        mediaId: String,
        target: TrackMatcher.Target,
        verify: (suspend (TrackMatcher.Target, SourceStream) -> Boolean)?,
        reserve: LossyReserve? = null,
    ): suspend (MusicSource, SourceStream) -> Boolean {
        var proofs = 0
        return { source, stream ->
            when {
                !HqQuality.worthProving(stream.format) -> {
                    if (automaticSwapTakes(stream.format)) reserve?.offer(stream)
                    TrackLog.d(
                        TAG,
                        "automatic look for $mediaId: ${source.displayName}'s ${stream.format.summary} " +
                            "is not lossless; passing over it",
                        about = mediaId,
                    )
                    false
                }
                verify == null -> true
                proofs >= MAX_AUTOMATIC_PROOFS -> {
                    TrackLog.d(
                        TAG,
                        "automatic look for $mediaId: $proofs candidates failed their proof; " +
                            "not proving ${source.displayName}'s",
                        about = mediaId,
                    )
                    false
                }
                else -> {
                    proofs++
                    holdTelegramSession(mediaId, stream)
                    val proved = proofHolds(mediaId, target, stream, verify)
                    if (!proved) releaseTelegramSession(mediaId)
                    proved
                }
            }
        }
    }

    /**
     * The first non-null answer of [lookup] and [search], both started now; the
     * other stops being waited for. A null waits for the other one.
     *
     * The second look used to finish waiting for the direct lookup before it
     * asked anybody, which on 11-07 was 8.1 seconds proving a 30-second MP3
     * preview nothing could use, with Telegram's FLAC not yet asked for. Started
     * together they share the addon calls (a running call is joined, not
     * repeated) and the one reference profile.
     *
     * The lookup itself is left to finish, as it always was: others can be
     * awaiting the same one, and cancelling it would throw at them.
     */
    suspend fun <T : Any> firstAnswerOf(
        lookup: (suspend () -> T?)?,
        search: suspend () -> T?,
    ): T? {
        if (lookup == null) return search()
        return coroutineScope {
            val racing = mutableListOf<Deferred<T?>>(async { lookup() }, async { search() })
            var answer: T? = null
            while (answer == null && racing.isNotEmpty()) {
                val done = select<Deferred<T?>> {
                    racing.forEach { racer -> racer.onAwait { racer } }
                }
                racing.remove(done)
                answer = done.await()
            }
            racing.forEach { it.cancel() }
            answer
        }
    }

    /** Whether [stream] is read through TDLib rather than over HTTP. */
    fun isTelegramStream(stream: SourceStream): Boolean =
        stream.url.startsWith("${TelegramStreamUri.SCHEME}:")

    /**
     * Keeps TDLib's session open from a Telegram candidate's proof to the end
     * of its upgrade.
     *
     * The client closes on its last lease, so the proof's read closing it meant
     * the whole-file read straight after paid a cold session again: its first
     * four megabytes took 2,447 ms on 11-07 against 730 ms for each one after.
     */
    private val telegramSessions = ConcurrentHashMap<String, String>()
    private val telegramSessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun holdTelegramSession(mediaId: String, stream: SourceStream) {
        if (!isTelegramStream(stream)) return
        val track = TelegramStreamUri.trackId(stream.url) ?: return
        if (telegramSessions.putIfAbsent(mediaId, track) == null) TelegramClientManager.beginStream(track)
    }

    /** Off the caller's thread: this waits on the client's worker, and callers are on Main. */
    fun releaseTelegramSession(mediaId: String) {
        val track = telegramSessions.remove(mediaId) ?: return
        telegramSessionScope.launch { TelegramClientManager.endStream(track) }
    }

    /**
     * A replacement that cannot seek can never reach the listener, so waiting
     * for it to buffer past them is waiting for the audition's whole timeout.
     * Near the very start it does not matter: it opens where the song is.
     */
    fun auditionCannotReach(seekable: Boolean, positionMs: Long): Boolean =
        !seekable && positionMs > AUDITION_ANY_SEEK_NEEDED_MS

    private const val AUDITION_ANY_SEEK_NEEDED_MS = 1_000L

    /**
     * Separates the cost of the catalogue search from the cost of the sound
     * comparison, and fills the report used by the upgrade timing line.
     */
    class LookScope(
        private val verify: (suspend (TrackMatcher.Target, SourceStream) -> Boolean)?,
        val excludedSources: Set<String>,
        val excludedHosts: Set<String>,
    ) {
        private val startedNs = System.nanoTime()
        private var verifyNanos = 0L

        val measuredVerify: (suspend (TrackMatcher.Target, SourceStream) -> Boolean)? =
            verify?.let { check ->
                { target: TrackMatcher.Target, stream: SourceStream ->
                    val started = System.nanoTime()
                    try {
                        check(target, stream)
                    } finally {
                        verifyNanos += System.nanoTime() - started
                    }
                }
            }

        fun finish(report: SourceResolver.SearchReport) {
            val elapsedNs = System.nanoTime() - startedNs
            report.verifyMs = verifyNanos / 1_000_000L
            report.searchMs = ((elapsedNs - verifyNanos).coerceAtLeast(0L)) / 1_000_000L
        }
    }

    fun beginLook(
        mediaId: String,
        verify: (suspend (TrackMatcher.Target, SourceStream) -> Boolean)?,
    ): LookScope = LookScope(
        verify = verify,
        excludedSources = failedSources[mediaId].orEmpty().toSet(),
        excludedHosts = failedHosts[mediaId].orEmpty().toSet(),
    )
}
