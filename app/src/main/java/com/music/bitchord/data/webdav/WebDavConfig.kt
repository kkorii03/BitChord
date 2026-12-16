package com.music.bitchord.data.webdav

import com.music.bitchord.data.model.Song
import java.util.Locale

/**
 * WebDAV music library configuration and mapping.
 *
 * A WebDAV server is treated as a remote folder of audio files: tracks are
 * listed with PROPFIND, streamed over plain HTTPS with Basic auth, and shown
 * in the same Songs / Artists / Albums view as on-device files.
 */
object WebDavConfig {

    const val BROWSE_ID = "local:webdav"

    val audioExtensions = setOf(
        "mp3", "m4a", "mp4", "flac", "ogg", "opus", "aac", "wav", "wma", "aif", "aiff",
        "webm", "3gp", "3gpp", "dsf", "dff",
    )

    /** Named as audio, but Media3 1.11 has no WMA/ASF or AIFF extractor. */
    private val unplayableContainers = setOf("wma", "aif", "aiff")

    /**
     * Containers that can hold video too. A WebDAV listing knows its
     * `getcontenttype`, so an audio-only `.mp4`/`.webm` is kept by that
     * answer whereas a file the server calls video is not. Without a content
     * type the extension is treated the conservative way, as it must be for SMB.
     */
    private val videoContainers = setOf("mp4", "webm", "3gp", "3gpp")

    fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    /**
     * When this build's network policy blocks cleartext, reject `http://`
     * explicitly with an actionable message instead of letting every request
     * fail as an unexplained connection error. See [cleartextPermitted] for
     * where `cleartextAllowed` comes from.
     */
    fun cleartextRefusal(url: String, cleartextAllowed: Boolean): String? {
        val normalized = normalizeUrl(url)
        if (!cleartextAllowed && normalized.startsWith("http://", ignoreCase = true)) {
            return "WebDAV는 HTTPS 주소가 필요합니다. 일반 HTTP는 로컬 네트워크의 서버(예: 192.168.x.x)에서만 작동합니다"
        }
        return null
    }

    fun isConfigured(url: String): Boolean {
        val normalized = normalizeUrl(url)
        if (!normalized.startsWith("http://", ignoreCase = true) &&
            !normalized.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }
        // "not a url" normalizes to "https://not a url" — only a parseable
        // host counts as configured.
        return hostOf(normalized) != null
    }

    fun basicAuthHeader(username: String, password: String): String? {
        if (username.isBlank() && password.isBlank()) return null
        val credentials = "$username:$password"
        val encoded = java.util.Base64.getEncoder()
            .encodeToString(credentials.toByteArray(Charsets.UTF_8))
        return "Basic $encoded"
    }

    fun hostOf(url: String): String? = runCatching {
        java.net.URI(normalizeUrl(url)).host?.lowercase(Locale.ROOT)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    fun isAudioFile(name: String, contentType: String? = null): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext !in audioExtensions || ext in unplayableContainers) return false
        if (contentType?.startsWith("video/", ignoreCase = true) == true) return false
        if (ext !in videoContainers) return true
        return contentType?.startsWith("audio/", ignoreCase = true) == true
    }

    /**
     * Stable track id for a remote file. Prefixed so it never collides with a
     * YouTube id, a MediaStore content URI, or a module source key.
     */
    fun idFor(fileUrl: String): String = "webdav:$fileUrl"

    fun isWebDavId(videoId: String): Boolean = videoId.startsWith("webdav:")

    /**
     * A row for a remote file. Title/artist come from the filename —
     * "Artist - Title.ext" splits, anything else is a title by an unknown
     * artist — and the parent folder names the album when there is one.
     */
    fun songFor(fileUrl: String, albumName: String? = null): Song {
        val decoded = runCatching {
            java.net.URLDecoder.decode(fileUrl.substringAfterLast('/'), "UTF-8")
        }.getOrDefault(fileUrl.substringAfterLast('/'))
        return com.music.bitchord.data.remote.RemoteSong.build(
            videoId = idFor(fileUrl),
            streamUrl = fileUrl,
            fileName = decoded,
            albumName = albumName,
            source = "WebDAV",
            browseId = BROWSE_ID,
        )
    }
}

/** Publishes the saved server's credentials to the shared HTTP client. */
fun WebDavAuth.update(url: String, username: String, password: String) =
    update(WebDavConfig.hostOf(url), WebDavConfig.basicAuthHeader(username, password))
