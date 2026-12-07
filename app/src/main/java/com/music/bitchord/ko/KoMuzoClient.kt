package com.music.bitchord.ko

import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.StreamFormat
import com.music.bitchord.data.sources.StreamRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * [KO] muzo (11-30): the credit-keeping half of the Muzo source, free of Android
 * so a JVM test can drive it with its own clock and fetcher.
 *
 * One lookup (`/api/v1/stream/lossless?id=`) costs one of 100 daily credits, so
 * every answer is kept: a found file on disk for [ENTRY_TTL_MS], a 404 for
 * [MISS_TTL_MS], a spent quota until the next 00:00 UTC. Nothing here polls or
 * schedules: state changes only when a walk asks.
 *
 * The key travels only as a request header — never in a URL, never in a log
 * line (see [SourceStream.toString] and `TrackLog`'s redactions).
 */
internal class KoMuzoClient(
    private val key: String,
    private val fetch: Fetch,
    private val store: Store = Store.None,
    private val now: () -> Long = System::currentTimeMillis,
    private val jitterMs: (retry: Int) -> Long = { retry -> RETRY_BASE_MS * retry + Random.nextLong(RETRY_JITTER_MS) },
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val log: (String) -> Unit = {},
    /** The low-power / metered gate a background lookup must pass. */
    private val backgroundAllowed: () -> Boolean = { true },
    /** Where a paid lookup runs, apart from the walk that asked for it. */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    /** One GET. A thrown [IOException] is a transport failure (timeout, reset), retried like a 5xx. */
    fun interface Fetch {
        suspend fun get(url: String, headers: Map<String, String>): Answer
    }

    /** [remaining] is the `X-RateLimit-Remaining` header, when the answer carried one. */
    class Answer(val code: Int, val body: String?, val remaining: Int?)

    interface Store {
        fun load(): Snapshot?
        fun save(snapshot: Snapshot)

        object None : Store {
            override fun load(): Snapshot? = null
            override fun save(snapshot: Snapshot) = Unit
        }
    }

    /** Who is asking: the row playing now may spend the reserve; nothing else may. */
    enum class Purpose(val label: String) { PLAYING("playing"), BACKGROUND("background") }

    @Serializable
    data class Entry(val url: String, val urls: List<String> = emptyList(), val at: Long = 0L) {
        /** Every origin the answer named, its own url first. */
        val origins: List<String> get() = (listOf(url) + urls).filter { it.startsWith("https://") }.distinct()
    }

    @Serializable
    data class Snapshot(
        val entries: Map<String, Entry> = emptyMap(),
        /** id -> when Muzo said it has no file (404/400). */
        val misses: Map<String, Long> = emptyMap(),
        /** Epoch ms of the 00:00 UTC before which no lookup is made (a 429, or remaining 0). */
        val spentUntil: Long = 0L,
        val remaining: Int? = null,
        val remainingAt: Long = 0L,
        val goneUrls: Map<String, Set<String>> = emptyMap(),
        val refreshedUntil: Map<String, Long> = emptyMap(),
    )

    val offered: Boolean get() = key.isNotBlank()

    private val lock = Any()
    private val saveLock = Mutex()
    @Volatile private var loaded = false
    private var snap = Snapshot()
    /** The one lookup in flight per id; walks await it, none owns it. */
    private val flights = ConcurrentHashMap<String, Deferred<Result<Entry?>>>()
    /** A 5xx / timeout after its retries: a miss for this play, not remembered on disk. */
    private val transientMiss = ConcurrentHashMap<String, Long>()
    private val issued = ConcurrentHashMap<String, MutableSet<String>>()
    /** Ids a CDN refusal already earned their one fresh lookup. */
    private val freshGranted = ConcurrentHashMap.newKeySet<String>()
    /** Ids whose fresh lookup was refused by the CDN too: not asked again this run. */
    private val dead = ConcurrentHashMap.newKeySet<String>()
    /** Ids an eligible audio row asked about this run (the source-level gate). */
    private val vouched = ConcurrentHashMap.newKeySet<String>()
    /** Ids a video row stands for this run: never served, even from the cache. */
    private val refused = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var keyRefused = false
    @Volatile private var spentLogged = 0L

    /** Whether Muzo answered 401 for the build's key this run: the source is not usable. */
    val keyWasRefused: Boolean get() = keyRefused

    /** Lookups actually sent this run; for tests and the log export. */
    @Volatile var lookups = 0
        private set

    /** Marks [id] as asked about by a row known to be an audio track. */
    fun vouch(id: String) {
        vouched += id
    }

    /** Marks [id] as a video row's: no lookup and no stream, from any path, this run. */
    fun refuse(id: String) {
        refused += id
    }

    /**
     * Whether a stream for [id] may be handed out at all: an audio row vouched
     * for it this run, or an eligible row's earlier lookup left an entry on
     * disk. A video row's id never qualifies.
     */
    suspend fun mayServe(id: String): Boolean {
        if (id in refused) return false
        if (id in vouched) return true
        ensureLoaded()
        return synchronized(lock) { snap.entries.containsKey(id) }
    }

    /**
     * The file for [id], from the cache or one lookup, or null when Muzo has
     * none to give now. Throws [IOException] when the lookup failed after its
     * retries, so the caller's cooldown counts it (only the walk that started
     * that lookup; a walk that joined it gets null, as it did under the lock).
     */
    suspend fun entry(id: String, request: StreamRequest, purpose: Purpose): Entry? {
        if (!offered || keyRefused) return null
        // Only a lossless upgrade is worth a credit; a capped or lossy ask never is.
        if (request != StreamRequest.Lossless) return null
        if (KoMuzoRow.youtubeId(id) == null || id in dead) return null
        ensureLoaded()
        if (!mayServe(id)) return null
        cached(id)?.let {
            log("muzo: cached $id")
            return it
        }
        if (blocked(id, purpose)) return null
        // The paid lookup runs in [scope], not in this walk: a walk that times
        // out or loses its race only stops waiting, and the answer it paid for
        // is still kept for the next one (review MUZO-CR-1 / QUOTA-1).
        val mine = scope.async<Result<Entry?>>(start = CoroutineStart.LAZY) {
            // Another walk may have answered while this one was getting here.
            cached(id)?.let { return@async Result.success(it) }
            if (blocked(id, purpose, quiet = true)) return@async Result.success(null)
            try {
                Result.success(ask(id))
            } catch (e: IOException) {
                Result.failure(e)
            }
        }
        val flight = flights.putIfAbsent(id, mine)
        if (flight != null) {
            mine.cancel()
        } else {
            mine.invokeOnCompletion { flights.remove(id, mine) }
        }
        // Only the walk that started the lookup counts its failure, as before.
        return (flight ?: mine).await().getOrElse { if (flight == null) throw it else null }
            ?.let { synchronized(lock) { it.withoutGoneOrigins(id) } }
    }

    /** A stream for one origin of [id]'s file, carrying the bearer the CDN needs. */
    fun streamOf(id: String, url: String, configId: String?, request: StreamRequest): SourceStream? = synchronized(lock) {
        if (id in refused || isGone(id, url)) return@synchronized null
        issued.getOrPut(url) { ConcurrentHashMap.newKeySet() }.add(id)
        SourceStream(
            url = url,
            format = StreamFormat(codec = "flac"),
            headers = mapOf(AUTHORIZATION to "Bearer $key"),
            sourceConfigId = configId,
            trackId = id,
            request = request,
        )
    }

    /** Whether [headers] carry this client's bearer. */
    fun carriesKey(headers: Map<String, String>): Boolean =
        offered && headers.any { (name, value) -> name.equals(AUTHORIZATION, ignoreCase = true) && value == "Bearer $key" }

    fun issuedIds(url: String): Set<String> = issued[url]?.toSet().orEmpty()

    fun isGone(id: String, url: String): Boolean = synchronized(lock) {
        snap.goneUrls[id]?.contains(urlHash(url)) == true
    }

    /** Retire the exact URL. A duplicate 410 must leave any replacement alone. */
    suspend fun gone(id: String, url: String): Boolean = withContext(NonCancellable) {
        ensureLoaded()
        val changed = synchronized(lock) {
            val blocked = snap.goneUrls[id].orEmpty()
            val hash = urlHash(url)
            if (hash in blocked) return@synchronized false
            val entries = if (snap.entries[id]?.origins?.contains(url) == true) {
                vouch(id)
                snap.entries - id
            } else snap.entries
            snap = snap.copy(entries = entries, goneUrls = snap.goneUrls + (id to (blocked + hash)))
            true
        }
        if (changed) persist()
        changed
    }

    private fun urlHash(url: String): String = MessageDigest.getInstance("SHA-256")
        .digest(url.toByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    /** The origin after [refusedUrl] in [id]'s cached answer, or null when none is left. No credit. */
    fun nextOrigin(id: String, refusedUrl: String): String? {
        val origins = synchronized(lock) { snap.entries[id] }?.origins ?: return null
        val at = origins.indexOf(refusedUrl)
        return if (at < 0) null else origins.asSequence().drop(at + 1).firstOrNull { !isGone(id, it) }
    }

    /**
     * A CDN answered [code] for [id]'s file. A refusal (401/403/404) drops
     * the entry and allows one fresh lookup; a second refusal parks the id for
     * this run. True when the refusal was taken.
     */
    suspend fun cdnRefused(id: String, code: Int?): Boolean {
        if (code == null || code !in CDN_REFUSALS) return false
        ensureLoaded()
        synchronized(lock) { snap = snap.copy(entries = snap.entries - id) }
        if (freshGranted.add(id)) {
            log("muzo: $id file refused HTTP $code; entry dropped, one fresh lookup allowed")
        } else {
            dead += id
            log("muzo: $id file refused HTTP $code again; not asked again this run")
        }
        persist()
        return true
    }

    private fun cached(id: String): Entry? = synchronized(lock) {
        snap.entries[id]?.takeIf { now() - it.at < ENTRY_TTL_MS }?.withoutGoneOrigins(id)
    }

    private fun Entry.withoutGoneOrigins(id: String): Entry? {
        val live = origins.filterNot { isGone(id, it) }
        return live.firstOrNull()?.let { copy(url = it, urls = live.drop(1)) }
    }

    /** The answers that stop a lookup before it is sent; logs why unless [quiet]. */
    private fun blocked(id: String, purpose: Purpose, quiet: Boolean = false): Boolean {
        // QUOTA-4: a walk that got here before another lookup's 401 does not send again.
        if (keyRefused) return true
        val t = now()
        if (synchronized(lock) { (snap.refreshedUntil[id] ?: 0) > t }) return true
        val missAt = synchronized(lock) { snap.misses[id] }
        if (missAt != null && t - missAt < MISS_TTL_MS) {
            if (!quiet) log("muzo: no file $id (remembered)")
            return true
        }
        transientMiss[id]?.let { if (t - it < TRANSIENT_MISS_MS) return true }
        val spent = synchronized(lock) { snap.spentUntil }
        if (spent > t) {
            logSpent(spent)
            return true
        }
        if (purpose == Purpose.BACKGROUND) {
            if (!backgroundAllowed()) return true
            val left = remainingToday(t)
            if (left != null && left <= RESERVE) {
                if (!quiet) log("muzo: reserve kept remaining=$left for ${purpose.label}")
                return true
            }
        }
        return false
    }

    private suspend fun ask(id: String): Entry? {
        val url = "$LOOKUP_URL?id=$id"
        var retry = 0
        var transport: IOException? = null
        while (true) {
            // QUOTA-4: a retry after a 5xx stops once any lookup was refused the key.
            if (keyRefused) return null
            val reservedUntil = synchronized(lock) {
                if (id !in snap.goneUrls) null else {
                    val t = now()
                    if ((snap.refreshedUntil[id] ?: 0) > t) return null
                    nextUtcMidnight(t).also { until ->
                        snap = snap.copy(refreshedUntil = snap.refreshedUntil + (id to until))
                    }
                }
            }
            // A URL can be retired while an ordinary lookup is backing off. Reserve before the next GET.
            if (reservedUntil != null) {
                if (!persist()) throw IOException("Muzo refresh reservation could not be saved")
                if (now() >= reservedUntil) return null
            }
            if (keyRefused) return null
            lookups++
            val answer = try {
                fetch.get(url, mapOf(KEY_HEADER to key))
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                transport = e
                null
            }
            answer?.remaining?.let(::noteRemaining)
            val code = answer?.code
            if (code != null) log("muzo: lookup $id -> $code remaining=${answer?.remaining ?: "?"}")
            when {
                code == 200 -> {
                    val parsed = parse(answer?.body)
                    val entry = synchronized(lock) {
                        parsed?.withoutGoneOrigins(id)?.also {
                            snap = snap.copy(entries = bounded(snap.entries + (id to it)) { it.at })
                        }
                    }
                    if (entry == null) {
                        transientMiss[id] = now()
                        log("muzo: lookup $id answered no usable file")
                        persist()
                        return null
                    }
                    persist()
                    return entry
                }
                code == 404 || code == 400 -> {
                    synchronized(lock) { snap = snap.copy(misses = bounded(snap.misses + (id to now())) { it }) }
                    log("muzo: no file $id (remembered)")
                    persist()
                    return null
                }
                code == 429 -> {
                    spend()
                    persist()
                    return null
                }
                code == 401 -> {
                    if (!keyRefused) {
                        keyRefused = true
                        log("muzo: key refused")
                    }
                    return null
                }
                code == null || code >= 500 -> {
                    if (reservedUntil == null && retry < MAX_RETRIES) {
                        retry++
                        pause(jitterMs(retry))
                        continue
                    }
                    transientMiss[id] = now()
                    persist()
                    // The transport fault stays the cause, so the cooldown can tell a dead network from a dead host.
                    throw IOException("Muzo lookup failed (${code?.let { "HTTP $it" } ?: "no answer"}) after $retry retries", transport.takeIf { code == null })
                }
                else -> {
                    transientMiss[id] = now()
                    persist()
                    throw IOException("Muzo lookup answered HTTP $code")
                }
            }
        }
    }

    private fun parse(body: String?): Entry? {
        val root = runCatching { JSON.parseToJsonElement(body.orEmpty()) as? JsonObject }.getOrNull() ?: return null
        val format = (root["format"] as? JsonPrimitive)?.content
        if (format != null && !format.equals("flac", ignoreCase = true)) return null
        val url = (root["url"] as? JsonPrimitive)?.content.orEmpty()
        val urls = (root["urls"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList()
        // The bearer is only ever sent over TLS: a plain-http origin is not used.
        return Entry(url, urls, now()).takeIf { it.origins.isNotEmpty() }?.let {
            if (it.url.startsWith("https://")) it else it.copy(url = it.origins.first())
        }
    }

    private fun noteRemaining(remaining: Int) {
        val t = now()
        synchronized(lock) { snap = snap.copy(remaining = remaining, remainingAt = t) }
        if (remaining <= 0) spend()
    }

    private fun spend() {
        val until = nextUtcMidnight(now())
        synchronized(lock) { snap = snap.copy(spentUntil = maxOf(snap.spentUntil, until)) }
        logSpent(until)
    }

    private fun logSpent(until: Long) {
        if (spentLogged == until) return
        spentLogged = until
        log("muzo: quota spent until ${Instant.ofEpochMilli(until)}")
    }

    /** The last remaining count, if it was read on the current UTC day. */
    private fun remainingToday(t: Long): Int? = synchronized(lock) {
        snap.remaining?.takeIf { snap.remainingAt / DAY_MS == t / DAY_MS }
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        val read = withContext(Dispatchers.IO) { runCatching { store.load() }.getOrNull() }
        synchronized(lock) {
            if (loaded) return
            snap = read?.pruned(now()) ?: Snapshot()
            loaded = true
        }
    }

    private suspend fun persist(): Boolean =
        saveLock.withLock {
            val copy = synchronized(lock) { snap.pruned(now()).also { snap = it } }
            withContext(Dispatchers.IO) { runCatching { store.save(copy) }.isSuccess }
        }

    private fun Snapshot.pruned(t: Long) = copy(
        entries = bounded(entries.filterValues { t - it.at < ENTRY_TTL_MS }) { it.at },
        misses = bounded(misses.filterValues { t - it < MISS_TTL_MS }) { it },
        refreshedUntil = refreshedUntil.filterValues { it > t },
    )

    private fun <V> bounded(map: Map<String, V>, at: (V) -> Long): Map<String, V> =
        if (map.size <= MAX_ENTRIES) map
        else map.entries.sortedByDescending { at(it.value) }.take(MAX_ENTRIES).associate { it.key to it.value }

    companion object {
        const val LOOKUP_URL = "https://data.kouzu.in/api/v1/stream/lossless"
        const val KEY_HEADER = "X-API-Key"
        const val AUTHORIZATION = "Authorization"
        const val MAX_RETRIES = 2
        const val RESERVE = 30
        const val MAX_ENTRIES = 500
        const val DAY_MS = 24 * 60 * 60 * 1000L
        const val ENTRY_TTL_MS = 7 * DAY_MS
        const val MISS_TTL_MS = 7 * DAY_MS
        const val TRANSIENT_MISS_MS = 10 * 60 * 1000L
        private const val RETRY_BASE_MS = 400L
        private const val RETRY_JITTER_MS = 800L
        private val CDN_REFUSALS = setOf(401, 403, 404)
        private val JSON = Json { ignoreUnknownKeys = true }

        fun nextUtcMidnight(t: Long): Long = (t / DAY_MS + 1) * DAY_MS
    }
}
