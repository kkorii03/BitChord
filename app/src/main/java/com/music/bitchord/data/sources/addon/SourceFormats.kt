package com.music.bitchord.data.sources.addon

import com.music.bitchord.BuildConfig
import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.sources.readBounded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/**
 * What kind of thing is on the end of a URL somebody pasted.
 *
 * The screen used to assume: whatever you typed was an addon whose manifest sat
 * at `/manifest.json`, and if it wasn't you got "that URL answered, but not
 * with an addon manifest" — true, unhelpful, and identical for a JSON file that
 * was simply a different *kind* of index. People paste all sorts of links at a
 * box that says "link".
 *
 * Two ideas run through this file. The first is that a manifest is a
 * *description* of an addon and the endpoints are the addon — so a missing or
 * oddly-named manifest is not a reason to refuse anything, and the last thing
 * tried is always "does `/search` actually answer". The second is that a
 * refusal should say what was found, not just that it wasn't wanted.
 */
sealed interface DetectedFormat {

    /**
     * An addon server — this app's own protocol. See [AddonClient].
     *
     * [manifest] may be one the addon published or one synthesised from a
     * working `/search`; nothing downstream depends on which, because
     * everything that reads it treats every field as optional.
     */
    data class Addon(val manifest: AddonManifest, val baseUrl: String) : DetectedFormat

    /**
     * A module index: JS plugins listed under `category:*` keys, run in the
     * QuickJS sandbox. See [ModuleIndex][com.music.bitchord.data.sources.module.ModuleIndex].
     */
    data class ModuleIndex(val moduleCount: Int, val url: String) : DetectedFormat

    /** Recognised, and not something this app can play. [reason] is shown to the user. */
    data class Unsupported(val reason: String) : DetectedFormat
}

/**
 * When this build blocks cleartext (see cleartextPermitted), accepting an `http://`
 * addon would only fail later as a generic "nothing answered". Say what is
 * actually wrong instead.
 */
internal fun cleartextAddonRefusal(url: String, cleartextAllowed: Boolean): String? {
    val parsed = url.toHttpUrlOrNull() ?: return null
    if (!cleartextAllowed && parsed.scheme == "http") {
        // [KO] shown on the sources screen, so in Korean like the other refusals here.
        // up111: upstream 1.11 lets plain HTTP through for an addon on this
        // phone or the local network, so the refusal says so.
        return "애드온 주소는 HTTPS여야 합니다. 일반 HTTP는 이 휴대폰이나 로컬 네트워크(예: 192.168.x.x)에 있는 애드온에서만 작동합니다"
    }
    return null
}

private const val MAX_INDEX_BYTES = 4L * 1024 * 1024

object SourceFormats {

    /**
     * What a link that answers with a web page, or with a JSON document that is
     * not a search answer, is told. Kept here so the identify pass, the health
     * row and the sources screen all say the same sentence.
     */
    const val NOT_ADDON_URL =
        "애드온 주소가 아닙니다. 웹페이지 주소 대신 애드온 서버 주소(manifest.json 이 있는 주소)를 넣으십시오."

    /** A repository page is a different mistake from an arbitrary web page. */
    const val REPOSITORY_URL =
        "저장소 페이지 주소입니다. 안내(README)에 있는 애드온 서버 주소를 넣으십시오."

    private const val NOT_JSON = "이 주소는 JSON을 반환하지 않았습니다"

    private const val TAG = "BitChord"

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
    }

    /**
     * Fetches [rawUrl], works out what it is, and falls back to asking the
     * server directly when no document settles it.
     *
     * Three passes, cheapest first:
     *
     *  1. **The link as given**, when it names a `.json` document. That is the
     *     whole point of accepting any JSON link, and appending `/manifest.json`
     *     to a document would ask for a path that cannot exist.
     *  2. **`{base}/manifest.json`**, the conventional location — tried second
     *     for a `.json` link and first for anything else, since a bare address
     *     is an addon's root.
     *  3. **`{base}/search`**, which is not a document at all but the addon
     *     answering for itself. This is what makes a manifest optional: an
     *     addon that never published one, or published it somewhere nothing
     *     guessed, still works, and there is no honest reason to turn it away
     *     over a missing description of something that demonstrably functions.
     */
    suspend fun identify(rawUrl: String): Result<DetectedFormat> = withContext(Dispatchers.IO) {
        val url = AddonUrlCodec.resolve(rawUrl).trim().trimEnd('/')
        if (url.toHttpUrlOrNull() == null) {
            return@withContext Result.success(
                DetectedFormat.Unsupported("BitChord가 열 수 있는 웹 주소가 아닙니다"),
            )
        }
        cleartextAddonRefusal(url, cleartextAllowed = com.music.bitchord.data.sources.cleartextPermitted(url))?.let { refusal ->
            return@withContext Result.success(DetectedFormat.Unsupported(refusal))
        }

        // A repository page is never an addon, and probing it only spends the
        // host's rate limit on an HTML search page. Said before any request so
        // the refusal names the mistake the user actually made.
        repositoryReason(url)?.let {
            return@withContext Result.success(DetectedFormat.Unsupported(it))
        }

        val base = AddonClient.normalizeBase(url)
        val isDocument = url.substringBefore('?').endsWith(".json", ignoreCase = true)
        val attempts = if (isDocument) {
            listOf(url, AddonClient.manifestUrl(base))
        } else {
            listOf(AddonClient.manifestUrl(url), url)
        }

        var lastFailure: Throwable? = null
        var firstUnsupported: DetectedFormat.Unsupported? = null

        for (attempt in attempts) {
            val body = fetch(attempt).getOrElse { failure ->
                lastFailure = failure
                continue
            }
            when (val found = detect(body, attempt)) {
                is DetectedFormat.Unsupported -> firstUnsupported = firstUnsupported ?: found
                else -> return@withContext Result.success(found)
            }
        }

        // Nothing readable was published. Ask the endpoints instead — this is
        // the pass that lets an addon with no manifest be added at all.
        val probed = AddonClient(base).probeSearch()
        if (probed.isSuccess) {
            TrackLog.d(TAG, "identify(${AddonClient.redact(base)}) — no manifest, but /search answered")
            return@withContext Result.success(
                DetectedFormat.Addon(manifest = synthesised(base), baseUrl = base),
            )
        }

        // An HTML answer is a web page, not an addon, even when its status code
        // was 200. The same is true of the URL itself when it was not JSON:
        // saying "that was not JSON" is true but leaves the user pasting the
        // same kind of link again.
        val probeFailure = probed.exceptionOrNull()
        val urlWasHtml = firstUnsupported?.reason == NOT_JSON
        if (probeFailure?.message == NOT_ADDON_URL || urlWasHtml) {
            return@withContext Result.success(DetectedFormat.Unsupported(NOT_ADDON_URL))
        }

        // Report what was actually found over the transport error from a URL
        // the user never typed.
        firstUnsupported?.let { return@withContext Result.success(it) }
        Result.failure(lastFailure ?: AddonUnavailable("이 주소에서 응답이 없습니다"))
    }

    /**
     * The repository-page refusal for [rawUrl], or null when the host is not a
     * code host. An addon may be hosted on GitHub Pages, which is a different
     * host and still works; only the repository page itself is refused.
     *
     * A raw document is not the repository page: `/owner/repo/raw/...` and
     * GitLab's `/owner/repo/-/raw/...` return file contents, so a JSON index
     * served from there is still allowed through to [identify]'s normal
     * document pass.
     */
    fun repositoryReason(rawUrl: String): String? {
        val url = rawUrl.trim().toHttpUrlOrNull() ?: return null
        val host = url.host.lowercase()
        val isGitLab = host == "gitlab.com" || host == "www.gitlab.com"
        if (host != "github.com" && host != "www.github.com" && !isGitLab) return null
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        if (segments.size < 2) return null
        val rawDocument = if (isGitLab) {
            // A project can sit in nested groups (`/group/sub/repo/-/raw/...`),
            // so the `-/raw` marker is looked for anywhere after the owner.
            (segments.size >= 3 && segments[2].equals("raw", ignoreCase = true)) ||
                segments.drop(2).zipWithNext().any { (dash, raw) ->
                    dash == "-" && raw.equals("raw", ignoreCase = true)
                }
        } else {
            segments.size >= 3 && segments[2].equals("raw", ignoreCase = true)
        }
        return if (rawDocument) null else REPOSITORY_URL
    }

    /**
     * Which format [body] is, decided on its shape alone.
     *
     * Kept pure and separate from the fetching so every branch below is a test
     * against a real payload rather than a live server. Order matters: several
     * of these formats are objects with an array in them, and a looser test
     * would swallow the ones beneath it.
     */
    fun detect(body: String, url: String = ""): DetectedFormat {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull()
            ?: return DetectedFormat.Unsupported(NOT_JSON)

        val obj = root as? JsonObject
            ?: return DetectedFormat.Unsupported(
                "이 JSON은 배열입니다. BitChord는 객체 형식만 읽을 수 있습니다",
            )

        // 1. A module index: JS plugins filed under "category:*" keys. First
        //    because its marker is unmistakable and belongs to no other format.
        if (obj.keys.any { it.startsWith("category:") }) {
            val modules = runCatching {
                com.music.bitchord.data.sources.module.ModuleIndex.parseModules(json, body)
            }.getOrDefault(emptyList())
            return if (modules.isEmpty()) {
                DetectedFormat.Unsupported("모듈 인덱스에 모듈이 없습니다")
            } else {
                DetectedFormat.ModuleIndex(modules.size, url)
            }
        }

        // 2. An addon manifest. Recognised by `resources`, or failing that by
        //    the id/name/version trio every manifest carries — a manifest that
        //    omits `resources` is under-described, not disqualified, and what
        //    it can actually do is settled by asking rather than by reading.
        val looksLikeManifest = obj["resources"] is JsonArray ||
            (obj.containsKey("id") && (obj.containsKey("name") || obj.containsKey("version")))
        if (looksLikeManifest) {
            val manifest = runCatching { json.decodeFromJsonElement(AddonManifest.serializer(), obj) }
                .getOrNull()
                ?: return DetectedFormat.Unsupported("애드온 매니페스트처럼 보이지만 읽을 수 없습니다")

            // The one thing genuinely required. Everything this app does with
            // an addon starts by asking it for a track by name, so an addon
            // that cannot be searched has nothing to offer — where one that
            // cannot `stream` may still work, since a search row is allowed to
            // carry its own URL. Only enforced when the addon actually said
            // what it does; silence is not a claim to refuse over.
            if (manifest.resources.isNotEmpty() && !manifest.declares("search")) {
                val declared = manifest.resources.joinToString(", ")
                return DetectedFormat.Unsupported(
                    "This addon declares $declared — BitChord needs search",
                )
            }
            return DetectedFormat.Addon(manifest, AddonClient.normalizeBase(url))
        }

        // 3. Recognisably an index of *something*, just not one of ours. Worth
        //    separating from "no idea": it says the link was the right sort of
        //    thing and this is the wrong app for it, rather than sending
        //    someone hunting for a typo in a URL that is perfectly correct.
        val listKey = obj.entries
            .firstOrNull { it.value is JsonArray && (it.value as JsonArray).isNotEmpty() }?.key
        if (listKey != null) {
            return DetectedFormat.Unsupported(
                "That JSON lists \"$listKey\", which is not a format BitChord reads",
            )
        }

        val keys = obj.keys.take(4).joinToString(", ").ifBlank { "nothing" }
        return DetectedFormat.Unsupported("Unrecognised JSON — it holds $keys")
    }

    /**
     * A stand-in for an addon that answered but never described itself.
     *
     * Named for its host, which is the only thing known about it, and declaring
     * the two resources it has just demonstrated it has. The sources screen
     * shows this until the addon publishes something better.
     */
    private fun synthesised(base: String) = AddonManifest(
        id = base,
        name = base.toHttpUrlOrNull()?.host.orEmpty().ifBlank { base },
        resources = listOf("search", "stream"),
    )

    /** One GET, as plain as it gets: this runs before anything is configured. */
    private suspend fun fetch(url: String): Result<String> = runCatching {
        val request = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "BitChord/v${com.music.bitchord.BuildConfig.VERSION_NAME}")
            .build()
        Http.transportClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                if (response.code >= 500) throw AddonUnavailable("HTTP ${response.code}")
                throw AddonException("HTTP ${response.code}")
            }
            val body = response.body ?: throw AddonException("Empty response")
            val bytes = body.byteStream().use { readBounded(it, MAX_INDEX_BYTES) }
            bytes.toString(Charsets.UTF_8).takeIf { it.isNotBlank() }
                ?: throw AddonException("Empty response")
        }
    }.onFailure {
        TrackLog.d(TAG, "identify(${AddonClient.redact(url)}) failed: ${it.message}")
    }
}
