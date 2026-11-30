package com.music.bitchord.ko

import com.music.bitchord.data.sources.SourceKind

/**
 * [KO] muzo critic round (MUZO-CACHE-1): Muzo bytes and a Muzo pin are kept per
 * YouTube id, not per row. Without this, a row that is not known to be an audio
 * track (`at=0` or no `at`: an MV, a converted video row, a type-unknown row)
 * with the same id as an audio row played earlier was handed that row's cached
 * or pinned Muzo file. User rule: no Muzo for any such row, on any path.
 *
 * Pure (no Android types) so the JVM tests can drive it.
 */
internal object KoMuzoCacheGate {

    /** Appended to the key of an entry that holds Muzo's bytes, for a barred row: its own YouTube copy lives apart. */
    const val SUFFIX = "#nomuzo"

    /**
     * Whether the playback URI is a queue row that is not known to be an audio
     * track. [n] is the row's `n` parameter: every queue row's URI carries it
     * (see `Song.matchQuery`). A bare internal URI (read-ahead, a key lookup)
     * names no row and is left as it was.
     */
    fun barred(n: String?, at: String?): Boolean = n != null && KoMuzoRow.audioTrackParam(at) != true

    /** Whether an entry's served-source tag (`configId|trackId|codec`) names a Muzo config. */
    fun muzoServed(servedSource: String?, kindOf: (String) -> SourceKind?): Boolean =
        servedSource?.substringBefore('|')?.takeIf { it.isNotBlank() }
            ?.let { runCatching { kindOf(it) }.getOrNull() } == SourceKind.MUZO

    /** The key a barred row reads: never an entry holding Muzo's bytes. */
    fun keyFor(key: String, barred: Boolean, muzoCopy: (String) -> Boolean): String =
        if (barred && muzoCopy(key)) key + SUFFIX else key

    fun isDiverted(key: String?): Boolean = key?.contains(SUFFIX) == true

    /**
     * [YOUTUBE]: serve YouTube and leave the id's pin alone. [REPIN]: serve
     * YouTube and pin it, so the entry and the pin name the same file again.
     */
    enum class Step { PROCEED, YOUTUBE, REPIN, REFUSE }

    /**
     * What the resolver does for a barred row's open, before a pin is served.
     * [diverted]: the key is the row's own `#nomuzo` entry. [muzoPinned]: the
     * id's live stream choice is Muzo's. [marked]: the URI names an upgrade
     * entry (`q=`) whose parked stream is gone or was Muzo's.
     *
     * With no Muzo pin, an upgrade entry is re-resolved as before (the walk asks
     * Muzo nothing for a barred row). With one, it fails: neither YouTube nor
     * Muzo is that entry's file. A plain diverted entry is only ever filled from
     * YouTube; the pin stays with the shared entry whose Muzo bytes it continues.
     * A shared entry that holds no Muzo bytes (empty, or YouTube's) is YouTube's:
     * served from YouTube and re-pinned, so a later open of it is not continued
     * by Muzo's file. An entry holding some other file would be spliced either
     * way, so the open fails.
     */
    fun step(
        barred: Boolean,
        diverted: Boolean,
        muzoPinned: Boolean,
        marked: Boolean,
        heldByYouTube: () -> Boolean,
        holdsNothing: () -> Boolean,
    ): Step = when {
        !barred || (!muzoPinned && (!diverted || marked)) -> Step.PROCEED
        marked -> Step.REFUSE
        diverted -> Step.YOUTUBE
        heldByYouTube() || holdsNothing() -> Step.REPIN
        else -> Step.REFUSE
    }
}
