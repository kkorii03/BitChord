package com.music.bitchord.data.sources

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.proxy.ProxyRouter
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.addon.AddonAuthException
import com.music.bitchord.data.sources.addon.AddonAuth
import com.music.bitchord.data.sources.addon.AddonClient
import com.music.bitchord.data.sources.addon.AddonException
import com.music.bitchord.data.sources.addon.AddonManifest
import com.music.bitchord.data.sources.addon.AddonNotFound
import com.music.bitchord.data.sources.addon.AddonStream
import com.music.bitchord.data.sources.addon.AddonTrack
import com.music.bitchord.data.sources.addon.AddonUnavailable
import com.music.bitchord.data.sources.addon.SourceFormats
import com.music.bitchord.playback.StreamContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.Locale

/**
 * A [MusicSource] backed by one addon server the user pointed at.
 *
 * The [config]'s [SourceConfig.baseUrl] is the addon's own URL — the thing
 * pasted on the sources screen, token and all. Everything below that is
 * [AddonClient]: this class is the translation between what the addon says and
 * what the rest of the app understands, and it is deliberately the only place
 * that knows both vocabularies.
 *
 * Where [ModuleSource] has to fan out across every plugin in an index and
 * reconcile their answers, one addon is one catalogue and one search. There is
 * no interleaving, no per-module budget and no engine pool, which is most of
 * why this file is a third the length of that one. A user wanting two
 * catalogues adds two addons, and [SourceRegistry] walks them in order.
 */
class AddonSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = config.kind
    override val displayName: String get() = config.displayName

    /** Holds the pick for this instance's life: changing it is an edit, and [SourceRegistry] rebuilds on one. */
    private val client = AddonClient(config.baseUrl, config.pickedQuality)

    /**
     * When this addon last refused the credential, so [health] can say so even
     * while the manifest is cached and still answers.
     *
     * A manifest is public metadata and is cached for ten minutes; the search
     * and stream endpoints are where the token is actually spent. Without this
     * mark a 401 on `/search` would leave the sources screen reporting `Ok`
     * until the manifest cache expired, hiding the only fix the listener has.
     * Cleared by any successful request, and treated as stale after
     * [AUTH_FAILURE_MEMORY_MS].
     */
    @Volatile
    private var lastAuthFailureAtMs: Long = 0L

    /** The HTTP status of that refusal: a 402 is a spent quota, not a bad credential. */
    @Volatile
    private var lastAuthStatus: Int = 0

    /**
     * Rows this addon has recently handed over, by their own track id.
     *
     * Two things need them after the fact and neither is reachable from a bare
     * id. The first is the duration the catalogue claimed, which
     * [QualityUpgrade][com.music.bitchord.playback.QualityUpgrade] checks a
     * substitute against before cutting it into a track already playing — a
     * match on title and artist alone has put a 189s cut under a 163s
     * recording before. The second is the row's own `streamURL`, which the
     * spec allows in place of a `/stream` answer and which is the only thing
     * left to try when that endpoint has nothing.
     *
     * Bounded and cleared wholesale rather than pruned: it is an optimisation
     * on both counts, and a miss costs a field of metadata, not a track.
     */
    private val rows = Collections.synchronizedMap(
        object : LinkedHashMap<String, AddonTrack>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, AddonTrack>) = size > MAX_ROWS
        },
    )

    // ── Manifest policy ───────────────────────────────────────────────────

    /** The stored config as it is now: the manifest switches change without this source being rebuilt. */
    private val live: SourceConfig get() = SourceRegistry.config(config.id) ?: config

    /**
     * True while this addon asked for a lossless output (`checkValidLossless`)
     * and none is connected. Checked before every request this class makes —
     * [SourceRegistry.active] already leaves the addon out of the walks, but a
     * queued track names its source directly and arrives here regardless.
     */
    private fun shutOut(what: String): Boolean {
        if (!live.awaitsLosslessOutput) return false
        TrackLog.d(TAG, "${config.displayName}: no lossless output connected; not asking it for $what")
        return true
    }

    /**
     * [shutOut], then the manifest's current answer, then [shutOut] again — so
     * an addon that has just turned the switch on is stopped before the request
     * rather than after it. The manifest is the client's shared, cached copy,
     * which the request was about to read for its settings anyway.
     *
     * An addon that doesn't declare `bitchordAuth` is out of date but still
     * used: the sources screen flags it, and nothing is sent to it but the
     * plain requests it has always had. One that declares it needs this device
     * verified. While the device was just refused, every request would fail
     * the same way before leaving the phone, so none is made, and the reason is
     * logged once rather than once per query.
     */
    private suspend fun admitted(what: String): Boolean {
        if (shutOut(what)) return false
        val declared = refreshPolicy()
        if (shutOut(what)) return false
        if ((declared ?: live.bitchordAuth) != true) return true
        AddonAuth.standingRefusal()?.let { reason ->
            if (reason != loggedRefusal) {
                loggedRefusal = reason
                TrackLog.d(TAG, "${config.displayName}: skipped until verification is retried — $reason")
            }
            return false
        }
        loggedRefusal = null
        return true
    }

    /** The refusal [admitted] last logged a skip for, so a run of skips costs one line. */
    @Volatile
    private var loggedRefusal: String? = null

    /**
     * Reads the manifest (the client's cached copy when there is one) and
     * stores what it says. An addon with no usable manifest is recorded as out
     * of date, since it has nowhere to declare `bitchordAuth`; a manifest that
     * merely couldn't be fetched just now changes nothing.
     *
     * Returns whether the addon is up to date by what was just read, or null
     * when nothing could be read and the stored answer has to stand.
     */
    suspend fun refreshPolicy(): Boolean? =
        client.manifest().fold(
            onSuccess = { manifest ->
                recordPolicy(manifest)
                manifest.requiresBitChordAuth
            },
            onFailure = { failure ->
                if (failure is AddonException) {
                    SourceRegistry.markAddonOutdated(config.id)
                    false
                } else {
                    null
                }
            },
        )

    private fun recordPolicy(manifest: AddonManifest) =
        SourceRegistry.updatePolicy(
            config.id,
            manifest.downloadsAllowed,
            manifest.requiresLosslessOutput,
            manifest.qualityOptions,
            manifest.requiresBitChordAuth,
        )

    // ── Health ────────────────────────────────────────────────────────────

    /**
     * Whether this addon is there and is one this app can use.
     *
     * The manifest answers all three questions at once — reachable, well
     * formed, and declaring the two resources a track needs — which is why the
     * distinction [SourceHealth] draws is available here for free.
     * [AddonException] is the addon or its URL being wrong in a way no amount
     * of retrying fixes, and so is a rejection; anything else is a server
     * having a bad minute and is worth trying again on the next track.
     */
    override suspend fun health(): SourceHealth = withContext(Dispatchers.IO) {
        if (config.baseUrl.isBlank()) {
            return@withContext SourceHealth.Rejected("애드온 URL이 필요합니다")
        }
        if (shutOut("a health check")) {
            return@withContext SourceHealth.Rejected(NEEDS_LOSSLESS_OUTPUT)
        }
        SourceFormats.repositoryReason(config.baseUrl)?.let {
            return@withContext SourceHealth.Rejected(it)
        }
        client.manifest().fold(
            onSuccess = { manifest ->
                recordPolicy(manifest)
                // The manifest just read may itself be what asks not to be
                // contacted without a lossless output; honour it before the
                // `/search` probe below.
                if (shutOut("a health check")) {
                    return@fold SourceHealth.Rejected(NEEDS_LOSSLESS_OUTPUT)
                }
                if (authRecentlyRejected()) {
                    return@fold SourceHealth.Rejected(authRejectedReason())
                }
                // An addon that asks for auth is still not usable if this device
                // can't be verified. Said here, in the auth service's words,
                // because otherwise the row reads healthy while every search
                // fails, and the reason is only in the log.
                if (manifest.requiresBitChordAuth) client.checkAuth().exceptionOrNull()?.let { failure ->
                    val reason = failure.message ?: "BitChord couldn't verify this device"
                    return@fold if (failure is AddonUnavailable) {
                        SourceHealth.Unreachable(reason)
                    } else {
                        SourceHealth.Rejected(reason)
                    }
                }
                // A healthy manifest only says the host is reachable: the
                // token is spent on `/search`, and a fresh instance (after a
                // restart or a registry rebuild) has no local auth mark yet.
                // Ask once so a refused credential cannot hide behind the
                // ten-minute manifest cache and still report `Ok`.
                val probeFailure = client.probeSearch().exceptionOrNull()
                if (probeFailure is AddonAuthException) {
                    noteAuthFailure(probeFailure.status)
                    return@fold SourceHealth.Rejected(authRejectedReason())
                }
                // The auth service itself being unreachable is the connection,
                // not a refusal: say so rather than reading as rejected.
                if (probeFailure is AddonUnavailable) {
                    return@fold SourceHealth.Unreachable(
                        probeFailure.message ?: "BitChord couldn't verify this device",
                    )
                }
                SourceHealth.Ok(
                    listOfNotNull(
                        manifest.displayName.takeIf { it.isNotBlank() },
                        manifest.version.takeIf { it.isNotBlank() }?.let { "v$it" },
                    ).joinToString(" ").ifBlank { null },
                )
            },
            onFailure = { failure ->
                // No readable manifest is not the same as no addon. The
                // endpoints are what this app uses; the manifest only describes
                // them, and an addon that never published one is healthy the
                // moment it answers a search. Reported plainly rather than as a
                // success with a hidden caveat, so the row says which of the two
                // kinds of working this is. It has nowhere to declare
                // `bitchordAuth`, though, so it is recorded as out of date and
                // the row flags that on its own line.
                if (failure is AddonException) SourceRegistry.markAddonOutdated(config.id)
                val probe = client.probeSearch()
                if (probe.isSuccess) {
                    TrackLog.d(TAG, "${config.displayName}: no manifest, but search answers")
                    return@fold SourceHealth.Ok("매니페스트 없음 · 검색은 가능")
                }
                // The probe is the only thing that has actually looked at what
                // /search returns. When it says the answer was a web page or
                // not a search list, that is the reason to show — not the
                // missing manifest that led here. Every other AddonException
                // (an empty body, a 4xx) is left to the manifest failure's own
                // classification below: those are temporary or besides the
                // point, not proof that the address is not an addon.
                val probeFailure = probe.exceptionOrNull()
                if (probeFailure is AddonException &&
                    probeFailure.message == SourceFormats.NOT_ADDON_URL
                ) {
                    return@fold SourceHealth.Rejected(SourceFormats.NOT_ADDON_URL)
                }
                val reason = failure.message ?: "애드온에 연결할 수 없습니다"
                if (failure is AddonAuthException) {
                    SourceHealth.Rejected(authRejectedReason(failure.status))
                } else if (failure is AddonException) {
                    SourceHealth.Rejected(reason)
                } else {
                    TrackLog.w(TAG, "addon unreachable for ${config.displayName}: $reason")
                    SourceHealth.Unreachable(reason)
                }
            },
        )
    }

    /**
     * What the addon calls itself, or null if it has not said yet.
     *
     * The sources screen stores this into the config's label so the row reads
     * "Unified · Quality First" rather than "unified-addon.netlify.app". Asking
     * the addon is the only honest way to get that: a hostname is where a thing
     * is, not what it is, and there is no reason to make a user invent a name
     * for something that already published one.
     *
     * Free after [health] — the manifest is shared and cached by the client, so
     * this reads what the probe already fetched.
     */
    suspend fun manifestName(): String? =
        if (shutOut("its name")) null else client.manifest().getOrNull()?.displayName?.ifBlank { null }

    // ── Search ────────────────────────────────────────────────────────────

    /**
     * One request, one catalogue, in the order the addon returned it.
     *
     * [waitForAll] is ignored, and has nothing here to mean: it exists so a
     * background pass can wait out the slow plugin in a module index, and an
     * addon is a single call whose entire cost is one HTTP round trip.
     *
     * The tier is [request]'s when a stream is what this search is for, and
     * lossless otherwise. Asking at the tier that will actually be streamed is
     * the point: a tier-aware catalogue describes its rows differently per
     * tier, and a metered listener searching for something to play at 128kbps
     * was being handed rows advertising a FLAC this app was never going to ask
     * that addon for — ranked on a quality claim that would not survive the
     * `/stream` call. A search with no request behind it is the search box,
     * where the best the catalogue holds is exactly what should be shown.
     *
     * The order is left exactly as it arrived.
     * [TrackMatcher][com.music.bitchord.data.sources.TrackMatcher] decides which
     * rows are the recording and [SourceResolver] decides which to open; an
     * addon knows its own catalogue better than a re-sort here would.
     */
    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> =
        withContext(Dispatchers.IO) {
            if (query.isBlank()) return@withContext emptyList()
            if (!admitted("a search")) return@withContext emptyList()
            val tier = request?.tier ?: AddonClient.TIER_LOSSLESS
            val tracks = client.search(
                query,
                tier,
                // The track's own metadata, not the query's folded words.
                title = target?.title.orEmpty(),
                artist = target?.artist.orEmpty(),
            ).getOrElse { failure ->
                if (failure is CancellationException) throw failure
                TrackLog.w(TAG, "${config.displayName}: search failed — ${failure.message}")
                if (failure is AddonAuthException) {
                    noteAuthFailure(failure.status)
                } else {
                    // The empty list below reads as "this catalogue does not
                    // have it" unless the failure is reported, and the resolver
                    // then remembers that for ten minutes. An answer nobody could
                    // read, an empty body, a 4xx and a 404 on `/search` (which,
                    // unlike one on `/stream`, is not about a track) are none of
                    // them that answer.
                    val unavailable = failure as? AddonUnavailable
                    SourceResolver.reportSourceFailure(
                        config.id,
                        network = unavailable?.transport == true,
                        restUntilMs = unavailable?.restUntilMs ?: 0L,
                    )
                }
                return@withContext emptyList()
            }
            lastAuthFailureAtMs = 0L
            tracks.asSequence()
                .filter { it.id.isNotBlank() && it.title.isNotBlank() }
                .take(limit)
                .map { track ->
                    rows[track.id] = track
                    Song(
                        videoId = SourceRegistry.trackKey(config.id, track.id),
                        title = track.title,
                        artist = track.artist,
                        albumName = track.album.ifBlank { null },
                        thumbnailUrl = track.artwork,
                        durationText = track.durationSec?.let {
                            "${it / 60}:${"%02d".format(Locale.ROOT, it % 60)}"
                        },
                        // Atmos is read before the tier label and not from it.
                        // Tidal publishes its immersive rows as
                        // `audioQuality: LOW`, so a row scored on that label
                        // alone sorts the one mix the listener turned Atmos on
                        // for *below* every stereo row — see
                        // [AddonTrack.isDolbyAtmos].
                        sourceQuality = if (track.isDolbyAtmos) {
                            ModuleSource.DOLBY
                        } else {
                            ModuleSource.qualityTier("${track.audioQuality} ${track.format}")
                        },
                        sourceHiRes = !track.isDolbyAtmos && track.isHiRes,
                    )
                }
                .toList()
        }

    // ── Stream ────────────────────────────────────────────────────────────

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? =
        stream(trackId, request, stereoOnly = false)

    /**
     * As [stream], for a row the listener picked from the Addons search.
     *
     * [stereoOnly] is that row being the stereo mix, and it withholds the
     * `?atmos=auto` every other request carries — see [AddonClient.stream].
     * Only the pinned play of a row asks for this; matching a YouTube track
     * to an addon and the upgrade passes still welcome whichever mix the
     * addon thinks best.
     */
    suspend fun stream(trackId: String, request: StreamRequest, stereoOnly: Boolean): SourceStream? =
        streamInternal(trackId, request, stereoOnly, fresh = false)

    /**
     * As [stream], but forces `/stream` to answer again instead of reusing a
     * completed answer.
     *
     * A URL that was refused on its first fetch may have been minted for one
     * request only; asking the addon for another is the one way to learn a
     * replacement. In-flight work is still shared, so a retry beside a request
     * already on the wire cannot double the load.
     */
    internal suspend fun streamFresh(
        trackId: String,
        request: StreamRequest,
        stereoOnly: Boolean = false,
    ): SourceStream? = streamInternal(trackId, request, stereoOnly, fresh = true)

    private suspend fun streamInternal(
        trackId: String,
        request: StreamRequest,
        stereoOnly: Boolean,
        fresh: Boolean,
    ): SourceStream? =
        withContext(Dispatchers.IO) {
            if (!admitted("a stream")) return@withContext null
            val tier = request.tier
            val result = if (fresh) {
                client.streamFresh(trackId, tier, stereoOnly)
            } else {
                client.stream(trackId, tier, stereoOnly)
            }
            val answer = result.getOrNull()

            if (answer == null) {
                // A 404 is the addon saying it does not hold this recording,
                // which is a miss and belongs in no log. Anything else is a
                // fault worth a line, and both end the same way: whatever the
                // search row had, else null so [SourceResolver] moves on.
                val failure = result.exceptionOrNull()
                if (failure !is AddonNotFound) {
                    TrackLog.w(TAG, "${config.displayName}: stream failed for $trackId — ${failure?.message}")
                }
                if (failure is AddonAuthException) {
                    noteAuthFailure(failure.status)
                    // The row's own URL is not a way around a refused
                    // credential: handing it back would make this look like a
                    // successful match and clear the source's rest, hiding the
                    // refusal from the resolver and the listener.
                    return@withContext null
                }
                if (failure is AddonUnavailable) {
                    SourceResolver.reportSourceFailure(
                        config.id,
                        network = failure.transport,
                        restUntilMs = failure.restUntilMs,
                    )
                }
                return@withContext fromRow(trackId, tier, request, stereoOnly)
            }

            val url = answer.url.ifBlank { null } ?: run {
                // The addon answered, and said it has nothing for this one. Its
                // own words when it gave any: some report a backend that came
                // up empty, others a credential the user has to go and set on
                // the addon's own setup page — and that second kind is only
                // ever actionable if it is said out loud here.
                TrackLog.w(
                    TAG,
                    "${config.displayName}: no stream for $trackId" +
                        (answer.error?.ifBlank { null }?.let { " — $it" } ?: ""),
                )
                return@withContext fromRow(trackId, tier, request, stereoOnly)
            }

            lastAuthFailureAtMs = 0L
            openable(url, answer, trackId, tier, request, stereoOnly).also { stream ->
                if (stereoOnly && stream?.format?.isDolbyAtmos == true) {
                    TrackLog.w(
                        TAG,
                        "${config.displayName}: asked for the stereo mix of $trackId with no Atmos hint " +
                            "and was sent Atmos anyway",
                    )
                }
            }
        }

    /**
     * The stream the search row carried, when the `/stream` call had nothing.
     *
     * The spec allows a row to publish its own `streamURL` and says a host may
     * skip the stream call entirely when one is present. This app does not skip
     * it — a row's URL comes with none of the codec, container and transport
     * metadata that decides how the player opens it, and giving that up to save
     * one round trip is a poor trade. As a *fallback* it is worth having: an
     * addon that serves permanent direct links and treats `/stream` as optional
     * is otherwise unplayable here for no good reason.
     */
    private fun fromRow(
        trackId: String,
        tier: String,
        request: StreamRequest,
        stereoOnly: Boolean,
    ): SourceStream? {
        val row = rows[trackId] ?: return null
        val url = row.streamURL?.ifBlank { null } ?: return null
        TrackLog.d(TAG, "${config.displayName}: using the search row's own URL for $trackId")
        return openable(
            url,
            AddonStream(url = url, format = row.format),
            trackId,
            tier,
            request,
            stereoOnly,
        )
    }

    /**
     * Everything between a URL the addon named and one the player may open.
     *
     * Three refusals, each of which is the only place it can be caught:
     *
     *  - **Unopenable.** [ModuleSource.malformed] is OkHttp's own parser plus
     *    the doubled-origin test, asked here where refusing costs nothing.
     *  - **Encrypted.** The spec forbids an addon sending a protected rendition
     *    unless the request asked for one, and this app never does. Handing the
     *    player bytes it has no key for fails later and less clearly.
     *  - **Immersive, on a device that can't.** [ModuleSource.unplayable] again,
     *    for exactly the reason set out there: an Atmos rendition is routinely
     *    the *only* one offered for a track, so there is no lower sibling to
     *    fall back to and refusing is what lets another source be heard.
     */
    private fun openable(
        url: String,
        answer: AddonStream,
        trackId: String,
        tier: String,
        request: StreamRequest,
        stereoOnly: Boolean,
    ): SourceStream? {
        if (ModuleSource.malformed(url)) {
            TrackLog.w(
                TAG,
                "${config.displayName}: malformed URL for $trackId; skipping it — ${AddonClient.redact(url)}",
            )
            return null
        }
        if (answer.isEncrypted) {
            TrackLog.w(
                TAG,
                "${config.displayName}: $trackId came back encrypted, which BitChord never asked for — passing",
            )
            return null
        }

        val format = formatOf(answer, url, tier)
        if (ModuleSource.unplayable(format, atmosAllowed = DeviceCodecs.atmosWanted)) {
            val why = DeviceCodecs.atmosRefusal()
            TrackLog.w(
                TAG,
                "${config.displayName}: answered a $tier request with ${format.summary}, $why — passing",
            )
            return null
        }

        // Said out loud rather than left to be sniffed. An addon serving an HLS
        // playlist from an extensionless path — which the reference addon does,
        // at `/dash/{id}` — is the exact shape that reaches a progressive
        // extractor and fails as an unreadable container. The addon told us
        // what it is; the player only needed to be passed it on.
        answer.transport?.let { StreamContainer.declare(url, it) }

        // The URL is usually a CDN, not the addon's own host. Remember it so
        // the playback and download fetches follow the same proxy decision as
        // the request that produced it.
        ProxyRouter.rememberStreamHost(config.id, url)

        return SourceStream(
            url = url,
            format = format,
            headers = answer.requestHeaders,
            durationSec = rows[trackId]?.durationSec,
            request = request,
            stereoOnly = stereoOnly,
        )
    }

    /**
     * What is really on the end of the URL, from what the addon said about it.
     *
     * Ordered by how much each claim is worth. A stated `codec` is the addon
     * answering the question directly and is taken as given. A container names
     * the envelope, which for `flac`, `wav` and `mp3` settles the codec too.
     * Then whatever else names a codec outright: the `format` field, the mime
     * type, the URL's own extension. Only then a quality label naming a lossless
     * tier, because a label describes what was asked for and the extension is
     * what catches a server that has quietly walked down its fallback chain and
     * handed back `.128.mp3`.
     *
     * An envelope that holds any of several things ([OPEN_CONTAINERS]) comes
     * after the label. `audio/mp4` with `HI_RES_LOSSLESS` is the same claim a
     * DASH row makes, and the decoder is asked before anyone hears it, so saying
     * "mp4" there would call a lossless stream lossy on no evidence. With no
     * lossless label it is recorded as the container it is.
     *
     * Null when none of them knows, which is left null rather than guessed at:
     * [StreamFormat.isLossless] answering "unknown" is information, and
     * answering "no" when it does not know is not.
     */
    private fun formatOf(answer: AddonStream, url: String, tier: String): StreamFormat {
        val named = answer.format.trim().lowercase(Locale.ROOT)
        val mime = answer.mimeType?.substringAfterLast('/')?.substringBefore(';')?.trim()
            ?.lowercase(Locale.ROOT)
        val extension = url.substringBefore('?').substringAfterLast('.').lowercase(Locale.ROOT)
        val codec = answer.statedCodec?.takeIf { it in AUDIO_CODECS }
            ?: answer.statedContainer?.takeIf { it in SELF_DESCRIBING_CONTAINERS }
            ?: if (answer.isDolbyAtmos) {
                "eac3-joc"
            } else {
                listOf(named, mime, extension).firstOrNull { it in AUDIO_CODECS && it !in OPEN_CONTAINERS }
                    ?: if (ModuleSource.qualityTier(answer.qualityText) == ModuleSource.LOSSLESS) {
                        "flac"
                    } else {
                        listOf(mime, named, extension).firstOrNull { it in AUDIO_CODECS }
                    }
            }

        // The tier's own published meaning is the last resort and only for
        // the lossy rungs, where "HIGH" is a statement of 320 and the
        // number is what says "this is not what you asked for". Flagged, so
        // stats for nerds measures the stream instead of repeating the tier.
        val tierKbps = when (tier) {
            AddonClient.TIER_HIGH -> 320
            AddonClient.TIER_LOW -> 128
            else -> null
        }
        return StreamFormat(
            codec = codec,
            kbps = answer.kbps ?: tierKbps,
            sampleRateHz = answer.sampleRateHz,
            bitDepth = answer.bits,
            kbpsInferred = answer.kbps == null && tierKbps != null,
        )
    }

    /** What this app asks an addon for, in the vocabulary the reference host uses. */
    private val StreamRequest.tier: String
        get() = when (this) {
            is StreamRequest.Lossless -> AddonClient.TIER_LOSSLESS
            is StreamRequest.Best -> AddonClient.TIER_HIGH
            is StreamRequest.Capped ->
                if (maxKbps <= ModuleSource.LOW_CEILING_KBPS) AddonClient.TIER_LOW else AddonClient.TIER_HIGH
        }

    /** Dropped along with the source it belongs to — see [SourceRegistry.publish]. */
    fun release() {
        rows.clear()
        client.clear()
    }

    /** Forces the next completed track lookup back onto the network. */
    fun clearCompletedTrackCalls() {
        client.clearCompletedTrackCalls()
    }

    /**
     * The same words a manual upgrade uses when this source refuses its
     * credential. Shown on the source's own row, so it does not repeat the
     * name. A 402 is the host's spent upstream quota, which reconnecting
     * cannot fix, so it says to wait instead.
     */
    private fun authRejectedReason(status: Int = lastAuthStatus): String =
        if (status == 402) {
            "애드온의 사용 한도가 다 찼습니다. 잠시 후 다시 시도합니다."
        } else {
            "애드온 인증이 거부되었습니다. 애드온을 다시 연결해 주십시오."
        }

    private fun noteAuthFailure(status: Int) {
        lastAuthStatus = status
        lastAuthFailureAtMs = System.currentTimeMillis()
        SourceResolver.reportSourceAuthFailure(config.id)
    }

    private fun authRecentlyRejected(): Boolean =
        lastAuthFailureAtMs != 0L &&
            System.currentTimeMillis() - lastAuthFailureAtMs < AUTH_FAILURE_MEMORY_MS

    private companion object {
        const val TAG = "BitChord"

        /** What a gated addon's health says, for the editor's Test line. The sources list draws its own. */
        const val NEEDS_LOSSLESS_OUTPUT =
            "이 애드온은 무손실 출력에서만 작동합니다 — 무손실 지원 기기를 사용하십시오"

        /** How many search rows to remember. A long queue's worth, several times over. */
        const val MAX_ROWS = 256

        /**
         * How long a refused credential is remembered for [health]. Matches the
         * source rest rule: long enough to keep pointing at Settings, short
         * enough that a fixed token is not hidden by an old failure.
         */
        const val AUTH_FAILURE_MEMORY_MS = 30 * 60 * 1000L

        /**
         * Containers that name their own codec. A `.flac` holds FLAC and
         * nothing else; an `mp4` or an `ogg` holds any of several things and
         * says nothing on its own, so those are deliberately absent.
         */
        val SELF_DESCRIBING_CONTAINERS = setOf("flac", "wav", "mp3", "aiff")

        /**
         * What may be believed as a codec, from a field or from a URL's
         * extension.
         *
         * `mp4` is in the list and is the interesting one. It names a container
         * rather than a codec, so it is not in [SELF_DESCRIBING_CONTAINERS] and
         * never overrides something better — but leaving it out entirely was
         * wrong in a way worth spelling out. A live addon's JioSaavn backend
         * answers `{"format": "mp4", "quality": "320kbps"}` with a URL ending
         * `_320.mp4`, and with `mp4` unrecognised *nothing* named the codec: the
         * format came back with a null one, and a null codec means
         * [StreamFormat.isLossless] answers "unknown" rather than "no".
         *
         * Unknown is not a harmless answer here. It is the answer that lets a
         * 320kbps AAC stream stay in contention against a FLAC when
         * [SourceResolver] is choosing between them, on the grounds that nobody
         * could rule it out. Recording the container says the true and useful
         * thing — this is MP4, and MP4 is not a lossless container — without
         * inventing the codec inside it.
         */
        val AUDIO_CODECS = setOf(
            "flac", "alac", "wav", "aiff", "mp3", "aac", "he-aac", "m4a", "mp4",
            "ogg", "opus", "vorbis", "webm", "eac3-joc", "ec3-joc",
        )

        /** In [AUDIO_CODECS], but naming an envelope that could hold a lossless stream or a lossy one. */
        val OPEN_CONTAINERS = setOf("m4a", "mp4", "ogg", "webm")
    }
}
