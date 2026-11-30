package com.music.bitchord.ko

import com.music.bitchord.data.lyrics.LyricsSource

/**
 * The enabled lyrics sources in the priority order the listener set in the
 * sources dialog, for the Lyrics page summary. Sorting by declaration order
 * listed them in a different order from the one they are asked in.
 */
internal fun koLyricsSourcesInOrder(
    order: List<LyricsSource>,
    enabled: Set<LyricsSource>,
): List<LyricsSource> =
    order.filter { it in enabled }.distinct() + enabled.filter { it !in order }.sortedBy { it.ordinal }
