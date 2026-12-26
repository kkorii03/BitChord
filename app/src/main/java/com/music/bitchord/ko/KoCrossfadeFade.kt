package com.music.bitchord.ko

import com.music.bitchord.playback.CrossfadeController

/**
 * [KO] crossfade-fade
 *
 * The planned style's own faders with the transition-only loudness match, and
 * the per-quarter gain samples kept for the end log. An echo out leaves the
 * outgoing fader open: the filter's echo is what takes that song away.
 */
internal fun CrossfadeController.koFadeGainsAt(progress: Float): KoCrossfadeGain.Gains =
    KoCrossfadeGain.Gains(
        incoming = (lanes.gain(false, progress) * koMatchGain(lanes.match.incomingGain, progress)).coerceIn(0f, 1f),
        outgoing = (
            (if (lanes.echo) 1f else lanes.gain(true, progress)) *
                koMatchGain(lanes.match.outgoingGain, progress, easeIn = true)
            ).coerceIn(0f, 1f),
    )

/**
 * The loudness match at [progress]: eased back to unity over the last
 * [CrossfadeController.LOUDNESS_MATCH_RELEASE] of the blend, so nothing steps
 * at the end. [easeIn] is for the outgoing song, which is already being heard
 * at its own level: some v1.12 styles hold its fader at full well into the
 * blend, and the match then dropped it by up to 6 dB on the first tick.
 */
internal fun koMatchGain(planned: Double, progress: Float, easeIn: Boolean = false): Float {
    val release = CrossfadeController.LOUDNESS_MATCH_RELEASE
    val weight = minOf(
        ((1f - progress) / release).coerceIn(0f, 1f),
        if (easeIn) (progress / release).coerceIn(0f, 1f) else 1f,
    ).toDouble()
    return (1.0 + (planned - 1.0) * weight).toFloat().coerceIn(0f, 1f)
}

/**
 * Records each quarter at the moment the fade crosses it, using the same fader
 * functions playback uses. A skipped tick therefore still reports the gain at
 * 25/50/75 rather than whatever the next tick happened to be.
 */
internal fun CrossfadeController.koLogFadeGains(progress: Float) {
    if (progress <= ko.lastFadeProgress) return
    ko.lastFadeProgress = progress
    while (ko.lastFadeQuarter < 3 && progress >= (ko.lastFadeQuarter + 1) * 0.25f) {
        val quarter = ko.lastFadeQuarter + 1
        val gains = koFadeGainsAt(quarter * 0.25f)
        ko.fadeQuarterGains[quarter - 1] =
            "${quarter * 25}%=${KoCrossfadeLog.gainText(gains.incoming)}/${KoCrossfadeLog.gainText(gains.outgoing)}"
        ko.lastFadeQuarter = quarter
    }
}
