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
import com.music.bitchord.ko.KoEjsFailureCache
import com.metrolist.innertubex.extraction.PlayerConfig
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
    private var playerDir: File? = null
    private var warmup: Job? = null
    private var cacheLink: Job? = null
    private val warmLock = Any()
    private val playerWriteLock = Any() // [KO] ejs-prep
    private var warmStarted: Boolean = false
    private var poTokenPrewarm: (suspend (String?) -> Unit)? = null
    @Volatile private var ejsPrep: com.music.bitchord.ko.KoEjsPlayerPrep? = null // [KO] ejs-prep

    /**
     * @param filesDir where the preprocessed EJS players are kept.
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
        ejsPreprocess: (suspend (playerJs: String, lib: String, core: String) -> String?)? = null, // [KO] ejs-prep
    ) {
        prefs = store
        poTokens = poTokenProvider
        this.poTokenPrewarm = poTokenPrewarm
        playerDir = File(filesDir, "innertubex_players").apply { mkdirs() }
        // [KO] fix1208: the failure marks only stop KoEjsPlayerPrep's own run; extraction never reads them.
        val failures = KoEjsFailureCache(requireNotNull(playerDir))
        ejsPrep = ejsPreprocess?.let { com.music.bitchord.ko.KoEjsPlayerPrep.create(it, ::writePlayer, scope, failures) }
        cacheLink = scope.launch {
            cipherService.setPreprocessedPlayerCache(::readPlayer, ::writePlayer)
        }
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
            cacheLink?.join()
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

    /**
     * EJS preprocessed players, kept across processes. Solving a player from
     * scratch is the 8.7s step; a preprocessed one is reused per player version,
     * so only the first launch after YouTube rotates its player pays it.
     */
    private suspend fun readPlayer(key: String): String? =
        playerDir?.let { File(it, key) }?.takeIf { it.isFile }?.readText()
            ?: ejsPrep?.onMissing(key) // [KO] ejs-prep: made once per player version, see KoEjsPlayerPrep

    // [KO] ejs-prep: two writers (the library and KoEjsPlayerPrep) must not share one "$key.tmp" at once.
    private fun writePlayer(key: String, value: String?): Unit = synchronized(playerWriteLock) {
        val dir = playerDir ?: return
        val file = File(dir, key)
        if (value == null) {
            file.delete()
            return
        }
        val tmp = File(dir, "$key.tmp")
        tmp.writeText(value)
        tmp.renameTo(file)
        ejsPrep?.onStored(key) // [KO] fix1208: a solve worked for this player, so its failure mark goes
        // Players rotate every few days; only the newest are worth their megabytes.
        dir.listFiles()?.filter { !it.name.endsWith(".tmp") && !it.name.endsWith(".failed") }?.sortedByDescending { it.lastModified() }
            ?.drop(KEPT_PLAYERS)?.forEach { it.delete() }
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
        engine { preconfigured = client }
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
    // [KO] fix1208: the cipher may always fetch the full player script and solve it locally, as in vc239.
    // vc240 answered it with a local 404 once a player's prep had failed once; the prep failure is
    // intermittent (65ba00d2 prepped 15:24, failed 21:23), and 12-08 then had 426 "cipher
    // deobfuscation produced no url" for 4478f82b against 2 on vc239.
    // [KO] fix1209: the one exception is the 5 s Creator-first ask, whose config carries
    // NO_FULL_PLAYER_SCRIPT (see [creatorExtractor]); only that URL is refused here.
    private val cipherHttp = httpClient(Http.client.newBuilder().addInterceptor { chain ->
        val request = chain.request()
        if (!skipsFullScript(request.url)) {
            chain.proceed(request)
        } else {
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(404).message("Full player script skipped").body("".toResponseBody()).build()
        }
    }.build())
    private val cipherService = YouTubeCipherService(cipherHttp, remoteStore, logger)

    /** Every config any walk (normal, proxy, Creator) hands the cipher, unchanged; its player URL is noted for the prep. */
    private fun playerConfig(config: PlayerConfig): PlayerConfig =
        config.also { ejsPrep?.onPlayerUrl(it.playerUrl) }

    /** [KO] fix1208 test seam: what [KoPlayerUrlTap] hands the extractor for [config]. */
    internal fun extractionConfigForTest(config: PlayerConfig): PlayerConfig = playerConfig(config)

    /** [KO] fix1209: the Creator-first config. Keeps the hash for remote solvers, refuses the local script. */
    private fun creatorConfig(config: PlayerConfig): PlayerConfig = config.copy(
        playerUrl = config.playerUrl.toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter(NO_FULL_PLAYER_SCRIPT, "1")?.build()?.toString().orEmpty(),
    )

    /** [KO] fix1209 test seam. */
    internal fun creatorConfigForTest(config: PlayerConfig): PlayerConfig = creatorConfig(config)

    /** [KO] fix1209 test seam: whether the cipher's HTTP client answers [url] itself with a 404. */
    internal fun cipherRefusesForTest(url: String): Boolean = url.toHttpUrlOrNull()?.let(::skipsFullScript) == true

    private fun skipsFullScript(url: okhttp3.HttpUrl): Boolean = url.queryParameter(NO_FULL_PLAYER_SCRIPT) != null

    private val extractor = InnerTubeExtractor(
        configParser = com.music.bitchord.ko.KoPlayerUrlTap(YtConfigParserImpl(http, innerTube, remoteStore, logger), ::playerConfig),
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
    // [KO] oom1119: one cipher service for both stacks. Each one copies the 3.8 MB
    // preprocessed player ~10 times per solve (Java) and parses it in QuickJS
    // (~150 MB native); two of them let the direct and proxy legs solve at once,
    // which is the 02:08:49 OOM. The cipher only fetches base.js, never media.
    private val proxyCipherService get() = cipherService
    private val proxyExtractor by lazy {
        InnerTubeExtractor(
            configParser = com.music.bitchord.ko.KoPlayerUrlTap(YtConfigParserImpl(proxyHttp, proxyInnerTube, proxyRemoteStore, logger), ::playerConfig),
            cipherService = proxyCipherService,
            innerTube = proxyInnerTube,
            tokenProvider = tokenProvider,
            logger = logger,
        )
    }

    // Isolate these configs from the normal proxy walk, and share the cipher runtime.
    // [KO] fix1209: the Creator-first ask has a 5 s budget, so it must not run the local
    // EJS solve (20-45 s, often QuickJsException). Phone 12-09 on vc241, where it did:
    // 4 of 12 resolves under 6 s (others 19-74 s); vc240, where it did not: 14 of 19.
    // When it finds nothing, the normal walks still solve with the full script.
    private val creatorExtractor by lazy {
        InnerTubeExtractor(
            configParser = com.music.bitchord.ko.KoPlayerUrlTap(YtConfigParserImpl(proxyHttp, proxyInnerTube, proxyRemoteStore, logger), ::creatorConfig),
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
        itx.visitorData = Innertube.ensureVisitorData()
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
        suspend fun walk(excludedClients: Set<String>) = withContext(com.music.bitchord.ko.KoDeadClients.walkContext(deadRoute, videoId)) {
            walker.extract(
                videoId = videoId,
                hints = ContentHints(
                    isUploaded = true.takeIf { uploaded },
                    // InnerTubeX treats this as a manual override and asks this one
                    // client instead of walking its catalog from the top. Used to
                    // lead with the profile that served the last track — see
                    // [ResolutionOrder]; null keeps the measured default order.
                    playbackClientOverrideId = preferredClientId,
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
        // [KO] fix1119 F3: a failure without them, even "definitely gone", is not the verdict; ask them too.
        val stream = com.music.bitchord.ko.KoDeadClients.walkSkippingDead(dead, { skipDead -> walk(if (skipDead) skip + dead else skip) }) { e ->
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
        )
        if (minted.size >= MAX_REMEMBERED) minted.clear()
        minted[extracted.url] = extracted
        return extracted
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
    ): VideoStream? {
        val excluded = pictureExcludedClients(excludedFor(videoId), skipClients)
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
        cacheLink?.cancel()
        cacheLink = null
        synchronized(warmLock) { warmStarted = false }
        prefs = null
        poTokens = null
        poTokenPrewarm = null
        ejsPrep = null // [KO] ejs-prep
        playerDir = null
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
     * [KO] cold1125: none. This was ZemerTeam's player_configs.json, which
     * InnerTubeX cc74e737b6 refuses (its stores take MetrolistGroup/faraday URLs
     * only), so no table was ever loaded from it. All the URL still did was make
     * GitHubPlayerConfigClient ask cdn.jsdelivr.net and then
     * raw.githubusercontent.com for faraday's old registry/players/<hash>.json,
     * removed there on 2026-07-09: two 404s (up to 2 s each, never remembered)
     * inside the one cipher lock, on every song's solve. Blank skips both; the
     * local EJS player solves as it always did.
     */
    private const val PLAYER_CONFIG_URL = ""
    /** The client a picture asks when the video ranking found nothing and audio learned no InnerTubeX path. */
    private const val DEFAULT_VIDEO_FALLBACK_CLIENT = "WEB_CREATOR"
    private const val NO_FULL_PLAYER_SCRIPT = "bitchord_no_full_player"
    private const val LOW_KBPS = 64
    /** Itag 774, Premium's Opus rung. */
    private const val PREMIUM_OPUS_KBPS = 256
    private const val EXCLUDE_MS = 10 * 60 * 1000L
    private const val MAX_REMEMBERED = 64
    private const val KEPT_PLAYERS = 3
}
