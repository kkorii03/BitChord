package com.music.bitchord.ko

import com.music.bitchord.data.MonotonicClock
import com.music.bitchord.data.TrackLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * [KO] vis1217: a PO token YouTube stopped honouring, seen as a media 403 past
 * the first MiB on a URL that carries one (`pot=`).
 *
 * vc247 log 12-17 14:55-15:23: every YouTube stream, direct and proxy, was
 * refused that way (126 `probe REFUSED: HTTP 403 ... range=bytes=1048576-...
 * pot=true`) while fresh tokens kept being minted on the same BotGuard page,
 * and each video row was skipped and remembered for 10 minutes as "not
 * available in this country". At 15:23:29 a NewPipe bot check refreshed the
 * visitor id (StreamResolver.noteBotChallenge), the next mint recreated the
 * page for the new visitor (`creating page (forceRecreate=false,
 * reason=session)`), and every track played again. Nothing tied the 403 itself
 * to that recovery.
 *
 * [recover] does the same refresh on the 403 itself. The page follows the
 * visitor on its own: PoTokenGenerator recreates it when the visitor id it is
 * asked for changes, and its result cache is keyed by that id. Event-driven
 * only (no timer); at most one refresh per [COOLDOWN_MS] for the whole app;
 * each walk re-asks once ([StreamResolver] keeps that flag).
 *
 * A 403 at the first byte or on a URL without `pot` is not this signal: a
 * `__nopo` URL is refused past the first MiB by design.
 */
object KoStalePoSession {
    private const val TAG = "BitChord"

    /** At most one visitor refresh per this long, app-wide. */
    const val COOLDOWN_MS = 3L * 60 * 1000

    /** The refresh is one small request; a slow one must not eat the start budget. */
    const val REFRESH_TIMEOUT_MS = 3_000L

    private const val FIRST_MIB = 1024L * 1024
    private const val MAX_REMEMBERED = 64

    enum class Decision {
        /** The visitor already changed since this URL was minted: just ask again. */
        RETRY,

        /** Refresh the visitor id, then ask again. */
        REFRESH,

        /** The fresh visitor itself was refused: an ordinary refusal. */
        SPENT,

        /** A refresh ran moments ago and did not take: leave this one, but do not judge the track. */
        COOLDOWN,
    }

    /** True for HTTP 403 on a ranged read that starts past the first MiB of a `pot=` URL. */
    fun isTokenRefusal(code: Int, range: String, url: String): Boolean {
        if (code != 403) return false
        val start = range.removePrefix("bytes=").substringBefore('-').toLongOrNull() ?: return false
        if (start < FIRST_MIB) return false
        return url.toHttpUrlOrNull()?.queryParameter("pot") != null
    }

    /** What to do about a token refusal of a URL minted with [used] while [current] is the visitor now. */
    fun decide(used: String?, current: String?, lastFresh: String?, lastRefreshAtMs: Long?, nowMs: Long): Decision = when {
        current != null && current != used -> Decision.RETRY
        lastRefreshAtMs != null && nowMs - lastRefreshAtMs < COOLDOWN_MS ->
            if (used != null && used == lastFresh) Decision.SPENT else Decision.COOLDOWN
        else -> Decision.REFRESH
    }

    private val lock = Mutex()
    @Volatile private var lastRefreshAtMs: Long? = null
    @Volatile private var lastFresh: String? = null
    private val held = ConcurrentHashMap<String, Long>()

    /**
     * Called once per walk on a token refusal of a URL minted with [used].
     * Returns true when the walk should ask again (the visitor is now different).
     * Single-flight: a second walk refused with the same visitor waits for the
     * first one's refresh and then just re-asks.
     */
    suspend fun recover(
        videoId: String,
        used: String?,
        current: () -> String?,
        refresh: suspend () -> String?,
    ): Boolean = lock.withLock {
        val now = MonotonicClock.nowMs()
        when (decide(used, current(), lastFresh, lastRefreshAtMs, now)) {
            Decision.RETRY -> {
                held.remove(videoId)
                TrackLog.w(TAG, "potoken: $videoId was refused at 1MiB with an older visitor; asking again with the fresh one", about = videoId)
                true
            }
            Decision.SPENT -> {
                held.remove(videoId)
                TrackLog.w(TAG, "potoken: $videoId refused at 1MiB with the fresh visitor too; not refreshing again", about = videoId)
                false
            }
            Decision.COOLDOWN -> {
                hold(videoId, now)
                TrackLog.w(TAG, "potoken: stale session skipped for $videoId; a refresh ran under ${COOLDOWN_MS / 60_000} min ago", about = videoId)
                false
            }
            Decision.REFRESH -> {
                lastRefreshAtMs = now
                val fresh = try {
                    withTimeoutOrNull(REFRESH_TIMEOUT_MS) { refresh() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    TrackLog.w(TAG, "potoken: visitor refresh failed: ${e.message}", about = videoId)
                    null
                }
                if (fresh != null && fresh != used) {
                    lastFresh = fresh
                    held.remove(videoId)
                    TrackLog.w(TAG, "potoken: stale session after 403 at 1MiB -> fresh visitor + page ($videoId)", about = videoId)
                    true
                } else {
                    hold(videoId, now)
                    TrackLog.w(TAG, "potoken: stale session after 403 at 1MiB, but no fresh visitor came; $videoId not judged", about = videoId)
                    false
                }
            }
        }
    }

    private fun hold(videoId: String, now: Long) {
        if (held.size >= MAX_REMEMBERED) held.clear()
        held[videoId] = now
    }

    /**
     * True when [videoId]'s last token refusal could not get its fresh-session
     * retry: its refusal must not become the 10-minute "country" verdict.
     */
    fun verdictHeld(videoId: String): Boolean {
        val at = held[videoId] ?: return false
        return MonotonicClock.nowMs() - at < COOLDOWN_MS
    }

    /** Tests only. */
    internal fun resetForTest() {
        lastRefreshAtMs = null
        lastFresh = null
        held.clear()
    }
}
