package com.music.bitchord.ko

import com.music.bitchord.data.NerdStats

/**
 * [KO] fix1208: whether the player's quality badge says "Upgrading quality"
 * (품질 업그레이드 중).
 *
 * Upstream's rule is kept as it was: a lossless race still running for this
 * track with nothing lossless measured yet, or a lossless request still
 * buffering with nothing measured at all. The fork adds one thing: a video row
 * is never upgraded (user decision), so it never says it is, buffering and slow
 * resolves included. "Video row" is the one flag the upgrade path already uses:
 * `Song.isVideo`, which is the playback URI's `&m=1` and `Target.isVideo` behind
 * "no upgrade look … video-row" and next-prep "hq=none(video)".
 */
object KoUpgradeBadge {
    fun upgrading(
        videoRow: Boolean,
        stillRacing: Boolean,
        isLoading: Boolean,
        losslessRequested: Boolean,
        measured: NerdStats.Snapshot?,
    ): Boolean = !videoRow &&
        ((stillRacing && measured?.isLossless != true) || (isLoading && losslessRequested && measured == null))
}
