package com.music.bitchord.data.net

/**
 * The order and the time limits for starting a track YouTube refuses here.
 *
 * A region/Premium refusal is not a question that gets better with waiting:
 * the reported start spent 53 s inside one walk before a catalogue copy was
 * allowed to make a sound. This policy bounds each rescue so the listener
 * hears something — the normal copy, the proxy, a high-quality recording, or
 * the next row — within [TOTAL_BUDGET_MS].
 *
 * The steps are deliberately ordered the way the listener expects them:
 * another normal upload of the same recording first, then the overseas proxy,
 * then a high-quality source (played while the existing `hq-verify` pass runs
 * in the background), and only then the next queue row. Nothing here polls:
 * each caller runs one step and moves on when it answers or its deadline
 * expires.
 */
enum class BlockedStartStep {
    DIRECT,
    ALTERNATE,
    PROXY,
    HIGH_QUALITY,
    NEXT_TRACK,
}

/** One rescue and the most time it may spend before the next one starts. */
data class BlockedStartBudget(val step: BlockedStartStep, val timeoutMs: Long)

object BlockedStartPolicy {
    /** The whole rescue, from the play tap to a first sound or the next row. */
    const val TOTAL_BUDGET_MS = 9_000L

    /**
     * The part of [TOTAL_BUDGET_MS] the stream resolver may spend after the
     * first refusal. The rest is reserved for the catalogue search that can
     * actually make a sound on a region-blocked track: 10-31 Betty spent its
     * whole minute inside the resolver and was only then allowed to look for
     * the FLAC that played it. Five seconds leaves the four-second
     * high-quality window intact.
     */
    const val RESOLVER_BUDGET_MS = 5_000L

    /**
     * How long a direct client's refusal is allowed to sit beside InnerTubeX
     * before the proxy is started. The direct answer lands in ~300 ms on this
     * device; nine seconds was the walk that produced the report.
     */
    const val DIRECT_HOLD_MS = 1_000L

    /** Another normal upload of the same recording: one bounded catalogue ask. */
    const val ALTERNATE_TIMEOUT_MS = 1_500L

    /** The overseas player request and its media probe. */
    const val PROXY_TIMEOUT_MS = 2_500L

    /**
     * A high-quality source when YouTube has nothing. The first note is not
     * held for `hq-verify`; that comparison still runs afterwards, on the
     * existing rules, and can refuse the copy while it plays.
     */
    const val HIGH_QUALITY_TIMEOUT_MS = 4_000L

    /**
     * [KO] late-hq (12-17 log, 하루하루 c84VnpGFbrw): a slow proxy leg is not a
     * verdict, so the resolver walked twice (6.7 s + 4.8 s) and the nine
     * seconds were gone before the catalogue rung ran: `high_quality
     * result=none`, skip, and the second tap played from JioSaavn in 1.4 s.
     * When YouTube has used up the budget, the high-quality rung still gets
     * this window of its own before the row is skipped.
     */
    const val HIGH_QUALITY_LATE_FLOOR_MS = 2_500L

    /** The window the high-quality rung runs in: its own share, or the late floor when none is left. */
    fun highQualityWindowMs(sharedTimeoutMs: Long): Long =
        if (sharedTimeoutMs > 0L) sharedTimeoutMs else HIGH_QUALITY_LATE_FLOOR_MS

    /**
     * The steps worth attempting, in the order they are attempted.
     *
     * Walked with [nextStep] rather than written out by hand: the order is the
     * one thing a caller and this policy must agree on, and a separate list
     * would let a later edit reorder one without the other.
     */
    fun plan(proxyAvailable: Boolean, highQualityAvailable: Boolean): List<BlockedStartBudget> =
        buildList {
            var step = nextStep(BlockedStartStep.DIRECT)
            while (step != null && step != BlockedStartStep.NEXT_TRACK) {
                val timeout = when (step) {
                    BlockedStartStep.ALTERNATE -> ALTERNATE_TIMEOUT_MS
                    BlockedStartStep.PROXY -> PROXY_TIMEOUT_MS.takeIf { proxyAvailable }
                    BlockedStartStep.HIGH_QUALITY -> HIGH_QUALITY_TIMEOUT_MS.takeIf {
                        highQualityAvailable
                    }
                    else -> null
                }
                if (timeout != null) add(BlockedStartBudget(step, timeout))
                step = nextStep(step)
            }
            add(BlockedStartBudget(BlockedStartStep.NEXT_TRACK, 0L))
        }

    /** The next step in the fixed order, or null after [BlockedStartStep.NEXT_TRACK]. */
    fun nextStep(step: BlockedStartStep): BlockedStartStep? = when (step) {
        BlockedStartStep.DIRECT -> BlockedStartStep.ALTERNATE
        BlockedStartStep.ALTERNATE -> BlockedStartStep.PROXY
        BlockedStartStep.PROXY -> BlockedStartStep.HIGH_QUALITY
        BlockedStartStep.HIGH_QUALITY -> BlockedStartStep.NEXT_TRACK
        BlockedStartStep.NEXT_TRACK -> null
    }

    /**
     * The time [step] may still spend, never more than what is left of the
     * whole rescue. A spent budget is zero, which means try the next step now
     * rather than start work that can only outlive the listener's patience.
     *
     * Except the high-quality search: it is the rung that actually saved the
     * report's track (10-31 Betty, a FLAC from Qobuz), so it always gets its own
     * window, and the alternate ahead of it leaves that window free instead of
     * eating the last second and sending a playable track to the skip.
     */
    fun timeoutFor(step: BlockedStartStep, elapsedMs: Long): Long {
        val remaining = (TOTAL_BUDGET_MS - elapsedMs.coerceAtLeast(0L)).coerceIn(0L, TOTAL_BUDGET_MS)
        return when (step) {
            BlockedStartStep.DIRECT -> DIRECT_HOLD_MS.coerceAtMost(remaining)
            BlockedStartStep.ALTERNATE -> ALTERNATE_TIMEOUT_MS.coerceAtMost(
                (remaining - HIGH_QUALITY_TIMEOUT_MS).coerceAtLeast(0L),
            )
            BlockedStartStep.PROXY -> PROXY_TIMEOUT_MS.coerceAtMost(remaining)
            // The high-quality window is still the protected rung, but it is
            // now paid for out of the same nine seconds. When the resolver has
            // already spent the budget, starting a four-second catalogue
            // search can only outlive the listener, so the answer is zero and
            // the row moves on.
            BlockedStartStep.HIGH_QUALITY -> HIGH_QUALITY_TIMEOUT_MS.coerceAtMost(remaining)
            BlockedStartStep.NEXT_TRACK -> 0L
        }
    }

    /**
     * The first-audio figure the track summary records: real elapsed time from
     * the play tap, never the zero a late same-row transition used to write.
     *
     * A crossfaded row has genuinely been sounding since before it became
     * current, so its answer is zero. A missing start means the track never
     * made a sound and the summary keeps `firstAudio=-`.
     */
    fun firstAudioMs(selectedAtMs: Long?, nowMs: Long, alreadyAudible: Boolean): Long? = when {
        alreadyAudible -> 0L
        selectedAtMs == null -> null
        else -> (nowMs - selectedAtMs).coerceAtLeast(0L)
    }

    /**
     * The longest one start can still be in flight: the rescue's whole budget
     * plus the high-quality rung's own window, which sits outside it.
     */
    private const val SELECTION_CLOCK_MS = TOTAL_BUDGET_MS + HIGH_QUALITY_TIMEOUT_MS

    /**
     * Whether a row becoming current again is still the same wait, whose clock
     * has to be kept, or a new selection that needs a new one.
     *
     * A source/version swap arrives seconds after the play tap and must not
     * restart the clock, or a track rescued near the end of the budget is
     * reported as 0 ms (10-31). The same row selected again after an idle gap
     * is a different thing: keeping the old clock reported 74 s of silence as
     * that row's first-audio figure, and handed the rescue a budget that was
     * already spent. Past [SELECTION_CLOCK_MS] nothing of the first start is
     * still running, so the clock belongs to the new selection.
     */
    fun stillSameSelection(sameRow: Boolean, elapsedSinceSelectionMs: Long?): Boolean =
        sameRow && elapsedSinceSelectionMs != null &&
            elapsedSinceSelectionMs in 0..SELECTION_CLOCK_MS

    /**
     * The first-audio figure a summary keeps when the same row becomes current
     * again (a version or source refresh).
     *
     * The outgoing summary is written and cleared first, so the new summary
     * cannot read the old measurement from its own fields. The caller passes
     * the value it captured before logging them. A same-id refresh keeps a
     * measurement already taken; otherwise a crossfaded row is zero and a row
     * that has not sounded has no figure yet. This is what stops the 10-31
     * firstAudio=0 being written over a track the listener waited 32 s for.
     */
    fun summaryFirstAudioMs(
        previousVideoId: String?,
        currentVideoId: String?,
        previousFirstAudioMs: Long?,
        alreadyAudible: Boolean,
        previousEnded: Boolean = false,
    ): Long? = when {
        // A repeat of the same row is a new play, not a refresh: the outgoing
        // track ran to its end and the next one has not sounded yet, even
        // though the gapless handoff can make the caller report it audible.
        currentVideoId != null &&
            currentVideoId == previousVideoId &&
            previousEnded -> null
        // A same-row refresh keeps the measurement already taken.
        currentVideoId != null &&
            currentVideoId == previousVideoId &&
            previousFirstAudioMs != null -> previousFirstAudioMs
        alreadyAudible -> 0L
        else -> null
    }

    /**
     * Whether a direct client's refusal is the blocked-start signal that starts
     * the resolver's shared budget. Only a refusal in a gated region counts: an
     * ordinary refusal outside the gate must keep the old unbounded race, so
     * this is the one condition every direct route uses.
     */
    fun directRefusalStartsRescue(gated: Boolean, refused: Boolean): Boolean =
        gated && refused

    /**
     * Whether a direct refusal should start the proxy beside InnerTubeX now.
     *
     * Keeping InnerTubeX in front of an ordinary refusal is deliberate (a
     * learned path must not lose the lead), but a *playing* direct client may
     * not hold the track silent for the thirteen-second walk. The same
     * truth table as before, with the elapsed-time term added:
     *
     *  - direct not refused            -> false (nothing to escalate)
     *  - refused, InnerTubeX finished  -> false (its answer is already in hand)
     *  - refused, InnerTubeX running, under the hold -> false
     *  - refused, InnerTubeX running, at/over the hold -> true
     */
    fun shouldStartProxyEarly(
        directRefused: Boolean,
        innerTubeXStillRunning: Boolean,
        elapsedMs: Long,
    ): Boolean = directRefused && innerTubeXStillRunning && elapsedMs >= DIRECT_HOLD_MS

    /**
     * Whether a gated start should hand the track to the proxy after the same
     * short hold even though no direct client has refused yet.
     *
     * The direct path is benched after five refusals in six tracks, so the
     * first ask on the next blocked row is InnerTubeX alone — the 8-10 s walk
     * in the 11-03 report. Waiting for that walk to refuse left the proxy no
     * time at all (its race window had already expired), which is why the
     * proxy never won. In a gated region the proxy is the known workaround, so
     * it starts beside the first ask once the hold has passed:
     *
     *  - not gated                     -> false (no proxy was asked for)
     *  - InnerTubeX already answered   -> false (its answer is in hand)
     *  - still running, under the hold -> false (let the direct/learned ask lead)
     *  - still running, at/over hold   -> true
     */
    fun shouldStartProxyWhileWaiting(
        gated: Boolean,
        innerTubeXStillRunning: Boolean,
        elapsedMs: Long,
    ): Boolean = gated && innerTubeXStillRunning && elapsedMs >= DIRECT_HOLD_MS

    /**
     * The ceiling for the proxy leg of an early race.
     *
     * A gated start is bounded even before the first refusal arrives: that
     * refusal is what used to earn the short window, and waiting for it was
     * the bug. Outside the gate the old unbounded race is kept untouched.
     */
    fun proxyTimeoutMs(
        gated: Boolean,
        blockedSignal: Boolean,
        elapsedMs: Long,
        remainingMs: Long,
    ): Long =
        if (!gated && !blockedSignal) Long.MAX_VALUE
        else minOf(timeoutFor(BlockedStartStep.PROXY, elapsedMs), remainingMs)

    /**
     * How long a proxy leg may keep asking after its window closed.
     *
     * In rs18-rs20 the leg's answer landed after the window 13 times on rows
     * still waiting for their own sound: 93-2078 ms on eleven of them, 4.4 s and
     * 5.6 s on the other two. Each was thrown away and the start waited up to
     * 26 s more for the InnerTubeX walk. Three seconds keeps the eleven and stays
     * inside the rescue: a window never exceeds [RESOLVER_BUDGET_MS], and the
     * two together still leave the rest of [TOTAL_BUDGET_MS].
     */
    const val LATE_PROXY_GRACE_MS = 3_000L

    /**
     * The proxy leg's own ceiling, measured from the moment it starts: its
     * window plus [LATE_PROXY_GRACE_MS]. It bounds only a wait on the leg
     * alone; while the walk it races is still asking, the leg is not cut (rs22
     * 182a T1tl66trXTQ: answer 1.2 s past the ceiling, walk 143 s later).
     * An unbounded window (outside the gate, no refusal yet) stays unbounded, exactly as before, so no leg there
     * ever outlives it. A spent window ([windowMs] <= 0) starts no leg at all.
     */
    fun lateProxyCeilingMs(windowMs: Long): Long = when {
        windowMs == Long.MAX_VALUE -> Long.MAX_VALUE
        windowMs <= 0L -> 0L
        else -> windowMs + LATE_PROXY_GRACE_MS
    }

    /**
     * Whether a proxy leg is kept racing after its window closed.
     *
     *  - the window already produced a stream -> false (nothing left to want)
     *  - the leg already failed               -> false (it has nothing to add)
     *  - the leg is still asking              -> true
     *  - the leg answered as the window shut  -> true (adopted at once, not dropped)
     */
    fun keepProxyAfterWindow(windowAnswered: Boolean, legActive: Boolean, legAnswered: Boolean): Boolean =
        !windowAnswered && (legActive || legAnswered)

    /**
     * Whether the high-quality source is the next step after the alternate
     * lookup. This is the same condition the playback rescue used before the
     * policy existed, kept as one truth table so a later change cannot let a
     * different recording or a truly gone upload become a catalogue search:
     *
     *  - an alternate was already found            -> false (it plays first)
     *  - the row must keep its recording           -> false (mid-song failure)
     *  - the failure is the network, not the track -> false (retry, not swap)
     *  - the upload itself is gone                 -> false (skip)
     *  - otherwise                                 -> true
     */
    fun shouldSearchHighQuality(
        alternateFound: Boolean,
        allowAlternateRecording: Boolean,
        networkFault: Boolean,
        definitelyGone: Boolean,
    ): Boolean = !alternateFound && allowAlternateRecording && !networkFault && !definitelyGone

    /**
     * Whether the slow extraction failsafe should be skipped after both the
     * direct ladder and the proxy refused. Extraction reads the same watch
     * page and cannot answer a region or Premium gate; spending its attempts
     * is the silence this policy exists to cut.
     */
    fun shouldSkipExtraction(directRefused: Boolean, proxyFailed: Boolean): Boolean =
        directRefused && proxyFailed

    /** The one line every stage writes, in the format the device logs are read by. */
    fun logLine(mediaId: String, step: BlockedStartStep, result: String, ms: Long): String =
        "blocked-start: $mediaId step=${step.name.lowercase()} result=$result ms=${ms.coerceAtLeast(0L)}"

    /**
     * What a resolve has left once no ladder answered.
     *
     * [GONE] and [BLOCKED] are verdicts about the recording or the region, so
     * extraction — which reads the same watch page — can only repeat them.
     * [EXTRACTION] is the only case where the slow failsafe is worth its
     * thirteen seconds.
     */
    fun afterNoStream(gone: Boolean, blockedSignal: Boolean): NoStreamPath = when {
        gone -> NoStreamPath.GONE
        blockedSignal -> NoStreamPath.BLOCKED
        else -> NoStreamPath.EXTRACTION
    }

    /**
     * Whether the slow extraction should run *beside* the InnerTubeX walk
     * rather than after cancelling it.
     *
     * The walk starts with the first ask, so a gated start that spends its
     * direct probe and then its proxy window reaches the fallback with the walk
     * still in flight. The 11-05 log is exactly that: the window closed at
     * 5004 ms, the walk was cancelled there, and extraction answered at
     * 16725 ms. Cancelling it threw away an answer that was one request away
     * and paid the whole extraction for it.
     *
     * A walk still running is therefore raced against extraction: the first
     * real answer is played and the other is stopped, so a late walk can
     * shorten the fallback but can never replace a stream that has already
     * been returned to the player. [NoStreamPath.GONE] and
     * [NoStreamPath.BLOCKED] stay out of it — those are verdicts, and there is
     * nothing left worth racing for.
     */
    fun extractionBesideWalk(path: NoStreamPath, walkStillRunning: Boolean): Boolean =
        path == NoStreamPath.EXTRACTION && walkStillRunning

    /**
     * [KO] C4c-1: whether a blocked start's "unplayable" may be remembered for
     * the ten-minute verdict window.
     *
     *  - no proxy to ask                          -> true (the old verdict)
     *  - the proxy walked and refused or found none -> true
     *  - the proxy only ran out of budget, timed out or was never heard -> false
     *
     * A slow proxy is a network fault, not a fact about the recording: the
     * start still skips or switches as before, but the next tap asks again.
     */
    fun verdictIsFinal(proxyConfigured: Boolean, proxyRefused: Boolean): Boolean =
        !proxyConfigured || proxyRefused

    /**
     * [KO] SX-3: whether a resolve's permanent-looking failure may be stored
     * as an unplayable verdict.
     *
     * [chainFinal] is [com.music.bitchord.data.innertube.StreamResolver.isFinalVerdict]
     * of the failure. A country/Premium gate ([gateRefusal]) is what the proxy
     * exists to answer, so on the extraction exit it is only a verdict when
     * [proxyVerdictFinal] says so (no proxy configured, or the proxy itself
     * refused). A takedown, an age gate or paid content is stored as before.
     */
    fun storeVerdict(chainFinal: Boolean, gateRefusal: Boolean, proxyVerdictFinal: Boolean): Boolean =
        chainFinal && (!gateRefusal || proxyVerdictFinal)
}

/** The path a resolve takes when nothing in the ladder produced a stream. */
enum class NoStreamPath {
    /** The recording is gone; asking any other source answers the same. */
    GONE,

    /** The gate already refused; extraction reads the same watch page. */
    BLOCKED,

    /** No verdict yet: the slow extraction failsafe is the only path left. */
    EXTRACTION,
}
