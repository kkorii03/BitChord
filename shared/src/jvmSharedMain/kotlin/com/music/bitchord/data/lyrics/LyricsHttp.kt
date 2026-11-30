package com.music.bitchord.data.lyrics

import com.music.bitchord.data.Http
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Shared plumbing for the lyric providers.
 *
 * They are all raced against each other by [LyricsRepository], so a provider
 * that hangs holds up the whole lookup. [LYRICS_TIMEOUT_SECONDS] is deliberately
 * far shorter than [Http]'s stream-oriented timeouts: a lyric that arrives
 * after the second chorus is of no use to anyone, and the fallbacks behind it
 * are the better answer.
 */
private const val LYRICS_TIMEOUT_SECONDS = 6L

internal const val LYRICS_AGENT = "BitChord (https://github.com/bitchord)"

val lyricsJson = Json { ignoreUnknownKeys = true; isLenient = true }

private val client by lazy {
    // Derived from the shared client, so the connection pool and DNS stay
    // common — only the deadline differs.
    Http.client.newBuilder()
        .callTimeout(LYRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .connectTimeout(3, TimeUnit.SECONDS)
        .build()
}

/** Body of a successful GET, or null for any failure at all. */
internal fun lyricsGet(url: String): String? = runCatching {
    val request = Request.Builder().url(url)
        .header("User-Agent", LYRICS_AGENT)
        .header("Accept", "application/json")
        .build()
    client.newCall(request).execute().use { response ->
        if (response.isSuccessful) response.body?.string() else null
    }
}.getOrNull()

/**
 * [KO] [lyricsGet], except that a definite "not there" (404, 410) is an empty
 * body instead of null. A caller that remembers misses may remember that one;
 * a timeout or an offline radio says nothing about the document.
 */
internal fun lyricsGetOrAbsent(url: String): String? = runCatching {
    val request = Request.Builder().url(url)
        .header("User-Agent", LYRICS_AGENT)
        .header("Accept", "application/json")
        .build()
    client.newCall(request).execute().use { response ->
        when {
            response.isSuccessful -> response.body?.string()
            response.code == 404 || response.code == 410 -> ""
            else -> null
        }
    }
}.getOrNull()

/** Body of a successful form POST, or null for any failure at all. */
internal fun lyricsPostForm(url: String, form: String): String? = runCatching {
    val request = Request.Builder().url(url)
        .header("User-Agent", LYRICS_AGENT)
        .header("Accept", "*/*")
        .post(form.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
        .build()
    client.newCall(request).execute().use { response ->
        if (response.isSuccessful) response.body?.string() else null
    }
}.getOrNull()

/**
 * [lyricsGet] with the headers a service's own web page sends — the Korean
 * services answer their web player's requests, so the request looks like one
 * of those: a browser agent, the page as referer, nothing signed.
 */
internal fun lyricsGetAsBrowser(url: String, referer: String, accept: String = "application/json"): String? = runCatching {
    val request = Request.Builder().url(url)
        .header("User-Agent", BROWSER_AGENT)
        .header("Accept", accept)
        .header("Accept-Language", "ko-KR,ko;q=0.9")
        .header("Referer", referer)
        .build()
    client.newCall(request).execute().use { response ->
        if (response.isSuccessful) response.body?.string() else null
    }
}.getOrNull()

private const val BROWSER_AGENT =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0 Mobile Safari/537.36"
