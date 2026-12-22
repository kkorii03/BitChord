package com.music.bitchord.data.innertube

import com.music.bitchord.data.MonotonicClock
import com.metrolist.innertubex.InnerTube
import com.metrolist.innertubex.InnerTubeLogLevel
import com.metrolist.innertubex.InnerTubeLogger
import com.metrolist.innertubex.cipher.PlayerConfigRepository
import com.metrolist.innertubex.cipher.RemotePlayerConfigStore
import com.metrolist.innertubex.cipher.YouTubeCipherService
import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.innertubex.extraction.ExtractedStream
import com.metrolist.innertubex.extraction.InnerTubeExtractor
import com.metrolist.innertubex.extraction.PoTokenResult
import com.metrolist.innertubex.extraction.StreamResolveException
import com.metrolist.innertubex.extraction.TokenProvider
import com.metrolist.innertubex.extraction.TokenProviderCapabilities

import com.metrolist.innertubex.extraction.strategy.PlaybackClientCatalog
import com.metrolist.innertubex.extraction.strategy.PoTokenProviderKind
import com.metrolist.innertubex.extraction.YtConfigParserImpl
import com.metrolist.innertubex.extraction.generateClientPlaybackNonce
import com.metrolist.innertubex.models.YouTubeLocale
import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** YouTube stream extraction through InnerTubeX's live-benchmarked client catalog and cipher tiers. */
object InnerTubeXResolver {

    private const val TAG = "BitChord"

    /** A stream InnerTubeX found, and the identity its media fetch has to wear. */
    class Extracted(
        val videoId: String,
        val url: String,
        val kbps: Int,
        val mimeType: String,
        val loudnessDb: Double?,
        val clientName: String,
        /** InnerTubeX's catalog id for the exact client variant; what exclusions key on. */
        val profileId: String,
        val headers: Map<String, String>,
        /** [KO] vis1217: the visitor id the token was minted for; see KoStalePoSession. */
        val visitorData: String? = null,
    )

    /**
     * Where the remote player config is remembered between runs — the phone's
     * SharedPreferences, a properties file on the desktop.
     */
    interface ConfigStore {
        fun getString(key: String): String?
        fun getLong(key: String): Long?
        fun putString(key: String, value: String)
        fun putLong(key: String, value: Long)
    }

    /** Whether InnerTubeX's DEBUG lines reach the track log — the phone's debug builds. */
    @Volatile
    var debugLogging: Boolean = false

    private var prefs: ConfigStore? = null
    private var poTokens: TokenProvider? = null
    private var warmup: Job? = null
    private val warmLock = Any()
    private var warmStarted: Boolean = false
    private var poTokenPrewarm: (suspend (String?) -> Unit)? = null

    /**
     * @param filesDir where InnerTubeX 0.7 kept its preprocessed EJS players;
     *   only cleared now (see [OLD_PLAYER_DIR]).
     * @param poTokenProvider the platform's BotGuard minter — the phone's
     *   WebView one. Null where there is none, which leaves the clients that
     *   need a PoToken out of the catalog.
     * @param poTokenPrewarm loads the minter ahead of the first track, with the
     *   same visitor id the walk will use. Called once per warm, never on a timer.
     */
    fun init(
        filesDir: File,
        store: ConfigStore,
        poTokenProvider: TokenProvider?,
        poTokenPrewarm: (suspend (String?) -> Unit)? = null,
    ) {
        prefs = store
        poTokens = poTokenProvider
        this.poTokenPrewarm = poTokenPrewarm
        // [KO] itx014: off the caller's thread; init runs during app start.
        if (File(filesDir, OLD_PLAYER_DIR).exists()) scope.launch { clearOldPlayers(filesDir) }
    }

    /**
     * [KO] itx014: InnerTubeX 0.14 deciphers in Kotlin (quackjs) and never reads
     * preprocessed EJS players; the 0.7 ones (~4 MB each) and their `.failed`
     * marks would otherwise stay on the phone for good.
     */
    internal fun clearOldPlayers(filesDir: File) {
        File(filesDir, OLD_PLAYER_DIR).deleteRecursively()
    }

    /**
     * Starts the cold warm-up once, on the first event that actually needs it:
     * a playback request or the first screen.
     *
     * The warm-up used to start from [init] after a fixed delay, which meant a
     * process woken in the background paid for the player config, the EJS
     * solver and the BotGuard page without a screen or a track to show for it.
     * The first play calls this before resolving, so first sound is not made
     * slower by the move; every later call is a no-op.
     */
    fun ensureWarm() {
        if (prefs == null) return
        synchronized(warmLock) {
            if (warmStarted) return
            warmStarted = true
        }
        warm(0L)
    }

    /**
     * Prepare the session and BotGuard page. Leave watch config and cipher work
     * to extraction so warm-up cannot hold either library lock during first play.
     */
    private fun warm(delayMs: Long) {
        synchronized(warmLock) { warmStarted = true }
        warmup?.cancel()
        warmup = scope.launch {
            delay(delayMs)
            // Settle the shell's visitor first: [ensureVisitorData] otherwise
            // mints an anonymous id that [ensureSessionScope] can replace a
            // moment later, and a BotGuard page is bound to the visitor that
            // created it (see [com.music.bitchord.data.innertube.potoken.PoTokenGenerator]).
            try {
                Innertube.ensureSessionScope()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "session scope warm-up failed: ${e.message}")
            }
            val visitor = runCatching {
                Innertube.ensureVisitorData()
            }.onFailure { if (it is CancellationException) throw it }
                .onFailure { TrackLog.w(TAG, "InnerTubeX warm-up failed: ${it.message}") }
                .getOrNull()
            val poPrewarm = poTokenPrewarm?.let { prewarm ->
                launch {
                    try {
                        prewarm(visitor ?: Innertube.ensureVisitorData())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        TrackLog.w(TAG, "PoToken prewarm failed type=${e::class.simpleName ?: "unknown"}")
                    }
                }
            }
            poPrewarm?.join()
        }
    }

    /** The installed PoToken provider, or one that can mint nothing when there is not one. */
    private val tokenProvider = object : TokenProvider {
        override val capabilities: TokenProviderCapabilities
            get() = poTokens?.capabilities ?: TokenProviderCapabilities(providers = emptySet(), usesWebView = false)

        override suspend fun getPoToken(videoId: String, visitorData: String, cookie: String?): PoTokenResult? =
            poTokens?.getPoToken(videoId, visitorData, cookie)

        override suspend fun close() {
            poTokens?.close()
        }
    }

    private fun httpClient(client: OkHttpClient) = HttpClient(OkHttp) {
        // The given transport, plus a look at each player answer for YouTube's
        // own reason when it turns a client away: see [PlayabilityLog].
        engine { preconfigured = client.newBuilder().addInterceptor(PlayabilityLog.interceptor).build() }
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true })
        }
        install(HttpTimeout) {
            requestTimeoutMillis = 30_000
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = 20_000
        }
        expectSuccess = false
    }

    private val http = httpClient(Http.client)

    private val logger = InnerTubeLogger { event ->
        com.music.bitchord.ko.KoDeadClients.observe(event.tag, event.message, event.details) // [KO] UPG-speed 1
        if (event.level == InnerTubeLogLevel.DEBUG && !debugLogging) return@InnerTubeLogger
        val details = if (event.details.isEmpty()) "" else event.details.entries.joinToString(prefix = " [", postfix = "]") { "${it.key}=${it.value}" }
        val line = "ITX ${event.tag}: ${event.message}$details"
        if (event.level == InnerTubeLogLevel.INFO || event.level == InnerTubeLogLevel.DEBUG) TrackLog.d(TAG, line) else TrackLog.w(TAG, line)
    }

    private val repository = object : PlayerConfigRepository {
        override val enabled: Boolean get() = prefs != null
        override val sourceUrl: String = PLAYER_CONFIG_URL
        override val defaultSourceUrl: String = PLAYER_CONFIG_URL
        override var cachedJson: String
            get() = prefs?.getString("json").orEmpty()
            set(value) { prefs?.putString("json", value) }
        override var cachedAtMs: Long
            get() = prefs?.getLong("cached_at_ms") ?: 0L
            set(value) { prefs?.putLong("cached_at_ms", value) }
        override var cachedSourceUrl: String
            get() = prefs?.getString("source_url").orEmpty()
            set(value) { prefs?.putString("source_url", value) }
        override var cachedEtag: String
            get() = prefs?.getString("etag").orEmpty()
            set(value) { prefs?.putString("etag", value) }
    }

    private val innerTube = InnerTube(http, logger = logger)
    private val remoteStore = RemotePlayerConfigStore(http, repository, logger)
    // [KO] itx014: InnerTubeX 0.14 deciphers with quackjs' Kotlin PlayerProgram (faraday hints when
    // known, its own discovery otherwise); there is no local EJS solve to skip any more, so every
    // walk (normal, proxy, Creator-first) gets the full player script and this one cipher service.
    // The 0.7 EJS path failed 541x on 12-10 for player 98ec7f09 ("deobfuscation produced no url").
    private val cipherService = YouTubeCipherService(http, remoteStore, logger)

    private val extractor = InnerTubeExtractor(
        configParser = YtConfigParserImpl(http, innerTube, remoteStore, logger, cipherService = cipherService),
        cipherService = cipherService,
        innerTube = innerTube,
        tokenProvider = tokenProvider,
        logger = logger,
    )

    /**
     * The same extraction stack, wired to a client that pins every YouTube
     * request to the proxy.
     *
     * Lazy because the overwhelming majority of tracks never need it, and
     * separate because the client choice is made when InnerTubeX is built,
     * not per request: there is no public seam to swap it for one walk.
     */
    private val proxyHttp by lazy { httpClient(Http.proxyMediaClient) }
    private val proxyInnerTube by lazy { InnerTube(proxyHttp, logger = logger) }
    private val proxyRemoteStore by lazy { RemotePlayerConfigStore(proxyHttp, repository, logger) }
    // [KO] oom1119: one cipher service for both stacks (02:08:49 OOM came from two
    // EJS runtimes solving at once). itx014: still one, so the player script is
    // downloaded and compiled once for every walk. The cipher only fetches base.js.
    private val proxyCipherService get() = cipherService
    private val proxyExtractor by lazy {
        InnerTubeExtractor(
            configParser = YtConfigParserImpl(proxyHttp, proxyInnerTube, proxyRemoteStore, logger, cipherService = proxyCipherService),
            cipherService = proxyCipherService,
            innerTube = proxyInnerTube,
            tokenProvider = tokenProvider,
            logger = logger,
        )
    }

    // Isolate these configs from the normal proxy walk, and share the cipher runtime.
    // [KO] itx014: the 5 s Creator-first ask uses the same player script and Kotlin
    // cipher as every other walk (fix1209's "no full player script" marker is gone:
    // it existed only to keep the 20-45 s local EJS solve out of this budget).
    private val creatorExtractor by lazy {
        InnerTubeExtractor(
            configParser = YtConfigParserImpl(proxyHttp, proxyInnerTube, proxyRemoteStore, logger, cipherService = proxyCipherService),
            cipherService = proxyCipherService,
            innerTube = proxyInnerTube,
            tokenProvider = tokenProvider,
            logger = logger,
        )
    }

    /** [KO] oom1119 test seam: the proxy walk must not get a second cipher service. */
    internal fun proxySharesCipherForTest(): Boolean = proxyCipherService === cipherService

    /** [KO] cold1125 test seam: where the cipher service looks for remote player configs. */
    internal fun playerConfigsForTest(): PlayerConfigRepository = repository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** What each minted URL was, so its fetch can be dressed and its refusal attributed. */
    private val minted = ConcurrentHashMap<String, Extracted>()

    /** Clients refused a track mid-playback, by videoId, and until when. */
    private val excluded = ConcurrentHashMap<String, ConcurrentHashMap<String, Long>>()

    /**
     * InnerTubeX picks one format per ask and has no bitrate ceiling of its own:
     * [maxKbps] only chooses between its smallest and best rungs, and
     * [requireM4a] asks for its best AAC-in-MP4.
     *
     * [uploaded] says [videoId] is one of the signed-in user's own uploads. That
     * changes which clients InnerTubeX will use — authenticated ones only, login
     * cookies first, no embedded fallback — see [UploadedTracks].
     *
     * [premium] says the signed-in account has YouTube Premium. For an Opus ask
     * it sends InnerTubeX down the route age-restricted tracks already take:
     * the signed-in clients first, instead of the anonymous direct ask that
     * answers everything else. Only a signed-in client is offered Premium's
     * ~256kbps Opus (itag 774); the anonymous one tops out at itag 251. The
     * ask is then [AudioQuality.HIGH] — highest bitrate wins — since AUTO's
     * scoring would happily settle for 251. Signed out, InnerTubeX ignores it.
     *
     * Signed in without Premium audio, an ordinary song is asked of the
     * signed-in WEB_REMIX first: see [signedInFirst].
     *
     * @return a stream for [videoId], or null when every client InnerTubeX would
     *   try is refused or [skipClients] has ruled it out.
     * @param viaProxy sends this one walk, and the media fetch it mints,
     *   through the configured proxy. Used only for a track the direct route
     *   refused from a Korean IP.
     * @throws com.metrolist.innertubex.extraction.StreamResolveException with a
     *   reason when InnerTubeX exhausted its catalog.
     */
    suspend fun extract(
        videoId: String,
        maxKbps: Int,
        skipClients: Set<String> = emptySet(),
        requireM4a: Boolean = false,
        uploaded: Boolean = false,
        preferredClientId: String? = null,
        viaProxy: Boolean = false,
        premium: Boolean = false,
        creatorFirst: Boolean = false,
    ): Extracted? {
        val itx = if (viaProxy) proxyInnerTube else innerTube
        val walker = when {
            creatorFirst -> creatorExtractor
            viaProxy -> proxyExtractor
            else -> extractor
        }
        itx.cookie = Innertube.cookie
        if (creatorFirst && !itx.hasSapCookieAuth()) return null
        val visitor = Innertube.ensureVisitorData() // [KO] vis1217: kept on the result
        itx.visitorData = visitor
        itx.locale = YouTubeLocale(gl = Innertube.currentRegion, hl = Innertube.currentLanguage)
        // [KO] UPG-speed 1: a catalog walk first leaves out the clients that never
        // answered on this route (KoDeadClients), and walks again with them when
        // that finds nothing, so they stay a fallback. A one-client override ask
        // is left as it was.
        val deadRoute = com.music.bitchord.ko.KoDeadClients.route(viaProxy, com.music.bitchord.data.net.YouTubeProxy.routeGeneration, com.music.bitchord.ko.KoDeadClients.place())
        val skip = excludedFor(videoId) + skipClients
        val dead = if (preferredClientId == null) com.music.bitchord.ko.KoDeadClients.dead(deadRoute) - skip else emptySet()
        // Premium's rung is ~256kbps; a ceiling under that couldn't keep it.
        val premiumOpus = premium && !requireM4a && maxKbps >= PREMIUM_OPUS_KBPS
        suspend fun walk(excludedClients: Set<String>, client: String? = preferredClientId) = withContext(com.music.bitchord.ko.KoDeadClients.walkContext(deadRoute, videoId)) {
            walker.extract(
                videoId = videoId,
                hints = ContentHints(
                    isUploaded = true.takeIf { uploaded },
                    // InnerTubeX treats this as a manual override and asks this one
                    // client instead of walking its catalog from the top. Used to
                    // lead with the profile that served the last track — see
                    // [ResolutionOrder]; null keeps the measured default order.
                    playbackClientOverrideId = client,
                )
                    .withPremium(premiumOpus)
                    .withStreamCapabilities(allowHls = false, allowSabr = false, allowBoundedRange = true),
                excludedClients = excludedClients,
                audioQuality = when {
                    requireM4a -> AudioQuality.MP4
                    maxKbps <= LOW_KBPS -> AudioQuality.LOW
                    premiumOpus -> AudioQuality.HIGH
                    else -> AudioQuality.AUTO
                },
                clientPlaybackNonce = generateClientPlaybackNonce(),
            )
        }
        // Upstream 1.11.1: an ordinary song is asked of the account first. [KO] never on
        // the proxy, where that client is the gated one, nor over a client the caller named.
        val signedIn = if (preferredClientId == null && !viaProxy && signedInFirst(premiumOpus, uploaded, skip + dead)) {
            try {
                walk(skip, SIGNED_IN_CLIENT)?.takeIf { it.sabrBootstrap == null }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.d(TAG, "signed-in $SIGNED_IN_CLIENT found nothing for $videoId: ${e.message}", about = videoId)
                null
            }.also { if (it == null) onSignedInFirstFailed() }
        } else {
            null
        }
        // [KO] fix1119 F3: a failure without them, even "definitely gone", is not the verdict; ask them too.
        val stream = signedIn ?: com.music.bitchord.ko.KoDeadClients.walkSkippingDead(dead, { skipDead -> walk(if (skipDead) skip + dead else skip) }) { e ->
            TrackLog.w(TAG, "InnerTubeX walk without ${dead.joinToString()} failed for $videoId: ${e.message}; asking them too")
        } ?: return null
        com.music.bitchord.ko.KoDeadClients.served(deadRoute, stream.clientName) // [KO] UPG-speed 1
        check(stream.sabrBootstrap == null) { "SABR is not supported by this playback engine" }
        val mime = stream.mimeType.orEmpty()
        val extracted = Extracted(
            videoId = videoId,
            url = stream.audioUrl,
            kbps = (stream.bitrate ?: 0) / 1000,
            mimeType = if (stream.codecs.isNullOrBlank()) mime else "$mime; codecs=\"${stream.codecs}\"",
            loudnessDb = stream.loudnessDb,
            clientName = stream.clientName,
            profileId = stream.profileId,
            headers = stream.headers,
            visitorData = visitor, // [KO] vis1217
        )
        if (minted.size >= MAX_REMEMBERED) minted.clear()
        minted[extracted.url] = extracted
        return extracted
    }

    // ---- Signed in first ----------------------------------------------------

    /** Signed-in asks that found nothing or whose link was refused, in a row. */
    @Volatile
    private var signedInFailures = 0

    /** Until when ([MonotonicClock]) ordinary songs skip the signed-in ask. */
    @Volatile
    private var signedInPausedUntil = 0L

    /**
     * Whether to ask the signed-in [SIGNED_IN_CLIENT] before InnerTubeX's usual
     * order.
     *
     * Left alone, InnerTubeX asks for an ordinary song with the anonymous
     * clients first (VISIONOS, ANDROID_VR, iOS), which can't carry an account
     * at all, and reaches the web clients, which can, only when those fail.
     * Premium audio, uploads and explicit or age-gated tracks already go
     * signed in first; this does the same for everything else a signed-in
     * listener plays. Naming the client is the only way to ask for that:
     * InnerTubeX has no hint meaning "prefer the account".
     *
     * Not tried when the client has already been refused for this track. After
     * [SIGNED_IN_FAILURE_LIMIT] failures in a row it is paused for
     * [SIGNED_IN_PAUSE_MS]. A free account's WEB_REMIX links can be refused past
     * the first megabyte, and every track shouldn't pay a request for that.
     */
    private fun signedInFirst(premiumOpus: Boolean, uploaded: Boolean, excludedClients: Set<String>): Boolean =
        !premiumOpus && !uploaded &&
            !Innertube.cookie.isNullOrBlank() &&
            excludedClients.none(::isSignedInClient) &&
            MonotonicClock.nowMs() >= signedInPausedUntil

    private fun isSignedInClient(profileId: String): Boolean =
        profileId == SIGNED_IN_CLIENT || profileId.startsWith("${SIGNED_IN_CLIENT}__")

    /**
     * How a probe of a link from [profileId] went, so the signed-in ask learns
     * when the account's links are refused. Other clients' links say nothing about it.
     */
    fun onProbed(profileId: String, playable: Boolean) {
        if (!isSignedInClient(profileId)) return
        if (playable) signedInFailures = 0 else onSignedInFirstFailed()
    }

    private fun onSignedInFirstFailed() {
        if (++signedInFailures < SIGNED_IN_FAILURE_LIMIT) return
        signedInFailures = 0
        signedInPausedUntil = MonotonicClock.nowMs() + SIGNED_IN_PAUSE_MS
        TrackLog.w(TAG, "signed-in $SIGNED_IN_CLIENT failed $SIGNED_IN_FAILURE_LIMIT times in a row; anonymous first for a while")
    }

    /** A music video's picture: a video-only stream, and the identity its fetch has to wear. */
    class VideoStream(
        val videoId: String,
        val url: String,
        val width: Int,
        val height: Int,
        val mimeType: String,
        val headers: Map<String, String>,
        /** Every height this video is offered at, largest first — what a quality picker lists. */
        val heights: List<Int>,
        /** InnerTubeX's catalog id for the client that minted [url]; what a refusal skips. */
        val profileId: String,
    ) {
        val aspect: Float get() = if (height > 0) width.toFloat() / height else 0f
    }

    /**
     * The picture for [videoId], at most [maxHeight] tall, for the player to
     * show over its own audio — as the web player's videoDeck does. The audio
     * this resolves alongside is ignored: the main player already has its own.
     *
     * [ageRestricted] matters more for video than for audio: asked for video,
     * InnerTubeX ranks the TV, VR and iOS clients first and WEB_REMIX last, and
     * several of those front-runners can't serve an age-gated video at all, so
     * the request budget goes on `LOGIN_REQUIRED`s. Saying so drops them, puts
     * the signed-in clients first and retries a refused one with a fresh PoToken.
     *
     * [client] names the one client to ask, past InnerTubeX's own rules for
     * which clients may serve video: see [VISIONOS_CLIENT].
     *
     * @param skipClients profiles refused for this picture already.
     * @param preferredClientId the manifest that served the audio last (see
     *   [StreamResolver.preferredInnerTubeXClient]), retried for the picture
     *   when the video ranking finds nothing. Null keeps the old one-shot walk.
     * @return null when InnerTubeX found no video-only stream, which for a
     *   catalogue track (a still image as its "video") is the normal answer.
     * @throws com.metrolist.innertubex.extraction.StreamResolveException with
     *   [AGE_RESTRICTED][com.metrolist.innertubex.extraction.StreamResolveException.Reason.AGE_RESTRICTED]
     *   when every client asked was turned away by the age gate.
     */
    suspend fun extractVideo(
        videoId: String,
        maxHeight: Int,
        skipClients: Set<String> = emptySet(),
        ageRestricted: Boolean = false,
        preferredClientId: String? = null,
        client: String? = null,
    ): VideoStream? {
        val excluded = pictureExcludedClients(excludedFor(videoId), skipClients)
        if (client != null) return askVideo(videoId, maxHeight, excluded, ageRestricted, client)
        return extractVideoWithFallback(preferredClientId, excluded) { clientId ->
            askVideo(videoId, maxHeight, excluded, ageRestricted, clientId)
        }
    }

    /**
     * The clients a picture walk skips. Audio refusals are deliberately not
     * part of it: a client that has no audio format for this track can still
     * carry its video-only one, and inheriting them left the video walk asking
     * only the clients that cannot answer it.
     */
    internal fun pictureExcludedClients(
        @Suppress("UNUSED_PARAMETER") audioRefused: Set<String>,
        pictureRefused: Set<String>,
    ): Set<String> = pictureRefused

    /**
     * The video ranking demotes the web clients that can actually answer a
     * music video; when it finds nothing, asking the client audio learned
     * (`WEB_CREATOR` with its PoToken) is the one profile known to work here.
     * With no learned client — audio served by the direct path, as in Korea —
     * `WEB_CREATOR` itself is asked instead of giving up.
     *
     * [ask] receives the client to ask, or null for the regular video ranking.
     * Only an empty ranking or [NO_PLAYABLE_STREAM][StreamResolveException.Reason.NO_PLAYABLE_STREAM]
     * asks the fallback; a network or age-gate failure is the caller's to retry.
     */
    internal suspend fun extractVideoWithFallback(
        preferredClientId: String?,
        excludedClients: Set<String>,
        ask: suspend (clientId: String?) -> VideoStream?,
    ): VideoStream? {
        val fallbackClientId = preferredClientId ?: DEFAULT_VIDEO_FALLBACK_CLIENT
        var rankedFailure: StreamResolveException? = null
        val ranked = try {
            ask(null)
        } catch (e: StreamResolveException) {
            if (preferredClientId == null &&
                e.reason != StreamResolveException.Reason.NO_PLAYABLE_STREAM
            ) {
                throw e
            }
            rankedFailure = e
            null
        }
        if (ranked != null) return ranked
        if (rankedFailure != null &&
            rankedFailure.reason != StreamResolveException.Reason.NO_PLAYABLE_STREAM
        ) {
            throw rankedFailure
        }
        if (isExcluded(fallbackClientId, excludedClients)) {
            if (rankedFailure != null) throw rankedFailure
            return null
        }
        val fallback = ask(fallbackClientId)
        if (fallback != null) return fallback
        if (rankedFailure != null) throw rankedFailure
        return null
    }

    internal fun isExcluded(manifestId: String, excludedClients: Set<String>): Boolean {
        // An id the catalog no longer knows cannot be asked as an override.
        val manifest = PlaybackClientCatalog.findManifest(manifestId) ?: return true
        // The override forces a PoToken; a refusal of the untokenized variant
        // does not rule out the tokenized profile the fallback is asking for.
        return manifestId in excludedClients ||
            manifest.client.clientName in excludedClients ||
            PlaybackClientCatalog.profileIds(manifest, usedPoToken = true).any { it in excludedClients }
    }

    private suspend fun askVideo(
        videoId: String,
        maxHeight: Int,
        excludedClients: Set<String>,
        ageRestricted: Boolean,
        preferredClientId: String?,
    ): VideoStream? {
        innerTube.cookie = Innertube.cookie
        innerTube.visitorData = Innertube.ensureVisitorData()
        innerTube.locale = YouTubeLocale(gl = Innertube.currentRegion, hl = Innertube.currentLanguage)
        val stream = extractor.extract(
            videoId = videoId,
            hints = ContentHints(
                isAgeRestricted = true.takeIf { ageRestricted },
                wantVideo = true,
                maxVideoHeight = maxHeight,
                playbackClientOverrideId = preferredClientId,
            ).withStreamCapabilities(allowHls = false, allowSabr = false, allowBoundedRange = true),
            excludedClients = excludedClients,
            audioQuality = AudioQuality.LOW,
            clientPlaybackNonce = generateClientPlaybackNonce(),
        ) ?: return null
        // A live broadcast's video-only URL is a window that ends in seconds,
        // like its audio one; no picture beats a frozen one.
        val url = stream.videoUrl?.takeUnless(StreamResolver::isLiveUrl) ?: return null
        val width = stream.videoWidth ?: 0
        val height = stream.videoHeight ?: 0
        val mime = stream.videoMimeType.orEmpty()
        TrackLog.d(
            TAG,
            "video: ${width}x$height $mime ${stream.videoCodecs.orEmpty()} via ${stream.profileId}" +
                if (ageRestricted) " (age-restricted)" else "",
            about = videoId,
        )
        return VideoStream(
            videoId = videoId,
            url = url,
            width = width,
            height = height,
            mimeType = mime,
            headers = stream.headers,
            heights = (stream.availableVideoHeights.orEmpty() + height)
                .filter { it > 0 }
                .distinct()
                .sortedDescending(),
            profileId = stream.profileId,
        )
    }

    /**
     * A picture's URL was refused mid-playback: the same signal [onRefused]
     * acts on for audio, minus the exclusion — the picture keeps its own, so a
     * video-only refusal doesn't bench a client the audio is fine on.
     */
    fun onVideoRefused() {
        scope.launch { runCatching { cipherService.refreshAfterStreamRejection() } }
    }

    private val _sessionGeneration = MutableStateFlow(0)

    /**
     * Bumped on every sign-in and sign-out, so what's remembered against the
     * old session elsewhere (the picture's "no video here" verdicts) can tell
     * it is stale.
     */
    val sessionGeneration: StateFlow<Int> = _sessionGeneration.asStateFlow()

    /**
     * The catalog id inside a profile id: `WEB_CREATOR__po` is the
     * `WEB_CREATOR` manifest with a PoToken, and is what the override asks for.
     * Null when [profileId] names no catalog entry (legacy ids), in which case
     * there is nothing to remember an order for.
     */
    fun manifestIdForProfile(profileId: String?): String? {
        val candidate = PlaybackClientCatalog.manifestIdFromProfileId(profileId)
            ?: profileId?.substringBefore("__")
            ?: return null
        return candidate.takeIf { PlaybackClientCatalog.find(it) != null }
    }

    /** Headers the media fetch for [url] must carry, when InnerTubeX minted it. */
    fun headersFor(url: String): Map<String, String>? = minted[url]?.headers

    /** What [url] was minted from, when InnerTubeX minted it and has not forgotten it. */
    fun extractedFor(url: String): Extracted? = minted[url]

    /** Test seam: register a minted URL without running a network extraction. */
    internal fun rememberForTest(extracted: Extracted) {
        if (minted.size >= MAX_REMEMBERED) minted.clear()
        minted[extracted.url] = extracted
    }

    /** [KO] warmup-deferral — whether a session change may start the cold walk. */
    internal fun shouldWarmOnSessionChanged(warmStarted: Boolean): Boolean = warmStarted

    /** Test seam: whether the cold warm-up has been started. */
    internal fun warmStartedForTest(): Boolean = synchronized(warmLock) { warmStarted }

    /** Test seam: forget the warm-up wiring without starting any network work. */
    internal fun resetWarmForTest() {
        warmup?.cancel()
        warmup = null
        synchronized(warmLock) { warmStarted = false }
        prefs = null
        poTokens = null
        poTokenPrewarm = null
        minted.clear()
        excluded.clear()
    }

    /**
     * Records that googlevideo refused [url] mid-playback.
     *
     * @return what the URL was minted from, or null when InnerTubeX did not
     *   mint it. The caller needs the videoId to re-resolve the same track and
     *   the format hints to ask for the same rendition.
     * @param bench false when the refusal is about the route, not the client
     *   (the URL was minted on a proxy route that is no longer in force): the
     *   URL is forgotten, but the client is not skipped for the track.
     */
    fun onRefused(url: String, bench: Boolean = true): Extracted? {
        val refused = minted.remove(url) ?: return null
        // [KO] review R1: a route-change 403 says nothing about the client or its cipher.
        if (!bench) return refused
        exclude(refused.videoId, refused.profileId)
        // A refused ciphered URL is the signal the remote cipher config may be stale; it has its own cooldown.
        scope.launch { runCatching { cipherService.refreshAfterStreamRejection() } }
        return refused
    }

    fun exclude(videoId: String, profileId: String) {
        TrackLog.w(TAG, "InnerTubeX: $profileId refused $videoId; skipping it for this track", about = videoId)
        excluded.getOrPut(videoId) { ConcurrentHashMap() }[profileId] = MonotonicClock.nowMs() + EXCLUDE_MS
    }

    fun onSessionChanged() {
        excluded.clear()
        minted.clear()
        // Another account, or none: what the last one's signed-in asks met says nothing of it.
        signedInFailures = 0
        signedInPausedUntil = 0L
        // A new cookie or visitor means a new player config and PoToken binding,
        // but only for a walk that was already justified by a screen or a play.
        // Starting one here would make a background session refresh pay the
        // 3-10s cold walk with nothing on screen to show for it.
        val started = synchronized(warmLock) { warmStarted }
        if (prefs != null && shouldWarmOnSessionChanged(started)) warm(0)
        _sessionGeneration.update { it + 1 }
    }

    internal fun excludedFor(videoId: String): Set<String> {
        val entries = excluded[videoId] ?: return emptySet()
        val now = MonotonicClock.nowMs()
        entries.entries.removeAll { it.value <= now }
        return entries.keys.toSet()
    }

    /** [KO] review R1 test seam: the clients skipped for [videoId] now. */
    internal fun excludedForTest(videoId: String): Set<String> = excludedFor(videoId)

    /**
     * [KO] itx014: faraday's live landmark table (sig expression, n class,
     * signature timestamp per player hash, with aliases), the source InnerTubeX
     * 0.14 accepts (MetrolistGroup/faraday, a `player_configs.json`, no
     * redirects). Fetched with an ETag at most every 6 h and on an unknown
     * player or a CDN refusal (both rate-limited by the library), only when a
     * solve needs it; never on a timer. It had player 98ec7f09 on 12-08.
     * (cold1125 had blanked a ZemerTeam URL that InnerTubeX 0.7 refused.)
     */
    private const val PLAYER_CONFIG_URL =
        "https://raw.githubusercontent.com/MetrolistGroup/faraday/master/registry/player_configs.json"
    /** Where InnerTubeX 0.7 kept preprocessed EJS players; cleared once by [init]. */
    private const val OLD_PLAYER_DIR = "innertubex_players"
    /** The client a picture asks when the video ranking found nothing and audio learned no InnerTubeX path. */
    private const val DEFAULT_VIDEO_FALLBACK_CLIENT = "WEB_CREATOR"
    private const val LOW_KBPS = 64
    /** Itag 774, Premium's Opus rung. */
    private const val PREMIUM_OPUS_KBPS = 256
    private const val EXCLUDE_MS = 10 * 60 * 1000L
    /**
     * The anonymous visionOS client, as the fallback for pictures and audio
     * both. For audio InnerTubeX has it in its own order, but behind the
     * signed-in clients for Premium, explicit and age-restricted asks, and
     * only for the tracks its rules allow; named, it is asked early and for
     * any track. For pictures: InnerTubeX 0.7.0
     * took music videos from it, and BitChord 1.9 to 1.10.1 played them that way;
     * from 0.7.3 InnerTubeX keeps it to audio ("legacy direct playback verified
     * for normal and explicit audio only"), unverified for video rather than
     * found broken. Named outright, InnerTubeX lets it serve video again. That
     * matters to listeners whose TVHTML5_SIMPLY, WEB_REMIX and WEB_CREATOR are
     * all refused: with SABR off, those three were the only clients left.
     */
    const val VISIONOS_CLIENT = "VISIONOS_0_1"

    /** The signed-in client an ordinary song is asked of first: YouTube Music's own web app. */
    private const val SIGNED_IN_CLIENT = "WEB_REMIX"
    private const val SIGNED_IN_FAILURE_LIMIT = 3

    private const val SIGNED_IN_PAUSE_MS = 30 * 60 * 1000L
    private const val MAX_REMEMBERED = 64
}
