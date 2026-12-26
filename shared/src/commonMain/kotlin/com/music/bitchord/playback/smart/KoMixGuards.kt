package com.music.bitchord.playback.smart

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

/** How far two tracks' perceived loudness may be matched, in dB. */
const val MAX_LOUDNESS_MATCH_DB = 6.0

/** Per-side gains for a transition-only loudness match, plus the incoming side's dB correction. */
data class LoudnessMatch(
    val incomingGain: Double = 1.0,
    val outgoingGain: Double = 1.0,
    /** Positive means the incoming track is quieter and the outgoing side is trimmed instead. */
    val gainDb: Double = 0.0,
)

/**
 * Matches the two sides of a blend to each other without ever boosting.
 *
 * A player's volume cannot exceed unity, so a quieter incoming track is
 * matched by trimming the louder outgoing one instead. The result is the same
 * relative balance, it needs no extra headroom, and both gains are back at 1
 * the moment the transition ends.
 */
fun loudnessMatch(outgoingLufs: Double, incomingLufs: Double): LoudnessMatch {
    if (!outgoingLufs.isFinite() || !incomingLufs.isFinite()) return LoudnessMatch()
    // Zero is the model's "not measured" default (old caches and unanalysed
    // tracks); real programme loudness is always negative. Treating it as a
    // value would trim the other side by up to 6 dB while one analysis is
    // still pending.
    if (outgoingLufs >= 0.0 || incomingLufs >= 0.0) return LoudnessMatch()
    if (outgoingLufs <= -69.0 || incomingLufs <= -69.0) return LoudnessMatch()
    val db = (outgoingLufs - incomingLufs).coerceIn(-MAX_LOUDNESS_MATCH_DB, MAX_LOUDNESS_MATCH_DB)
    if (abs(db) < 0.5) return LoudnessMatch()
    return if (db < 0) {
        LoudnessMatch(
            incomingGain = 10.0.pow(db / 20.0).coerceIn(0.5, 1.0),
            outgoingGain = 1.0,
            gainDb = db,
        )
    } else {
        LoudnessMatch(
            incomingGain = 1.0,
            outgoingGain = 10.0.pow(-db / 20.0).coerceIn(0.5, 1.0),
            gainDb = db,
        )
    }
}

/**
 * [KO] What the fork's old planner and policy protected, held around upstream's
 * [MixPlanner] instead of inside it, so the ten styles stay upstream's.
 */
object KoMixGuards {

    /** What a track says about itself, for [seamReason]. */
    data class TrackText(val title: String = "", val artist: String = "", val album: String = "")

    /** Less room than this inside the guard and the measured end of the song is no evidence. */
    private const val MIN_GUARDED_RUNWAY_SEC = 0.5

    /**
     * [MixPlanner.plan], kept inside [AutomixWorkPolicy.smartArmTooEarly].
     *
     * The controller never arms a plan that starts more than
     * [AutomixWorkPolicy.EARLY_MIX_GUARD_MS] before its fade could, so such a
     * pair used to lose its mix altogether. It is planned again with the whole
     * mix inside that window: same songs, same grids, only the early outro is
     * no longer an anchor. When even the measured end of the sound lies before
     * the window (a tail analysis on the wrong timeline, or a long silent
     * tail), that measurement is dropped and the pair gets the un-analysed
     * crossfade at the end of the file.
     */
    fun plan(input: MixPlanInput): MixPlan {
        val natural = MixPlanner.plan(input)
        if (!tooEarly(natural, input)) return natural
        val guarded = MixPlanner.plan(
            input.copy(
                out = input.out.copy(outroStartTime = 0.0),
                earliestOutSec = max(
                    input.earliestOutSec,
                    input.outDurationSec - AutomixWorkPolicy.EARLY_MIX_GUARD_MS / 1000.0,
                ),
            ),
        )
        if (guarded.facts.runwaySec > MIN_GUARDED_RUNWAY_SEC && !tooEarly(guarded, input)) return guarded
        return MixPlanner.plan(input.copy(out = TrackAnalysis(trackId = input.outId)))
    }

    private fun tooEarly(plan: MixPlan, input: MixPlanInput): Boolean = AutomixWorkPolicy.smartArmTooEarly(
        transitionStartMs = (plan.mixOutSec * 1000).toLong(),
        durationMs = (input.outDurationSec * 1000).toLong(),
        fadeMs = (plan.durationSec * 1000).toLong(),
    )

    /** The loudness match for [plan]: none for a gapless join, where nothing overlaps. */
    fun loudnessMatch(plan: TransitionPlan, out: TrackAnalysis, into: TrackAnalysis): LoudnessMatch =
        if (plan.mixStyle == MixStyleId.SEAM.id) {
            LoudnessMatch()
        } else {
            com.music.bitchord.playback.smart.loudnessMatch(out.loudnessLufs, into.loudnessLufs)
        }

    /** Spoken word, in any of a track's title, artist or album: mixing it is never wanted. */
    private val SPOKEN_TEXT = Regex(
        """\b(podcast|episode|audiobook|speech|concert)\b""",
        RegexOption.IGNORE_CASE,
    )

    /** Music whose movements run into each other: joined, not faded, unless it has an outro to fade over. */
    private val CLASSICAL_TEXT = Regex(
        """\b(classical|orchestra|symphony|opera)\b""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * A live recording, read off a title or album. Only the way a release *labels*
     * one counts — "(Live)", "[Live at Wembley]", "Song - Live", an album called
     * "Live at …" or "Live: …" — because the bare word was matching ordinary song
     * titles: "Live It Up", "Live Your Life", "Live While We're Young" were all
     * refused a mix, and a refused pair gets no seek-bar marker either.
     */
    private val LIVE_TEXT = Regex(
        // A bracketed tag: "(Live)", "(Acoustic Live)", "[Live at Wembley]", "(Live Version)".
        """[(\[]\s*(?:[^)\]]*\s)?live(?:\s+(?:at|from|in|on|version|session|recording|performance|edit)\b[^)\]]*)?\s*[)\]]""" +
            // A dash suffix: "Song - Live", "Song – Live from the Garden".
            """|[-–—]\s*live(?:\s+(?:at|from|in|on|version|session|recording|performance|edit)\b.*)?\s*$""" +
            // A live album: "Live at Wembley", "Live: At The Hall".
            """|^\s*live\s*(?::|\s(?:at|from|in|on)\b)""",
        RegexOption.IGNORE_CASE,
    )

    private fun TrackText.isSpoken() = SPOKEN_TEXT.containsMatchIn("$title $artist $album")

    // Not the artist for "live": there is a band called Live.
    private fun TrackText.runsOn() = LIVE_TEXT.containsMatchIn(title) || LIVE_TEXT.containsMatchIn(album) ||
        CLASSICAL_TEXT.containsMatchIn("$title $artist $album")

    /**
     * Why this pair is joined without a mix, or null when it may have one.
     *
     * Worded like the controller's own seam reasons: the status line shows what
     * is before the colon.
     */
    fun seamReason(
        out: TrackAnalysis,
        outDurationSec: Double,
        outText: TrackText,
        inText: TrackText,
    ): String? {
        if (outText.isSpoken() || inText.isSpoken()) return "spoken word: gapless"
        val outroAtEnd = out.isUsable && outDurationSec > 0 &&
            out.outroStartTime >= MixPlanner.LAST_PART_SHARE * outDurationSec
        if (!outroAtEnd && (outText.runsOn() || inText.runsOn())) return "live or classical: gapless"
        return null
    }
}
