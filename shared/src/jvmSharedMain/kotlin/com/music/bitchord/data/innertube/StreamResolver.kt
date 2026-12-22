package com.music.bitchord.data.innertube

import com.music.bitchord.data.MonotonicClock
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YouTubeAddressFamily
import com.music.bitchord.data.Http
import com.music.bitchord.data.NerdStats
import com.music.bitchord.data.net.BlockedStartPolicy
import com.music.bitchord.data.net.BlockedStartRescue
import com.music.bitchord.data.net.BlockedStartStep
import com.music.bitchord.data.net.LateLegRace
import com.music.bitchord.data.net.LogUrl
import com.music.bitchord.data.net.NoStreamPath
import com.music.bitchord.data.net.ProxyFailure
import com.music.bitchord.data.net.ProxyHealthMonitor
import com.music.bitchord.data.net.ProxyPlayback
import com.music.bitchord.data.net.ProxyPlaybackPolicy
import com.music.bitchord.data.net.ResolutionFacts
import com.music.bitchord.data.net.ResolveBooking
import com.music.bitchord.data.net.YouTubeProxy
import com.music.bitchord.data.net.raceForFirstSuccess
import com.music.bitchord.data.net.raceLateLeg
import com.music.bitchord.data.net.startProxyLeg as launchProxyLeg
import com.music.bitchord.ko.KoDirectBench
import com.music.bitchord.ko.KoMediaProbe // [KO] review T1-A
import com.music.bitchord.ko.KoStalePoSession // [KO] vis1217
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.AccountTerminatedException
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PaidContentException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
import org.schabi.newpipe.extractor.exceptions.SoundCloudGoPlusContentException
import org.schabi.newpipe.extractor.exceptions.UnsupportedContentInCountryException
import org.schabi.newpipe.extractor.exceptions.YoutubeMusicPremiumContentException
import org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream as NewPipeVideoStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Turns a videoId into a URL ExoPlayer can actually stream.
 *
 *  1. **InnerTubeX first.** Its live-benchmarked client catalog, cipher tiers
 *     and PoTokens decide which identity asks and unlock what it answers. See
 *     [InnerTubeXResolver].
 *
 *  2. **NewPipe as the failsafe.** It re-derives everything from the watch
 *     page, which is several hundred kilobytes of HTML Google rate-shapes under
 *     load, so it is kept off the hot path and reached only when InnerTubeX
 *     finds nothing. See [newPipeStream].
 *
 *  3. **Whether the URL is real.** A URL can be dead on arrival for reasons no
 *     amount of care predicts, so nothing is handed to the player, or cached,
 *     until bytes have been fetched from it. See [probe].
 */
object StreamResolver {
    /** The bitrate ceiling in force — the phone's quality setting for the connection it is on. */
    @Volatile
    var maxKbps: () -> Int = { Int.MAX_VALUE }

    /**
     * Whether the listener says their account has YouTube Premium and wants
     * its higher Opus rung — see [InnerTubeXResolver.extract]'s `premium`.
     */
    @Volatile
    var premiumAudio: () -> Boolean = { false }

    /**
     * Drops the remembered stream URLs, so the next play of a track resolves
     * afresh — for a setting that changes which stream a resolve picks.
     */
    fun forgetResolved() {
        recent.clear()
    }

    private const val TAG = "BitChord"

    /** Past this, an extractor fetch is worth flagging rather than just noting. */
    private const val SLOW_FETCH_MS = 2000L

    /** See [OkHttpDownloader.execute] — the one request the extractor is not allowed to make. */
    private const val NEXT_ENDPOINT = "/youtubei/v1/next"

    /** Well-formed, empty, and over the library's fifty-character floor. */
    private const val EMPTY_NEXT_RESPONSE =
        """{"responseContext":{},"contents":{},"currentVideoEndpoint":{},"trackingParams":""}"""

    /** NewPipe needs a Downloader; reuse the app's single OkHttp client. */
    private class OkHttpDownloader : Downloader() {
        override fun execute(request: Request): Response {
            // The `next` endpoint answers "what plays after this" — related
            // videos and the autoplay queue. `fetchPage()` asks for it
            // unconditionally while building a StreamExtractor, and this app
            // never reads the answer: it is here for [audioStreams] and gets
            // its own up-next from [Innertube.next] on a different client.
            //
            // Declining it is worth a special case because of what it costs.
            // Measured across extractions, every other request in the chain
            // lands in 110-670ms, while this one takes seven seconds or simply
            // hangs — it was the single request behind
            // `extractor fetch FAILED after 12004ms`, and since one hung call
            // fails the whole attempt, an endpoint nothing here reads was
            // deciding whether a track played at all.
            //
            // Answered with an empty-but-well-formed envelope rather than an
            // error, so nothing downstream treats it as a failed fetch; NewPipe
            // finds no related items, which is exactly as many as are wanted.
            // It has to be this padded: the library rejects any JSON body under
            // fifty characters outright with "JSON response is too short", so a
            // bare `{}` fails the whole extraction rather than quietly
            // returning nothing.
            if (NEXT_ENDPOINT in request.url()) {
                return Response(200, "OK", emptyMap(), EMPTY_NEXT_RESPONSE, request.url())
            }
            val builder = okhttp3.Request.Builder()
                .method(request.httpMethod(), request.dataToSend()?.toRequestBody())
                .url(request.url())

            var hasUserAgent = false
            request.headers().forEach { (name, values) ->
                if (name.equals("User-Agent", ignoreCase = true) && values.isNotEmpty()) {
                    hasUserAgent = true
                }
                when {
                    values.size > 1 -> {
                        builder.removeHeader(name)
                        values.forEach { builder.addHeader(name, it) }
                    }
                    values.size == 1 -> builder.header(name, values[0])
                }
            }
            if (!hasUserAgent) {
                // Chrome, not Firefox: NewPipe's own internal fetches — the
                // player JS included — go out under whatever this default is.
                // PixelMusic-ref's equivalent downloader defaults to this same
                // Chrome UA and does not hit the "Could not parse
                // deobfuscation function" failure this app was getting on the
                // identical video and NewPipeExtractor version; a Firefox UA
                // here is the one input that differed.
                builder.header(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36",
                )
            }

            // Every byte NewPipe fetches passes through here, and until this
            // line none of it was visible: an extraction that took thirty
            // seconds reported thirty seconds, with nothing to say whether that
            // was one shaped watch page, a player POST, or the player
            // JavaScript. Naming the request and its size is what makes the
            // difference between measuring the step and guessing at it.
            val requestStart = MonotonicClock.nowMs()
            val response = try {
                extractorClient.newCall(builder.build()).execute()
            } catch (e: Exception) {
                // The one that matters most, and the one a log written only on
                // the way out never sees: a request that times out or is torn
                // down produces no line at all, so an extraction killed by a
                // single hung call looks like an extraction that was slow for
                // no reason. Named here, then rethrown unchanged.
                TrackLog.w(
                    TAG,
                    "extractor fetch FAILED after ${MonotonicClock.nowMs() - requestStart}ms " +
                        "${request.httpMethod()} ${LogUrl.of(request.url())}: " +
                        "${e.javaClass.simpleName}: ${e.message}",
                )
                throw e
            }
            val took = MonotonicClock.nowMs() - requestStart
            if (took > SLOW_FETCH_MS) {
                TrackLog.w(TAG, "extractor fetch ${took}ms ${request.httpMethod()} ${LogUrl.of(request.url())}")
            } else {
                TrackLog.d(TAG, "extractor fetch ${took}ms ${request.httpMethod()} ${LogUrl.of(request.url())}")
            }
            if (response.code == 429) {
                response.close()
                throw ReCaptchaException("reCaptcha Challenge requested", request.url())
            }
            return Response(
                response.code,
                response.message,
                response.headers.toMultimap(),
                response.body?.string(),
                response.request.url.toString(),
            )
        }
    }

    private val init by lazy { NewPipe.init(OkHttpDownloader()) }

    /**
     * The extractor's own leash on [Http.client].
     *
     * Everything NewPipe fetches — the watch page above all — goes out through
     * here, and [Http.client] sets no `callTimeout` at all. Its 30-second read
     * timeout does not stand in for one: a read timeout is per read, so a
     * response that yields a few bytes at a time resets it forever and the call
     * never ends. That is not a hypothetical failure mode but the exact shaping
     * this file's header describes Google applying to the watch page, and it
     * was observed doing it — an extraction that simply never returned, twice
     * in a row, leaving a track buffering until ExoPlayer gave up and retried
     * into the same wall. Unbounded is the one thing this call must not be,
     * because it is the failsafe: nothing runs after it.
     *
     * It gets its **own connection pool**, and that is the point of it rather
     * than a detail. Sharing [Http.client]'s pool means the watch-page GET can
     * be handed a connection to `www.youtube.com` left over from an Innertube
     * `player` POST, and a pooled connection that the far end has quietly
     * stopped answering does not fail — it hangs, silently, until something
     * times it out. `retryOnConnectionFailure` cannot save it, because nothing
     * is failing. That is exactly the shape the measurements have: a first
     * attempt that burns the whole ceiling and a second, on a fresh connection,
     * that succeeds in 2.2 seconds. Its own pool means extraction never
     * inherits a socket some other part of the app finished with.
     *
     * Sharing the pool was never required, either. The address-family argument
     * in [Http] is about a googlevideo media fetch matching the `player`
     * request that minted its URL; this fetches HTML from `www.youtube.com`,
     * and the googlevideo URL it comes back with is fetched later through
     * [Http.client] regardless.
     *
     * The ceiling is sized against a healthy extraction — about two seconds —
     * rather than against patience. Twelve is generous enough that a merely
     * slow page still completes, and short enough that a hung one costs a few
     * seconds before [EXTRACTION_ATTEMPTS] tries again on a new connection,
     * instead of half a minute of silence.
     */
    private val extractorClient by lazy {
        Http.client.newBuilder()
            // Short, because a connection this app is *not* using is a
            // connection going stale. The observed failure is a request that
            // gets no response at all and dies on the ceiling exactly — twelve
            // thousand and one milliseconds, over and over, on three different
            // endpoints. That is not a slow server, it is a socket the far side
            // (or a NAT on the way) has silently dropped while it sat idle
            // between tracks, being handed to the next request as though it
            // were good. Half a minute of keepalive is short enough that most
            // are re-established rather than resurrected.
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            // And for the ones that go stale while held: HTTP/2 pings make the
            // client notice a dead peer itself, in seconds, instead of waiting
            // out a response that is never coming. These endpoints are all
            // HTTP/2, so this is the mechanism actually available for detecting
            // it rather than merely giving up on it.
            .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
            .callTimeout(EXTRACTOR_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private const val PING_INTERVAL_SECONDS = 5L

    /**
     * Sized so that giving up and trying again is cheaper than waiting.
     *
     * A healthy extractor request lands in 100-700ms and the retry that follows
     * a hung one has, every time it has been watched, succeeded immediately —
     * so the ceiling is not protecting a slow-but-viable request, it is deciding
     * how long a dead connection costs. At twelve seconds one stall turned a
     * four-second start into twenty-six; at five, the same stall costs about
     * six seconds all in.
     */
    private const val EXTRACTOR_TIMEOUT_SECONDS = 5L

    /**
     * @return a directly streamable URL that has been proven to serve bytes,
     *   or throws with a reason worth showing.
     *
     * Results are held briefly — see [recent]. Resolving is the slow part of
     * starting a track, and ExoPlayer asks again for every re-open: each seek
     * outside the buffer, and each range the cache fills in.
     */
    suspend fun resolve(videoId: String, canRetryFailure: () -> Boolean = { false }): String =
        retryStartWalk(canRetryFailure) { resolveOnce(videoId) }

    /** One retry. A session replacement cancels the walk, not the caller. */
    suspend fun <T> retryStartWalk(
        canRetryFailure: () -> Boolean = { false },
        walk: suspend () -> T,
    ): T {
        try {
            return walk()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val retry = when (e) {
                is CancellationException -> e.message == "InnerTube session changed"
                is PermanentlyUnplayableException -> !e.verdictFinal && canRetryFailure()
                else -> canRetryFailure()
            }
            if (!retry) throw e
        }
        return walk()
    }

    private suspend fun resolveOnce(videoId: String): String {
        init
        // The first playback request is the event that pays the cold warm-up.
        InnerTubeXResolver.ensureWarm()

        val cached = recent[videoId]
        if (cached != null && MonotonicClock.nowMs() - cached.at < URL_TTL_MS) {
            // A URL minted through the proxy is only playable while the proxy
            // route is still usable *and* is the one that minted it. If the
            // proxy was switched off, past its health window, the scope
            // changed back, or the route moved to the backup (or a new
            // configuration), forget it and let the ordinary path resolve a
            // fresh URL instead. Reusing the old one is a 403: googlevideo
            // binds it to the address that answered the player request.
            if (ProxyPlaybackPolicy.cachedUrlUsable(
                    proxyGeneration = cached.proxyGeneration,
                    currentGeneration = ProxyPlayback.currentRouteGeneration,
                    canResolveViaProxy = ProxyPlayback.canUseCachedProxyUrl(),
                    allScopeNow = ProxyPlaybackPolicy.allScopeNow(
                        configUsable = com.music.bitchord.data.net.YouTubeProxy.config.usable,
                        allScope = com.music.bitchord.data.net.YouTubeProxy.config.scope ==
                            com.music.bitchord.data.net.ProxyScope.ALL_YOUTUBE,
                        bypassing = ProxyHealthMonitor.shouldBypassProxy(),
                    ),
                    mintedOnAllScope = cached.mintedOnAllScope,
                )
            ) {
                return cached.url
            }
            recent.remove(videoId)
        }

        // A verdict, not a failure: asking again cannot change the answer, so
        // every caller after the first is told so without a request being sent.
        // See [rememberUnplayable] for why this is the fix for "stuck loading".
        unplayableReason(videoId)?.let { throw PermanentlyUnplayableException(it) }

        // The walk owns the route stamp. It is computed once inside the shared
        // walk rather than here: a caller that joined an in-flight walk used to
        // capture the route *after* the URL had already been minted, and a
        // route/scope change during that walk then labelled the old URL with
        // the new route, which the next open fetched through the wrong server
        // (403). See [coalescedResolve].
        val walked = coalescedResolve(videoId)
        val stream = walked.stream

        // The container carries no bitrate field, so this is the only place the
        // real figure is ever known.
        NerdStats.onStreamPicked(videoId, stream.kbps)
        stream.loudnessDb?.let { rememberLoudness(videoId, it) }
        remember(videoId, stream.url, walked.generation, walked.onAllScope)
        return stream.url
    }

    /** Per-track loudness, read once and kept for as long as the process runs. */
    private val loudness = ConcurrentHashMap<String, Double>()

    /** Bounded like every sibling map: the queue in hand, not a history of the install. */
    internal fun rememberLoudness(videoId: String, db: Double) {
        if (loudness.size >= MAX_REMEMBERED) loudness.clear()
        loudness[videoId] = db
    }

    /**
     * YouTube's own normalization figure for [videoId], or null when it has
     * never resolved or never carried one.
     *
     * Populated by [resolve] the first time a track's stream is asked for —
     * which happens for every YouTube-queued track whether or not another
     * source ends up serving its bytes, since the YouTube walk always runs
     * alongside a substitute lookup rather than only when one fails. So a
     * track substituted to JioSaavn or an addon still carries the figure its
     * YouTube counterpart resolved.
     */
    fun loudnessDbFor(videoId: String): Double? = loudness[videoId]

    /**
     * A track this app cannot play, for a reason that will read the same in ten
     * seconds — an age gate no session gets past, a takedown, a region block.
     *
     * Its own type because everything above the resolver has to be able to tell
     * it apart from a failure worth retrying, and the layers in between are
     * ExoPlayer's: a load error carries whatever exception it was given and
     * nothing else, so the distinction has to travel in the type. See
     * [PlaybackService][com.music.bitchord.playback.PlaybackService]'s load-error
     * policy and `recoverFrom`.
     */
    class PermanentlyUnplayableException(
        reason: String,
        /**
         * [KO] C4c-1: false when a blocked start gave up only because the proxy
         * did not answer inside its budget. The start still skips or switches
         * like any verdict, but nothing remembers it for ten minutes.
         */
        val verdictFinal: Boolean = true,
    ) : IOException(reason)

    /**
     * [KO] C4c-1: whether [error] may be stored as an unplayable verdict. False
     * when any [PermanentlyUnplayableException] in its cause chain is a slow
     * proxy's non-final one (a coroutine stack-trace copy wraps the original).
     */
    fun isFinalVerdict(error: Throwable?): Boolean {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var cause = error
        while (cause != null && seen.add(cause)) {
            if (cause is PermanentlyUnplayableException && !cause.verdictFinal) return false
            cause = cause.cause
        }
        return true
    }

    /**
     * YouTube's "sign in to prove you are not a bot" challenge.
     *
     * A separate type from [PermanentlyUnplayableException] on purpose: the
     * challenge belongs to the network, not to the recording, so playback must
     * stop and report it instead of treating the track as gone and walking the
     * queue. The message is still the listener-facing reason.
     */
    class BotChallengeException(reason: String) : IOException(reason)

    /**
     * Tracks that have already failed for a reason retrying cannot fix, and
     * until when.
     *
     * This is the single change that turns the observed failure — a track that
     * sits in BUFFERING for minutes on end, hammering youtubei — back into a
     * failure that happens once. Nothing above this object retries *less* than
     * three deep: ExoPlayer's own load-error policy retries the source, this
     * service's `recoverFrom` retries the player, and read-ahead resolves the
     * same track again on its own schedule. Against a permanent refusal every
     * one of those is a full client walk plus a triple extraction — measured in
     * the report at roughly twenty-seven walks and fifty youtubei requests in a
     * 2m41s window, for a track whose answer was settled by the first one.
     *
     * Entries expire rather than being permanent, because the reasons behind
     * them do: an age gate stops mattering the moment the listener signs in
     * (see [forgetUnplayable], called from the login flow), and Google's region
     * verdicts are measured in hours, not sessions. A bot challenge is
     * deliberately *not* stored here at all — it belongs to the network, not
     * the track, and is reported through [BotChallengeException] instead. Ten
     * minutes is the same budget [STAND_DOWN_MS] uses, for the same reason —
     * long enough that the storm cannot re-form, short enough that a listener
     * who fixes the cause does not have to restart the app.
     */
    private val unplayable = ConcurrentHashMap<String, Verdict>()

    private class Verdict(val reason: String, val at: Long)

    /**
     * When the visitor id was last refreshed for a bot challenge.
     *
     * A burned visitor id is worth replacing exactly once per window: every
     * track doing it would spend a network round trip on an answer that is
     * usually still the same, and the next challenge is better served by the
     * fresh id than by another refresh. The window is the same as the
     * unplayable verdict's, for the same reason — long enough to break a
     * storm, short enough that a listener who changes network does not have to
     * restart.
     */
    @Volatile
    private var lastBotRefreshAtMs = 0L

    private const val BOT_REFRESH_COOLDOWN_MS = 10 * 60 * 1000L

    private const val BOT_CHALLENGE_REASON = "YouTube가 이 네트워크에서 봇 확인을 요구합니다"

    /**
     * Records a network-wide bot challenge and refreshes the burned visitor id
     * at most once per [BOT_REFRESH_COOLDOWN_MS].
     *
     * Deliberately does not touch [unplayable]: a challenge says nothing about
     * this videoId, and remembering it per track is what used to turn one
     * network refusal into a queue-wide skip.
     */
    private fun noteBotChallenge(videoId: String) {
        val now = System.currentTimeMillis()
        val refresh = synchronized(this) {
            if (now - lastBotRefreshAtMs >= BOT_REFRESH_COOLDOWN_MS) {
                lastBotRefreshAtMs = now
                true
            } else {
                false
            }
        }
        TrackLog.w(
            TAG,
            "$videoId hit YouTube's bot check; this is the network, not the track",
            about = videoId,
        )
        if (refresh) {
            // Off the failure path: the listener is waiting for the error, not
            // for a replacement identity. The next resolve will use it if it
            // lands in time, and a failure here is only a log line.
            resolverScope.launch {
                runCatching { Innertube.ensureVisitorData(refresh = true) }
                    .onFailure {
                        if (it is CancellationException) throw it
                        TrackLog.w(TAG, "could not refresh the visitor id after a bot check: ${it.message}")
                    }
            }
        }
    }

    fun unplayableReason(videoId: String): String? {
        val entry = unplayable[videoId] ?: return null
        if (MonotonicClock.nowMs() - entry.at < UNPLAYABLE_TTL_MS) return entry.reason
        unplayable.remove(videoId)
        return null
    }

    private fun rememberUnplayable(videoId: String, reason: String) {
        if (unplayable.size > MAX_REMEMBERED) unplayable.clear()
        unplayable[videoId] = Verdict(reason, MonotonicClock.nowMs())
    }

    /**
     * Whether [videoId] currently has a verdict saying no client can serve it.
     *
     * Read by the alternate-version search so a candidate that will be refused
     * the moment playback asks for it is not offered as a rescue.
     */
    fun isUnplayable(videoId: String): Boolean = unplayableReason(videoId) != null

    /**
     * Records that [videoId] cannot be played, for callers that have already
     * established the answer (the playback failure path). The same cache
     * [resolve] consults, so read-ahead and the next play stop asking too.
     */
    fun markUnplayable(videoId: String, reason: String) {
        rememberUnplayable(videoId, reason)
    }

    /**
     * Forget every verdict recorded above.
     *
     * Signing in is the one event that can turn an age-gated track playable,
     * and signing out the one that can turn it back — so both have to clear
     * this, or the listener who signs in specifically to play a track is told
     * for the next ten minutes that it still cannot be played. InnerTubeX's
     * exclusions go with it: a client refused while anonymous is owed a fresh
     * hearing now that there is a session to send.
     */
    fun onSessionChanged() {
        InnerTubeXResolver.onSessionChanged()
        com.music.bitchord.ko.KoDeadClients.clear("session changed") // [KO] UPG-speed 1
        unplayable.clear()
        UploadedTracks.clear()
        // The remembered URLs were minted for the identity that just left: a
        // signed-in walk and an anonymous one are not handed the same streams.
        // Kept, one would play the old session's URL for up to [URL_TTL_MS].
        recent.clear()
        lastRefused.clear()
    }

    private const val UNPLAYABLE_TTL_MS = 10 * 60 * 1000L

    /**
     * One walk per videoId at a time.
     *
     * [AudioCache]'s read-ahead resolves the queued track before it is
     * reached, to warm the cache; if the queue advances faster than that
     * walk finishes, playback calls [resolve] for the same track a second
     * time before the first walk has populated [recent]. Left alone, that is
     * two full client walks in flight for the same track at once, each
     * paying for the other's requests — round trips measured elsewhere in
     * this file at ~250ms stretched past 3s under exactly this contention.
     * A second caller for a videoId already being resolved waits on the
     * first walk instead of starting its own.
     *
     * Parented to [resolverScope] rather than the caller's own coroutine, so
     * that a caller giving up on its own timeout — see
     * [PlaybackService][com.music.bitchord.playback.PlaybackService] —
     * cancels only its own wait, not the walk a second caller may still be
     * waiting on. Being parented elsewhere is also why the walk has to be told
     * whose it is — [TrackLog.about] — rather than inheriting it: this is the
     * single largest producer of lines in the log, and every one of them was
     * previously filed against whatever happened to be playing while the walk
     * ran, which for read-ahead is the track before this one.
     */    private suspend fun coalescedResolve(videoId: String): ResolvedWalk {
        inFlight[videoId]?.let { return it.await() }
        // Started lazily so that losing the race below costs nothing: the walk
        // that gets discarded has not run a line, so cancelling it fires no
        // requests and leaves no half-finished deferred behind.
        val walk = resolverScope.async(TrackLog.about(videoId), start = CoroutineStart.LAZY) {
            // Captured once, at the walk's start, so every caller that joins
            // this walk shares the same stamp. A joiner capturing its own after
            // `await` would label a URL minted under the old route with the new
            // one and the next open would fetch it through a server that never
            // issued it (403).
            val mintedGeneration = YouTubeProxy.routeGeneration
            val allScopeAtStart = allScopeInForce()
            // A live broadcast's adaptive URL is one window of a stream that keeps
            // growing: it plays the few seconds that exist and then ends. Live is
            // played from its HLS playlist (upstream 81369066f); only live URLs
            // pay for the lookup. [KO] live-hls
            val stream = try {
                com.music.bitchord.ko.KoResolveOom.failSoft(videoId) { // [KO] oom3: an OOM fails the walk as an IOException
                    resolveUncached(videoId).let { found ->
                        if (isLiveUrl(found.url)) liveHlsStream(videoId) ?: found else found
                    }
                }
            } catch (e: Exception) {
                // Remove this failed flight before any waiter can retry it.
                val failed = currentCoroutineContext()[Job]
                inFlight.computeIfPresent(videoId) { _, running -> running.takeUnless { it === failed } }
                throw e
            }
            // Whether ALL was still in force when the URL was actually
            // obtained. A proxy outage that begins mid-walk sends the failsafe
            // down the direct route; stamping that URL as proxy-minted made it
            // get fetched through the proxy once the bypass expired (403). Both
            // ends are required for the same reason as the reverse switch: a URL
            // minted before ALL came on was minted directly.
            val onAllScope = ProxyPlaybackPolicy.mintedOnAllScopeAfterWalk(
                allScopeAtStart = allScopeAtStart,
                allScopeAtEnd = allScopeInForce(),
            )
            ResolvedWalk(
                stream = stream,
                // Off ALL, only an actual markResolved registration carries a
                // route; a direct URL (or one minted during the bypass) must
                // stay unstamped or the next open follows a proxy that never
                // issued it.
                generation = if (onAllScope) mintedGeneration else ProxyPlayback.registeredGenerationFor(stream.url),
                onAllScope = onAllScope,
            )
        }
        val running = inFlight.putIfAbsent(videoId, walk)
        if (running != null) {
            walk.cancel()
            return running.await()
        }
        // Unregistered by the walk's own completion rather than by the awaiter,
        // which is the difference between coalescing and only appearing to.
        //
        // This used to be `try { deferred.await() } finally { inFlight.remove }`,
        // and the finally is the bug: the walk is parented to [resolverScope]
        // precisely so a caller giving up does not kill it, so a caller that
        // gives up — which is every read-ahead resolve the queue moves past, and
        // every [PlaybackService] resolve that hits its own timeout — took the
        // still-running walk out of the map on its way out. The next caller then
        // found nothing in flight and started a second full walk against the
        // same videoId, which is exactly what the logs show: two overlapping
        // resolves for one track, 4472ms and 4620ms, 2.8s of them concurrent,
        // each paying for the other's round trips. The doc comment above
        // promised one walk per videoId and the finally guaranteed the opposite.
        walk.invokeOnCompletion { inFlight.remove(videoId, walk) }
        walk.start()
        return walk.await()
    }

    private val inFlight = ConcurrentHashMap<String, Deferred<ResolvedWalk>>()

    /**
     * A finished walk and the route stamp every caller of it must share.
     *
     * The stamp travels with the walk because it describes the state when the
     * URL was obtained, not the state each caller happens to observe after
     * waiting for it.
     */
    private class ResolvedWalk(
        val stream: Stream,
        val generation: Long?,
        val onAllScope: Boolean,
    )

    /** A direct-built stream and the client that minted it; [client] is null for an InnerTubeX result. */
    private class DirectRun(val stream: Stream, val client: String?)

    /** Whether ALL_YOUTUBE is actually in force now — not merely selected. */
    private fun allScopeInForce(): Boolean = ProxyPlaybackPolicy.allScopeNow(
        configUsable = com.music.bitchord.data.net.YouTubeProxy.config.usable,
        allScope = com.music.bitchord.data.net.YouTubeProxy.config.scope ==
            com.music.bitchord.data.net.ProxyScope.ALL_YOUTUBE,
        bypassing = ProxyHealthMonitor.shouldBypassProxy(),
    )

    private val resolverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * What the last few starts learned about which path answers here: the
     * client that served the previous track is tried first, and the anonymous
     * direct path sits out once it has been refused five times in six.
     */
    private val order = ResolutionOrder()

    /** Hands [order] the phone's preferences so a learned winner survives a restart for a day. */
    fun initLearning(store: ResolutionOrder.Store) {
        order.attach(store)
    }

    /**
     * The InnerTubeX manifest that served audio last — `WEB_CREATOR` on the
     * Korean no-Premium path — so the picture can ask the one client known to
     * work there when the video ranking finds nothing. Null for a direct or
     * NewPipe winner, or before anything has been learned.
     */
    fun preferredInnerTubeXClient(): String? = ResolutionOrder.itxManifest(order.preferred())

    private suspend fun resolveUncached(videoId: String): Stream {
        val resolveStart = MonotonicClock.nowMs()
        // A blocked start is one budget, not one timeout per stage. The first
        // real refusal starts this clock; every later rescue rung asks it how
        // much is left, and a stream that arrives after it is dropped. The
        // report spent 24 s in this method alone (a 9 s InnerTubeX walk, an
        // upload retry and a 14.9 s proxy walk), then another 7 s extracting,
        // before the first sound at 32 s.
        val blockedBudget = BlockedStartRescue(
            startedAtMs = resolveStart,
            totalBudgetMs = BlockedStartPolicy.RESOLVER_BUDGET_MS,
        )
        var blockedSignal = false
        fun noteBlockedSignal(source: String) {
            if (!blockedSignal) {
                blockedSignal = true
                TrackLog.w(
                    TAG,
                    "blocked-start: $videoId first refusal from $source at " +
                        "${MonotonicClock.nowMs() - resolveStart}ms",
                )
            }
        }
        // A track that has already played through the proxy is known to be
        // refused here, so asking the direct clients again only spends the
        // eleven seconds this memory exists to save. A proxy miss falls
        // through to the ordinary ladder rather than failing the track.
        var proxyAttempted = false
        // [KO] C4c-1: the proxy's own refusal (it walked and said no, or found
        // nothing). A leg that only timed out, ran out of budget or could not
        // reach the proxy leaves this null, and its blocked-start verdict is
        // not remembered for ten minutes.
        var proxyLegRefusal: Throwable? = null
        if (ProxyPlayback.canResolveViaProxy() && ProxyPlayback.isRemembered(videoId)) {
            proxyAttempted = true
            TrackLog.d(TAG, "proxy-playback: $videoId remembered")
            try {
                return resolveViaProxy(videoId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // resolveViaProxy has already logged the reason. [KO] SW7B-1: a
                // real refusal here is the proxy's verdict too; proxyAttempted
                // keeps every later leg from asking, so dropping it left the
                // blocked start unstorable and re-walked on every stacked retry.
                if (!ProxyFailure.isProxyDown(e) && !e.isSignInConfirmNotBot() &&
                    !KoMediaProbe.isTransient(e)
                ) {
                    proxyLegRefusal = e
                }
            }
        }

        // In Korea without Premium the clients InnerTubeX leads with are the
        // refused ones; the anonymous IOS/ANDROID request is what plays there,
        // so it goes first once the gate is known, and last for everyone else.
        // Through the overseas proxy only metadata travels; player requests stay
        // on the Korean connection (see ProxyScopeMatcher), where the Music
        // clients are refused just as when gated, so the same order applies.
        val gated = MusicGateFallback.isActive() || com.music.bitchord.data.net.YouTubeProxy.config.usable

        // The path that served the last track goes first — see [ResolutionOrder].
        // A winner that has missed twice in a row has already been forgotten, and
        // a benched direct path is not a winner worth leading with either.
        // [KO] Premium's rung is only offered to a signed-in walk, so with it on no
        // remembered (usually anonymous) client leads; the direct ask stays behind it.
        val learned = order.preferred().takeUnless { premiumAudio() && !gated }
        val preferredItx = ResolutionOrder.itxManifest(learned)
        val preferDirect = learned == ResolutionOrder.DIRECT
        val orderLabel = if (learned != null) "learned" else "default"

        // Which path served, the learned path's miss and the proxy memory are
        // one decision (see [ResolveBooking]): a walk the proxy stopped cannot
        // book itself the winner after the proxy stream was adopted.
        val booking = ResolveBooking()
        fun served(key: String, label: String) {
            booking.served(key, label)
        }

        // A proxy leg's stream is handed on: it teaches [order] nothing (the
        // path still walking was stopped, not refused) and only now is the
        // track remembered as one the proxy plays, with its URL registered to
        // the route that minted it. Every place a leg's stream wins goes here.
        fun adoptProxyLeg(stream: Stream, late: Boolean): Stream {
            booking.adoptProxy(if (late) "proxy (late)" else "proxy")
            return stream
        }

        var itxWalked = false
        var directTried = false

        // The direct path's answer, in the one form the proxy retry cares
        // about: a client said UNPLAYABLE/LOGIN_REQUIRED rather than merely
        // being slow. Read by the failure handler below.
        var directUnplayable = false
        var directUnplayableReason: String? = null
        var itxUnplayableReason: String? = null

        fun blockedReason(): String =
            directUnplayableReason ?: itxUnplayableReason
                ?: "이 국가에서는 이용할 수 없는 노래입니다"

        // A claim, a takedown or a private upload names the recording itself.
        // A region/Premium gate, an age-restricted or a paid track is not gone:
        // those still have to reach the proxy retry and extraction. Only the
        // definitely-gone set may settle the resolve early; KoDirectBench is
        // still used below for bench decisions, where age/paid count too.
        fun goneReason(): String? =
            directUnplayableReason?.takeIf { UnplayableReason.isDefinitelyGone(it) }
                ?: itxUnplayableReason?.takeIf { UnplayableReason.isDefinitelyGone(it) }

        fun goneRefusal(): Boolean = goneReason() != null

        // When InnerTubeX leads (a learned InnerTubeX path, or the default
        // non-gated ladder), its walk can take thirteen seconds on a track the
        // sub-second direct ask can already pronounce gone. The direct probe
        // therefore starts beside it; only a definitive recording verdict may
        // cancel the walk. See [raceDirectDefinitive].
        val itxLeads = preferredItx != null || (!preferDirect && !gated)
        // The InnerTubeX walk started beside the direct ask on a gated start,
        // so the proxy window measures a walk that is already warm.
        var itxEarly: Deferred<Stream?>? = null

        // This resolve's one proxy leg (proxyAttempted allows only one), owned
        // here so the finally stops it on every way out, a track change included.
        var proxyLeg: Deferred<Stream?>? = null
        // A leg whose early-race window closed while it was still asking. The
        // no-stream fallback below races it instead of throwing its answer away.
        var lateProxy: Deferred<Stream?>? = null
        // When the leg's ceiling runs out; only a wait on the leg alone reads it.
        var proxyLegDeadline = Long.MAX_VALUE

        /** [KO] C4c-1: whether this blocked start's verdict may be remembered. */
        fun proxyVerdictFinal(): Boolean = BlockedStartPolicy.verdictIsFinal(
            // [KO] SX-2: configured by the settings, not health-gated: a proxy
            // in its unreachable window was simply not asked.
            proxyConfigured = proxyAttempted || ProxyPlayback.isConfiguredForPlayback(),
            proxyRefused = proxyLegRefusal != null,
        )

        /** What is left of the leg's ceiling, for [raceLateLeg]'s wait on it alone. */
        fun proxyLegAloneMs(): Long =
            if (proxyLegDeadline == Long.MAX_VALUE) Long.MAX_VALUE
            else (proxyLegDeadline - MonotonicClock.nowMs()).coerceAtLeast(0L)

        /**
         * The proxy walk as a leg of its own, outside the window's race, so the
         * window closing stops waiting for it without cancelling it. While the
         * walk it races is still asking it keeps asking too (see
         * [launchProxyLeg]); waited for alone it gets
         * [BlockedStartPolicy.lateProxyCeilingMs] from its start.
         */
        fun startProxyLeg(windowMs: Long, onFailure: (Exception) -> Unit = {}): Deferred<Stream?> {
            val ceilingMs = BlockedStartPolicy.lateProxyCeilingMs(windowMs)
            proxyLegDeadline =
                if (ceilingMs == Long.MAX_VALUE) Long.MAX_VALUE else MonotonicClock.nowMs() + ceilingMs
            return launchProxyLeg(resolverScope, TrackLog.about(videoId), ceilingMs) {
                try {
                    // Its memory is held by [booking] until the stream is
                    // adopted ([adoptProxyLeg]); a leg the walk beat leaves none.
                    resolveViaProxy(videoId, remember = { url, generation ->
                        booking.proxyAnswered { rememberProxyStream(videoId, url, generation) }
                    })
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (!ProxyFailure.isProxyDown(failure) && !failure.isSignInConfirmNotBot() &&
                        !KoMediaProbe.isTransient(failure) // [KO] review T1-A: back-pressure is no refusal
                    ) {
                        proxyLegRefusal = failure // [KO] C4c-1
                    }
                    onFailure(failure)
                    null
                }
            }.also { proxyLeg = it }
        }

        /**
         * Whether the leg survives its window: [won] is the window's stream.
         * A leg that answered just as the window shut counts as kept, so its
         * stream is adopted by the late race at once rather than dropped.
         */
        fun keptAfterWindow(leg: Deferred<Stream?>, won: Stream?): Deferred<Stream?>? {
            val answered = leg.isCompleted && !leg.isCancelled &&
                runCatching { leg.getCompleted() }.getOrNull() != null
            return leg.takeIf {
                BlockedStartPolicy.keepProxyAfterWindow(
                    windowAnswered = won != null,
                    legActive = leg.isActive,
                    legAnswered = answered,
                )
            }
        }

        var directPrecheck: Deferred<DirectProbe<DirectRun>>? =
            if (itxLeads && order.directAllowed()) {
                resolverScope.async(TrackLog.about(videoId)) {
                    timed("$videoId direct") {
                        directProbe(videoId, checkActive = { ensureActive() })
                    }
                }
            } else {
                null
            }

        suspend fun tryDirect(): Stream? {
            if (directTried) return null
            directTried = true
            if (!order.directAllowed()) {
                // Five refusals in the last six tracks: each one costs about
                // 400ms before InnerTubeX even starts, so stop paying it until
                // the bench expires or the process restarts.
                directPrecheck?.cancel()
                TrackLog.d(TAG, "resolve: direct path is benched, skipping it for $videoId")
                return null
            }
            val probe = try {
                directPrecheck?.also { directPrecheck = null }?.await()
                    ?: timed("$videoId direct") { directProbe(videoId) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                TrackLog.w(TAG, "direct probe failed for $videoId: ${e.javaClass.simpleName}: ${e.message}")
                DirectProbe.Other(refused = false, reason = null)
            }
            if (probe is DirectProbe.Stream) {
                served(ResolutionOrder.DIRECT, "direct ${probe.value.client}")
                order.noteDirectServed()
                return probe.value.stream
            }
            if (probe is DirectProbe.Gone) {
                directUnplayable = true
                directUnplayableReason =
                    UnplayableReason.keepTrackSpecific(directUnplayableReason, probe.reason)
            } else if (probe is DirectProbe.Other) {
                if (probe.refused) {
                    directUnplayable = true
                    if (BlockedStartPolicy.directRefusalStartsRescue(gated, probe.refused)) {
                        noteBlockedSignal("direct")
                    }
                }
                directUnplayableReason =
                    UnplayableReason.keepTrackSpecific(directUnplayableReason, probe.reason)
            }
            // A takedown, a claim, a deleted upload or the player's own
            // UNPLAYABLE answer is a fact about this recording, not about the
            // direct path. Counting it would bench that path for the next,
            // perfectly playable track — the report shows exactly that: one
            // blocked song and the following start lost its learned order.
            if (KoDirectBench.countsAgainstPath(directUnplayableReason)) { // [KO] direct-bench-scope
                order.noteDirectRefused()
                order.noteRefused(ResolutionOrder.DIRECT)
            }
            return null
        }

        suspend fun tryInnerTubeX(preferredManifest: String?): Stream? {
            if (itxWalked) return null
            itxWalked = true
            var servedHere: String? = null
            // A walk stopped by a winning proxy leg can still finish its
            // blocking HTTP call. What it then finds is not what served the
            // track, and what it missed is not a refusal (see below).
            val walkJob = currentCoroutineContext()[Job]
            val found = timed("$videoId InnerTubeX") {
                innerTubeXStreamAllowingUploads(
                    videoId,
                    preferredManifest = preferredManifest,
                    onServed = { key, label ->
                        servedHere = key
                        // Checked and written as one step: a proxy adopted in
                        // between cannot be overwritten by this walk.
                        booking.served(key, label, stillWalking = { walkJob?.isActive != false })
                    },
                    onFailure = {
                        itxUnplayableReason = UnplayableReason.keepTrackSpecific(itxUnplayableReason, it)
                    },
                    onBlocked = { if (gated) noteBlockedSignal("InnerTubeX") },
                    // In a gated region the first 403 is the answer, not a
                    // reason to ask the same client as an upload. Hand the
                    // track to the proxy immediately when one is configured;
                    // with no proxy the old walk is kept.
                    abortAfterFirstRefusal = gated && ProxyPlayback.canResolveViaProxy(),
                )
            }
            // A claim, a deleted upload or a bare UNPLAYABLE says nothing about
            // the learned path: benching it would make the next, playable track
            // start on the slower default order for a refusal that was never
            // its fault.
            //
            // The learned client also missed when a later client of the same
            // walk served the track (its URL probe timed out): one miss, not a
            // silent hand-over. Uncounted, the stand-in's success replaced the
            // winner outright, and one transient timeout made the 15-45 s
            // cipher client (TVHTML5_SIMPLY) lead every start for the run
            // (11-08 rounds 150-153, both builds). See [ResolutionOrder.noteServed].
            //
            // A walk cancelled because the proxy won was stopped, not refused:
            // it books nothing, even if the cancel lands after this check
            // ([ResolveBooking.bookMiss] decides under the same lock).
            currentCoroutineContext().ensureActive()
            if (preferredManifest != null && servedHere != ResolutionOrder.itx(preferredManifest) &&
                KoDirectBench.countsAgainstPath(itxUnplayableReason) // [KO] direct-bench-scope
            ) {
                booking.bookMiss(stillWalking = { walkJob?.isActive != false }) {
                    order.noteRefused(ResolutionOrder.itx(preferredManifest))
                }
            }
            return found
        }

        suspend fun tryInnerTubeXWatchingDirect(preferredManifest: String?): Stream? {
            // A benched direct path has no probe to watch, but the track must
            // still get its proxy after the same hold. Returning straight to
            // InnerTubeX here is what let its 8-10 s walk spend the whole
            // rescue before the proxy was even asked (11-03 report).
            val precheck = directPrecheck
            val itx = resolverScope.async(TrackLog.about(videoId)) {
                tryInnerTubeX(preferredManifest)?.let { DirectRun(it, client = null) }
            }
            // A learned InnerTubeX path keeps its lead, but not for the whole
            // thirteen-second walk when the direct client has already said the
            // request is refused. The reported start waited 9 s here before the
            // proxy was even asked; the direct answer had been in hand since
            // 269 ms. The old truth table is unchanged for every other answer:
            // a stream or an ordinary slow probe still lets InnerTubeX lead.
            val raced = try {
                withTimeoutOrNull(BlockedStartPolicy.DIRECT_HOLD_MS) {
                    if (precheck != null) {
                        raceDirectDefinitive(precheck, itx)
                    } else {
                        // No direct probe: let InnerTubeX use the head start,
                        // then the proxy joins it. Awaiting the deferred does
                        // not cancel the walk when the hold expires.
                        itx.await()?.let { DirectVerdictRace.ViaInnerTubeX(it) }
                    }
                }
            } catch (cancelled: CancellationException) {
                itx.cancel()
                throw cancelled
            }
            if (raced != null) {
                return when (raced) {
                    is DirectVerdictRace.Gone -> {
                        directUnplayable = true
                        directUnplayableReason =
                            UnplayableReason.keepTrackSpecific(directUnplayableReason, raced.reason)
                        TrackLog.d(
                            TAG,
                            "resolve: $videoId definitive by direct in ${MonotonicClock.nowMs() - resolveStart}ms",
                        )
                        throw PermanentlyUnplayableException(raced.reason)
                    }
                    is DirectVerdictRace.ViaInnerTubeX -> raced.value.stream
                    DirectVerdictRace.None -> null
                }
            }
            val directRun = if (precheck?.isCompleted == true) {
                runCatching { precheck.getCompleted() }.getOrNull()
            } else {
                null
            }
            if (directRun is DirectProbe.Gone) {
                itx.cancel()
                directUnplayable = true
                directUnplayableReason =
                    UnplayableReason.keepTrackSpecific(directUnplayableReason, directRun.reason)
                throw PermanentlyUnplayableException(directRun.reason)
            }
            val directRefused = directRun is DirectProbe.Other && directRun.refused
            if (directRun is DirectProbe.Other) {
                directUnplayable = directRun.refused
                if (BlockedStartPolicy.directRefusalStartsRescue(gated, directRun.refused)) {
                    noteBlockedSignal("direct")
                }
                directUnplayableReason =
                    UnplayableReason.keepTrackSpecific(directUnplayableReason, directRun.reason)
            }
            val elapsed = MonotonicClock.nowMs() - resolveStart

            // The walk's last race: the direct probe's verdict beside InnerTubeX.
            // Run once, either below or as the rest a late proxy leg races.
            suspend fun finalRace(): Stream? {
                val outcome = try {
                    if (precheck != null) {
                        raceDirectDefinitive(precheck, itx)
                    } else {
                        // No direct probe to watch: InnerTubeX is the only ask.
                        itx.await()?.let { DirectVerdictRace.ViaInnerTubeX(it) }
                            ?: DirectVerdictRace.None
                    }
                } catch (cancelled: CancellationException) {
                    itx.cancel()
                    throw cancelled
                }
                return when (outcome) {
                    is DirectVerdictRace.Gone -> {
                        directUnplayable = true
                        directUnplayableReason =
                            UnplayableReason.keepTrackSpecific(directUnplayableReason, outcome.reason)
                        TrackLog.d(
                            TAG,
                            "resolve: $videoId definitive by direct in ${MonotonicClock.nowMs() - resolveStart}ms",
                        )
                        throw PermanentlyUnplayableException(outcome.reason)
                    }
                    is DirectVerdictRace.ViaInnerTubeX -> outcome.value.stream
                    DirectVerdictRace.None -> null
                }
            }

            // A direct probe that already has a playable stream is not a
            // blocked start: InnerTubeX still leads it, and racing the proxy
            // would only add a Tokyo request to a track that can play.
            val directStreamReady = directRun is DirectProbe.Stream
            if ((BlockedStartPolicy.shouldStartProxyEarly(
                    directRefused = directRefused,
                    innerTubeXStillRunning = !itx.isCompleted,
                    elapsedMs = elapsed,
                ) || (!directStreamReady && BlockedStartPolicy.shouldStartProxyWhileWaiting(
                    gated = gated,
                    innerTubeXStillRunning = !itx.isCompleted,
                    elapsedMs = elapsed,
                ))) && ProxyPlayback.canResolveViaProxy() && !proxyAttempted
            ) {
                proxyAttempted = true
                TrackLog.d(
                    TAG,
                    BlockedStartPolicy.logLine(
                        videoId,
                        BlockedStartStep.DIRECT,
                        if (directRefused) "refused" else "waiting",
                        elapsed,
                    ),
                )
                TrackLog.i(
                    TAG,
                    BlockedStartPolicy.logLine(videoId, BlockedStartStep.PROXY, "start", elapsed),
                )
                // A gated start is bounded even before the first refusal
                // arrives: waiting for that refusal was what left the proxy
                // no window at all. An ordinary refusal outside the gate keeps
                // the old unbounded race.
                val proxyTimeout = BlockedStartPolicy.proxyTimeoutMs(
                    gated = gated,
                    blockedSignal = blockedSignal,
                    elapsedMs = elapsed,
                    remainingMs = blockedBudget.remainingMs(),
                )
                val itxStream = resolverScope.async(TrackLog.about(videoId)) { itx.await()?.stream }
                // The whole race is bounded, not just the proxy leg. A proxy
                // failure that landed first used to leave the race waiting on
                // the thirteen-second InnerTubeX walk, which is the same
                // silence in a different coroutine.
                //
                // The proxy's own exception is kept rather than collapsed into
                // the race's `null`: a dead proxy is a network fault, not a
                // verdict about this recording. Losing it here made the block
                // below throw [PermanentlyUnplayableException], which the outer
                // handler remembers for ten minutes and which skipped
                // extraction — the exact guard [ProxyFailure.isProxyDown]
                // exists to keep transient (see the proxy retry below).
                //
                // The proxy walk is its own leg rather than a route inside the
                // window's race: when the window closes it is no longer waited
                // for, but it is not cancelled either. Its answer used to land
                // 0.1-2.6 s after the window and be thrown away while the start
                // waited for this walk (rs20 171a WdiSosDz4ss: proxy stream at
                // 3.9 s, first sound at 27.4 s). It now races the rest below.
                var proxyFailure: Throwable? = null
                val leg = startProxyLeg(proxyTimeout) { proxyFailure = it }
                val racedPair = try {
                    withTimeoutOrNull(proxyTimeout) {
                        raceForFirstSuccess(
                            direct = { itxStream.await() },
                            proxy = { leg.await() },
                        )
                    }
                } catch (cancelled: CancellationException) {
                    itxStream.cancel()
                    itx.cancel()
                    leg.cancel()
                    throw cancelled
                }
                val winner = racedPair?.first
                val won = racedPair?.second
                val lateLeg = keptAfterWindow(leg, won)
                if (winner == "proxy") {
                    itxStream.cancel()
                    itx.cancel()
                } else if (racedPair == null) {
                    // The proxy window closed without an answer. Leave the
                    // InnerTubeX walk running for the final race below instead
                    // of cancelling it: awaiting a cancelled deferred would
                    // throw CancellationException and abort the whole resolve.
                    itxStream.cancel()
                }
                // The walk won inside the window: stop the leg, as the race
                // used to stop the proxy route it ran itself.
                if (won != null && winner != "proxy") leg.cancel()
                TrackLog.i(
                    TAG,
                    BlockedStartPolicy.logLine(
                        videoId,
                        BlockedStartStep.PROXY,
                        if (won != null) "ok:$winner" else "failed",
                        MonotonicClock.nowMs() - resolveStart,
                    ),
                )
                if (won != null) return if (winner == "proxy") adoptProxyLeg(won, late = false) else won
                // Only a failure inside the window decides what follows, as
                // before. A leg kept past it can add a stream, never a verdict:
                // if it fails, the start goes on exactly as if it had been cut
                // at the window.
                val deadProxy = if (lateLeg == null) proxyFailure else null
                if (deadProxy != null && ProxyFailure.isProxyDown(deadProxy)) {
                    TrackLog.w(
                        TAG,
                        "blocked-start: $videoId step=proxy result=error ms=" +
                            "${MonotonicClock.nowMs() - resolveStart}; " +
                            "proxy route failed, keeping the track transient",
                    )
                    itxStream.cancel()
                    itx.cancel()
                    throw deadProxy
                }
                val skipWalk = BlockedStartPolicy.shouldSkipExtraction(
                    directRefused = directRefused,
                    proxyFailed = true,
                )
                if (lateLeg != null) {
                    // A walk this start would give up on is not raced: the
                    // leg gets the rest of its ceiling alone, then the old
                    // verdict below applies.
                    val walkRest: suspend () -> Stream? = { finalRace() }
                    when (val late = raceLateLeg(lateLeg, if (skipWalk) null else walkRest, { proxyLegAloneMs() })) {
                        is LateLegRace.Late -> {
                            adoptProxyLeg(late.value, late = true)
                            itx.cancel()
                            TrackLog.i(
                                TAG,
                                "proxy-playback: $videoId late leg adopted at " +
                                    "${MonotonicClock.nowMs() - resolveStart}ms",
                            )
                            return late.value
                        }
                        is LateLegRace.Rest -> {
                            TrackLog.d(
                                TAG,
                                "proxy-playback: $videoId late leg dropped " +
                                    "(${if (late.value != null) "walk first" else "no answer"}) at " +
                                    "${MonotonicClock.nowMs() - resolveStart}ms",
                            )
                            // The final race has already run as [rest].
                            if (!skipWalk) return late.value
                        }
                    }
                }
                if (skipWalk) {
                    // Extraction reads the same watch page and answers the same
                    // gate; walking it here is the rest of the reported minute.
                    TrackLog.w(
                        TAG,
                        "blocked-start: $videoId direct and proxy both refused; " +
                            "not spending extraction",
                    )
                    throw PermanentlyUnplayableException(
                        directUnplayableReason ?: itxUnplayableReason
                            ?: "이 국가에서는 이용할 수 없는 노래입니다",
                        verdictFinal = proxyVerdictFinal(), // [KO] C4c-1
                    )
                }
            }
            // No early refusal, or no proxy to ask: preserve the old race
            // exactly. The direct result is already complete, so this costs no
            // second request.
            return finalRace()
        }

        try {
        val stream = try {
            // The first ask is the cheap one (the learned or preferred route,
            // ~0.3 s). Most tracks are served right there and never involve the
            // proxy; racing every track would double the player requests and
            // send playable tracks through Tokyo.
            val first = when {
                preferredItx != null -> tryInnerTubeXWatchingDirect(preferredItx)
                preferDirect -> tryDirect()
                else -> null
            }
            if (first == null && goneRefusal()) {
                // The recording itself is gone (claim, takedown, private or
                // deleted). Extraction and a proxy walk answer the same on
                // every client, so settle it once instead of spending the
                // retry budget on an answer already in hand.
                throw PermanentlyUnplayableException(
                    goneReason() ?: "이 노래는 재생할 수 없습니다",
                )
            }
            // Parenthesised so the extraction failsafe below applies to every
            // branch, the race included, not only to the last `else`.
            (if (first != null) {
                first
            } else if (!goneRefusal() &&
                (preferredItx != null || preferDirect) &&
                ProxyPlayback.canResolveViaProxy() && !proxyAttempted
            ) {
                // The first ask was refused (with no first ask there is nothing
                // to read yet, and the ordinary ladder plus the refusal handler
                // below still route a gated track to the proxy). A Korea-gated track would now spend
                // five or more seconds on the rest of the direct ladder before
                // the proxy got its turn (Sorry, 9.4 s to first sound), so the
                // proxy starts beside the rest of it and the first stream wins.
                proxyAttempted = true
                val elapsedNow = MonotonicClock.nowMs() - resolveStart
                TrackLog.i(
                    TAG,
                    "proxy-playback: $videoId early race (first refusal at ${elapsedNow}ms)",
                )
                // This race used to have no ceiling at all. The InnerTubeX walk
                // could run its full upload retry and the proxy could run its
                // own fourteen seconds, and the track waited for both even
                // though the first refusal was already in hand. The same
                // budget the rest of the rescue obeys applies here.
                val proxyTimeout = BlockedStartPolicy.proxyTimeoutMs(
                    gated = gated,
                    blockedSignal = blockedSignal,
                    elapsedMs = elapsedNow,
                    remainingMs = blockedBudget.remainingMs(),
                )
                val raced = if (proxyTimeout <= 0L) {
                    null
                } else {
                    // The proxy is its own leg so a window that closes does
                    // not throw its answer away; the fallback below races it.
                    val leg = startProxyLeg(proxyTimeout)
                    withTimeoutOrNull(proxyTimeout) {
                        raceForFirstSuccess(
                            direct = {
                                if (gated) {
                                    tryDirect() ?: tryInnerTubeX(null)
                                } else {
                                    tryInnerTubeX(null) ?: tryDirect()
                                }
                            },
                            proxy = { leg.await() },
                        )
                    }.also { r ->
                        val won = r?.second
                        if (won != null) {
                            if (r?.first == "proxy") adoptProxyLeg(won, late = false) else leg.cancel()
                        }
                        lateProxy = keptAfterWindow(leg, won)
                    }
                }
                TrackLog.i(
                    TAG,
                    "proxy-playback: $videoId race won by ${raced?.first ?: "timeout"} in " +
                        "${MonotonicClock.nowMs() - resolveStart}ms",
                )
                raced?.second
            } else if (gated) {
                // With no learned route the gated ladder asks the anonymous
                // IOS/ANDROID player first (~0.3 s). When it answers UNPLAYABLE
                // that is the first refusal: Blue Valentine then spent 10 s on
                // InnerTubeX before the proxy was tried (14.3 s to first
                // sound), so the proxy starts beside InnerTubeX from here. A
                // benched direct path is the same silence, so the proxy starts
                // there too rather than waiting for a refusal that will never
                // be asked for.
                //
                // InnerTubeX now starts beside that direct ask instead of
                // inside the proxy window. Its walk needs ~1 s of client
                // selection before the player request leaves and ~1.8 s for
                // the answer (`player responses received [elapsedMs=1805]`,
                // `direct stream selected [elapsedMs=3291]`), while the window
                // is 2.5 s measured from the race start — so the walk was cut
                // off ~0.5 s short on every gated start, reported as "found no
                // usable stream", and the track paid the 12.7 s extraction on
                // top of the 5 s window (11-05 log: 25.9 s to first sound).
                // The direct ask still leads; a direct stream cancels the walk
                // before it can ask for a byte on the ~0.3 s happy path.
                itxEarly = if (itxWalked) {
                    null
                } else {
                    resolverScope.async(TrackLog.about(videoId)) { tryInnerTubeX(null) }
                }
                suspend fun innerTubeXLeg(): Stream? =
                    itxEarly?.await() ?: tryInnerTubeX(null)
                tryDirect() ?: if (goneRefusal()) {
                    null
                } else if (ProxyPlayback.canResolveViaProxy() && !proxyAttempted) {
                    proxyAttempted = true
                    val elapsedNow = MonotonicClock.nowMs() - resolveStart
                    TrackLog.i(
                        TAG,
                        "proxy-playback: $videoId early race " +
                            "(${if (directUnplayable) "direct refused" else "direct benched or slow"} " +
                            "at ${elapsedNow}ms)",
                    )
                    TrackLog.d(TAG, "TIMING $videoId itx head start: ${elapsedNow}ms")
                    val proxyTimeout = BlockedStartPolicy.proxyTimeoutMs(
                        gated = gated,
                        blockedSignal = blockedSignal,
                        elapsedMs = elapsedNow,
                        remainingMs = blockedBudget.remainingMs(),
                    )
                    val raced = if (proxyTimeout <= 0L) {
                        null
                    } else {
                        // Its own leg, like the walk: a window that closes
                        // stops waiting for it and the fallback races both.
                        val leg = startProxyLeg(proxyTimeout)
                        withTimeoutOrNull(proxyTimeout) {
                            raceForFirstSuccess(
                                direct = { innerTubeXLeg() },
                                proxy = { leg.await() },
                            )
                        }.also { r ->
                            val won = r?.second
                            if (won != null) {
                                if (r?.first == "proxy") adoptProxyLeg(won, late = false) else leg.cancel()
                            }
                            lateProxy = keptAfterWindow(leg, won)
                        }
                    }
                    TrackLog.i(
                        TAG,
                        "proxy-playback: $videoId race won by ${raced?.first ?: "timeout"} in " +
                            "${MonotonicClock.nowMs() - resolveStart}ms",
                    )
                    // A proxy win ends the walk: a stream is in hand and
                    // nothing else is wanted. A window that merely *closed*
                    // leaves it running — the walk was one request from
                    // answering, and cancelling it here is what sent every
                    // gated start into the 11.7 s extraction (11-05 log:
                    // window closed at 5004 ms, walk cancelled, extraction
                    // answered at 16725 ms). It is raced against extraction
                    // below and stopped by the finally either way.
                    if (raced != null && raced.first != "direct") itxEarly?.cancel()
                    raced?.second
                } else {
                    innerTubeXLeg()
                }
            } else {
                tryInnerTubeXWatchingDirect(null) ?: tryDirect()
            }) ?: run {
                val noStreamPath = BlockedStartPolicy.afterNoStream(goneRefusal(), blockedSignal)
                // The walk that outlived the proxy window above, if it is
                // still asking. It is the only thing here that can answer
                // sooner than extraction — see [extractionBesideWalk].
                val lateWalk = itxEarly?.takeIf { it.isActive }
                // The proxy leg whose early-race window closed while it was
                // still asking. It races whatever this fallback does next and
                // can only add a stream: if it fails, the fallback ends exactly
                // as it did when the window cancelled it. A verdict about the
                // recording (GONE) does not wait for it.
                val lateLeg = lateProxy.also { lateProxy = null }
                suspend fun orLateProxy(rest: (suspend () -> Stream?)?): Stream? {
                    val outcome = raceLateLeg(lateLeg, rest, { proxyLegAloneMs() })
                    if (outcome is LateLegRace.Late) {
                        adoptProxyLeg(outcome.value, late = true)
                        itxEarly?.cancel()
                    }
                    if (lateLeg != null) {
                        TrackLog.i(
                            TAG,
                            "proxy-playback: $videoId late leg " +
                                "${if (outcome is LateLegRace.Late) "adopted" else "dropped"} at " +
                                "${MonotonicClock.nowMs() - resolveStart}ms",
                        )
                    }
                    return when (outcome) {
                        is LateLegRace.Late -> outcome.value
                        is LateLegRace.Rest -> outcome.value
                    }
                }
                when (noStreamPath) {
                    NoStreamPath.GONE -> {
                        // The direct ladder may have been the one to name the claim
                        // or the deletion. Extraction reads the same watch page and
                        // would spend its attempts repeating that answer.
                        throw PermanentlyUnplayableException(
                            goneReason() ?: "이 노래는 재생할 수 없습니다",
                        )
                    }
                    NoStreamPath.BLOCKED -> {
                        // The first region/refusal signal already said what
                        // extraction will say: it reads the same watch page.
                        // Spending its three attempts is the remaining silence in
                        // the report, so stop here and let playback spend the
                        // reserved budget on a catalogue copy or the next row.
                        // A proxy leg still asking is the same recording, so it
                        // gets the rest of its ceiling first.
                        orLateProxy(null)?.let { return@run it }
                        TrackLog.w(
                            TAG,
                            "blocked-start: $videoId extraction skipped after the first refusal at " +
                                "${MonotonicClock.nowMs() - resolveStart}ms",
                        )
                        throw PermanentlyUnplayableException(blockedReason(), verdictFinal = proxyVerdictFinal()) // [KO] C4c-1
                    }
                    NoStreamPath.EXTRACTION -> {
                        if (BlockedStartPolicy.extractionBesideWalk(noStreamPath, lateWalk != null)) {
                            // The window that just closed used to cancel this
                            // walk and pay the 11.7 s extraction for it.
                            // Whichever answers first is played; the other is
                            // stopped, so a late walk can only shorten this
                            // fallback — it is never adopted after a stream has
                            // been returned (the `finally` stops the loser and
                            // nothing above re-resolves this row).
                            //
                            // `direct`/`proxy` are [raceForFirstSuccess]'s
                            // labels: here they are the walk and extraction.
                            var extractionFailure: Throwable? = null
                            val walkOrExtraction: suspend () -> Stream? = {
                                val raced = raceForFirstSuccess(
                                    direct = { lateWalk!!.await() },
                                    proxy = {
                                        try {
                                            timed("$videoId newPipeStream") {
                                                newPipeStream(videoId, ::pickForQuality)
                                            }
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (e: Exception) {
                                            // Kept so a failed extraction still
                                            // reports its own reason (a bot check
                                            // is not a generic failure).
                                            extractionFailure = e
                                            throw e
                                        }
                                    },
                                )
                                val walkWon = raced.first == "direct" && raced.second != null
                                TrackLog.d(
                                    TAG,
                                    "TIMING $videoId late walk: ${if (walkWon) "adopted" else "dropped"} " +
                                        "${MonotonicClock.nowMs() - resolveStart}ms",
                                )
                                // A walk winner has already named its own path
                                // through [served] in its onServed callback.
                                raced.second?.also { if (!walkWon) served(ResolutionOrder.NEW_PIPE, "NewPipe") }
                            }
                            orLateProxy(walkOrExtraction) ?: throw extractionFailure
                                ?: IOException("stream resolution found no stream for $videoId")
                        } else {
                            TrackLog.w(TAG, "InnerTubeX found no usable stream for $videoId; falling back to extraction")
                            // The failure is kept, not thrown inside the race,
                            // so a late proxy leg can still answer after a
                            // quick extraction failure; it is thrown as before
                            // when nothing answered.
                            var extractionFailure: Throwable? = null
                            val extraction: suspend () -> Stream? = {
                                try {
                                    timed("$videoId newPipeStream") { newPipeStream(videoId, ::pickForQuality) }
                                        .also { served(ResolutionOrder.NEW_PIPE, "NewPipe") }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (e: Exception) {
                                    extractionFailure = e
                                    null
                                }
                            }
                            orLateProxy(extraction) ?: throw extractionFailure
                                ?: IOException("stream resolution found no stream for $videoId")
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkageError) {
            // Every strategy above either runs third-party extraction code or
            // drives YouTube's player JavaScript, so any of them can turn out to
            // have been compiled against an API this OS version does not carry.
            // That arrives as an Error, which the clause below does not catch and
            // no caller of this function catches either — ExoPlayer's loader
            // thread least of all, which is where it surfaced as a process kill
            // rather than a failed track. Converted here, at the one point every
            // strategy passes through, so the answer is the same wherever the
            // linkage failure came from.
            TrackLog.w(
                TAG,
                "resolve hit a linkage failure for $videoId after " +
                    "${MonotonicClock.nowMs() - resolveStart}ms: ${e.javaClass.name}: ${e.message}",
                e,
            )
            throw IOException("Stream resolution cannot run on this device: $e", e)
        } catch (e: Exception) {
            // The one path out of here that said nothing at all. A resolve that
            // throws is handed to ExoPlayer as a load error, which retries it on
            // a backoff of its own — so the symptom is a track that sits in
            // BUFFERING and walks the clients again every thirty seconds, with
            // no line anywhere naming what actually went wrong. The stack trace
            // is the point: the failure is usually several frames inside
            // NewPipe, where the message alone ("null", commonly) identifies
            // nothing.
            TrackLog.w(
                TAG,
                "resolve failed for $videoId after ${MonotonicClock.nowMs() - resolveStart}ms: " +
                    "${e.javaClass.name}: ${e.message}",
                e,
            )
            // A direct refusal that reads like the Korean-IP gate gets exactly
            // one more walk, with this single player request pinned to the
            // proxy. The player response's stream URL is then bound to the
            // proxy's address, which is why [ProxyPlayback] remembers the URL
            // and the media fetch follows it there.
            if (!proxyAttempted &&
                !goneRefusal() &&
                !(blockedSignal && blockedBudget.isExpired()) &&
                !UnplayableReason.isDefinitelyGone(permanentReason(e)) &&
                ProxyPlayback.canResolveViaProxy() &&
                ProxyPlaybackPolicy.isRegionRefusal(
                    signInConfirmNotBot = e.isSignInConfirmNotBot(),
                    directUnplayable = directUnplayable,
                )
            ) {
                proxyAttempted = true
                TrackLog.i(TAG, "proxy-playback: $videoId refused direct -> via proxy")
                try {
                    val proxyTimeout = if (blockedSignal) blockedBudget.remainingMs() else 0L
                    // [KO] C4c-1: the proxy was not heard here (no budget left, or
                    // no answer inside it), so neither exit is a stored verdict.
                    if (blockedSignal && proxyTimeout <= 0L) {
                        throw PermanentlyUnplayableException(blockedReason(), verdictFinal = proxyVerdictFinal())
                    }
                    return if (blockedSignal) {
                        withTimeoutOrNull(proxyTimeout) { resolveViaProxy(videoId) }
                            ?: throw PermanentlyUnplayableException(blockedReason(), verdictFinal = proxyVerdictFinal())
                    } else {
                        resolveViaProxy(videoId)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (proxyFailure: Exception) {
                    // A dead proxy is a network fault, not a verdict about the
                    // track: undo the health window and let the usual retry
                    // path try the direct route again once it has cleared.
                    if (ProxyFailure.isProxyDown(proxyFailure)) throw proxyFailure
                    if (KoMediaProbe.isTransient(proxyFailure)) throw proxyFailure // [KO] review T1-A: googlevideo said wait; no verdict
                    if (proxyFailure.isSignInConfirmNotBot()) {
                        noteBotChallenge(videoId)
                        throw BotChallengeException(BOT_CHALLENGE_REASON)
                    }
                    // [KO] C4c-1: a budget exit above is not the proxy's answer.
                    if (!isFinalVerdict(proxyFailure)) {
                        TrackLog.w(TAG, "$videoId: the proxy did not answer in the blocked budget; not remembered as unplayable")
                        throw proxyFailure
                    }
                    val reason = permanentReason(proxyFailure)
                        ?: "이 국가에서는 이용할 수 없는 노래입니다"
                    throwIfStaleHeld(videoId, reason) // [KO] vis1217
                    rememberUnplayable(videoId, reason)
                    TrackLog.w(TAG, "$videoId is not playable: $reason; not asking again for 10 minutes")
                    throw PermanentlyUnplayableException(reason)
                }
            }
            // The bot challenge is a fact about this network, not this
            // recording. Remembering it per videoId made every queued track
            // look broken and the player skip through them; refreshing the
            // visitor id once gives the next request a chance with an identity
            // that has not been accused.
            if (e.isSignInConfirmNotBot()) {
                noteBotChallenge(videoId)
                throw BotChallengeException(BOT_CHALLENGE_REASON)
            }
            // Recorded before it is rethrown, so the retries stacked above this
            // — ExoPlayer's, the service's, read-ahead's — are answered from
            // memory instead of each one asking InnerTubeX and extracting three
            // times against a refusal that is never going to soften.
            permanentReason(e)?.let { reason ->
                // [KO] C4c-1: a slow proxy's budget exit skips this start like
                // any verdict, but is not remembered: the next tap asks again.
                // [KO] SX-3: so does a gate refusal from extraction while a
                // configured proxy has not itself refused (its leg was cut).
                if (!BlockedStartPolicy.storeVerdict(
                        chainFinal = isFinalVerdict(e),
                        gateRefusal = e.isProxyWorthyRefusal(),
                        proxyVerdictFinal = proxyVerdictFinal(),
                    )
                ) {
                    TrackLog.w(TAG, "$videoId is not playable now: $reason; the proxy did not answer, not remembered")
                    throw PermanentlyUnplayableException(reason, verdictFinal = false)
                }
                throwIfStaleHeld(videoId, reason) // [KO] vis1217
                rememberUnplayable(videoId, reason)
                TrackLog.w(TAG, "$videoId is not playable: $reason; not asking again for 10 minutes")
                throw PermanentlyUnplayableException(reason)
            }
            throw e
        }
        val took = MonotonicClock.nowMs() - resolveStart
        // Learn only paths that are cheap enough to lead with. Extraction is
        // the failsafe: it is slow by design and must not become the default
        // because it happened to answer once.
        booking.winnerKey()?.takeIf { it != ResolutionOrder.NEW_PIPE }?.let(order::noteServed)
        TrackLog.d(
            TAG,
            "resolve: $videoId via ${booking.winnerLabel() ?: "unknown"} in $took ms (order=$orderLabel)",
        )
        TrackLog.d(TAG, "TIMING $videoId total resolve: $took ms")
        ResolutionFacts.note(videoId, "direct")
        return stream
        } finally {
            // The precheck belongs to this walk only. If an early exit — a
            // vanished recording, an extraction failsafe or a caller's
            // cancellation — leaves it unconsumed, stop its HTTP/probe work
            // rather than letting it finish out on resolverScope.
            directPrecheck?.cancel()
            itxEarly?.cancel()
            // The proxy leg, kept past its window or not, never outlives the
            // resolve: a returned stream, a verdict or a track change stops it.
            proxyLeg?.cancel()
        }
    }

    /**
     * One more walk for [videoId], with the player ask and the media probe
     * pinned to the proxy.
     *
     * The caller has already established that the direct route was refused
     * in the Korean-IP pattern, and that a proxy is configured, usable and not
     * in its unreachable window. This method makes no such decision again: a
     * failure here is either handed back as a network fault or recorded as a
     * verdict by the caller.
     */
    private suspend fun resolveViaProxy(
        videoId: String,
        maxKbps: Int = maxKbps(),
        requireM4a: Boolean = false,
        allowBackupRetry: Boolean = true,
        // When the answer's proxy memory is written. A proxy leg defers it
        // until its stream is adopted; every other caller plays what it gets.
        remember: (url: String, generation: Long) -> Unit = { url, generation ->
            rememberProxyStream(videoId, url, generation)
        },
    ): Stream {
        val start = MonotonicClock.nowMs()
        // The route this request is actually sent on. The answer is stamped
        // with it below even if a health switch has moved the current route
        // by the time the bytes URL comes back. Stamped before the request, not
        // after it: a browse success can move the route while this player walk
        // is in flight, and stamping at the end would label the URL with a
        // server that never minted it.
        val requestGeneration = ProxyPlayback.currentRouteGeneration
        // [KO] SX-1: every network fault on this walk is swallowed below it
        // (InnerTubeX returns null, the direct asks run in runCatching), so a
        // dead or stalled proxy used to end as the plain "found no stream" a
        // real refusal ends with, and was stored as a verdict. These record
        // whether anything on the route answered, and the first fault if not.
        var heardAnswer = false
        var routeFault: Throwable? = null
        // [KO] review T1: a plain player answer settles the walk only when the
        // media probe behind it did not stall. A probe that timed out or got
        // the proxy's own 502/504 (Probe.UNREACHABLE) is the route failing on
        // the bytes leg, not the track being refused; a refused probe is an answer.
        var playerAnswered = false // [KO] review T1
        var mediaStalled = false // [KO] review T1
        var mediaTransient = false // [KO] review T1-A: googlevideo's 429/503/5xx through the route
        val onProbe: (Probe) -> Unit = { verdict -> // [KO] review T1
            if (verdict == Probe.REFUSED) {
                heardAnswer = true
            } else if (verdict == Probe.UNREACHABLE) {
                mediaStalled = true
                if (routeFault == null) routeFault = SocketTimeoutException("proxy media probe stalled")
            } else if (verdict == Probe.TRANSIENT) {
                mediaTransient = true // [KO] review T1-A
            }
        }
        val found = try {
            val stream = timed("$videoId proxy InnerTubeX") {
                innerTubeXStreamAllowingUploads(
                    videoId,
                    maxKbps,
                    requireM4a,
                    viaProxy = true,
                    onFailure = { message -> if (UnplayableReason.isDefinitive(message)) heardAnswer = true },
                    onBlocked = { heardAnswer = true },
                    onProbe = onProbe, // [KO] review T1
                )
            } ?: timed("$videoId proxy direct") {
                directStream(
                    videoId,
                    maxKbps,
                    viaProxy = true,
                    onUnplayable = { heardAnswer = true },
                    onAsked = { failure ->
                        // [KO] review T1: was heardAnswer; judged with the probe below.
                        if (failure == null) playerAnswered = true else if (routeFault == null) routeFault = failure
                    },
                    onProbe = onProbe, // [KO] review T1
                )
            }
            // Thrown here so the proxy-down branch below (health monitor,
            // backup retry) handles it exactly like a fault that escaped.
            if (stream == null) {
                KoMediaProbe.transientFailure(mediaTransient)?.let { throw it } // [KO] review T1-A: no verdict, proxy not down
                val answered = ProxyPlaybackPolicy.routeAnswered(heardAnswer, playerAnswered, mediaStalled) // [KO] review T1
                ProxyPlaybackPolicy.unansweredFailure(videoId, answered, routeFault)?.let { throw it }
            }
            stream
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.w(TAG, "proxy-playback: $videoId failed: ${e.javaClass.simpleName}: ${e.message}")
            if (ProxyFailure.isProxyDown(e)) {
                if (!allowBackupRetry) {
                    // This walk already used the backup; both are down.
                    ProxyHealthMonitor.recordBackupUnreachable()
                } else {
                    // A backup configured is asked once for this same track;
                    // the switch itself happens in the health monitor.
                    ProxyHealthMonitor.recordUnreachable("stream $videoId")
                    if (YouTubeProxy.usingBackup && !ProxyHealthMonitor.isMarkedUnreachable()) {
                        TrackLog.i(TAG, "proxy-playback: $videoId retrying through the backup proxy")
                        return resolveViaProxy(videoId, allowBackupRetry = false, remember = remember)
                    }
                }
            }
            throw e
        }
        if (found == null) {
            TrackLog.w(TAG, "proxy-playback: $videoId failed: no stream")
            throw IOException("stream resolution found no stream for $videoId")
        }
        ProxyHealthMonitor.recordSuccess(allowRouteChange = false)
        // A leg the walk beat was cancelled while its blocking call finished.
        // Its stream plays nowhere, so the track is not remembered as one that
        // needs the proxy (the next start would skip a direct path that works).
        currentCoroutineContext().ensureActive()
        TrackLog.i(TAG, "proxy-playback: $videoId ok in ${MonotonicClock.nowMs() - start}ms")
        remember(found.url, requestGeneration)
        return found
    }

    /**
     * The proxy memory for a stream that is handed to the player: the URL is
     * registered to the route that minted it (the media fetch follows it
     * there) and the track is remembered as one the proxy plays.
     */
    private fun rememberProxyStream(videoId: String, url: String, generation: Long) {
        val first = ProxyPlayback.markResolved(videoId, url, generation)
        ResolutionFacts.note(videoId, "proxy")
        if (first) TrackLog.d(TAG, "proxy-playback: $videoId remembered")
    }

    /**
     * Whether [this] is NewPipe's "sign in to prove you are not a bot" answer,
     * however many layers wrapped it on the way out.
     */
    private fun Throwable.isSignInConfirmNotBot(): Boolean {
        var current: Throwable? = this
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        while (current != null) {
            if (!seen.add(current)) return false
            if (current is SignInConfirmNotBotException ||
                UnplayableReason.isBotChallenge(current.message)
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }

    /**
     * Whether [this] is a refusal a proxy walk may answer — a country or
     * Premium gate, or the bot challenge — as opposed to a takedown or a
     * transport failure.
     */
    private fun Throwable.isProxyWorthyRefusal(): Boolean {
        var current: Throwable? = this
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        while (current != null) {
            if (!seen.add(current)) return false
            if (current is SignInConfirmNotBotException ||
                current is GeographicRestrictionException ||
                current is UnsupportedContentInCountryException ||
                current is YoutubeMusicPremiumContentException ||
                UnplayableReason.isRegionGate(current.message)
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }

    /**
     * A probed stream from [InnerTubeXResolver], or null to fall through to extraction.
     *
     * A client whose URL fails the probe is skipped and InnerTubeX asked again, up
     * to [INNERTUBEX_ATTEMPTS] times, since its catalog has further clients behind it.
     */
    private suspend fun innerTubeXStream(
        videoId: String,
        maxKbps: Int = maxKbps(),
        requireM4a: Boolean = false,
        uploaded: Boolean = false,
        escalateToUpload: Boolean = true,
        playRefusedUpload: Boolean = false,
        preferredManifest: String? = null,
        viaProxy: Boolean = false,
        onServed: (pathKey: String, label: String) -> Unit = { _, _ -> },
        onFailure: (String?) -> Unit = {},
        onBlocked: () -> Unit = {},
        abortAfterFirstRefusal: Boolean = false,
        onProbe: (Probe) -> Unit = {}, // [KO] review T1: each probe verdict, for the proxy walk
    ): Stream? {
        val skip = mutableSetOf<String>()
        var staleRetried = false // [KO] vis1217: one fresh-session re-ask per walk
        // In a gated region WEB_REMIX is the identity that answers UNPLAYABLE
        // for every track. InnerTubeX already walks its own catalog, but
        // excluding the profile by name when it is known saves the dead ask.
        if (MusicGateFallback.isActive() || com.music.bitchord.data.net.YouTubeProxy.config.usable) skip += "WEB_REMIX"
        // Upstream 1.11.1: InnerTubeX's own rules can leave visionOS out of a walk, so a walk
        // that found nothing asks it by name, once. It is anonymous (no use for an upload).
        // [KO] Not on the proxy or in the fast rescue walk: both have a next step waiting.
        suspend fun visionOsByName(): Stream? {
            if (viaProxy || uploaded || abortAfterFirstRefusal || skip.any(::isVisionOs)) return null
            TrackLog.d(TAG, "$videoId: nothing from InnerTubeX's own order; asking visionOS by name")
            val found = try {
                InnerTubeXResolver.extract(videoId, maxKbps, skip, requireM4a, preferredClientId = VISIONOS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "InnerTubeX $VISIONOS failed for $videoId: ${e.message}")
                null
            } ?: return null
            val verdict = timed("$videoId InnerTubeX ${found.profileId} probe") { probe(found.url, viaProxy) }
            onProbe(verdict)
            if (verdict != Probe.OK) {
                TrackLog.w(TAG, "InnerTubeX ${found.profileId} minted an unusable URL for $videoId: $verdict")
                return null
            }
            TrackLog.d(TAG, "resolved $videoId via InnerTubeX ${found.profileId} @ ${found.kbps}kbps")
            InnerTubeXResolver.manifestIdForProfile(found.profileId)
                ?.let { onServed(ResolutionOrder.itx(it), "InnerTubeX ${found.profileId}") }
            return Stream(found.url, found.kbps, found.mimeType, found.loudnessDb)
        }
        // The proxy's ordinary catalog can enter a cipher-heavy client before Creator.
        // Give the known working client one bounded ask, with the same byte probe.
        val creator = creatorFirstManifest(
            viaProxy, !Innertube.cookie.isNullOrBlank(), !uploaded && escalateToUpload,
            preferredManifest, skip + InnerTubeXResolver.excludedFor(videoId),
        )
        if (creator != null) {
            val deadline = MonotonicClock.nowMs() + CREATOR_FIRST_MS
            val found = withTimeoutOrNull(CREATOR_FIRST_MS) {
                try {
                    InnerTubeXResolver.extract(
                        videoId, maxKbps, skip, requireM4a, preferredClientId = creator, viaProxy = true, creatorFirst = true,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null // This single client cannot settle a catalog or proxy verdict.
                }
            }
            if (found != null) {
                // This shortened probe cannot settle proxy health or the normal profile's verdict.
                val verdict = timed("$videoId InnerTubeX ${found.profileId} probe") { probe(found.url, viaProxy, deadline) }
                if (verdict == Probe.OK) {
                    currentCoroutineContext().ensureActive()
                    TrackLog.d(TAG, "resolved $videoId via InnerTubeX ${found.profileId} @ ${found.kbps}kbps")
                    onServed(ResolutionOrder.itx(creator), "InnerTubeX ${found.profileId}")
                    return Stream(found.url, found.kbps, found.mimeType, found.loudnessDb)
                }
                // [KO] vis1217: the asks below then mint with the fresh visitor.
                if (verdict == Probe.REFUSED && freshSessionRetry(videoId, found, staleRetried)) staleRetried = true
            }
        }
        // Ask the remembered winner on its own first — see [ResolutionOrder].
        // The override makes InnerTubeX use that one client instead of walking
        // its catalog from the top, so the profile that answered last time is
        // no longer tried last. A miss falls through to the normal walk below.
        if (preferredManifest != null) {
            val found = try {
                InnerTubeXResolver.extract(
                    videoId,
                    maxKbps,
                    skip,
                    requireM4a,
                    uploaded,
                    preferredClientId = preferredManifest,
                    viaProxy = viaProxy,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "InnerTubeX $preferredManifest preferred ask failed for $videoId: ${e.javaClass.simpleName}: ${e.message}")
                onFailure(e.message)
                // The preferred client can answer "This track is unavailable"
                // just as the walk below can. In a gated region that is the
                // first refusal, and repeating the same client (or walking the
                // catalog as an upload) is the silence this rescue exists to
                // cut: hand the track straight to the next rescue step.
                if (abortAfterFirstRefusal && UnplayableReason.isDefinitive(e.message)) {
                    onBlocked()
                    TrackLog.w(TAG, "InnerTubeX $preferredManifest refused $videoId: ${e.message}; not repeating the client")
                    return null
                }
                null
            }
            if (found != null) {
                val verdict = timed("$videoId InnerTubeX ${found.profileId} probe") { probe(found.url, viaProxy) }
                onProbe(verdict) // [KO] review T1
                if (verdict == Probe.OK) {
                    TrackLog.d(TAG, "resolved $videoId via InnerTubeX ${found.profileId} @ ${found.kbps}kbps")
                    onServed(ResolutionOrder.itx(preferredManifest), "InnerTubeX ${found.profileId}")
                    return Stream(found.url, found.kbps, found.mimeType, found.loudnessDb)
                }
                TrackLog.w(TAG, "InnerTubeX ${found.profileId} minted an unusable URL for $videoId: $verdict")
                if (playRefusedUpload && uploaded && verdict == Probe.REFUSED) {
                    TrackLog.w(TAG, "playing $videoId's upload stream despite the probe: it is the only copy")
                    onServed(ResolutionOrder.itx(preferredManifest), "InnerTubeX ${found.profileId}")
                    return Stream(found.url, found.kbps, found.mimeType, found.loudnessDb)
                }
                // [KO] vis1217: a stale PO session re-asks (the walk below) instead of aborting or skipping the client.
                var again = false
                if (verdict == Probe.REFUSED) {
                    onBlocked()
                    again = freshSessionRetry(videoId, found, staleRetried)
                    if (again) staleRetried = true
                    if (abortAfterFirstRefusal && !again) {
                        TrackLog.w(TAG, "InnerTubeX ${found.profileId} refused $videoId; not repeating the client")
                        return null
                    }
                }
                if (!again) skip += found.profileId
            }
        }
        // [KO] vis1217: extra attempts, one for a fresh-session re-ask and one for upstream 1.11.1's IPv4 trial.
        var bonus = 0
        // The network a trial of IPv4 is running on, while the link it asked for is out.
        var ipv4Trial: String? = null
        var ipv4Asked = false
        try {
        repeat(INNERTUBEX_ATTEMPTS + 2) { attempt ->
            if (attempt >= INNERTUBEX_ATTEMPTS + bonus) return visionOsByName()
            val step = attempt - bonus // [KO] vis1217: the ask the re-ask stands in for
            val found = try {
                InnerTubeXResolver.extract(
                    videoId,
                    maxKbps,
                    skip,
                    requireM4a,
                    uploaded,
                    viaProxy = viaProxy,
                    premium = premiumAudio() && !viaProxy, // [KO] the bounded proxy rescue keeps its own order
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "InnerTubeX failed for $videoId: ${e.javaClass.simpleName}: ${e.message}")
                onFailure(e.message)
                // A Premium refusal from a web client says this network is
                // gated, not that this track is. The fallback decides the rest
                // of the session from here; the media walk itself keeps the
                // other clients in its own catalog.
                MusicGateFallback.observePremiumFailure(e.message, viaProxy) // [KO] N1 route of this walk
                // A takedown, a claim or a deleted upload is not something the
                // extraction failsafe can climb over. Reaching it anyway spent
                // three watch-page attempts on an answer InnerTubeX had
                // already settled. Thrown as-is so [resolveUncached]'s
                // permanent-reason handler records it once.
                if (UnplayableReason.isDefinitelyGone(e.message)) {
                    TrackLog.w(TAG, "InnerTubeX will not succeed for $videoId: ${e.message}")
                    throw e
                }
                if (UnplayableReason.isDefinitive(e.message)) {
                    onBlocked()
                    if (abortAfterFirstRefusal) {
                        TrackLog.w(TAG, "InnerTubeX refused $videoId: ${e.message}; not repeating the client")
                        return null
                    }
                }
                if (MusicGateFallback.isActive() && "WEB_REMIX" !in skip) {
                    // One more walk, now with the gated web profile excluded.
                    skip += "WEB_REMIX"
                    return@repeat
                }
                // YouTube's own verdict stands; anything less leaves visionOS its turn.
                return if (UnplayableReason.isDefinitive(e.message)) null else visionOsByName()
            } ?: return visionOsByName()
            val verdict = timed("$videoId InnerTubeX ${found.profileId} probe") { probe(found.url, viaProxy) }
            onProbe(verdict) // [KO] review T1
            ipv4Trial?.let { YouTubeAddressFamily.endTrial(it, played = verdict == Probe.OK) }
            ipv4Trial = null
            if (!viaProxy) InnerTubeXResolver.onProbed(found.profileId, verdict == Probe.OK)
            if (verdict == Probe.OK) {
                TrackLog.d(TAG, "resolved $videoId via InnerTubeX ${found.profileId} @ ${found.kbps}kbps")
                val manifest = InnerTubeXResolver.manifestIdForProfile(found.profileId)
                if (manifest != null) onServed(ResolutionOrder.itx(manifest), "InnerTubeX ${found.profileId}")
                return Stream(found.url, found.kbps, found.mimeType, found.loudnessDb)
            }
            TrackLog.w(TAG, "InnerTubeX ${found.profileId} minted an unusable URL for $videoId: $verdict")

            if (playRefusedUpload && uploaded && verdict == Probe.REFUSED) {
                TrackLog.w(TAG, "playing $videoId's upload stream despite the probe: it is the only copy")
                val manifest = InnerTubeXResolver.manifestIdForProfile(found.profileId)
                if (manifest != null) onServed(ResolutionOrder.itx(manifest), "InnerTubeX ${found.profileId}")
                return Stream(found.url, found.kbps, found.mimeType, found.loudnessDb)
            }
            if (verdict == Probe.REFUSED) {
                onBlocked()
                // [KO] vis1217: a stale PO session asks the same client once more with the fresh visitor.
                if (freshSessionRetry(videoId, found, staleRetried)) {
                    staleRetried = true
                    bonus++
                    return@repeat
                }
                if (abortAfterFirstRefusal) {
                    TrackLog.w(TAG, "InnerTubeX ${found.profileId} refused $videoId; not repeating the client")
                    return null
                }
                // Upstream 1.11.1: the link may be refused only for leaving by another address
                // family than the one it was minted on. [KO] The direct route alone, once a walk.
                if (!viaProxy && !ipv4Asked) {
                    ipv4Asked = true
                    ipv4Trial = YouTubeAddressFamily.beginTrial()
                    if (ipv4Trial != null) {
                        bonus++
                        return@repeat
                    }
                }
            }
            skip += found.profileId

            if (escalateToUpload && step == 0 && !uploaded && // [KO] vis1217: was attempt == 0
                verdict == Probe.REFUSED && !Innertube.cookie.isNullOrBlank()
            ) {
                askAsUpload(videoId, maxKbps, requireM4a, viaProxy, onServed)?.let { return it }
            }
        }
        } finally {
            // A trial whose link never got as far as the probe proved nothing.
            ipv4Trial?.let { YouTubeAddressFamily.endTrial(it, played = false) }
        }
        return visionOsByName()
    }

    private const val VISIONOS = InnerTubeXResolver.VISIONOS_CLIENT

    private fun isVisionOs(profileId: String) = profileId.startsWith(VISIONOS)

    /**
     * A probed stream from [DirectClientResolver]'s anonymous IOS/ANDROID
     * request, or null. Each candidate is probed with the same headers the
     * real fetch will send, so a URL that would 403 mid-track is skipped here.
     */
    private fun directStream(
        videoId: String,
        maxKbps: Int = maxKbps(),
        viaProxy: Boolean = false,
        onUnplayable: (String?) -> Unit = {},
        onServed: (client: String) -> Unit = {},
        onAsked: (failure: Throwable?) -> Unit = {}, // [KO] SX-1
        onProbe: (Probe) -> Unit = {}, // [KO] review T1
    ): Stream? = when (val probe = directProbe(videoId, maxKbps, viaProxy, onAsked = onAsked, onProbe = onProbe)) {
        is DirectProbe.Stream -> {
            onServed(probe.value.client.orEmpty())
            probe.value.stream
        }
        is DirectProbe.Gone -> {
            onUnplayable(probe.reason)
            null
        }
        is DirectProbe.Other -> {
            if (probe.refused) onUnplayable(probe.reason)
            null
        }
    }

    /**
     * The unprobed direct answer, kept separate from [directStream] so the
     * learned-InnerTubeX walk can watch it without touching the caller's
     * path-learning state. See [raceDirectDefinitive].
     */
    private fun directProbe(
        videoId: String,
        maxKbps: Int = maxKbps(),
        viaProxy: Boolean = false,
        checkActive: () -> Unit = {},
        onAsked: (failure: Throwable?) -> Unit = {}, // [KO] SX-1
        onProbe: (Probe) -> Unit = {}, // [KO] review T1
    ): DirectProbe<DirectRun> {
        var refused = false
        var refusedReason: String? = null
        for (found in DirectClientResolver.candidates(
            videoId,
            maxKbps,
            viaProxy,
            onRefused = { reason ->
                refused = true
                refusedReason = UnplayableReason.keepTrackSpecific(refusedReason, reason)
            },
            checkActive = checkActive,
            onAsked = onAsked,
        )) {
            checkActive()
            val verdict = probe(found.url, viaProxy) // [KO] review T1
            onProbe(verdict) // [KO] review T1
            if (verdict == Probe.OK) {
                TrackLog.d(TAG, "resolved $videoId via direct ${found.client} @ ${found.kbps}kbps")
                return DirectProbe.Stream(
                    DirectRun(
                        stream = Stream(found.url, found.kbps, found.mimeType),
                        client = found.client,
                    ),
                )
            }
            TrackLog.w(TAG, "direct ${found.client} URL for $videoId failed the probe")
        }
        // These clients carry no cookie, so "private" may only mean the
        // signed-in account owns it. Let the cookie-backed walk decide instead
        // of cancelling it and caching the track as permanently unplayable.
        val privateForSession = anonymousPrivateMayBeOwned(
            refusedReason,
            mayBeOwnPrivateUpload = UploadedTracks.contains(videoId) ||
                !Innertube.cookie.isNullOrBlank(),
        )
        return when {
            UnplayableReason.isDefinitelyGone(refusedReason) && !privateForSession ->
                DirectProbe.Gone(refusedReason.orEmpty())
            privateForSession ->
                DirectProbe.Other(refused = true, reason = null)
            else ->
                DirectProbe.Other(refused, refusedReason)
        }
    }

    /** One ask for [videoId] as the user's own upload; a hit is remembered in [UploadedTracks]. */
    private suspend fun askAsUpload(
        videoId: String,
        maxKbps: Int,
        requireM4a: Boolean,
        viaProxy: Boolean,
        onServed: (pathKey: String, label: String) -> Unit = { _, _ -> },
    ): Stream? {
        TrackLog.d(TAG, "first stream for $videoId was refused; asking as an upload")
        val found = try {
            InnerTubeXResolver.extract(
                videoId,
                maxKbps,
                emptySet(),
                requireM4a,
                uploaded = true,
                viaProxy = viaProxy,
                premium = premiumAudio() && !viaProxy, // [KO] the bounded proxy rescue keeps its own order
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.w(TAG, "asking for $videoId as an upload failed: ${e.javaClass.simpleName}: ${e.message}")
            return null
        }
        if (found == null) {
            TrackLog.w(TAG, "no stream for $videoId when asked as an upload")
            return null
        }
        val verdict = timed("$videoId InnerTubeX ${found.profileId} upload probe") { probe(found.url, viaProxy) }
        if (verdict != Probe.OK) {
            TrackLog.w(TAG, "InnerTubeX ${found.profileId} as an upload for $videoId: $verdict")
            return null
        }
        TrackLog.d(TAG, "resolved $videoId as an upload via InnerTubeX ${found.profileId} @ ${found.kbps}kbps")
        UploadedTracks.mark(videoId)
        InnerTubeXResolver.manifestIdForProfile(found.profileId)
            ?.let { onServed(ResolutionOrder.itx(it), "InnerTubeX ${found.profileId} (upload)") }
        return Stream(found.url, found.kbps, found.mimeType, found.loudnessDb)
    }

    /**
     * [innerTubeXStream], asked as an upload from the start when the track is
     * known to be one. An unknown one is escalated by [innerTubeXStream]
     * itself when its first stream is refused while signed in — asking again
     * here would put up to [INNERTUBEX_ATTEMPTS] more extractions in front of
     * every signed-in failure before the extraction fallback gets a turn.
     */
    private suspend fun innerTubeXStreamAllowingUploads(
        videoId: String,
        maxKbps: Int = maxKbps(),
        requireM4a: Boolean = false,
        preferredManifest: String? = null,
        viaProxy: Boolean = false,
        onServed: (pathKey: String, label: String) -> Unit = { _, _ -> },
        onFailure: (String?) -> Unit = {},
        onBlocked: () -> Unit = {},
        abortAfterFirstRefusal: Boolean = false,
        onProbe: (Probe) -> Unit = {}, // [KO] review T1
    ): Stream? {
        val known = UploadedTracks.contains(videoId)
        if (known) {
            innerTubeXStream(
                videoId,
                maxKbps,
                requireM4a,
                uploaded = true,
                playRefusedUpload = true,
                preferredManifest = preferredManifest,
                viaProxy = viaProxy,
                onServed = onServed,
                onFailure = onFailure,
                onBlocked = onBlocked,
                abortAfterFirstRefusal = abortAfterFirstRefusal,
                onProbe = onProbe, // [KO] review T1
            )
                ?.let { return it }
            TrackLog.w(TAG, "$videoId is marked as an upload but did not resolve as one; trying an ordinary ask")
            return innerTubeXStream(
                videoId,
                maxKbps,
                requireM4a,
                uploaded = false,
                escalateToUpload = false,
                preferredManifest = preferredManifest,
                viaProxy = viaProxy,
                onServed = onServed,
                onFailure = onFailure,
                onBlocked = onBlocked,
                abortAfterFirstRefusal = abortAfterFirstRefusal,
                onProbe = onProbe, // [KO] review T1
            )
        }
        return innerTubeXStream(
            videoId,
            maxKbps,
            requireM4a,
            preferredManifest = preferredManifest,
            viaProxy = viaProxy,
            onServed = onServed,
            onFailure = onFailure,
            onBlocked = onBlocked,
            abortAfterFirstRefusal = abortAfterFirstRefusal,
            onProbe = onProbe, // [KO] review T1
        )
    }

    /** The headers a media fetch for [url] must carry to match whoever minted it. */
    fun mediaHeadersFor(url: String): Map<String, String> {
        // Only googlevideo URLs can have been minted by InnerTubeX. Checking
        // that first keeps a module's own URL from loading the whole extractor
        // just to ask a map that can never contain it.
        val minted = if (url.toHttpUrlOrNull()?.host?.endsWith("googlevideo.com") == true) {
            InnerTubeXResolver.headersFor(url)
        } else {
            null
        }
        return minted ?: PlayerClient.forStreamUrl(url).mediaHeaders()
    }

    private const val CREATOR_FIRST_MS = 5_000L
    private const val INNERTUBEX_ATTEMPTS = 3

    internal fun creatorFirstManifest(
        viaProxy: Boolean,
        signedIn: Boolean,
        ordinaryAudio: Boolean,
        preferred: String?,
        excluded: Set<String>,
    ): String? = "WEB_CREATOR".takeIf {
        viaProxy && signedIn && ordinaryAudio && preferred == null && !InnerTubeXResolver.isExcluded(it, excluded)
    }

    /** Logs how long [block] took, whatever it returns — a timing probe, not a control flow change. */
    private suspend inline fun <T> timed(label: String, block: suspend () -> T): T {
        val start = MonotonicClock.nowMs()
        return block().also { TrackLog.d(TAG, "TIMING $label: ${MonotonicClock.nowMs() - start}ms") }
    }

    /**
     * A resolved stream: the URL, and what the format behind it turned out to
     * be. Playback only ever needs the URL; a download needs the rest of it to
     * name the file and declare its type.
     */
    class Stream(val url: String, val kbps: Int, val mimeType: String, val loudnessDb: Double? = null) {

        /**
         * The container these bytes are actually in, which is not always what
         * names them.
         *
         * Nothing here transcodes or remuxes — what googlevideo sends is what
         * lands on disk — so the extension has to describe the bytes rather
         * than the codec inside them. YouTube's Opus is Opus-in-WebM, and the
         * two sources disagree about how to say so: the player endpoint calls
         * it `audio/webm; codecs="opus"` and NewPipe calls it `audio/opus`.
         * Taking the latter at face value would write a WebM file named
         * `.opus`, and an `.opus` file is expected to be Ogg — which is how a
         * perfectly good download ends up refusing to open in half the players
         * on the device.
         *
         * App-private downloads can keep the WebM rendition, while exported
         * downloads require MP4. Playback also hands Opus around, and a file an
         * older build already wrote is still a `.webm` this app has to be able
         * to describe.
         */
        val downloadExtension: String
            get() = when {
                "mp4" in mimeType || "m4a" in mimeType -> "m4a"
                else -> "webm"
            }

        /** What the media store should be told this file is. */
        val downloadMimeType: String
            get() = if (downloadExtension == "m4a") "audio/mp4" else "audio/webm"
    }

    /**
     * A URL googlevideo refused, and enough about the rendition it served to
     * ask for the same one again.
     *
     * [url] is null when the failure path only knows the videoId — the item's
     * virtual `bitchord://` URI does not carry the resolved URL.
     *
     * [proxyGeneration]/[mintedOnAllScope] are the route stamp the URL had
     * before the refusal. A same-URL retry is still bound to the server that
     * minted it, so restoring these keeps a pre-ALL direct URL from being
     * relabelled as proxy-minted after the scope changed (403 on the next open).
     */
    class RefusedStream(
        val videoId: String,
        val url: String?,
        val mimeType: String?,
        val kbps: Int,
        val proxyGeneration: Long? = null,
        val mintedOnAllScope: Boolean = false,
    )

    /** A replacement stream for a refusal in the middle of a track. */
    class MidPlayStream(
        val videoId: String,
        val url: String,
        val headers: Map<String, String>,
        val viaProxy: Boolean,
        val client: String,
    )

    /**
     * The videoId behind [url], without changing any state.
     *
     * Used by the playback layer to key its retry budget before it decides
     * whether to ask for a replacement.
     */
    fun videoIdFor(url: String): String? =
        InnerTubeXResolver.extractedFor(url)?.videoId
            ?: recent.entries.firstOrNull { it.value.url == url }?.key

    /**
     * Records that googlevideo refused [url] in the middle of playback and
     * returns what is needed to ask for the same track again.
     *
     * The URL is forgotten and, when InnerTubeX minted it, that client is
     * excluded for this track — exactly as [onPlaybackRefused] always did,
     * except for a URL minted on an older proxy route ([KO] review R1). The
     * difference is the returned record: the caller can now re-resolve the same
     * videoId instead of being left with only a dead URL.
     */
    fun refuseMidPlay(url: String, responseCode: Int): RefusedStream? {
        // A 429/503 is back-pressure from the host, not a verdict about the
        // client that minted the URL. Forget the URL so the next resolve
        // cannot hand the same rate-limited one back for the rest of its TTL,
        // but do not bench a client or record a refusal for it: the server is
        // asking for time, and another client would be refused just the same.
        if (responseCode in RATE_LIMIT_CODES) {
            recent.entries.firstOrNull { it.value.url == url }?.key?.let(recent::remove)
            return null
        }
        if (responseCode !in REFUSAL_CODES) return null
        // Only googlevideo's URLs say anything about the client that minted
        // them. A module's stream URL answering 404 is that server's business,
        // and must not bench a YouTube client.
        if (url.toHttpUrlOrNull()?.host?.endsWith("googlevideo.com") != true) return null
        // The stamp belongs to the exact URL that was refused, not to whatever
        // is currently cached for the same track: a re-resolve can have left a
        // different URL under this videoId, and inheriting its generation would
        // fetch the retried URL over a route that never minted it (403).
        val matched = recent.entries.firstOrNull { it.value.url == url }
        // [KO] review R1: a URL minted on a proxy route that is no longer in
        // force has its bytes fetched over the wrong route (see
        // ProxyPlayback.usesProxyFor), so its 403 is about the route, not the
        // client. Forget the URL but do not bench the client for ten minutes.
        val routeStamp = ProxyPlayback.registeredGenerationFor(url) ?: matched?.value?.proxyGeneration // [KO] review R1
        val staleRoute = routeStamp != null && !ProxyPlayback.isCurrentRoute(routeStamp) // [KO] review R1
        val extracted = InnerTubeXResolver.onRefused(url, bench = !staleRoute) // [KO] review R1
        if (staleRoute && extracted != null) {
            TrackLog.w(TAG, "refused ${extracted.videoId} on an older proxy route; keeping ${extracted.profileId}") // [KO] review R1
        }
        val videoId = extracted?.videoId
            ?: matched?.key
            ?: return null
        // Read the stamp before the entry is dropped: a retry of this exact URL
        // still belongs to the route that minted it, even after a scope change.
        val minted = matched?.value
        matched?.key?.let(recent::remove)
        val parsed = url.toHttpUrlOrNull()
        val refused = RefusedStream(
            videoId = videoId,
            url = url,
            mimeType = extracted?.mimeType ?: parsed?.queryParameter("mime"),
            kbps = extracted?.kbps
                ?: parsed?.queryParameter("bitrate")?.toIntOrNull()?.div(1000)
                ?: 0,
            proxyGeneration = minted?.proxyGeneration,
            mintedOnAllScope = minted?.mintedOnAllScope ?: false,
        )
        if (lastRefused.size >= MAX_REMEMBERED) lastRefused.clear()
        lastRefused[videoId] = refused
        return refused
    }

    /**
     * Asks for [refused]'s track again: another direct client first, or the
     * proxy when [forceProxy] is set.
     *
     * The container and bitrate of the refused URL are carried into the ask, so
     * the replacement is the same rendition rather than a different encoding
     * whose byte offsets would not line up with the position playback has
     * already read. A failure here is a normal "no answer", not a verdict: the
     * caller's retry budget decides what happens next.
     */
    suspend fun reResolve(refused: RefusedStream, forceProxy: Boolean): MidPlayStream? {
        val parsed = refused.url?.toHttpUrlOrNull()
        val requireM4a =
            refused.mimeType?.contains("mp4", ignoreCase = true) == true ||
                parsed?.queryParameter("mime")?.contains("mp4", ignoreCase = true) == true
        val ceiling = refused.kbps.takeIf { it > 0 } ?: maxKbps()
        val stream = (if (forceProxy) {
            if (!ProxyPlayback.canResolveViaProxy()) return null
            try {
                resolveViaProxy(refused.videoId, ceiling, requireM4a)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LinkageError) {
                TrackLog.w(TAG, "mid-play re-resolve via proxy hit a linkage failure for ${refused.videoId}: ${e.message}")
                null
            } catch (e: Exception) {
                TrackLog.w(
                    TAG,
                    "mid-play re-resolve via proxy failed for ${refused.videoId}: " +
                        "${e.javaClass.simpleName}: ${e.message}",
                )
                null
            }
        } else {
            try {
                innerTubeXStreamAllowingUploads(
                    refused.videoId,
                    ceiling,
                    requireM4a,
                    viaProxy = false,
                ) ?: directStream(refused.videoId, ceiling, viaProxy = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LinkageError) {
                TrackLog.w(TAG, "mid-play re-resolve hit a linkage failure for ${refused.videoId}: ${e.message}")
                null
            } catch (e: Exception) {
                TrackLog.w(
                    TAG,
                    "mid-play re-resolve failed for ${refused.videoId}: " +
                        "${e.javaClass.simpleName}: ${e.message}",
                )
                null
            }
        }) ?: return null
        // A successful re-resolve outranks any verdict recorded while every
        // client was being refused: the track is playable again. The caller
        // records the URL only after it has checked that this is the same
        // rendition, so a rejected replacement is not left in [recent].
        unplayable.remove(refused.videoId)
        return MidPlayStream(
            videoId = refused.videoId,
            url = stream.url,
            headers = mediaHeadersFor(stream.url),
            viaProxy = ProxyPlayback.isProxiedUrl(stream.url),
            client = InnerTubeXResolver.extractedFor(stream.url)?.profileId
                ?: PlayerClient.forStreamUrl(stream.url).clientName,
        )
    }

    /**
     * The failure path's version of [reResolve]: the item's URI carries only
     * the videoId, so the refused URL's hints are read from the last refusal
     * recorded for it, if there was one.
     */
    suspend fun reResolveTrack(
        videoId: String,
        forceProxy: Boolean,
        refusedUrl: String? = null,
    ): MidPlayStream? {
        val refused = lastRefused[videoId] ?: RefusedStream(videoId, refusedUrl, null, 0)
        return reResolve(refused, forceProxy)
    }

    /**
     * Puts [url] back in [recent] after a retry of the same URL succeeded.
     *
     * [refuseMidPlay] removes it so no later resolve hands it back blindly;
     * a retry that worked is the evidence that it is good again.
     *
     * The stamp comes from the refused record when this is the same URL, not
     * from the state now: enabling ALL_YOUTUBE during a track must not turn a
     * direct URL into a proxy URL, which the next open would fetch through the
     * proxy and get 403. A replacement URL has no matching refusal, so it is
     * stamped from the state that just minted it.
     */
    fun rememberServed(videoId: String, url: String) {
        val refused = lastRefused[videoId]?.takeIf { it.url == url }
        if (refused == null) {
            remember(videoId, url)
        } else {
            remember(
                videoId,
                url,
                // The refusal record can only carry a stamp it read from the
                // recent cache before dropping the entry. When that entry was
                // already gone, fall back to the registration ProxyPlayback
                // kept for the URL, not the live ALL route: the URL is still
                // known to be proxy-minted, and leaving it unstamped would let
                // a route/scope change fetch it directly (403).
                capturedGeneration = refused.proxyGeneration
                    ?: ProxyPlayback.registeredGenerationFor(url),
                capturedOnAllScope = refused.mintedOnAllScope,
            )
        }
    }

    /**
     * Test seam: the route stamp currently stored for [videoId].
     *
     * Lets the cache tests state what a later open would actually follow,
     * without a proxy or a network walk.
     */
    internal fun cachedProxyStampForTest(videoId: String): ProxyPlaybackPolicy.ResolvedUrlStamp? =
        recent[videoId]?.let {
            ProxyPlaybackPolicy.ResolvedUrlStamp(it.proxyGeneration, it.mintedOnAllScope)
        }

    /**
     * As [resolve], but for a file being kept rather than a stream being heard:
     * the best format the *download* setting allows, and no connection has a
     * say. Opus-in-WebM is preferred for app-private downloads; exported files
     * require AAC-in-MP4 because Android's Music collection rejects WebM.
     *
     * Every adaptive audio format YouTube offers is either AAC in MP4 or Opus
     * (or Vorbis) in WebM. Android's media store will not mint an audio row for
     * `audio/webm` — measured on-device as
     * `IllegalArgumentException: Unsupported MIME type audio/webm` out of
     * `ContentResolver.insert`, thrown before a single byte has been fetched.
     * App-private storage has no such restriction, so it keeps Opus; an export
     * asks for MP4 from the start instead of discovering the restriction when
     * it creates the destination.
     *
     * There is no "best available" fallback below. A walk that takes another
     * container can no longer fulfil the destination already chosen: WebM
     * cannot be exported through the Music collection, and silently replacing
     * a requested private Opus download with AAC changes its codec. Running out
     * of the required ladder is therefore a failure with a sentence attached.
     *
     * The container is asked of InnerTubeX up front rather than filtered out
     * of whatever it picks, because it answers with one format per ask: MP4
     * when the destination needs it, its best Opus otherwise. It has no
     * bitrate ceiling of its own, so a rung over [maxKbps] sends the download
     * on to extraction for a lower one, and is kept should extraction fail.
     *
     * Nothing here touches [recent]. That cache exists to keep ExoPlayer's
     * re-opens off the network, and its entries are picked under the *playback*
     * ceiling — seeding it from here would hand a capped connection a stream it
     * was capped to avoid, and reading from it would hand a download whatever
     * bitrate playback happened to settle for. Both directions are wrong, and
     * they are wrong independently of what [maxKbps] says.
     *
     * Extraction sits behind InnerTubeX for the same reason it does in
     * [resolve]: a download reaching a wall playback climbs over has to climb
     * it too, or it fails while the track it is refusing to save is audibly
     * playing.
     *
     * @param maxKbps the ceiling from
     *   [DownloadQuality][com.music.bitchord.data.settings.DownloadQuality].
     *   Passed in rather than read here so that one download resolves at one
     *   bitrate: a setting changed mid-fetch, or a re-resolve after a refusal
     *   (see [Downloader.fetch][com.music.bitchord.download.Downloader.fetch]),
     *   must not splice two different renditions into one file.
     */
    suspend fun resolveForDownload(
        videoId: String,
        maxKbps: Int,
        requireM4a: Boolean = false,
    ): Stream {
        // A download is a playback request too: it must not wait on a warm-up
        // that was deliberately deferred until someone asked for a track.
        InnerTubeXResolver.ensureWarm()
        val stream = downloadStream(videoId, maxKbps, requireM4a)
        val allowed = if (requireM4a) setOf("m4a") else setOf("m4a", "webm")
        check(stream.downloadExtension in allowed) {
            "Can't save ${stream.mimeType} — try again"
        }
        return stream
    }

    private suspend fun downloadStream(videoId: String, maxKbps: Int, requireM4a: Boolean): Stream =
        withContext(TrackLog.about(videoId)) {
            init

            // Whether any client offered AAC at all, as distinct from whether one
            // could be turned into a working URL. Those are different failures and
            // only one of them is worth telling someone to try again about: a track
            // no client has an MP4 for will not have one in five minutes either,
            // while an MP4 that won't probe is a bad afternoon on Google's side.
            var offered = false
            var proxyTried = false

            // The same rule as playback: a download of a track whose player
            // request is known to need the proxy starts there, and a direct
            // walk that fails in the Korean-IP pattern gets one proxy attempt.
            val canProxy = ProxyPlayback.canResolveViaProxy()
            var proxyFallback: Stream? = null
            if (canProxy && ProxyPlayback.isRemembered(videoId)) {
                proxyTried = true
                TrackLog.d(TAG, "proxy-playback: $videoId remembered")
                val rememberedStream = proxyDownloadStream(videoId, maxKbps, requireM4a)
                proxyFallback = rememberedStream
                if (rememberedStream != null && rememberedStream.kbps <= maxKbps) {
                    return@withContext rememberedStream
                }
            }

            // InnerTubeX hands back its best rung of the container asked for, and
            // has no ceiling of its own. Within the setting's ceiling it is the
            // answer; above it (best Opus over Standard's 128kbps) extraction
            // below can pick the lower rung, and this is kept as the fallback.
            var itxFailureReason: String? = null
            // The proxy decision needs the first region/Premium/bot answer even
            // when a later client only times out; [keepTrackSpecific] would
            // replace it, losing both the proxy walk and the bot stop.
            var itxProxyReason: String? = null
            val found = innerTubeXStreamAllowingUploads(
                videoId,
                maxKbps,
                requireM4a,
                onFailure = { reason ->
                    itxFailureReason = UnplayableReason.keepTrackSpecific(itxFailureReason, reason)
                    itxProxyReason = UnplayableReason.keepProxyWorthy(itxProxyReason, reason)
                },
            )
                ?.takeIf { if (requireM4a) it.downloadExtension == "m4a" else it.downloadExtension == "webm" }
            if (found != null) {
                offered = true
                if (found.kbps <= maxKbps) return@withContext found
                TrackLog.d(TAG, "InnerTubeX's ${found.kbps}kbps is over the ${maxKbps}kbps download ceiling for $videoId")
            }

            // The failsafe changes how the URL is found, not which container the
            // destination can accept.
            val format = if (requireM4a) "MP4" else "Opus"
            if (found == null) TrackLog.w(TAG, "InnerTubeX found no usable $format for $videoId; extracting")
            val extracted = runCatching {
                newPipeStream(videoId) { candidates ->
                    // Capped the same way as the player-response selection, off
                    // the same setting, or the failsafe would quietly hand back
                    // a rendition the user said they didn't want to keep.
                    val matching = candidates.filter {
                        if (requireM4a) it.second.isM4a else it.second.isWebmOpus
                    }
                    underCeiling(matching, maxKbps)
                        ?.also { offered = true }
                }
            }
            extracted.getOrNull()?.let { return@withContext it }
            val extractionFailure = extracted.exceptionOrNull()
            if (extractionFailure is CancellationException) throw extractionFailure
            if (extractionFailure != null) {
                TrackLog.w(TAG, "extraction found no $format for $videoId: ${extractionFailure.message}")
            }
            // A download is the one place a country/Premium gate used to leave
            // a proxy-configured listener with no file: the direct walk threw
            // YoutubeMusicPremiumContentException (or InnerTubeX exhausted its
            // catalog), and only a bot exception was treated as proxy-worthy.
            // Both signals now earn the same single proxy walk playback gets.
            val proxyWorthy = extractionFailure?.isProxyWorthyRefusal() == true ||
                itxProxyReason?.let(UnplayableReason::isRegionGate) == true
            if (!proxyTried && canProxy && proxyWorthy) {
                proxyTried = true
                TrackLog.i(TAG, "proxy-playback: $videoId refused direct -> via proxy (download)")
                proxyDownloadStream(videoId, maxKbps, requireM4a)
                    ?.let { return@withContext it }
            }
            if (extractionFailure?.isSignInConfirmNotBot() == true ||
                itxProxyReason?.let(UnplayableReason::isBotChallenge) == true
            ) {
                noteBotChallenge(videoId)
                throw BotChallengeException(BOT_CHALLENGE_REASON)
            }

            // A rung above the ceiling beats no download at all; extraction does the same.
            proxyFallback?.let { return@withContext it }
            found?.let { return@withContext it }
            if (offered) error("지금은 다운로드 가능한 사본에 연결할 수 없습니다 — 다시 시도하십시오")
            error("이 노래에는 다운로드 가능한 오디오가 없습니다")
        }

    /**
     * A download's stream, asked through the proxy once.
     *
     * Only InnerTubeX is walked here: the extraction failsafe reads the watch
     * page through the app's direct client, and a proxy walk of it would need a
     * second extractor. The player request is the step the gate refuses, and
     * InnerTubeX is what the successful measurement used.
     */
    private suspend fun proxyDownloadStream(
        videoId: String,
        maxKbps: Int,
        requireM4a: Boolean,
        allowBackupRetry: Boolean = true,
    ): Stream? {
        val start = MonotonicClock.nowMs()
        val requestGeneration = ProxyPlayback.currentRouteGeneration
        val found = try {
            innerTubeXStreamAllowingUploads(videoId, maxKbps, requireM4a, viaProxy = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.w(TAG, "proxy-playback: $videoId failed: ${e.javaClass.simpleName}: ${e.message}")
            if (ProxyFailure.isProxyDown(e)) {
                if (!allowBackupRetry) {
                    ProxyHealthMonitor.recordBackupUnreachable()
                } else {
                    ProxyHealthMonitor.recordUnreachable("download $videoId")
                    if (YouTubeProxy.usingBackup && !ProxyHealthMonitor.isMarkedUnreachable()) {
                        TrackLog.i(TAG, "proxy-playback: $videoId retrying the download through the backup proxy")
                        return proxyDownloadStream(videoId, maxKbps, requireM4a, allowBackupRetry = false)
                    }
                }
            }
            return null
        } ?: run {
            TrackLog.w(TAG, "proxy-playback: $videoId failed: no stream")
            return null
        }
        val wantedExtension = if (requireM4a) "m4a" else "webm"
        if (found.downloadExtension != wantedExtension) {
            TrackLog.w(TAG, "proxy-playback: $videoId failed: ${found.mimeType} is not $wantedExtension")
            return null
        }
        ProxyHealthMonitor.recordSuccess(allowRouteChange = false)
        // [KO] review D8: beside the player's URL for this id, not in its place.
        val first = ProxyPlayback.markDownloadUrl(videoId, found.url, requestGeneration)
        ResolutionFacts.note(videoId, "proxy")
        TrackLog.i(TAG, "proxy-playback: $videoId ok in ${MonotonicClock.nowMs() - start}ms")
        if (first) TrackLog.d(TAG, "proxy-playback: $videoId remembered")
        return found
    }

    // ---- Format selection ---------------------------------------------------

    /**
     * Highest stream at or under the ceiling set for the connection in use; if
     * everything is above it (e.g. Low on a track that only has 130kbps+), take
     * the cheapest available rather than failing.
     */
    private fun <T> pickForQuality(candidates: List<Pair<Int, T>>): T? =
        underCeiling(candidates, maxKbps())

    /**
     * Highest of [candidates] at or under [maxKbps]; if everything is above it
     * — Standard on a track whose AAC ladder starts at 256, say — the cheapest
     * available, because a rung over budget still beats no audio at all.
     */
    private fun <T> underCeiling(candidates: List<Pair<Int, T>>, maxKbps: Int): T? {
        if (candidates.isEmpty()) return null
        val withinBudget = candidates.filter { it.first <= maxKbps }
        return (withinBudget.maxByOrNull { it.first } ?: candidates.minByOrNull { it.first })
            ?.second
    }

    // ---- Player JavaScript ----------------------------------------------------

    /**
     * Guards every call into [YoutubeJavaScriptPlayerManager].
     *
     * Its player-JS cache, including a *failed* parse's exception, lives in
     * static fields with no synchronization, shared by the whole process, and
     * this app resolves more than one track at once by design. A failure is
     * passed straight out rather than answered with `clearAllCaches` and a
     * retry: measured, that retry could only fail again and threw away the
     * parsed player the NewPipe fallback depends on, taking it from 2.7s to
     * 49.8s.
     */
    private val jsPlayerMutex = Mutex()

    // [KO] `init` first: a track played from a download or the cache never goes
    // through [resolve], so NewPipe had no downloader and every history
    // timestamp failed as "Could not fetch embedded watch page" (user log 11-08).
    private suspend fun <T> jsPlayerManager(block: () -> T): T = jsPlayerMutex.withLock { init; block() }

    /**
     * YouTube's current player revision, as the number a client quotes to prove
     * it is running that player.
     *
     * Named and shared rather than fetched at each of the three call sites,
     * because there is now a fourth kind of caller that is nothing to do with
     * streaming: [PlaybackTracker] needs one to be issued a tracking block at
     * all, and it has no business knowing that the value comes from parsing
     * YouTube's player JavaScript.
     *
     * Memoised for the process. It is a property of YouTube's deployment, not of
     * a track — the videoId is passed only because NewPipe's API takes one, to
     * decide which player script to fetch — and it changes on the order of days,
     * against a first parse that costs seconds.
     */
    suspend fun signatureTimestamp(videoId: String): Int? {
        cachedSignatureTimestamp?.let { return it }
        // NewPipe fetches the player script through the downloader [init]
        // installs. Every other caller has already been through [resolve] or
        // [downloadStream] by the time it gets here, which hid that this one
        // never touched it. With Direct Source Stream a track plays from an
        // addon and YouTube is never resolved at all, so the parse failed
        // with no downloader, the tracker never got a timestamp, and no play
        // reached the account's history.
        init
        return runCatching {
            jsPlayerManager { YoutubeJavaScriptPlayerManager.getSignatureTimestamp(videoId) }
        }
            .onFailure { TrackLog.w(TAG, "no signature timestamp: ${it.message}") }
            .getOrNull()
            ?.also { cachedSignatureTimestamp = it }
    }

    @Volatile
    private var cachedSignatureTimestamp: Int? = null

    // ---- Validation ---------------------------------------------------------

    private enum class Probe {
        /** Served media bytes; safe to play and to cache. */
        OK,

        /** Answered, but refused this request — the client is the problem. */
        REFUSED,

        /** Never got an answer worth interpreting; blame nothing in particular. */
        UNREACHABLE,

        /**
         * [KO] review T1-A: googlevideo answered, but not with media for now —
         * back-pressure ([KoMediaProbe.isTransientCode]) or a complete body
         * shorter than [PROBE_READ_BYTES]. Every check outside the proxy walk
         * reads it as it reads UNREACHABLE (only OK and REFUSED are tested).
         */
        TRANSIENT,
    }

    /**
     * Read the end of a URL before trusting it.
     *
     * This is the whole difference between a track that fails and a track that
     * fails *visibly and instantly*. A URL that 403s is indistinguishable from
     * a good one until something reads from it; hand it to ExoPlayer and the
     * failure surfaces as a track that spins and never starts.
     *
     * The range has to be as large as the real fetch will ask for, not a token
     * one. A URL minted for a session Google has reservations about serves
     * small ranges to anybody — enough to pass a small probe — and then refuses
     * the multi-megabyte ranges actual listening is made of with a 403.
     * The range starts past [AUTH_BOUNDARY_BYTES] when the file is that long:
     * some clients' URLs serve the first megabyte and 403 everything after
     * it, so a probe of the opening passes and playback dies ~50s in.
     * Sixteen kilobytes of the answer still have to actually arrive, so a
     * response that stalls after its headers is a failure too.
     *
     * The headers are the ones the media fetch will really use — see
     * [PlayerClient.forStreamUrl] — so this tests the request that matters
     * rather than a more favourable version of it.
     */
    private fun probe(url: String, viaProxy: Boolean = false, deadlineMs: Long? = null): Probe {
        val length = url.toHttpUrlOrNull()?.queryParameter("clen")?.toLongOrNull()
        val start = if (length != null && length > AUTH_BOUNDARY_BYTES + PROBE_READ_BYTES) AUTH_BOUNDARY_BYTES else 0L
        // A host with no range cap of its own reports Long.MAX_VALUE, which
        // must not be added to [start]: that overflowed into a negative end
        // and a 416 read as a refusal. Its real fetch asks for the rest of
        // the file, so the probe does too.
        val window = PlayerClient.rangeBytesFor(url)
        val range = when {
            window != Long.MAX_VALUE -> "bytes=$start-${minOf(start + window, length ?: Long.MAX_VALUE) - 1}"
            length != null -> "bytes=$start-${length - 1}"
            else -> "bytes=$start-"
        }
        val builder = okhttp3.Request.Builder().url(url)
            .header("Range", range)
        val sentHeaders = mediaHeadersFor(url)
        sentHeaders.forEach { (name, value) -> builder.header(name, value) }
        val request = builder.build()
        // A connection dropped before any answer ("unexpected end of stream",
        // a reset) says nothing about the URL, yet one of them used to decide
        // it: the client was skipped, and when it was the only direct one
        // left, the track waited minutes for the cipher path or never sounded
        // (rounds 184-187: half the emulator probes, then the URL re-probed
        // fine seconds later). OkHttp does not retry a fresh single-route
        // connection itself. So the same URL is asked once more; a timeout
        // is not, since a stall is the very failure this probe looks for.
        for (attempt in 1..PROBE_TRANSPORT_ATTEMPTS) {
            val remainingMs = deadlineMs?.minus(MonotonicClock.nowMs()) ?: Long.MAX_VALUE
            if (remainingMs <= 0L) return Probe.UNREACHABLE
            try {
                return probeOnce(request, range, url, sentHeaders, viaProxy, remainingMs)
            } catch (e: InterruptedIOException) {
                TrackLog.w(TAG, "probe failed: ${e.message}")
                return Probe.UNREACHABLE
            } catch (e: IOException) {
                if (attempt == PROBE_TRANSPORT_ATTEMPTS) {
                    TrackLog.w(TAG, "probe failed: ${e.message}")
                    return Probe.UNREACHABLE
                }
                TrackLog.w(TAG, "probe dropped, asking the same URL again: ${e.message}")
            } catch (e: Exception) {
                TrackLog.w(TAG, "probe failed: ${e.message}")
                return Probe.UNREACHABLE
            }
        }
        return Probe.UNREACHABLE
    }

    /** One probe request; a transport failure is thrown for [probe] to judge. */
    private fun probeOnce(
        request: okhttp3.Request,
        range: String,
        url: String,
        sentHeaders: Map<String, String>,
        viaProxy: Boolean,
        remainingMs: Long,
    ): Probe = (if (viaProxy) proxyProber else prober).newCall(request).apply {
        if (remainingMs < TimeUnit.SECONDS.toMillis(PROBE_TIMEOUT_SECONDS)) timeout().timeout(remainingMs, TimeUnit.MILLISECONDS)
    }.execute().use { response ->
        val contentType = response.header("Content-Type")
        val verdict = when {
            response.code in REFUSAL_CODES -> Probe.REFUSED
            KoMediaProbe.isTransientCode(response.code) -> Probe.TRANSIENT // [KO] review T1-A
            response.code !in 200..299 && response.code != 416 -> Probe.UNREACHABLE
            // A refusal dressed as a success: an error page, or the
            // consent/captcha interstitial, rather than audio.
            contentType?.startsWith("audio/") != true -> Probe.REFUSED
            // Headers can arrive long before a body that never does —
            // exactly the shaping this whole path exists to sidestep.
            // Insisting on the bytes is the point: a trickle that
            // yields its first byte and stalls is a failure too.
            // [KO] review T1-A: that stall throws (the call timeout's
            // InterruptedIOException, judged UNREACHABLE in [probe]); false
            // here is a complete body that ended short, googlevideo's answer.
            response.body?.source()?.request(PROBE_READ_BYTES) != true -> Probe.TRANSIENT // [KO] review T1-A: was UNREACHABLE
            else -> Probe.OK
        }
        if (verdict != Probe.OK) {
            TrackLog.w(
                TAG,
                "probe $verdict: HTTP ${response.code} type=$contentType " +
                    "range=$range ${describeMediaUrl(url)} " +
                    "sent=${sentHeaders.keys.sorted()}",
            )
        }
        if (verdict == Probe.REFUSED && KoStalePoSession.isTokenRefusal(response.code, range, url)) markTokenRefused(url) // [KO] vis1217
        verdict
    }

    /** [KO] vis1217: a refusal whose stale PO session could not be refreshed is not judged for 10 minutes. */
    private fun throwIfStaleHeld(videoId: String, reason: String) {
        if (!KoStalePoSession.verdictHeld(videoId)) return
        TrackLog.w(TAG, "$videoId is not playable now: $reason; its stale PO session was not refreshed, not remembered")
        throw PermanentlyUnplayableException(reason, verdictFinal = false)
    }

    /** [KO] vis1217: URLs whose `pot=` token was refused past the first MiB; read once by [freshSessionRetry]. */
    private val tokenRefused: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun markTokenRefused(url: String) {
        if (tokenRefused.size >= 64) tokenRefused.clear()
        tokenRefused += url
    }

    /**
     * [KO] vis1217: true when [found]'s refusal was a stale PO session and the
     * visitor id is now a different one, so the walk should ask once more.
     * [retried] is the walk's own once-only flag.
     */
    private suspend fun freshSessionRetry(videoId: String, found: InnerTubeXResolver.Extracted, retried: Boolean): Boolean {
        if (!tokenRefused.remove(found.url)) return false
        if (retried) {
            TrackLog.w(TAG, "potoken: $videoId refused at 1MiB again after its re-ask; not asking a third time", about = videoId)
            return false
        }
        return KoStalePoSession.recover(
            videoId,
            found.visitorData,
            current = { Innertube.visitorData },
            refresh = { Innertube.ensureVisitorData(refresh = true) },
        )
    }

    /** [probe] for tests: the verdict's name for [url], asked directly. */
    internal fun probeVerdictForTest(url: String): String = probe(url).name

    /** Same-URL probe attempts after a dropped connection; see [probe]. */
    private const val PROBE_TRANSPORT_ATTEMPTS = 2

    private val REFUSAL_CODES = setOf(403, 404, 410)

    /** Back-pressure, not a refusal: forget the URL but keep the client. */
    private val RATE_LIMIT_CODES = setOf(429, 503)

    /** A stream URL reduced to what describes it and nothing that could be replayed. */
    private fun describeMediaUrl(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return "url=unparseable"
        return "host=${parsed.host} path=${parsed.encodedPath} " +
            "c=${parsed.queryParameter("c")} itag=${parsed.queryParameter("itag")} " +
            "mime=${parsed.queryParameter("mime")} clen=${parsed.queryParameter("clen")} " +
            "pot=${parsed.queryParameter("pot") != null}"
    }

    /**
     * The probe's own client: the app's, but on a short leash.
     *
     * [Http.client]'s 30-second read timeout is right for a stream being
     * consumed as it arrives and far too patient for a yes/no question —
     * waiting it out is indistinguishable from the stall being tested for.
     * Built from the shared client, so the connection pool and DNS are the
     * same ones the real fetch will use.
     */
    private val prober by lazy {
        Http.client.newBuilder()
            .callTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    /**
     * The probe for a URL minted through the proxy. googlevideo authorises it
     * only from the proxy's address, so a direct probe would turn a perfectly
     * good stream into a REFUSED verdict.
     */
    private val proxyProber by lazy {
        Http.proxyMediaClient.newBuilder()
            .callTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private const val PROBE_TIMEOUT_SECONDS = 6L

    /** Where googlevideo stops authorising some clients' URLs (InnerTubeX: "CDN 403 after 1 MiB"). */
    private const val AUTH_BOUNDARY_BYTES = 1024L * 1024

    /** How much of the answer must actually arrive, to catch a stalled body. */
    private const val PROBE_READ_BYTES = 16L * 1024

    /**
     * A URL that [probe] cleared has been refused while actually playing.
     *
     * [probe] runs before playback and not again, so without this [recent]
     * would keep handing back the same dead URL for the rest of its TTL and
     * every replay would fail the same way. So the refusal is fed back: forget
     * the URL, and when InnerTubeX minted it, skip that client for the track.
     *
     * Called from the playback path — see
     * [ChunkedDataSource][com.music.bitchord.playback.ChunkedDataSource].
     */
    fun onPlaybackRefused(url: String, responseCode: Int) {
        refuseMidPlay(url, responseCode)
    }

    /**
     * Forgets a URL whose host asked for a longer pause than a loader thread
     * may take.
     *
     * [onPlaybackRefused] deliberately only handles 403/404/410: those are
     * refusals of the client, and a 429/503 is the host asking for time. But
     * leaving the URL in [recent] is the other half of that decision. The
     * playback path retries the same item after 350ms, the resolving factory
     * asks [resolve] again, and a cached entry hands back the exact URL the
     * host just rate-limited — three times, until the retry budget is gone and
     * the track is skipped. Forgetting it lets the next open mint a fresh URL
     * (another host, another client) instead of repeating a pause nobody
     * waited for.
     *
     * Forgetting [recent] is only half of it. The playback layer pins the URL
     * it chose — [StreamChoice] for every resolved stream and
     * [QualityUpgrade] for a swapped-in rendition — and those pins live above
     * this module and are reopened without asking the resolver again. The app
     * registers [rateLimitedListener] to drop them for the track, so the next
     * open resolves afresh instead of serving the URL that just asked for a
     * pause.
     */
    fun onRateLimited(url: String) {
        // InnerTubeX only knows the googlevideo URLs it minted; a module URL
        // must still reach the listener without loading the extractor.
        val extracted = if (url.toHttpUrlOrNull()?.host?.endsWith("googlevideo.com") == true) {
            InnerTubeXResolver.extractedFor(url)
        } else {
            null
        }
        val videoId = extracted?.videoId
            ?: recent.entries.firstOrNull { it.value.url == url }?.key
        if (videoId != null) {
            recent.remove(videoId)
            lastRefused.remove(videoId)
        }
        // The URL is passed even without a videoId: a forced module upgrade has
        // no YouTube id, and the playback layer can still match the URL to the
        // pin it is serving.
        rateLimitedListener?.invoke(videoId, url)
        if (videoId == null) {
            // Not silent: a URL with no track behind it can still have been
            // pinned by the playback layer, and an unexplained no-op here is
            // the difference between "nothing to forget" and "the cache key
            // did not match".
            TrackLog.w(TAG, "rate-limited URL has no known track: ${LogUrl.of(url)}")
            return
        }
        TrackLog.w(
            TAG,
            "rate-limited URL forgotten for $videoId; the next open will re-resolve",
            about = videoId,
        )
    }

    /**
     * Told the videoId (may be null) and URL of a rate-limited stream so the
     * playback layer can drop its pinned copy. Installed once by the app.
     */
    @Volatile
    var rateLimitedListener: ((videoId: String?, url: String) -> Unit)? = null

    // ---- Failsafe -----------------------------------------------------------

    /**
     * NewPipe's full extractor, kept for the case where every player client has
     * been turned away — it re-derives everything itself and is updated
     * upstream when YouTube changes, so it works when nothing else does.
     *
     * Last rather than first because of what it costs: it scrapes the watch
     * page, which is the request Google shapes hardest, and a shaped response
     * can hold this call open for the better part of a minute. Worth waiting
     * out when the alternative is silence; not worth paying for every track.
     *
     * Driven through [StreamExtractor][org.schabi.newpipe.extractor.stream.StreamExtractor]
     * directly rather than through `StreamInfo.getInfo`, which is the obvious
     * call and the expensive one. `getInfo` assembles everything a video page
     * has — it drives forty-odd extractor methods, among them `getVideoStreams`
     * and `getVideoOnlyStreams`, and YouTube answers those with twenty to
     * thirty formats whose `n` parameter each has to be transformed by running
     * YouTube's player JavaScript. This app then discards every one of them and
     * keeps the audio. Fetching the page and asking only for [audioStreams]
     * pays that transform four or five times instead: measured on-device at
     * 49.8s against 2.3s for the same track over the same connection.
     */
    private suspend fun newPipeStream(
        videoId: String,
        select: (List<Pair<Int, AudioStream>>) -> AudioStream?,
    ): Stream {
        var failure: Exception? = null
        repeat(EXTRACTION_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(EXTRACTION_RETRY_MS * attempt)
            try {
                return extractStream(videoId, select)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LinkageError) {
                // Not a failed extraction — a method or class the extractor was
                // compiled against that this OS version does not have, which is
                // the same answer every time and so is not worth the remaining
                // attempts. It reaches here as an Error rather than an Exception,
                // and an Error let past this point does not fail the track: it
                // unwinds through ExoPlayer's loader thread, where nothing is
                // catching it, and takes the process with it. That is what a
                // NoSuchMethodError out of NewPipe's URL codec did on every
                // Android below 13 — see the note in the vendored
                // `org.schabi.newpipe.extractor.utils.Utils`. Reported as an
                // Exception so the layers above treat it as the load failure it
                // is, with the type name kept because the message alone ("No
                // static method ...") reads like nothing.
                throw IOException("Extractor cannot run on this device: $e", e)
            } catch (e: Exception) {
                // A bot challenge is not worth three watch-page attempts: it
                // reads the same on every extraction and belongs to the
                // network. Handed straight to the caller, which stops instead
                // of walking the queue.
                if (e.isSignInConfirmNotBot()) {
                    TrackLog.w(TAG, "extraction hit YouTube's bot check for $videoId")
                    throw e
                }
                // A verdict about the content, not about this minute. There was
                // no classification here at all, so the most expensive retry in
                // the app was spent on the one class of failure that cannot
                // benefit from it: an age-restricted track threw
                // AgeRestrictedContentException, which extends
                // ContentNotAvailableException extends ParsingException extends
                // Exception, landed in this clause, and was granted all three
                // attempts with 1s and 2s backoffs — each one re-fetching the
                // watch page and holding [extractionGate] against every other
                // resolve in the process while it did. Three identical refusals
                // per walk, and the walk itself repeated. Named and rethrown on
                // the first one instead.
                permanentReason(e)?.let { reason ->
                    TrackLog.w(TAG, "extraction will not succeed for $videoId: $reason")
                    throw e
                }
                // Worth another go rather than worth giving up on: the common
                // failure here is a shaped or cut-off watch page, which is a
                // fact about this minute rather than about the track, and this
                // is the last thing standing between the listener and silence.
                TrackLog.w(
                    TAG,
                    "extraction attempt ${attempt + 1} of $EXTRACTION_ATTEMPTS failed for $videoId: ${e.message}",
                )
                failure = e
            }
        }
        throw failure ?: IllegalStateException("노래 사용 불가: 오디오 스트림 없음")
    }

    /**
     * Whether [url] is a window onto a live broadcast. googlevideo marks those
     * with `live=1` and `source=yt_live_broadcast`; a finished video has neither.
     */
    fun isLiveUrl(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.queryParameter("live") == "1" ||
            parsed.queryParameter("source") == "yt_live_broadcast"
    }

    /**
     * The HLS playlist of a live broadcast, or null when [videoId] is not live
     * or has none. Media3 plays it through `HlsMediaSource` — the `.m3u8` ending
     * is what [com.music.bitchord.playback.StreamContainer.manifestMimeOf] reads.
     */
    private suspend fun liveHlsStream(videoId: String): Stream? = try {
        extractionGate.withLock {
            withContext(Dispatchers.IO) {
                val extractor = ServiceList.YouTube.getStreamExtractor(
                    "https://www.youtube.com/watch?v=$videoId",
                )
                extractor.fetchPage()
                val live = extractor.streamType == StreamType.LIVE_STREAM ||
                    extractor.streamType == StreamType.AUDIO_LIVE_STREAM
                extractor.hlsUrl.takeIf { live && it.isNotBlank() }?.let {
                    TrackLog.d(TAG, "live stream $videoId served from its HLS playlist")
                    Stream(url = it, kbps = 0, mimeType = "application/x-mpegURL")
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        TrackLog.w(TAG, "live HLS lookup failed for $videoId: ${e.message}")
        null
    }

    /**
     * Why [e] means "never", or null if it only means "not just now".
     *
     * The distinction is the difference between one failed track and a request
     * storm, and it is not available from the exception hierarchy: NewPipe files
     * a takedown, a region block and a truncated watch page under the same
     * [ParsingException] ancestry, so a `catch (e: Exception)` treats "this
     * video does not exist" exactly like "the page arrived cut in half". Every
     * retry in this app sat downstream of that conflation.
     *
     * Kept as a message rather than a boolean because the message is what the
     * listener eventually sees, and "This video is age-restricted" is a
     * different thing to be told than `ERROR_CODE_IO_UNSPECIFIED`.
     */
    private fun permanentReason(e: Throwable): String? = when (e) {
        is PermanentlyUnplayableException -> e.message ?: "이 노래는 재생할 수 없습니다"
        // The whole reason this function exists — see [newPipeStream].
        is AgeRestrictedContentException ->
            if (Innertube.cookie == null) {
                "연령 제한 노래입니다. 재생하려면 YouTube에 로그인하십시오."
            } else {
                "YouTube가 이 앱에 연령 제한 노래를 제공하지 않습니다."
            }
        is GeographicRestrictionException -> "이 국가에서는 이용할 수 없는 노래입니다"
        is UnsupportedContentInCountryException -> "이 국가에서는 이용할 수 없는 노래입니다"
        // The direct path's own signal for this same gate. It is classified
        // only after [resolveUncached] has had its one chance to re-ask through
        // the proxy, so a configured proxy still gets to play the track.
        is SignInConfirmNotBotException -> "YouTube가 이 네트워크에서 봇 확인을 요구합니다"
        is PaidContentException -> "유료 콘텐츠 노래입니다"
        is YoutubeMusicPremiumContentException -> {
            // This is the class NewPipe throws when the web player is served
            // the Korea/no-Premium gate. Remembering it lets the rest of the
            // session use the youtube.com fallback instead of retrying a
            // refusal that will read the same on every track.
            MusicGateFallback.observePremiumFailure("YoutubeMusicPremiumContentException", MusicGateFallback.extractorRouteProxied()) // [KO] RG3-3
            "YouTube Music Premium이 필요한 노래입니다"
        }
        is PrivateContentException -> "비공개 노래입니다"
        is AccountTerminatedException -> "이 노래의 채널이 해지되었습니다"
        is SoundCloudGoPlusContentException -> "SoundCloud Go+가 필요한 노래입니다"
        // ExoPlayer and the coroutine machinery both wrap freely, and the
        // classification has to survive being wrapped or it never fires: the
        // failure that reaches [resolveUncached] arrives as whatever the last
        // layer chose to throw it as. NewPipe files a claim and a truncated
        // page under the same ancestry, and InnerTubeX's StreamResolveException
        // only carries the answer in its message, so the text is classified
        // here before the cause walk continues.
        else -> UnplayableReason.fromMessage(e.message)
            ?: e.cause?.takeIf { it !== e }?.let(::permanentReason)
    }

    /** How many times the watch page is worth asking for before giving up. */
    private const val EXTRACTION_ATTEMPTS = 3

    /** Multiplied by the attempt number, so the wait grows if the first retry doesn't take. */
    private const val EXTRACTION_RETRY_MS = 1000L

    /**
     * One extraction at a time, across the whole app.
     *
     * Extraction is not the network-bound step it looks like. Fetching the
     * watch page is the small part; the expensive part is running YouTube's
     * player JavaScript through Rhino to transform each format's `n`
     * parameter, which is CPU work on a phone against static state NewPipe
     * shares process-wide. Run concurrently it does not share out, it
     * collapses — measured on-device at 1.8s alone, 16.2s with two in flight
     * (both finishing within 35ms of each other, which is the tell), and 30.3s
     * with three. Read-ahead is what puts three or four in flight: the track
     * being waited on plus [AudioCache][com.music.bitchord.playback.AudioCache]'s
     * queue warm-up, every one of them an extraction now that no player client
     * is being served.
     *
     * So they are queued rather than raced. Serialised, three cost about two
     * seconds each in turn instead of thirty seconds each at once, and the one
     * a listener is actually waiting on is behind at most one other — see
     * `QUEUE_LOOKAHEAD`, kept at one for exactly this reason. The bound on how
     * long a single holder can keep the gate is [EXTRACTOR_TIMEOUT_SECONDS].
     */
    private val extractionGate = Mutex()

    /** Lets a test hold the gate, to check what the cover's loop does while it is busy. */
    internal val extractionGateForTest: Mutex get() = extractionGate

    private suspend fun extractStream(
        videoId: String,
        select: (List<Pair<Int, AudioStream>>) -> AudioStream?,
    ): Stream = extractionGate.withLock {
        withContext(Dispatchers.IO) {
            val waited = MonotonicClock.nowMs()
            val extractor = ServiceList.YouTube.getStreamExtractor(
                "https://www.youtube.com/watch?v=$videoId",
            )
            extractor.fetchPage()
            val candidates = extractor.audioStreams
                // Progressive only — DASH/HLS entries carry a manifest, not a URL.
                .filter {
                    !it.content.isNullOrBlank() &&
                        it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP
                }
            val stream = select(candidates.map { it.averageBitrate to it })
                ?: error("노래 사용 불가: 오디오 스트림 없음")
            TrackLog.d(
                TAG,
                "resolved $videoId via NewPipe ${stream.format?.name} @ ${stream.averageBitrate}kbps " +
                    "(extraction held the gate ${MonotonicClock.nowMs() - waited}ms)",
            )
            // stream.content is already playable, not raw: YoutubeStreamExtractor
            // resolves the signature cipher and the `n` parameter itself while
            // building audioStreams, so it is handed on as-is.
            Stream(
                url = stream.content,
                kbps = stream.averageBitrate,
                mimeType = stream.mime,
            )
        }
    }

    /** What a picture NewPipe found carries for a profile, where InnerTubeX's carry a catalog id. */
    const val NEWPIPE_VIDEO_PROFILE = "NEWPIPE"

    /**
     * [videoId]'s picture from NewPipe: a video-only stream at most [maxHeight]
     * tall, for when every client InnerTubeX may use for video has been turned
     * away.
     *
     * With SABR off, InnerTubeX can take a picture from only three clients
     * (TVHTML5_SIMPLY, WEB_REMIX and WEB_CREATOR), and YouTube can refuse all
     * three for one listener while serving the same video to anyone else. NewPipe
     * asks with clients of its own, so it is a second opinion rather than the
     * same refusal again.
     *
     * Behind [extractionGate] like the audio fallback, since both drive NewPipe's
     * player JavaScript; each of its requests is bounded by
     * [EXTRACTOR_TIMEOUT_SECONDS], so a picture can't hold up a track's audio for long.
     *
     * H.264 is preferred at a given height and AV1 avoided where anything else
     * exists: a phone without an AV1 decoder in hardware would decode it in
     * software, or not at all.
     *
     * @return null when NewPipe has no video-only stream either.
     */
    suspend fun newPipeVideo(videoId: String, maxHeight: Int): InnerTubeXResolver.VideoStream? =
        extractionGate.withLock {
            withContext(Dispatchers.IO) {
                val extractor = ServiceList.YouTube.getStreamExtractor(
                    "https://www.youtube.com/watch?v=$videoId",
                )
                extractor.fetchPage()
                val all = extractor.videoOnlyStreams.filter {
                    !it.content.isNullOrBlank() &&
                        it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP &&
                        it.height > 0
                }
                val decodable = all.filterNot { it.isAv1 }.ifEmpty { all }
                val fitting = decodable.filter { it.height <= maxHeight }
                    .ifEmpty { decodable.minByOrNull { it.height }?.let(::listOf).orEmpty() }
                val pick = fitting.maxWithOrNull(
                    compareBy<NewPipeVideoStream>({ it.height }, { it.isH264 }, { it.bitrate }),
                ) ?: return@withContext null
                val url = pick.content
                TrackLog.d(
                    TAG,
                    "NewPipe picture for $videoId: ${pick.width}x${pick.height} ${pick.codec} " +
                        "(${all.size} video-only streams)",
                    about = videoId,
                )
                InnerTubeXResolver.VideoStream(
                    videoId = videoId,
                    url = url,
                    width = pick.width,
                    height = pick.height,
                    mimeType = pick.format?.mimeType.orEmpty(),
                    headers = PlayerClient.forStreamUrl(url).mediaHeaders(),
                    heights = all.map { it.height }.distinct().sortedDescending(),
                    profileId = NEWPIPE_VIDEO_PROFILE,
                )
            }
        }

    private val NewPipeVideoStream.isH264: Boolean get() = codec?.startsWith("avc1") == true
    private val NewPipeVideoStream.isAv1: Boolean get() = codec?.startsWith("av01") == true

    /**
     * The container, which is all NewPipe's mime type reports.
     *
     * `MediaFormat.WEBMA_OPUS` — what YouTube's Opus arrives as — carries the
     * mime type `audio/webm`, identical to the Vorbis-in-WebM entry beside it.
     * Accurate about the bytes, and useless for telling the codec apart, which
     * is what [isM4a] is asked of the format for instead.
     */
    private val AudioStream.mime: String get() = format?.mimeType.orEmpty()

    /**
     * Whether these bytes are AAC in MP4, asked of the format rather than its
     * name.
     *
     * The name would in fact do here — `MediaFormat.M4A` reports `audio/mp4`,
     * the same thing the player endpoint calls it — but the enum is what
     * actually carries the answer, and the sibling case is a standing warning
     * against reading these mime types as codecs: the format that means Opus
     * says `audio/webm`, so a download demanding Opus by name concluded the
     * track hadn't any and fell through, while playback took the very same
     * stream and played it as Opus.
     */
    private val AudioStream.isM4a: Boolean
        get() = format == MediaFormat.M4A

    private val AudioStream.isWebmOpus: Boolean
        get() = format == MediaFormat.WEBMA_OPUS

    // ---- Video for the moving cover -------------------------------------------

    /** A video-only rendition of an upload, for a muted loop in the cover's place. */
    class VideoLoop(val url: String, val durationMs: Long, val expiresAtMs: Long)

    private val videoLoops = ConcurrentHashMap<String, VideoLoop>()

    /**
     * A video-only stream of [videoId] no taller than [maxHeight] — H.264 first,
     * which every decoder takes and seeks in cheaply, then VP9, then AV1 — or
     * null when there is none to be had. Asked of NewPipe, which hands back
     * URLs already deciphered; playback's own resolver asks only for audio.
     * Kept until shortly before the URL expires.
     */
    suspend fun videoLoop(videoId: String, maxHeight: Int = 480): VideoLoop? {
        val now = System.currentTimeMillis()
        videoLoops[videoId]?.let { if (it.expiresAtMs - now > LOOP_MARGIN_MS) return it }
        // The gate is shared with playback's own extraction, which a listener
        // may be waiting on: a cover's loop only takes it when it is free,
        // never queues in front of a track trying to start. A busy gate is
        // therefore the answer, not a reason to wait — the loop is a muted
        // decoration and comes back on the next cover.
        if (!extractionGate.tryLock()) return null
        val found = try {
            init // [KO] a cover can come before any resolve: "downloader is null" otherwise
            run {
                withContext(Dispatchers.IO) {
                    val extractor = ServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$videoId")
                    extractor.fetchPage()
                    val usable = extractor.videoOnlyStreams.filter {
                        !it.content.isNullOrBlank() &&
                            it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP &&
                            it.height in 1..maxHeight
                    }
                    val pick = usable.sortedWith(
                        compareBy<org.schabi.newpipe.extractor.stream.VideoStream>(
                            { LOOP_ITAGS.indexOf(it.itag).let { at -> if (at < 0) Int.MAX_VALUE else at } },
                            { -it.height },
                        ),
                    ).firstOrNull() ?: return@withContext null
                    val expires = pick.content.toHttpUrlOrNull()?.queryParameter("expire")?.toLongOrNull()
                        ?.times(1000) ?: (now + DEFAULT_LOOP_LIFETIME_MS)
                    TrackLog.d(TAG, "video loop for $videoId: itag ${pick.itag} ${pick.height}p")
                    VideoLoop(pick.content, extractor.length * 1000L, expires)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.w(TAG, "no video loop for $videoId: ${e.javaClass.simpleName}: ${e.message}")
            null
        } catch (e: LinkageError) {
            TrackLog.w(TAG, "no video loop for $videoId: ${e.javaClass.name}")
            null
        } finally {
            extractionGate.unlock()
        } ?: return null
        if (videoLoops.size >= 64) videoLoops.clear()
        videoLoops[videoId] = found
        return found
    }

    /** 480p and 360p: H.264, then VP9, then AV1. */
    private val LOOP_ITAGS = listOf(135, 134, 244, 243, 397, 396)
    private const val LOOP_MARGIN_MS = 20L * 60 * 1000
    private const val DEFAULT_LOOP_LIFETIME_MS = 5L * 60 * 60 * 1000

    // ---- Cache --------------------------------------------------------------

    /**
     * How many bytes the whole track is, or null if the URL doesn't say.
     *
     * Every progressive googlevideo URL carries the figure as `clen`. It is
     * worth reading from there because the alternative is an HTTP request that
     * reaches the end of the resource: a bounded range never reveals the total,
     * so read-ahead would have no way to know when it was finished. Resolving
     * is memoised, so asking costs nothing beyond the first time.
     */
    suspend fun contentLength(videoId: String): Long? =
        resolve(videoId).toHttpUrlOrNull()?.queryParameter("clen")?.toLongOrNull()

    /**
     * A cached URL, its age, and the proxy route generation that minted it.
     * [proxyGeneration] is null for a direct URL, which survives route changes.
     */
    private class Resolved(
        val url: String,
        val at: Long,
        val proxyGeneration: Long?,
        /** Whether the media fetch for this URL was minted on the ALL_YOUTUBE route. */
        val mintedOnAllScope: Boolean,
    )

    /**
     * Stream URLs already resolved, by videoId — and, since [resolve] only ever
     * stores one that has served bytes, already known good rather than merely
     * recent.
     *
     * Google issues them with several hours of validity, so the ceiling here is
     * chosen for a different reason: a URL is tied to the playback session that
     * minted it, and holding one indefinitely means a stale entry survives long
     * enough to fail a play. Twenty minutes covers a track and the seeking
     * around it while staying well inside the window where the URL is good.
     */
    private val recent = ConcurrentHashMap<String, Resolved>()

    /**
     * The last URL refused for each track, so the playback failure path can
     * ask for the same rendition again after the URL itself has been forgotten.
     * Bounded and session-scoped like [recent].
     */
    private val lastRefused = ConcurrentHashMap<String, RefusedStream>()

    private const val URL_TTL_MS = 20 * 60 * 1000L

    /** Enough for the queue in hand; this is a latency cache, not a store. */
    private const val MAX_REMEMBERED = 32

    private fun remember(
        videoId: String,
        url: String,
        capturedGeneration: Long? = null,
        capturedOnAllScope: Boolean? = null,
    ) {
        if (recent.size >= MAX_REMEMBERED) {
            val cutoff = MonotonicClock.nowMs() - URL_TTL_MS
            recent.entries.removeAll { it.value.at < cutoff }
            if (recent.size >= MAX_REMEMBERED) recent.clear()
        }
        // A Music-only proxy URL is registered by [ProxyPlayback.markResolved]
        // and that stamp is authoritative. An ALL_YOUTUBE URL is not registered
        // there, so [ProxyPlayback.generationFor]'s ALL branch supplies the
        // live route; guarding this on [ProxyPlayback.isProxiedUrl] was the bug:
        // every retried ALL URL (rememberServed passes no capture) lost its
        // stamp and was later fetched directly, which googlevideo answers with
        // 403 because the URL is bound to the proxy's address.
        val registered = ProxyPlayback.generationFor(url)
        val stamp = ProxyPlaybackPolicy.stampFor(
            capturedGeneration = capturedGeneration,
            capturedOnAllScope = capturedOnAllScope,
            registeredGeneration = registered,
            currentAllScope = com.music.bitchord.data.net.YouTubeProxy.config.scope ==
                com.music.bitchord.data.net.ProxyScope.ALL_YOUTUBE,
        )
        recent[videoId] = Resolved(
            url = url,
            at = MonotonicClock.nowMs(),
            proxyGeneration = stamp.proxyGeneration,
            mintedOnAllScope = stamp.mintedOnAllScope,
        )
        // A URL that resolved or answered a retry is no longer described by the
        // refusal that preceded it.
        lastRefused.remove(videoId)
    }
}
