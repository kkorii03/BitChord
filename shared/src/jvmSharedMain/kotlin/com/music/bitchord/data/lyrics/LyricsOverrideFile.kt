package com.music.bitchord.data.lyrics

import com.music.bitchord.data.TrackLog
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The per-song lyrics overrides kept beside the app's other files.
 *
 * A downloaded track carries the lyrics it was saved with, but a later
 * re-check can find a better sheet. Rewriting the audio container to hold it
 * means reading the whole file into memory (a lossless track can be over
 * 100MB) and replacing the file while the player is reading it, which is both
 * an out-of-memory risk and a way to corrupt the one thing playing. So the
 * replacement lives here instead: a small JSON file keyed by video id, read
 * before the file's own tags and before any provider lookup.
 *
 * The lines are stored structurally rather than as LRC text so the exact line
 * list — and therefore the text key the re-check saved its sync under — comes
 * back unchanged. [Entry.source] names the provider; [Entry.kind] says whether
 * a re-check wrote the override or the listener did. The second distinction is
 * here for the future hand-edit/provider-pin feature: a `user` override must
 * not be replaced by a later automatic re-check.
 *
 * Pure on purpose — [read] and [write] take a [File] rather than a `Context`,
 * and [choose] has no I/O at all, so the format and the priority rule are
 * tested on the JVM.
 */
object LyricsOverrideFile {

    /** One small JSON object under the app's own `files` directory. */
    const val FILE_NAME = "lyrics-overrides.json"

    private const val VERSION = 1

    /** Why an override exists. */
    enum class Kind(val value: String) {
        RECHECK("recheck"),
        USER("user"),
        ;

        companion object {
            fun of(value: String?): Kind =
                entries.firstOrNull { it.value == value } ?: RECHECK
        }
    }

    /** An override as the player reads it back. */
    class Stored(
        val lines: List<LyricLine>,
        val source: LyricsSource?,
        val savedAt: Long,
        val kind: Kind,
    )

    /**
     * The first layer that has lyrics: a per-song override, then the file's
     * own tags/sidecar, then what an online provider returned.
     */
    fun <T> choose(override: T?, file: T?, online: T?): T? = override ?: file ?: online

    fun read(file: File, videoId: String): Stored? = synchronized(lock) {
        // [KO] OPT1226: a file past [MAX_CACHED_BYTES] is not held decoded, so
        // its song ids and the last few answers are kept for the same stat.
        val stat = statOf(file)
        bigIndex?.takeIf { stat != null && it.stat == stat }?.let { index ->
            if (videoId !in index.ids) return@synchronized null
            if (index.answers.containsKey(videoId)) return@synchronized index.answers[videoId]
        }
        val stored = readFile(file).songs[videoId]?.let(::storedOf)
        bigIndex?.takeIf { stat != null && it.stat == stat }?.answers?.put(videoId, stored)
        stored
    }

    private fun storedOf(entry: Entry): Stored? {
        val lines = entry.lines.map { it.toLine() }
            .takeIf { parsed -> parsed.any { it.text.isNotBlank() } }
            ?: return null
        val source = entry.source?.let(LyricsSource::fromSaved)
        return Stored(lines, source, entry.savedAt, Kind.of(entry.kind))
    }

    fun write(
        file: File,
        videoId: String,
        lines: List<LyricLine>,
        source: LyricsSource?,
        savedAt: Long = System.currentTimeMillis(),
        kind: Kind = Kind.RECHECK,
    ): Boolean = synchronized(lock) {
        if (videoId.isBlank() || lines.none { it.text.isNotBlank() }) return@synchronized false
        runCatching {
            val current = readForWrite(file)
            val songs = current.songs.toMutableMap()
            songs[videoId] = Entry(
                source = source?.name,
                savedAt = savedAt,
                kind = kind.value,
                lines = lines.map(::fromLine),
            )
            val data = Data(VERSION, songs)
            file.parentFile?.mkdirs()
            val temporary = File(file.parentFile, ".${file.name}.tmp")
            temporary.writeText(json.encodeToString(Data.serializer(), data))
            if (!temporary.renameTo(file)) {
                temporary.copyTo(file, overwrite = true)
                temporary.delete()
            }
            true
        }.getOrDefault(false).also { forget() }
    }

    fun remove(file: File, videoId: String, kind: Kind? = null): Boolean = synchronized(lock) {
        runCatching {
            val current = readFile(file)
            val entry = current.songs[videoId] ?: return@synchronized false
            // A caller cleaning up after a replaced file removes only the
            // automatic answer; the listener's own override is theirs to keep.
            if (kind != null && Kind.of(entry.kind) != kind) return@synchronized false
            val songs = current.songs.toMutableMap()
            songs.remove(videoId)
            val data = Data(VERSION, songs)
            val temporary = File(file.parentFile, ".${file.name}.tmp")
            temporary.writeText(json.encodeToString(Data.serializer(), data))
            if (!temporary.renameTo(file)) {
                temporary.copyTo(file, overwrite = true)
                temporary.delete()
            }
            true
        }.getOrDefault(false).also { forget() }
    }

    /** Whether [text] is a readable override file, without touching any file. */
    fun readText(text: String): Boolean = runCatching {
        // L9: another version would be invisible to [read] and erased by the next write.
        json.decodeFromString(Data.serializer(), text).version == VERSION
    }.getOrDefault(false)

    /**
     * Replaces the whole file with a device-migration backup's copy inside the
     * same lock as [write] and [remove].
     *
     * Parsing before the swap keeps a malformed section from costing the device
     * the overrides it already had, and sharing the lock means a concurrent
     * re-check write cannot land its `.tmp` rename over the restored file.
     * A null [text] removes the file.
     */
    fun restore(file: File, text: String?): Boolean = synchronized(lock) {
        runCatching {
            if (text == null) {
                file.delete()
            } else {
                if (!readText(text)) return@synchronized false
                file.parentFile?.mkdirs()
                val temporary = File(file.parentFile, ".${file.name}.tmp")
                temporary.writeText(text)
                if (!temporary.renameTo(file)) {
                    temporary.copyTo(file, overwrite = true)
                    temporary.delete()
                }
            }
            true
        }.getOrDefault(false).also { forget() }
    }

    private fun readFile(file: File): Data = readable(file) ?: Data()

    /**
     * [KO] OPT1: the last good decode, by path and file stat. A song change read the
     * whole file three or four times (screen, service, translation ahead), every
     * song's word layers included. Every writer here drops it inside [lock]; the
     * stat check covers a change made outside this object. Only a good decode is
     * kept, so an unreadable file still reaches [readForWrite]'s `.bad` copy.
     */
    private class Decoded(val path: String, val modified: Long, val length: Long, val data: Data)

    private var decoded: Decoded? = null

    /** Test seam: how many times the file was actually decoded. */
    internal var decodes = 0
        private set

    /** The file's contents, or null when it exists but cannot be read as this version. */
    private fun readable(file: File): Data? = runCatching {
        if (!file.isFile) return Data()
        val path = file.absolutePath
        val modified = file.lastModified()
        val length = file.length()
        decoded?.takeIf { it.path == path && it.modified == modified && it.length == length }?.let { return it.data }
        val started = System.nanoTime()
        val data = json.decodeFromString(Data.serializer(), file.readText())
        decodes++
        TrackLog.d(TAG, "override-file: decoded bytes=$length ms=${(System.nanoTime() - started) / 1_000_000}")
        if (data.version != VERSION) {
            null
        } else {
            data.also {
                if (length <= MAX_CACHED_BYTES) {
                    decoded = Decoded(path, modified, length, it)
                } else {
                    // Another song's decode of the same file keeps the answers already held.
                    val stat = Stat(path, modified, length)
                    if (bigIndex?.stat != stat) bigIndex = BigIndex(stat, it.songs.keys.toHashSet())
                }
            }
        }
    }.getOrNull()

    /**
     * [KO] OPT1226: phone 12-15..17, the file had grown to 3.2MB, past
     * [MAX_CACHED_BYTES], and was decoded 749 times (737 of them the same
     * unchanged file, ~130ms and several MB of garbage each). Holding the
     * decode itself is what the cap refuses, so only the song ids and the last
     * [ANSWERS] answers are kept, for this one stat. A song with no override
     * costs nothing; a song that has one is decoded once until the file changes.
     */
    private data class Stat(val path: String, val modified: Long, val length: Long)

    private class BigIndex(val stat: Stat, val ids: Set<String>) {
        val answers = object : LinkedHashMap<String, Stored?>(ANSWERS, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Stored?>?) = size > ANSWERS
        }
    }

    private var bigIndex: BigIndex? = null

    private fun statOf(file: File): Stat? =
        if (file.isFile) Stat(file.absolutePath, file.lastModified(), file.length()) else null

    /** Every writer calls this inside [lock]. */
    private fun forget() {
        decoded = null
        bigIndex = null
    }

    private const val ANSWERS = 8

    /**
     * L9: what a write starts from. An unreadable file used to read as empty and
     * the write then replaced it, so one bad byte silently erased every stored
     * sheet, the listener's own picks included. It is set aside first (one copy,
     * replaced each time) so nothing is lost without a trace.
     */
    private fun readForWrite(file: File): Data {
        readable(file)?.let { return it }
        runCatching { file.copyTo(File(file.parentFile, "${file.name}.bad"), overwrite = true) }
        return Data()
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()

    private const val TAG = "BitChord"

    /** Larger files are decoded each time rather than held in memory for the whole run. */
    private const val MAX_CACHED_BYTES = 2L * 1024 * 1024

    @Serializable
    private class Data(
        val version: Int = VERSION,
        /** Keyed by video id; the value is the override for that recording. */
        val songs: Map<String, Entry> = emptyMap(),
    )

    @Serializable
    private class Entry(
        /** [LyricsSource] name, or null when the writer did not know it. */
        val source: String? = null,
        val savedAt: Long = 0L,
        /** [Kind.value]: `recheck` or `user`. */
        val kind: String = Kind.RECHECK.value,
        val lines: List<Line> = emptyList(),
    )

    @Serializable
    private class Line(
        val t: Long,
        val x: String,
        val w: List<Word> = emptyList(),
        val u: Long? = null,
        val b: Line? = null,
        val end: Boolean = false,
    ) {
        fun toLine(): LyricLine = LyricLine(
            timeMs = t,
            text = x,
            words = w.map { it.toWord() },
            sungUntilMs = u,
            background = b?.toLine(),
            alignment = if (end) LyricAlignment.End else LyricAlignment.Start,
        )
    }

    @Serializable
    private class Word(val s: Long, val e: Long, val x: String, val y: List<Syllable> = emptyList()) {
        fun toWord() = LyricWord(s, e, x, y.map { LyricSyllable(it.s, it.e, it.a, it.b) })
    }

    @Serializable
    private class Syllable(val s: Long, val e: Long, val a: Int, val b: Int)

    private fun fromLine(line: LyricLine): Line = Line(
        t = line.timeMs,
        x = line.text,
        w = line.words.map { word ->
            Word(
                word.startMs,
                word.endMs,
                word.text,
                word.syllables.map { Syllable(it.startMs, it.endMs, it.startChar, it.endChar) },
            )
        },
        u = line.sungUntilMs,
        b = line.background?.let(::fromLine),
        end = line.alignment == LyricAlignment.End,
    )
}
