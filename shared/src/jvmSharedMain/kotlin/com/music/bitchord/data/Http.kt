package com.music.bitchord.data

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.buffer
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * One shared OkHttp transport for the whole app, with a WebDAV-authenticated
 * wrapper for the configured WebDAV server. Both clients share the dispatcher,
 * connection pool and DNS. Callers talking to third-party source endpoints use
 * [transportClient], so a hostname match cannot attach the WebDAV credential.
 *
 * Sharing matters: googlevideo binds a stream URL to the connection context of
 * the `player` request that minted it. If Innertube and ExoPlayer used
 * separate HTTP stacks they could resolve to different addresses (v4 vs v6)
 * and the media fetch would come back 403. Sharing the transport keeps DNS,
 * address family and connection pooling identical for both.
 *
 * That sharing has a cost the defaults don't budget for. Every request the
 * app makes — [Innertube]'s player/browse calls, NewPipe's own signature and
 * `next`-endpoint fetches, [ChunkedDataSource][com.music.bitchord.playback.ChunkedDataSource]
 * and [AudioCache][com.music.bitchord.playback.AudioCache]'s multi-megabyte
 * chunk downloads, and every [StreamResolver] probe — funnels through this
 * transport, and OkHttp's stock [Dispatcher] allows only 5 requests in
 * flight to a single host at a time. A track streaming while its successor
 * pre-caches is two or three of those requests already; a resolve running
 * alongside them queues behind whichever is occupying the rest — invisibly,
 * since a request stuck in OkHttp's queue and a slow server both just look
 * like a request that took several extra seconds. Sized well past anything
 * this app actually drives concurrently, so the queue is never the reason a
 * request was slow.
 */
object Http {

    /** Puts IPv4 ahead of IPv6 without dropping either family. */
    internal fun ipv4First(addresses: List<InetAddress>): List<InetAddress> {
        val (ipv4, ipv6) = addresses.partition { it is Inet4Address }
        return ipv4 + ipv6
    }

    // ---- Temporary data-usage instrumentation --------------------------
    //
    // Added to answer, with real numbers instead of code-reading, which of
    // this app's network callers actually account for the reported data
    // usage (issue #48): every request funnels through this one client, so
    // a network interceptor here sees every byte the app receives,
    // regardless of which subsystem asked for it. Categorised by host —
    // googlevideo.com is YouTube's own audio bytes (and StreamResolver's
    // probes, distinguishable by their small actual read against a 2MB
    // Range ask), a canvas provider's CDN is motion artwork, youtube.com /
    // youtubei is API/extraction traffic. Grep logcat for "BCDataUsage"
    // during a play session; each line is one response with its actual
    // transferred bytes and the running total for its host.
    //
    // Left in place rather than deleted — the investigation this served is
    // not the last one this app will need — but off by default: flip to
    // true only while actively measuring. Wrapping every response body in a
    // counting source and writing a log line per request is not free, and
    // paying that on every install for a question already answered is the
    // wrong trade.
    private const val USAGE_LOGGING_ENABLED = false
    private const val USAGE_TAG = "BCDataUsage"
    private val usageTotals = ConcurrentHashMap<String, AtomicLong>()

    private class CountingSource(source: Source, private val onClose: (Long) -> Unit) :
        ForwardingSource(source) {
        private var bytes = 0L
        override fun read(sink: Buffer, byteCount: Long): Long {
            val read = super.read(sink, byteCount)
            if (read > 0) bytes += read
            return read
        }
        override fun close() {
            super.close()
            onClose(bytes)
        }
    }

    private class CountedBody(
        private val delegate: ResponseBody,
        private val counted: BufferedSource,
    ) : ResponseBody() {
        override fun contentType() = delegate.contentType()
        override fun contentLength() = delegate.contentLength()
        override fun source() = counted
    }

    private val usageInterceptor = okhttp3.Interceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)
        val body = response.body
        if (body == null) {
            response
        } else {
            val host = request.url.host
            val range = request.header("Range")
            val counting = CountingSource(body.source()) { bytes ->
                val total = usageTotals.computeIfAbsent(host) { AtomicLong() }.addAndGet(bytes)
                DebugLog.d(
                    USAGE_TAG,
                    "$host ${request.method} ${request.url.encodedPath} " +
                        "range=$range status=${response.code} bytes=$bytes total[$host]=$total",
                )
            }.buffer()
            response.newBuilder().body(CountedBody(body, counting)).build()
        }
    }
    // ---- End temporary instrumentation ----------------------------------

    /**
     * Adds the WebDAV Basic credential to requests aimed at the configured
     * server, so both PROPFIND listings and ExoPlayer's media fetches (which
     * share this client via OkHttpDataSource) authenticate the same way.
     *
     * Read off [com.music.bitchord.data.webdav.WebDavAuth] rather than prefs
     * so the network layer never touches storage: AppSettings publishes here.
     */
    private val webDavInterceptor = okhttp3.Interceptor { chain ->
        val request = chain.request()
        if (request.header("Authorization") == null &&
            com.music.bitchord.data.webdav.WebDavAuth.shouldAuthorize(request.url.host)
        ) {
            val header = com.music.bitchord.data.webdav.WebDavAuth.authHeader
            if (!header.isNullOrBlank()) {
                return@Interceptor chain.proceed(
                    request.newBuilder().header("Authorization", header).build(),
                )
            }
        }
        chain.proceed(request)
    }

    /**
     * OkHttp 5 already falls back between address families, but it starts with
     * whichever address the system returns first. On a dual-stack phone that
     * is often IPv6, and a single unreachable IPv6 route then decides the whole
     * probe: [com.music.bitchord.data.innertube.StreamResolver] marks the URL
     * UNREACHABLE and the client is skipped, even though the same host has a
     * working IPv4 address. Ordering IPv4 first keeps that fallback but makes
     * the first attempt the family most mobile networks can actually reach;
     * IPv6 stays in the list as the fallback rather than being dropped.
     */
    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = ipv4First(Dns.SYSTEM.lookup(hostname))
    }

    // [KO] up1101: the WebDAV credential is no longer part of the base stack.
    // Each client below that should carry it adds [webDavInterceptor] itself;
    // [transportClient] never does (upstream 27df62c0e).
    private fun buildClient(withProxy: Boolean): OkHttpClient = OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 16 })
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        // The optional YouTube proxy, applied here because every network path
        // in the app funnels through this one client — Innertube and NewPipe
        // included, and ExoPlayer's media fetches through OkHttpDataSource.
        // Both answer from mutable state, so a settings change needs no rebuild.
        // The metadata client's own four-second connect bound (see Innertube)
        // is what keeps a dead proxy from stalling Home.
        .apply {
            if (withProxy) {
                proxySelector(com.music.bitchord.data.net.YouTubeProxy.proxySelector)
                proxyAuthenticator(com.music.bitchord.data.net.YouTubeProxy.proxyAuthenticator)
            }
        }
        .apply { if (USAGE_LOGGING_ENABLED) addNetworkInterceptor(usageInterceptor) }
        .build()

    private val baseClient: OkHttpClient = buildClient(withProxy = true)

    /**
     * Shared transport without ambient WebDAV credentials.
     *
     * Untrusted and third-party endpoints must use this client. A hostname that
     * happens to match the configured WebDAV server must not receive its Basic
     * credential just because another subsystem is making the request.
     */
    val transportClient: OkHttpClient = baseClient

    /**
     * The shared client plus the WebDAV credential for requests aimed at the
     * configured server. WebDAV listings, its media fetches and WebDAV cover
     * loads use this client; addon and module endpoints use [transportClient].
     */
    val client: OkHttpClient = baseClient.newBuilder()
        .addInterceptor(webDavInterceptor)
        .build()

    /**
     * The same stack without any proxy, for the one direct retry a request
     * makes when the proxy route is found dead.
     */
    internal val directClient: OkHttpClient = buildClient(withProxy = false).newBuilder()
        .addInterceptor(webDavInterceptor)
        .build()

    /**
     * The same stack again, with every YouTube request pinned to the proxy.
     *
     * Used only for a stream whose player request was made through the proxy:
     * googlevideo ties its URLs to that address, so the media bytes — and the
     * probe that clears them — have to leave the same way. Its own connection
     * pool is the point: a direct socket to googlevideo must never be reused
     * for a request that has to arrive from somewhere else.
     */
    val proxyMediaClient: OkHttpClient = buildClient(withProxy = false).newBuilder()
        .proxySelector(com.music.bitchord.data.net.YouTubeProxy.forceYouTubeProxySelector)
        .proxyAuthenticator(com.music.bitchord.data.net.YouTubeProxy.proxyAuthenticator)
        .addInterceptor(webDavInterceptor)
        .build()
}
