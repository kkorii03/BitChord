package com.music.bitchord.data.sources.addon

import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.DeviceCodecs
import com.music.bitchord.data.sources.module.SharedCalls
import com.music.bitchord.data.net.HqRetryPolicy
import com.music.bitchord.playback.HqHostTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * One addon server, and every question this app knows how to ask it.
 *
 * Three endpoints, all GETs returning JSON, none of them executing anything on
 * this side. Compare [ModuleManager][com.music.bitchord.data.sources.module.ModuleManager],
 * which has to fetch an index, download a JavaScript file per entry and stand
 * up a QuickJS interpreter to ask the same two questions — the whole of that
 * apparatus is what this protocol replaces with a URL.
 *
 * One instance is held per configured source, so the manifest and the answers
 * shaped by it survive across tracks. Everything is shared through
 * [SharedCalls] on a scope that outlives any one caller, for the reason set out
 * there at length: the callers above this are *designed* to give up, and a
 * request abandoned after it has already reached somebody's server is work
 * their server did for nobody.
 *
 * [pickedQuality] is the `quality` value the listener chose for this addon, or
 * null for the addon's first listed option. See [settingsFor] for when it applies.
 */
class AddonClient(rawBaseUrl: String, private val pickedQuality: String? = null) {

    /** Where this addon lives, with `/manifest.json` and trailing slashes off. */
    val baseUrl: String = normalizeBase(rawBaseUrl)

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
    }

    private val calls = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val manifests = SharedCalls<AddonManifest>(MANIFEST_TTL_MS, calls, ::logReuse)
    private val searches = SharedCalls<AddonSearchResponse>(SEARCH_TTL_MS, calls, ::logReuse)
    private val streams = SharedCalls<AddonStream>(STREAM_TTL_MS, calls, ::logReuse)

    private fun logReuse(line: String) = TrackLog.d(TAG, line)

    /**
     * When this addon may be spoken to again, after it said it was being asked
     * too often.
     *
     * Per-instance and not per-request: a 429 is a statement about the server,
     * not about the one call that happened to draw it, so a search landing on
     * one holds back the stream lookup queued behind it too. Without that, a
     * fan-out simply re-trips the limiter with every sibling request and the
     * addon never gets the quiet it asked for.
     */
    @Volatile
    private var quietUntilMs = 0L

    /**
     * Only ever later: sibling requests answer in any order, and a one-second
     * retry from one of them must not cancel the ten minutes another was told.
     */
    private fun holdOffUntil(untilMs: Long) = synchronized(this) {
        quietUntilMs = maxOf(quietUntilMs, untilMs)
    }

    /**
     * Until when a manifest 404 is remembered.
     *
     * [SharedCalls] drops a failure by design — a server having a bad minute
     * should be asked again on the next track — so a manifest that is simply
     * absent was re-asked on every search and stream lookup, because both read
     * the manifest for their settings. A 404 is not that kind of failure: it is
     * a settled answer about this URL, and it is kept for the same window the
     * manifest itself would have been.
     */
    @Volatile
    private var manifestMissingUntilMs = 0L

    /** [KO] OPT1226: a refused manifest, answered again without a request until it lapses. */
    @Volatile
    private var manifestRefusal: KoManifestRefusal? = null

    /**
     * Whether this addon only answers the genuine app, so every request has to
     * carry [AddonAuth]'s token and proof.
     *
     * Learned rather than configured: the manifest declares `bitchordAuth`, or
     * a request comes back `401` with `WWW-Authenticate: BitChord`. Until then
     * nothing is sent, so an addon that never asked never sees a credential.
     */
    @Volatile
    private var authRequired = false

    // ── Manifest ──────────────────────────────────────────────────────────

    /**
     * What the addon says it is, or a failure explaining why it can't be used.
     *
     * The validation here is the gate the sources screen tests against, and it
     * is deliberately strict about exactly two things: an addon with no `id` is
     * not something that can be stored or told apart from another, and one that
     * does not declare both `search` and `stream` cannot take a track from a
     * query to audio. Failing at this point means the screen can say so while
     * the user is still looking at the URL they pasted, rather than the addon
     * being accepted and then silently returning nothing on every track.
     */
    suspend fun manifest(): Result<AddonManifest> {
        if (System.currentTimeMillis() < manifestMissingUntilMs) {
            return Result.failure(AddonException(NO_MANIFEST))
        }
        manifestRefusal?.takeIf { System.currentTimeMillis() < it.untilMs }?.let { return Result.failure(it.failure) }
        return manifests.get(
            key = baseUrl,
            describe = { "▶ addon manifest(${redact(baseUrl)})" },
        ) {
            fetch<AddonManifest>(manifestUrl(baseUrl), restOnGateway = false).mapCatching { manifest ->
                if (manifest.id.isBlank()) {
                    throw AddonException("URL이 응답했지만 애드온 매니페스트가 아닙니다")
                }
                if (!manifest.isPlayable) {
                    val declared = manifest.resources.joinToString(", ")
                    throw AddonException("This addon declares $declared — BitChord needs search")
                }
                if (manifest.requiresBitChordAuth) authRequired = true
                manifest
            }.recoverCatching { failure ->
                // A manifest 404 is not "no such track", it is "no addon here" —
                // the one place the miss/fault distinction below has to be undone.
                if (failure is AddonNotFound) {
                    manifestMissingUntilMs = System.currentTimeMillis() + MANIFEST_TTL_MS
                    throw AddonException(NO_MANIFEST)
                }
                if (KoManifestRefusal.holds(failure)) {
                    manifestRefusal = KoManifestRefusal(failure, System.currentTimeMillis() + KoManifestRefusal.HOLD_MS)
                }
                throw failure
            }
        }
    }

    /**
     * Whether the search endpoint answers, asked without reference to a
     * manifest.
     *
     * The manifest is a *description* of an addon and the endpoints are the
     * addon. Most of the time the description is there and is accurate, and
     * reading it is cheaper than probing — but an addon that never published
     * one, or published it under a name nothing guessed, is still a perfectly
     * working addon, and refusing it because a document was missing is refusing
     * it for the wrong reason. So this exists as the second opinion: ask
     * `/search` and see whether something addon-shaped comes back.
     *
     * Returns the number of tracks in the answer. Zero is a success — an addon
     * that holds nothing for one query is answering correctly — so callers must
     * read the [Result] rather than the count.
     */
    suspend fun probeSearch(): Result<Int> {
        val url = runCatching {
            endpoint(listOf("search"), mapOf("q" to PROBE_QUERY))
        }.getOrElse { return Result.failure(it) }
        return runCatching {
            val text = body(url, rejectHtml = true)
            // A web page can answer 200 on every path, and not every page
            // labels itself `text/html`. Any body that is not JSON is a page or
            // some other document, not a search answer, so a parse failure is
            // the same refusal as the header check rather than an unclassified
            // serialization error.
            val root = try {
                json.parseToJsonElement(text)
            } catch (failure: SerializationException) {
                throw AddonException(SourceFormats.NOT_ADDON_URL)
            }
            // Only an object whose `tracks` key is actually an array is the
            // search answer this app knows how to read; an error object and an
            // HTML page are not.
            val obj = root as? JsonObject
                ?: throw AddonException(SourceFormats.NOT_ADDON_URL)
            if (obj["tracks"] !is JsonArray) {
                throw AddonException(SourceFormats.NOT_ADDON_URL)
            }
            try {
                json.decodeFromJsonElement(AddonSearchResponse.serializer(), obj).tracks.size
            } catch (failure: SerializationException) {
                throw AddonException(SourceFormats.NOT_ADDON_URL)
            }
        }.onFailure { failure ->
            if (failure is CancellationException) throw failure
            if (failure !is AddonNotFound) {
                TrackLog.w(TAG, "  ✗ addon probe failed ${redact(url)}: ${failure.message}")
            }
        }
    }

    // ── Search ────────────────────────────────────────────────────────────

    /**
     * Tracks the addon holds for [query].
     *
     * The protocol has no limit parameter — an addon returns what it returns —
     * so trimming the list is the caller's job. Nothing else here is negotiable
     * either: the spec fixes the path, the parameter name and the shape coming
     * back.
     *
     * [title] and [artist], when known, go along as their own parameters
     * beside `q`. `q` mixes the two into one string, so an addon cannot tell
     * which words name the singer; given them apart it can keep the right
     * recording of a title several artists have sung. An addon that does not
     * read them ignores them, as it does any unknown parameter.
     */
    suspend fun search(
        query: String,
        tier: String,
        title: String = "",
        artist: String = "",
    ): Result<List<AddonTrack>> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return Result.success(emptyList())
        val params = settingsFor(tier) +
            listOf("title" to title.trim(), "artist" to artist.trim()).filter { it.second.isNotEmpty() }
        return searches.get(
            // The parameters are in the key because they are in the request:
            // the same query at a different quality is a different question,
            // and an addon whose catalogue differs by tier would otherwise
            // answer the second one with the first one's rows.
            key = keyOf(trimmed, params.toString()),
            describe = { "▶ addon search(${redact(baseUrl)}) q=\"$trimmed\" tier=$tier quality=${params[QUALITY_KEY]}" },
        ) {
            fetch<AddonSearchResponse>(endpoint(listOf("search"), params + ("q" to trimmed)))
                .mapCatching { answer ->
                    // Rows beside an error are still rows: one backend came up
                    // empty and another answered.
                    val error = answer.error?.ifBlank { null }
                    if (error != null && answer.tracks.isEmpty()) {
                        throw AddonException(error.take(MAX_ERROR_CHARS))
                    }
                    answer
                }
        }.map { it.tracks }
    }

    // ── Stream ────────────────────────────────────────────────────────────

    /**
     * A playable URL for one of this addon's own track ids.
     *
     * [trackId] goes in as a path *segment* rather than being interpolated into
     * the string: an addon's ids are whatever its backend uses, and one holding
     * a `/` or a `?` would otherwise rewrite the request into a different
     * endpoint entirely.
     *
     * [stereoOnly] withholds the `?atmos=` hint — see [settingsFor]. It is for
     * a stereo row the listener picked by hand from the Addons search: there
     * `auto` is not an offer but an override, and the addon answers with the
     * Atmos sibling of the very row that was chosen over it.
     */
    suspend fun stream(trackId: String, tier: String, stereoOnly: Boolean = false): Result<AddonStream> {
        val params = settingsFor(tier, stereoOnly)
        return streams.get(
            key = keyOf(trackId, params.toString()),
            describe = { "▶ addon stream(${redact(baseUrl)}) id=$trackId tier=$tier quality=${params[QUALITY_KEY]}" },
        ) {
            fetch<AddonStream>(endpoint(listOf("stream", trackId), params))
        }
    }

    /**
     * As [stream], but does not reuse a completed `/stream` answer.
     *
     * A URL already refused by the recipient is not worth handing back: the
     * addon may mint a one-request URL, or its backend may have moved on. An
     * in-flight answer is still joined, so this cannot double a request that
     * has already reached the server.
     */
    suspend fun streamFresh(
        trackId: String,
        tier: String,
        stereoOnly: Boolean = false,
    ): Result<AddonStream> {
        val params = settingsFor(tier, stereoOnly)
        streams.clearCompleted(keyOf(trackId, params.toString()))
        return stream(trackId, tier, stereoOnly)
    }

    // ── Settings passthrough ──────────────────────────────────────────────

    /**
     * The query parameters that travel with every request.
     *
     * Two layers, and the order between them is the point. The addon's own
     * declared defaults go on first, because that is what the reference host
     * sends when the user has changed nothing, and an addon is entitled to
     * assume it. Then `quality` is set to what this app is actually asking for,
     * overriding a declared default of the same key — a request for lossless
     * that arrived carrying the manifest's `"default": "high"` is a request for
     * lossless that comes back at 320kbps.
     *
     * The value sent for `quality` comes from the addon's own list rather than
     * this app's. The tiers here are `LOSSLESS`/`HIGH`/`LOW`, and an addon
     * declaring a `quality` select of `high|normal|low` understands none of them
     * — sending `LOSSLESS` there is not a strong ask, it is an invalid value that
     * lands on the addon's fallback. Only when the manifest enumerates nothing is
     * the tier name sent as-is, which is what the reference host does
     * unconditionally.
     *
     * Asking for the best it can get, the app sends the listener's pick for this
     * addon, or the first option listed when there is none. Matching on the word
     * `lossless` is not good enough here: an addon may use it for its CD tier and
     * list better ones above it. A pick the addon has since stopped listing is
     * dropped, since it would land on the addon's fallback; with no manifest in
     * hand there is nothing to judge it against, so it goes as chosen.
     *
     * A lower tier is a setting saying what a file may cost — a download kept at
     * High or Standard — and a pick does not get to overrule it, so that goes to
     * [matchTier] instead.
     *
     * The manifest is read best-effort. It is normally already in hand — it was
     * fetched to add the addon in the first place, and is shared and cached —
     * but an addon whose manifest is briefly unreachable while its search
     * endpoint is fine should still be searchable, one tier hint the poorer,
     * rather than failing outright on a document nothing here strictly needs.
     *
     * Last comes `atmos`, which is the one parameter here that is not about
     * quality. See [atmosHint].
     */
    private suspend fun settingsFor(tier: String, stereoOnly: Boolean = false): Map<String, String> {
        val manifest = manifest().getOrNull()
        val declared = manifest?.settings.orEmpty()
        val params = LinkedHashMap<String, String>()
        declared.forEach { setting ->
            val key = setting.key.takeIf { it.isNotBlank() } ?: return@forEach
            setting.defaultValue?.let { params[key] = it }
        }
        if (tier.isNotBlank()) {
            val options = declared.firstOrNull { it.key == QUALITY_KEY }
                ?.options.orEmpty()
                .mapNotNull { it.stringValue }
            val chosen = when {
                tier != TIER_LOSSLESS -> matchTier(tier, options)
                manifest == null -> pickedQuality
                else -> pickedQuality?.takeIf { it in options } ?: options.firstOrNull()
            }
            params[QUALITY_KEY] = chosen ?: tier
        }
        if (stereoOnly) {
            // Asked for the stereo mix by name, so nothing that lets the addon
            // swap in an immersive one: no hint, and a declared `atmos`
            // setting pinned to its "off" value rather than its default.
            val atmosSetting = declared.firstOrNull { it.key == ATMOS_KEY }
            if (atmosSetting == null) {
                params.remove(ATMOS_KEY)
            } else {
                params[ATMOS_KEY] = atmosSetting.options
                    .mapNotNull { it.stringValue }
                    .firstOrNull { ATMOS_OFF.matches(it) }
                    ?: ATMOS_NEVER
            }
        } else {
            atmosHint()?.let { params.putIfAbsent(ATMOS_KEY, it) }
        }
        return params
    }

    /**
     * `auto` when this device and this user both want immersive audio, null
     * otherwise — the standard `?atmos=` hint the spec defines for hosts.
     *
     * Without it an addon holding an Atmos mix has no way to know it may serve
     * one, so it takes its default branch and sends stereo. That is the whole
     * of why BitChord never heard Atmos from an addon: not a detection bug —
     * [AddonStream.isDolbyAtmos] reads every spelling an addon sends — but a
     * question that was never asked.
     *
     * Three things about the shape of this are deliberate:
     *
     *  - **The value is exactly `auto`.** `1`/`true` select the spec's *strict*
     *    mode, where a track with no immersive mix is an error rather than a
     *    stereo answer — which would turn every ordinary track on an
     *    Atmos-capable addon into a miss. `auto` is try-Atmos-then-stereo.
     *  - **It is asked for, not asserted.** Both gates are the same two the
     *    playback side enforces in
     *    [ModuleSource.unplayable][com.music.bitchord.data.sources.ModuleSource.unplayable],
     *    so an addon is only ever offered Atmos when an Atmos answer would
     *    actually be accepted. With either gate shut the parameter is absent
     *    entirely and the addon's own default — stereo — stands.
     *  - **[putIfAbsent], never an override.** An addon that declared its own
     *    `atmos` setting has said what it wants; the manifest's default wins
     *    and this adds nothing. Addons that have never heard of the parameter
     *    ignore it, which is the same basis on which `quality` is already sent
     *    unconditionally.
     *
     * Nothing here names a particular addon. The decoder probe is cached per
     * process and the settings read is a flow's current value, so this costs
     * nothing on the IO thread it already runs on.
     */
    private fun atmosHint(): String? {
        val wanted = DeviceCodecs.atmosWanted
        return if (wanted) ATMOS_AUTO else null
    }

    /**
     * The option in [options] that best answers a request below the top tier,
     * or null when the addon enumerated nothing to choose from.
     *
     * Matched on what an option *says* rather than on its position, so an addon
     * listing its tiers best-first and one listing them worst-first are both
     * read correctly. Failing a word match it falls to the first option listed,
     * which an addon that bothered to order them makes its recommended tier.
     */
    private fun matchTier(tier: String, options: List<String>): String? {
        if (options.isEmpty()) return null
        options.firstOrNull { it.equals(tier, ignoreCase = true) }?.let { return it }
        val wanted = if (tier.equals(TIER_LOW, ignoreCase = true)) LOW_WORDS else HIGH_WORDS
        return options.firstOrNull { option -> wanted.any { it in option.lowercase() } }
            ?: options.first()
    }

    // ── Transport ─────────────────────────────────────────────────────────

    /** `{base}/{segments…}?{params}`, with every part properly encoded. */
    private fun endpoint(segments: List<String>, params: Map<String, String>): String {
        val base = baseUrl.toHttpUrlOrNull()
            ?: throw AddonException("사용할 수 없는 주소입니다")
        val builder = base.newBuilder()
        segments.forEach(builder::addPathSegment)
        params.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        return builder.build().toString()
    }

    private suspend inline fun <reified T> fetch(url: String, restOnGateway: Boolean = true): Result<T> =
        runCatching {
            val text = body(url, restOnGateway = restOnGateway)
            try {
                json.decodeFromString<T>(text)
            } catch (failure: SerializationException) {
                // Same type, so nothing above reads it differently, but the
                // parser's own message quotes the body, and a stream answer's
                // body holds a signed URL. Every caller logs this message, and
                // the sources screen shows it.
                throw SerializationException(UNREADABLE_ANSWER)
            }
        }
            .onFailure { failure ->
                if (failure is CancellationException) throw failure
                // A miss is not worth a line. Everything else is: this is the
                // only place that knows why an addon didn't answer.
                if (failure !is AddonNotFound) {
                    TrackLog.w(TAG, "  ✗ addon call failed ${redact(url)}: ${failure.message}")
                }
            }

    /**
     * One GET, with the addon's own back-pressure honoured.
     *
     * A 429 is waited out rather than surfaced, because the alternative is a
     * source that drops out of the walk the moment it gets busy — and every
     * caller above this reads a failure as "this addon does not have the
     * track", which is a different and wrong conclusion. `Retry-After` is
     * believed when sent; otherwise the wait doubles. Both are capped, so a
     * rate-limited addon delays a track rather than stalling it.
     *
     * A 404 is deliberately its own exception. On `/stream/{id}` it is the
     * protocol's way of saying this addon does not hold that recording, which
     * is precisely the miss the caller is equipped to handle and not something
     * to log as a fault.
     *
     * A `401` carrying `WWW-Authenticate: BitChord` is the addon asking for
     * [AddonAuth]. The request is sent again at once with credentials. If an
     * addon reports the token `expired` or `invalid_token`, one fresh token is
     * fetched and the request tried once more. Any other refusal is final and
     * says why. None of these retries count against the 429 budget.
     */
    private suspend fun body(url: String, rejectHtml: Boolean = false, restOnGateway: Boolean = true): String = withContext(Dispatchers.IO) {
        var attempt = 0
        var authRetries = 0
        var redirects = 0
        var currentUrl = url
        var authAllowed = true
        var rejectedToken: String? = null
        while (true) {
            // This runs on the addon's own scope, which outlives every caller, so
            // a sleep here is not the caller's to cancel: a rest of minutes would
            // park one coroutine per track and wake them all on the same instant,
            // against the very host that asked to be left alone. Past what a
            // caller could wait it is refused instead, and the host's rest stands
            // for the next attempt.
            val quietMs = quietUntilMs - System.currentTimeMillis()
            if (quietMs > HqRetryPolicy.MAX_WAIT_MS) {
                throw AddonUnavailable(QUIET_MESSAGE, restUntilMs = quietUntilMs)
            }
            if (quietMs > 0) delay(quietMs)

            // [KO] health and rests stay keyed by the addon's own host, also
            // after a redirect: the addon is the source being judged.
            val host = HqHostTracker.hostOf(url)
            val auth = if (authRequired && authAllowed) authHeaders(currentUrl, rejectedToken) else emptyMap()
            val request = Request.Builder().url(currentUrl)
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .apply { auth.forEach { (name, value) -> header(name, value) } }
                .build()

            var redirect: String? = null
            val startedAtMs = System.currentTimeMillis()
            val call = try {
                client.newCall(request).execute()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // A read-ahead or source race cancelled this call; the blocking
                // execute surfaces that as an IOException. It says nothing
                // about the server and must not rest or penalize it.
                currentCoroutineContext().ensureActive()
                // A transport failure used to escape as a bare IOException.
                // Callers above read only AddonUnavailable as a source fault,
                // so a timed-out or refused addon was never cooled down and
                // was asked again on the very next track. It is a server
                // problem, and it is named as one here.
                HqHostTracker.noteResponse(host, System.currentTimeMillis() - startedAtMs, ok = false)
                HqHostTracker.rest(host, TRANSPORT_REST_MS)
                TrackLog.w(TAG, "  ✗ addon transport failed ${redact(url)}: ${failure.message}")
                throw AddonUnavailable(
                    failure.message ?: "애드온에 연결할 수 없습니다",
                    transport = true,
                )
            }

            val wait = try {
                call.use { response ->
                    val elapsedMs = System.currentTimeMillis() - startedAtMs
                    if (response.code in 300..399) {
                        // Followed by hand because OkHttp strips only Authorization;
                        // the addon's token and proof are custom headers and would
                        // otherwise be replayed to whatever host a redirect names.
                        redirect = response.header("Location")
                            ?.let { addonRedirectTarget(currentUrl, it) }
                            ?: throw AddonException("Addon redirect without a usable Location")
                        return@use RETRY_NOW
                    }
                    val authChallenge = response.takeIf { it.code == 401 }
                        ?.header("WWW-Authenticate")
                        ?.takeIf { it.trimStart().startsWith("BitChord", ignoreCase = true) }
                    when {
                        response.isSuccessful -> {
                            val text = response.body?.string()?.takeIf { it.isNotBlank() }
                            if (text == null) {
                                HqHostTracker.noteResponse(host, elapsedMs, ok = false)
                                throw AddonException("Empty response")
                            }
                            HqHostTracker.noteResponse(host, elapsedMs, ok = true)
                            if (rejectHtml &&
                                response.header("Content-Type").orEmpty()
                                    .contains("text/html", ignoreCase = true)
                            ) {
                                throw AddonException(SourceFormats.NOT_ADDON_URL)
                            }
                            return@withContext text
                        }
                        response.code == 404 -> {
                            // The server answered; it simply does not hold this
                            // recording. That is a successful round trip, not a
                            // fault that should lower its health score.
                            HqHostTracker.noteResponse(host, elapsedMs, ok = true)
                            throw AddonNotFound()
                        }
                        // A 429 is back-pressure from an awake server; 502/503/504
                        // is a free-tier instance that is asleep or booting. The
                        // latter gets exactly one wake-up request: retrying while
                        // the container is still starting only queues more work
                        // against the same cold start.
                        HqRetryPolicy.isRateLimited(response.code) ||
                            HqRetryPolicy.isSleepingGateway(response.code) -> {
                            val header = response.header("Retry-After")
                            // The gate returns the escalated rest, which is longer
                            // than this attempt's decision once the host has
                            // refused repeatedly. Keep that figure: using the
                            // un-escalated one made the next request arrive at the
                            // same host after the base minute and extend the burst.
                            val restMs = HqHostTracker.noteRateLimited(host, header, response.code)
                            val decision = HqRetryPolicy.decideAddon(
                                code = response.code,
                                header = header,
                                attempt = attempt,
                                nowMs = System.currentTimeMillis(),
                            )
                            if (!decision.retry) {
                                // Giving up here is not permission to call again at
                                // once. The host was just rested for at least
                                // REST_MS, or for the server's longer Retry-After;
                                // the next request has to wait out that same rest
                                // instead of turning one refusal into a stream of
                                // them.
                                val nowMs = System.currentTimeMillis()
                                // The manifest is best-effort metadata: a 503 on it
                                // must not park the whole client, or a search that
                                // would have answered is never sent. The host rest
                                // is still recorded above for the source cooldown.
                                if (restOnGateway) holdOffUntil(nowMs + restMs)
                                // A sleeping free-tier host wakes in about a
                                // minute; the source-level 30-minute rest would
                                // keep its candidates out for the rest of that
                                // window even after it is healthy again. Carry
                                // the host's own expiry so the caller can align
                                // the two without weakening the fallback used by
                                // a real, unreachable addon.
                                throw AddonUnavailable(
                                    QUIET_MESSAGE,
                                    restUntilMs = nowMs + restMs,
                                )
                            }
                            decision.waitMs
                        }
                        // A 401 carrying `WWW-Authenticate: BitChord` is the addon
                        // asking for [AddonAuth]. The request is sent again at once
                        // with credentials; an `expired`/`invalid_token` answer
                        // fetches one fresh token and tries once more. Any other
                        // refusal is final and says why.
                        authChallenge != null -> {
                            if (!authAllowed) {
                                throw AddonException("Addon redirected to another host and asked for credentials")
                            }
                            val code = AUTH_ERROR.find(authChallenge)?.groupValues?.get(1)
                            when {
                                authRetries >= 2 -> throw AddonException(AddonAuth.rejectionMessage(code))
                                auth.isEmpty() -> authRequired = true
                                code == "expired" || code == "invalid_token" ->
                                    rejectedToken = auth[AddonAuth.TOKEN_HEADER]
                                else -> throw AddonException(AddonAuth.rejectionMessage(code))
                            }
                            authRetries++
                            RETRY_NOW
                        }
                        // A refused credential is not a catalogue miss, and
                        // not an outage either: the server is awake and is
                        // answering, it just will not serve this addon until
                        // the user reconnects it. 402 is included because the
                        // hosts in the 10-31 report answer an exhausted
                        // upstream quota that way; 403 is a token that is not
                        // allowed to ask.
                        response.code == 401 ||
                            response.code == 402 ||
                            response.code == 403 -> {
                            HqHostTracker.noteResponse(host, elapsedMs, ok = true)
                            throw AddonAuthException("HTTP ${response.code}", response.code)
                        }
                        // A 5xx is a server having a bad minute and will be tried
                        // again on the next track; a 4xx is this app asking for
                        // something it will never be given — a wrong URL, a token
                        // that has expired — and no amount of retrying fixes it.
                        // The sources screen renders the two differently, and
                        // painting a transient outage as a configuration error
                        // sends people to re-paste a URL that was always correct.
                        response.code >= 500 -> {
                            HqHostTracker.noteResponse(host, elapsedMs, ok = false)
                            throw AddonUnavailable("HTTP ${response.code}")
                        }
                        else -> throw AddonException("HTTP ${response.code}")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IOException) {
                // The status line arrived, but the body read timed out or the
                // connection was cut mid-JSON. This is the same server fault as
                // a refused connection, but it used to escape the transport
                // catch above as a bare IOException: no response sample, no
                // rest, and callers did not recognize it as AddonUnavailable.
                currentCoroutineContext().ensureActive()
                HqHostTracker.noteResponse(host, System.currentTimeMillis() - startedAtMs, ok = false)
                HqHostTracker.rest(host, TRANSPORT_REST_MS)
                TrackLog.w(TAG, "  ✗ addon body failed ${redact(url)}: ${failure.message}")
                throw AddonUnavailable(
                    failure.message ?: "애드온에 연결할 수 없습니다",
                    transport = true,
                )
            }
            redirect?.let { next ->
                redirects++
                if (redirects > MAX_REDIRECTS) throw AddonException("Addon redirected too many times")
                authAllowed = authAllowed && addonAuthStillAllowed(currentUrl, next)
                currentUrl = next
                continue
            }
            if (wait == RETRY_NOW) continue
            holdOffUntil(System.currentTimeMillis() + wait)
            attempt++
        }
        @Suppress("UNREACHABLE_CODE")
        throw AddonException("unreachable")
    }

    /**
     * [AddonAuth]'s headers for [url]'s host. HTTPS only: over plain HTTP anyone
     * on the network could lift the token and a proof and replay them to this
     * addon within the proof's lifetime. The one exception is loopback, which
     * never leaves the machine, so an addon developer can test locally.
     */
    private suspend fun authHeaders(url: String, rejectedToken: String?): Map<String, String> {
        val parsed = url.toHttpUrlOrNull() ?: throw AddonException("Invalid addon URL")
        val loopback = parsed.host == "localhost" || parsed.host == "127.0.0.1" || parsed.host == "::1"
        if (!parsed.isHttps && !loopback) {
            throw AddonException("This addon asks for BitChord verification but isn't using HTTPS")
        }
        return AddonAuth.headersFor(parsed.host, rejectedToken)
    }

    /**
     * Whether this device can get [AddonAuth]'s credentials for this addon,
     * without asking the addon anything. What the sources screen shows when it
     * can't: a well-formed manifest says nothing about whether the auth service
     * will let this phone in (an unlocked bootloader, a revoked keybox).
     */
    suspend fun checkAuth(): Result<Unit> =
        runCatching { authHeaders(baseUrl, rejectedToken = null); Unit }
            .onFailure { if (it is CancellationException) throw it }

    /** How long to wait after a 429, from the header when it sent one. */
    private fun retryAfterMs(header: String?, attempt: Int): Long {
        val stated = header?.trim()?.toDoubleOrNull()?.times(1000)?.toLong()
        return (stated ?: (BACKOFF_BASE_MS shl attempt)).coerceIn(BACKOFF_BASE_MS, BACKOFF_CAP_MS)
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────

    /**
     * Everything held about this addon, dropped.
     *
     * Reached when the source is edited or removed, at which point the manifest
     * and every answer shaped by it describe a server that is no longer the one
     * selected.
     */
    fun clear() {
        manifests.clear()
        searches.clear()
        streams.clear()
        quietUntilMs = 0L
        manifestMissingUntilMs = 0L
        manifestRefusal = null
        authRequired = false
    }

    /**
     * Makes the next catalogue and stream lookups real requests without
     * disturbing a request already in flight.
     *
     * Used only for the listener's explicit "Upgrade quality" action. Normal
     * playback keeps those caches, but a manual retry must be able to recover
     * immediately from an addon which answered empty while one of its backends
     * was unavailable or handed out a URL that did not work.
     */
    fun clearCompletedTrackCalls() {
        manifestRefusal = null
        searches.clearCompleted()
        streams.clearCompleted()
    }

    /** Parts joined length-prefixed, so no byte a part may contain can act as a delimiter. */
    private fun keyOf(vararg parts: String) = parts.joinToString("|") { "${it.length}:$it" }

    companion object {
        private const val TAG = "BitChord"

        /** The tiers [AddonSource][com.music.bitchord.data.sources.AddonSource] asks in. */
        const val TIER_LOSSLESS = "LOSSLESS"
        const val TIER_HIGH = "HIGH"
        const val TIER_LOW = "LOW"

        internal const val QUALITY_KEY = "quality"

        /** The spec's immersive-audio hint: `auto` normally, an "off" only for a stereo row picked by hand. */
        private const val ATMOS_KEY = "atmos"
        private const val ATMOS_AUTO = "auto"
        private const val ATMOS_NEVER = "0"
        private val ATMOS_OFF = Regex("0|false|off|no|none|never|stereo", RegexOption.IGNORE_CASE)

        private val HIGH_WORDS = listOf("high", "320", "normal", "standard")
        private val LOW_WORDS = listOf("low", "96", "128", "min")

        private const val MANIFEST_SUFFIX = "/manifest.json"

        /** Said both when the 404 arrives and while it is remembered. */
        private const val NO_MANIFEST = "이 URL에 매니페스트가 없습니다"

        /** Said when this addon is still resting for longer than a call may wait. */
        private const val QUIET_MESSAGE = "애드온이 BitChord의 요청을 제한하고 있습니다"

        /** Said when an answer arrived and could not be read. */
        private const val UNREADABLE_ANSWER = "애드온 응답을 읽을 수 없습니다"

        /** As much of an addon's own error text as a log line needs. */
        private const val MAX_ERROR_CHARS = 120

        /**
         * A base URL from whatever the user pasted.
         *
         * An [AddonUrlCodec] share blob is decoded first, so a paste of
         * `{"url":"..."}` (or its base64) lands on the same base as the URL
         * itself. Both forms the spec names are accepted — `https://host/` and
         * `https://host/manifest.json` — because both are what people copy: an
         * addon's page lists one and the browser's address bar shows the other.
         * A token-bearing URL is left entirely intact apart from that filename,
         * since the token is *in the path* and every later call has to carry it.
         *
         * Any `.json` filename is stripped, not only `manifest.json`. The spec
         * names that one, but the box this comes from now accepts any JSON
         * document and identifies it — see [SourceFormats] — so a manifest
         * someone serves as `addon.json` should give the same base rather than
         * a base with a document on the end of it, which would send `/search`
         * to `…/addon.json/search`.
         *
         * A query is kept and read as nothing but a query, since an addon may
         * take its token there instead: every later call carries it the same
         * way, and a `/` or a `.json` inside it says nothing about the path.
         */
        fun normalizeBase(raw: String): String {
            val trimmed = AddonUrlCodec.resolve(raw).trim()
            val address = trimmed.substringBefore('?').trimEnd('/')
            val query = trimmed.drop(trimmed.substringBefore('?').length)
            val lastSegment = address.substringAfterLast('/', "")
            val base = if (lastSegment.endsWith(".json", ignoreCase = true) && address.contains("://")) {
                address.dropLast(lastSegment.length).trimEnd('/')
            } else {
                address
            }
            return base + query
        }

        /** The path goes in front of the query, or it would be read as part of the query. */
        fun manifestUrl(base: String): String {
            val address = base.substringBefore('?')
            val query = base.drop(address.length)
            return if (query.isEmpty()) "$base$MANIFEST_SUFFIX" else "${address.trimEnd('/')}$MANIFEST_SUFFIX$query"
        }

        /**
         * An addon URL with its path hidden, for logging.
         *
         * The path is what is sensitive here, which is the opposite of the
         * module index's redaction and for a concrete reason: this protocol
         * puts a user's private token in the path — `https://host/{token}/…` —
         * so a log line carrying the path carries the credential. The host is
         * kept, because it is what makes a line traceable to an addon at all
         * and it is not the secret.
         */
        fun redact(url: String): String =
            url.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}/***" } ?: "***"

        /**
         * How long a manifest is trusted.
         *
         * The spec's own update story is "just update your server" — the host
         * re-fetches the manifest and users never reinstall — so this cannot be
         * cached for the session. Ten minutes picks up a new settings schema or
         * declared resource within one sitting, while costing one fetch across a
         * run of tracks.
         */
        const val MANIFEST_TTL_MS = 10 * 60 * 1000L

        /** Whether a catalogue holds a recording is not a fact that turns over minute to minute. */
        const val SEARCH_TTL_MS = 10 * 60 * 1000L

        /**
         * How long a host that could not be reached at all is left alone.
         *
         * Shorter than a rate-limit rest: a connection reset or a four-second
         * DNS stall is not the server asking for a minute of quiet. It only
         * has to outlast the next track's preparation so a dead edge is not
         * the first thing every candidate asks.
         */
        const val TRANSPORT_REST_MS = 20_000L

        /**
         * How long a stream URL is reused — short, because its expiry is not
         * ours to set. The spec has addons state `expiresAt`, and the reference
         * host assumes an hour when they don't; five minutes sits far enough
         * inside either to be certain, while still covering what actually
         * repeats: the two candidates one match tries in turn, and the second
         * look arriving at the same track moments later.
         */
        const val STREAM_TTL_MS = 5 * 60 * 1000L

        private const val MAX_RETRIES = 2
        private const val MAX_REDIRECTS = 3

        /** [body]'s "send again now": an auth handshake, not back-pressure. */
        private const val RETRY_NOW = -1L

        /** The `error="..."` parameter of a `WWW-Authenticate: BitChord` challenge. */
        private val AUTH_ERROR = Regex("""error="([^"]*)"""")
        private const val BACKOFF_BASE_MS = 500L
        private const val BACKOFF_CAP_MS = 8_000L

        private val USER_AGENT = "BitChord/v${com.music.bitchord.BuildConfig.VERSION_NAME}"

        /**
         * What [probeSearch] asks for. Deliberately an ordinary word rather
         * than a nonsense string: an addon is entitled to return nothing for a
         * query nobody could match, and a probe that reliably comes back empty
         * proves less than one that usually comes back full.
         */
        private const val PROBE_QUERY = "music"

        /**
         * The shared transport, with a ceiling on the whole call.
         *
         * Derived from [Http.transportClient] rather than [Http.client]: an
         * addon server must never receive the saved WebDAV credential, even
         * when its hostname happens to match the configured WebDAV server.
         * The transport still shares the connection pool, dispatcher and DNS
         * with the rest of the app. What is added is [OkHttpClient.Builder.callTimeout]:
         * the base client bounds each *read*, which a server dribbling a byte
         * at a time never trips, and an addon doing that would otherwise hold
         * a source-resolution slot indefinitely. The spec asks addons to
         * answer search in under five seconds and streams in under three; the
         * ceiling is wider than that because a TorBox-backed addon cold-caching
         * a long FLAC spends twenty to thirty seconds before it can answer at
         * all — thirty-two was the worst a real Nebula addon took, and 35 s
         * left no room once the call itself is added to the wait. The read
         * timeout is lifted above the ceiling for the same reason: that wait
         * is silence, not a slow trickle, so an inherited read timeout would
         * fire first and the ceiling here would never be reached.
         */
        internal val client: OkHttpClient by lazy {
            Http.transportClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(45, TimeUnit.SECONDS)
                .build()
        }
    }
}

/** Resolve a redirect against the URL that produced it; null when unusable. */
internal fun addonRedirectTarget(currentUrl: String, location: String): String? =
    currentUrl.toHttpUrlOrNull()?.resolve(location)?.toString()

/** Credentials may only follow a redirect that stays on the same host. */
internal fun addonAuthStillAllowed(currentUrl: String, nextUrl: String): Boolean {
    val current = currentUrl.toHttpUrlOrNull() ?: return false
    val next = nextUrl.toHttpUrlOrNull() ?: return false
    return current.scheme.equals(next.scheme, ignoreCase = true) &&
        current.host.equals(next.host, ignoreCase = true) &&
        current.port == next.port
}

/**
 * Something about this addon or its URL that trying again will not fix — a
 * document that is not a manifest, an addon that cannot stream, a token that
 * is no longer accepted. Surfaced as
 * [SourceHealth.Rejected][com.music.bitchord.data.sources.SourceHealth.Rejected],
 * with a line fit to show a user.
 */
open class AddonException(message: String) : Exception(message)

/**
 * The addon refused this app's credential or permission — HTTP 401, 402 or 403.
 *
 * Separate from [AddonException] because the listener can act on it: the
 * source is not missing the track and is not down, it needs reconnecting in
 * Settings. A search answered this way must not be remembered as "nobody has
 * it", and the manual-upgrade answer names the source instead of claiming no
 * better copy exists.
 */
class AddonAuthException(
    message: String,
    val status: Int,
) : AddonException(message)

/**
 * The addon is momentarily not answering — down, overloaded, rate limiting.
 * Worth keeping switched on and worth asking again on the next track, which is
 * the whole distinction
 * [SourceHealth][com.music.bitchord.data.sources.SourceHealth] draws.
 *
 * [transport] is true when the addon could not be reached at all (DNS, TLS, a
 * refused connection, a body read that timed out). That still counts against
 * the source, but an offline device must not be parked for it.
 *
 * [restUntilMs] is the host's own rest expiry when the addon answered with a
 * rate-limit or sleeping-gateway code. It lets [SourceCooldown] stop parking
 * the whole source for thirty minutes once the host itself is awake again.
 * Zero means no host rest was recorded (a transport fault, a plain 5xx), so
 * the source keeps its ordinary cooldown.
 */
class AddonUnavailable(
    message: String,
    val transport: Boolean = false,
    val restUntilMs: Long = 0L,
) : Exception(message)

/** The addon answered, and does not have what was asked for. A miss, not a fault. */
class AddonNotFound : Exception("이 애드온에 없음")

/**
 * [KO] OPT1226: phone 12-15..17, four addons refused every request (Laucs 402,
 * Lossless Bridge 403, one 410, one 401) and each search sent three: the
 * manifest for [AddonSource]'s policy check, the manifest again for the
 * search's settings, then the search. A refused manifest is now answered from
 * here for [HOLD_MS], so the settings read sends nothing. The search itself is
 * still sent every time (the source rest rule decides when), so a refusal is
 * never kept as a miss and a fixed credential is seen on the next search.
 */
internal class KoManifestRefusal(val failure: Throwable, val untilMs: Long) {
    companion object {
        const val HOLD_MS = 60_000L

        /** A refused credential (401/402/403) or a gone address (410): the same answer a minute later. */
        fun holds(failure: Throwable): Boolean =
            failure is AddonAuthException || (failure is AddonException && failure.message == "HTTP 410")
    }
}
