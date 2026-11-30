package com.music.bitchord.data.sources

import com.music.bitchord.data.model.Song
import java.util.Locale

/**
 * A URL the player can open, and what is expected to come back out of it.
 *
 * [headers] travel with the fetch because some sources bind the stream URL to
 * the request that asks for it — see the User-Agent dance in
 * [StreamResolver][com.music.bitchord.data.innertube.StreamResolver]. Sources
 * that don't care leave it empty.
 */
data class SourceStream(
    val url: String,
    val format: StreamFormat = StreamFormat(),
    val headers: Map<String, String> = emptyMap(),
    /**
     * Whether this is less than was asked for, taken because nothing better
     * turned up in time.
     *
     * Playing it is the right call — a track that plays at 128kbps beats a
     * track that doesn't play — but it is worth knowing, because the reason is
     * usually a catalogue that was slow rather than a catalogue that was
     * missing, and the same question asked again during playback gets a better
     * answer often enough to be worth asking. See
     * [QualityUpgrade][com.music.bitchord.playback.QualityUpgrade].
     */
    val belowRequest: Boolean = false,
    /**
     * How long the catalogue says this recording is, when it says.
     *
     * Carried so that a stream found for a track that is *already playing* can
     * be checked against the length the decoder reports before it is cut in —
     * see [QualityUpgrade][com.music.bitchord.playback.QualityUpgrade.lookAgain].
     * The match that produced this stream was made on a duration claimed by
     * whoever queued the track, which is not the same evidence: measured here,
     * a 163s track was matched to a 189s cut of the same song under the same
     * title, and the only place that was catchable before the audio broke was
     * against the runtime being played.
     */
    val durationSec: Int? = null,
    /**
     * Which [MusicSource.configId] this came from, when the caller knows.
     *
     * Set by [SourceResolver] once a source has actually answered — never by a
     * source itself, since it has no reason to know its own id. Kept so a
     * second look during playback (see
     * [QualityUpgrade][com.music.bitchord.playback.QualityUpgrade]) can leave
     * the source already serving the track out of the search: asking it again
     * for the same recording at the same tier is deterministic and only ever
     * reproduces the stream already playing.
     */
    val sourceConfigId: String? = null,
    /**
     * The source's own id for the track this URL serves, when the caller knows.
     *
     * Set by [SourceResolver] from the matched search row. Kept because the
     * audio verification remembers a verdict per (YouTube id, source track id)
     * — the same catalogue can hold two rows under one title, and one of them
     * may be the cover that the other is not.
     */
    val trackId: String? = null,
    /**
     * The source row's own title and uploader, when the caller had them.
     *
     * The downloaded file is filed under the catalogue song's name, so these
     * are the only names that can still say the source supplied an arrangement
     * (a piano cover, an instrumental, a karaoke backing) rather than the
     * record. See [com.music.bitchord.data.sources.DownloadHealthPolicy].
     */
    val trackTitle: String? = null,
    val trackArtist: String? = null,
    /**
     * The request this URL was resolved for, when the resolver knows.
     *
     * Carried so a URL refused on its first fetch can be re-asked at exactly
     * the same tier. Reconstructing the request from [format] guessed a
     * different rung — a capped row's FLAC read back as a lossless ask — and
     * could fetch a higher tier than the listener's data cap allowed.
     */
    val request: StreamRequest? = null,
    /**
     * Whether the listener picked a stereo row rather than whichever mix the
     * catalogue prefers. A fresh URL for a refused one must stay on that row;
     * asking again without the hint can swap in its Atmos sibling.
     */
    val stereoOnly: Boolean = false,
) {
    /** [KO] muzo: header names only, so a bearer key never reaches a log line through string interpolation. */
    override fun toString(): String = com.music.bitchord.ko.koSourceStreamText(this)
}

/**
 * How much of the stream the caller is willing to pay for.
 *
 * Not a quality *setting* — the setting lives in
 * [AppSettings][com.music.bitchord.data.settings.AppSettings] and is turned
 * into one of these per request, because the answer depends on the connection
 * in hand at the moment a track starts, not on what was chosen in Settings
 * an hour ago on a different network.
 */
sealed interface StreamRequest {
    /** Bit-exact, whatever it costs. Sources that can't do it should say so rather than substitute. */
    data object Lossless : StreamRequest

    /** A transcode at or below [maxKbps]. What a metered connection asks for. */
    data class Capped(val maxKbps: Int) : StreamRequest

    /** Whatever the source considers its best lossy rendition. */
    data object Best : StreamRequest
}

/**
 * Whether a source is reachable and usable, asked before it is trusted with a
 * track.
 *
 * The distinction between [Unreachable] and [Rejected] is the whole point:
 * a server that is down is worth retrying and worth leaving enabled, and one
 * that refused the credentials is neither. Both look identical at the call
 * site otherwise, and a sources screen that renders them the same way sends
 * people to re-type a password that was never wrong.
 */
sealed interface SourceHealth {
    data class Ok(val detail: String? = null) : SourceHealth
    data class Unreachable(val reason: String) : SourceHealth
    data class Rejected(val reason: String) : SourceHealth

    val isOk: Boolean get() = this is Ok
}

/**
 * One place tracks can come from.
 *
 * Deliberately small: a source is asked to search its own catalogue and to turn
 * one of its own track ids into something openable. It is not asked for home
 * feeds, related tracks or radio — those stay with YouTube, which is the only
 * source that has them, and a source interface wide enough to express them
 * would be an interface only one implementation could ever satisfy.
 *
 * Implementations are constructed by [SourceRegistry] from a stored
 * [SourceConfig] and are expected to be cheap to build and safe to hold: no
 * connections are opened until something is actually asked for.
 *
 * All three methods run on IO and may throw; [SourceResolver] and the sources
 * screen are the only callers, and both treat a throw as "this one didn't
 * work" rather than letting it reach the user as a crash.
 */
interface MusicSource {

    /** The configured instance this was built from — unique across the registry. */
    val configId: String

    val kind: SourceKind

    /** What the user named it, falling back to the server's own hostname. */
    val displayName: String

    /**
     * Whether the automatic quality walks may ask this source.
     *
     * True for an ordinary catalogue. Telegram overrides it because its client
     * is deliberately opened only for a request: an automatic walk before a
     * signed-in listener has chosen a chat would have nothing to search and
     * would open TDLib behind their back. Explicit search still uses the source
     * directly — see [SourceResolver].
     */
    val automaticUpgradeEligible: Boolean get() = true

    /**
     * Why [automaticUpgradeEligible] is false, as the `hq-search` verdict.
     *
     * Null when the source is eligible, or when its reason is not worth a log
     * line. Telegram returns `signed-out` so the automatic walk leaves the one
     * line the source plan asks for instead of silently disappearing.
     */
    val automaticUpgradeIneligibleReason: String? get() = null

    /** Reachability and credentials, for the sources screen and for skipping dead sources. */
    suspend fun health(): SourceHealth

    /**
     * Tracks matching [query], as [Song]s already tagged with this source's id
     * so that playing one comes back here — see [SourceRegistry.trackUri].
     *
     * @param waitForAll whether every backend this source fans out to is worth
     *   waiting for. False while someone is staring at a paused player, where
     *   a straggler costs more than the rows it would have added; true for the
     *   background pass that runs *during* playback and can afford the slow
     *   catalogue that turns out to be the one holding the FLAC.
     * @param request the stream this search is being made on behalf of, when it
     *   is being made on behalf of one. A catalogue that describes its rows by
     *   tier — most of them do, in the `audioQuality` a row advertises —
     *   answers a different question at each one, and a search made to find
     *   something to play at 128kbps should not be ranked on FLAC rows the
     *   caller is never going to ask for. Null is a search nobody is about to
     *   stream from: the user typing in the search box, where the best the
     *   catalogue has is exactly what should be shown.
     * @param target the recording [query] was built from, when a known track is
     *   being looked for. Null for the search box. A source whose backend can
     *   match on separate title and artist fields may pass them on; [query]
     *   alone cannot tell two recordings of the same title apart.
     */
    suspend fun search(
        query: String,
        limit: Int = 25,
        waitForAll: Boolean = false,
        request: StreamRequest? = null,
        target: TrackMatcher.Target? = null,
    ): List<Song>

    /**
     * @param trackId this source's own id for the track, as issued by [search].
     * @return an openable stream, or null when this source turns out not to
     *   have the track after all — which is a miss, not an error, and lets
     *   [SourceResolver] move to the next source without logging a failure.
     */
    suspend fun stream(trackId: String, request: StreamRequest): SourceStream?
}
