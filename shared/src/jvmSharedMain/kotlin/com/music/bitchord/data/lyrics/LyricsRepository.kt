package com.music.bitchord.data.lyrics

import com.music.bitchord.data.TrackLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Where the player gets its lyrics.
 *
 * Sources tried in [order] — the user's own priority list in Settings,
 * defaulting to [LyricsSource.offered]; a [hidden][LyricsSource.hidden] one is
 * never asked, whatever the saved settings say:
 *
 *  - [AmllTtml] — the AMLL TTML DB, human word-timed TTML keyed by Apple id.
 *  - [LrcRed] — Apple Music TTML filed by ISRC, and the catalogue
 *    [BiniLyrics] itself answers from.
 *  - [BetterLyrics] and [BiniLyrics] — Apple Music TTML,
 *    per-syllable, from independent hosts so one having a bad day
 *    doesn't cost the timing.
 *  - [LyricsPlus] — the YouLy+ backend; finest timing of the lot, flakiest hosting.
 *  - [SyncLrc] — one aggregator's word-timed karaoke answer, rate-limited to 30/min.
 *  - [SimpMusicLyrics] — keyed on the video id, so it can't fetch the wrong edit.
 *  - [Unison] — contributed rather than licensed; thin, and occasionally the
 *    only place a track exists.
 *  - [LrcLib], [KuGou] — line-synced only, but between them
 *    almost always up, and [KuGou] carries a lot that the others don't.
 *
 * Every enabled source is asked *at the same time*, but their answers are
 * taken in [order]: the loop awaits them one at a time in that sequence, so a
 * lower-priority source finishing first never preempts one still pending
 * ahead of it. Asked one after another instead, a miss on each source would
 * cost its own round trip before the next was even tried, and a track with no
 * lyrics anywhere would spend the best part of a minute finding that out with
 * eight of them. Run together, a miss costs whatever the slowest one needed
 * to still be waited on took.
 *
 * A word-timed answer wins outright. Failing that, a line-timed one is taken
 * from the highest-priority source that had it — better a whole line lighting
 * up in sync than the right animation on lyrics that don't exist.
 *
 * ### Matching on the recording
 *
 * Everything above matches a *name*, and a name is ambiguous in a way that
 * matters: a single and its album cut share a title, an artist and very nearly
 * a length, and routinely differ in the words. An ISRC names one recording and
 * settles it. Two sources accept one — [BiniLyrics] and [LyricsPlus] — and
 * [BiniLyrics] is also the one that hands them out, reporting the ISRC of
 * whatever its own search matched.
 *
 * So the recording is settled *before* anybody is asked for words: one small
 * search against [BiniLyrics], whose answer is a name every other source can
 * use. It costs a round trip at the head of the lookup, which is why it is
 * capped at [IDENTIFY_TIMEOUT_MS] and why its result is kept against the video
 * id — a track asked about twice pays for this once. A downloaded or local file
 * can skip it entirely: its own tags name the recording, which is what the
 * [isrc] parameter is for.
 *
 * Only run when the user has [LyricsSource.BINI_LYRICS] enabled. It is a
 * request to a third party like any other, and a source somebody has turned off
 * is a source this app does not contact — not even for something it would only
 * use to help the sources they left on.
 */
object LyricsRepository {

    private const val TAG = "Lyrics"

    /** Lyrics, and which source they turned out to come from. */
    data class Result(
        val source: LyricsSource,
        val lines: List<LyricLine>,
        /**
         * The (title, artist) the search that found these was made under —
         * the original's name for a cover, or the name an original-language
         * retry found. Their timings belong to that recording.
         */
        val searchedAs: Pair<String, String>? = null,
    )

    /**
     * [sources] is the user's pick from Settings; anything not in it is not
     * contacted at all. An empty set means no lyrics, which is the same answer
     * as switching the feature off. [order] is tried first-to-last; a source
     * missing from it (an upgrade that added one after the order was last
     * saved) falls in after everything named, in [LyricsSource]'s own order.
     *
     * [prioritizeSyllableSync] decides what happens once *something* has come
     * back: off, the highest-priority source's own answer is taken as-is,
     * word-synced or not — priority is priority, and second-guessing it with
     * more network calls after it has already answered is not what "first"
     * was supposed to mean. On, a merely line-synced answer is kept only as a
     * fallback, and the search keeps going through the rest of [order] for a
     * word-synced one, taking the top-priority source that has one.
     */
    suspend fun lyrics(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        sources: Set<LyricsSource> = LyricsSource.entries.toSet(),
        order: List<LyricsSource> = LyricsSource.entries,
        prioritizeSyllableSync: Boolean = false,
        isrc: String? = null,
        /** Called from the provider job itself, including for lazily-started providers. */
        onSourceStarted: ((LyricsSource) -> Unit)? = null,
        /**
         * Reports a completed provider attempt. A null result is a miss, and
         * [LyricsFailure] says why — network, timeout, blocked or genuinely
         * absent. A cancelled race loser is deliberately not reported as one.
         */
        onSourceResult: ((LyricsSource, Result?, LyricsFailure?) -> Unit)? = null,
        /** Lets callers turn a cancelled race loser back into "not fetched". */
        onSourceCancelled: ((LyricsSource) -> Unit)? = null,
        /**
         * A video upload rather than a catalogue track: its own captions are
         * the likeliest lyrics to fit it, so [LyricsSource.YOUTUBE_TRANSCRIPT]
         * is asked first, where the listener has it switched on.
         */
        isVideo: Boolean = false,
        /**
         * Other (title, artist) readings to try, in order, when [title] and
         * [artist] find nothing — a cover whose title could be read two ways.
         */
        alternatives: List<Pair<String, String>> = emptyList(),
        /**
         * False when [artist] is only a cover's singer — the title never named
         * the original's artist. Failing everything else, the song is then
         * looked for by its title alone (see [OriginalNames.fromTitle]).
         */
        artistKnown: Boolean = true,
        /**
         * Other names the row's artist is known by — a group a solo member
         * plays in, or a stage name written beside the legal one. Evidence
         * only; see [ArtistAliases].
         */
        artistAliases: List<String> = emptyList(),
        /**
         * With nothing found anywhere, have [transcriber] write the lyrics
         * down off the video. Only for what is playing or about to — never
         * for one provider tried by hand, or a download filling its tags.
         */
        transcribe: Boolean = false,
    ): Result? {
        // A hand-picked provider (one source) is the drawer's business, not
        // an answer another device should be handed for this track.
        if (sources.size <= 1) {
            return answerLyrics(
                videoId, title, artist, durationMs, album, sources, order, prioritizeSyllableSync, isrc,
                onSourceStarted, onSourceResult, onSourceCancelled, isVideo, alternatives, artistKnown,
                artistAliases, transcribe,
            )
        }
        val answer = kotlinx.coroutines.CompletableDeferred<Result?>()
        connectAnswers[videoId] = answer
        return try {
            answerLyrics(
                videoId, title, artist, durationMs, album, sources, order, prioritizeSyllableSync, isrc,
                onSourceStarted, onSourceResult, onSourceCancelled, isVideo, alternatives, artistKnown,
                artistAliases, transcribe,
            ).also { answer.complete(it) }
        } catch (error: Throwable) {
            // Cancelled or failed: nothing to share, and a waiting device
            // should look elsewhere rather than be told "no lyrics".
            connectAnswers.remove(videoId, answer)
            answer.cancel()
            throw error
        }
    }

    /**
     * This track's automatic lookup, finished or still running, if one was
     * made recently: what BitChord Connect hands a paired computer, so the
     * same song is not looked up once per device. Null when nothing was
     * asked; the deferred is cancelled if the lookup it stands for was.
     */
    fun recent(videoId: String): kotlinx.coroutines.Deferred<Result?>? = connectAnswers[videoId]

    /**
     * The last [SHARED] automatic lookups, by video id; see [recent].
     * [KO] named apart from the fork's own `recent` answer memo below.
     */
    private const val SHARED = 30
    private val connectAnswers: MutableMap<String, kotlinx.coroutines.CompletableDeferred<Result?>> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, kotlinx.coroutines.CompletableDeferred<Result?>>(SHARED, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: Map.Entry<String, kotlinx.coroutines.CompletableDeferred<Result?>>,
                ) = size > SHARED
            },
        )

    /** [KO] The fork's whole answer for [lyrics]: the search, then the transcription fallback. */
    private suspend fun answerLyrics(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
        isrc: String?,
        onSourceStarted: ((LyricsSource) -> Unit)?,
        onSourceResult: ((LyricsSource, Result?, LyricsFailure?) -> Unit)?,
        onSourceCancelled: ((LyricsSource) -> Unit)?,
        isVideo: Boolean,
        alternatives: List<Pair<String, String>>,
        artistKnown: Boolean,
        artistAliases: List<String>,
        transcribe: Boolean,
    ): Result? {
        // The title's own language, when it names a version ("Lethe (ENG
        // cover)"). Passed all the way down so every provider's sheet is
        // checked before it can be accepted.
        val language = LyricsAiGuard.namedLanguage(title)
        // One deadline for the whole answer, the transcription fallback
        // included. Made here rather than inside the search so a Gemini
        // request after a miss cannot keep the panel spinning past it.
        val deadline = LookupDeadline(lookupDeadlineMs)
        val found = lookUpAll(
            videoId, title, artist, durationMs, album, sources, order, prioritizeSyllableSync, isrc,
            onSourceStarted, onSourceResult, onSourceCancelled, isVideo, alternatives, artistKnown,
            artistAliases, language, deadline,
        )
        // An upload labelled an instrumental has no words to write down: skip
        // the paid Gemini request before it is made.
        if (found != null || !transcribe || sources.isEmpty() || LyricsAiGuard.isInstrumentalTitle(title)) return found
        // [KO] deadline: the miss may only mean slow sources: the sheet below is shown now but kept for a recheck.
        val cut = deadline.cut
        // Not held to the search's deadline: Gemini listening to the whole
        // track takes tens of seconds (next-prep with lyrics=gemini_transcript
        // took 55 s), so the 12 s bound would end every AI sheet before it was
        // written. Its own, longer bound keeps a stuck request from spinning
        // the panel for ever; the request itself runs on [background], so this
        // bound ends only the caller's wait — a sheet written down after it is
        // kept by [saveLateTranscription] instead of living in [heard] alone.
        // Kept like any answer, so the next play — today or after a restart —
        // shows it without listening again.
        val key = questionKey(
            videoId, title, artist, durationMs, album, prioritizeSyllableSync, isrc, isVideo, artistKnown,
            alternatives, order, sources, artistAliases,
        )
        val run = transcriptionRun(videoId, durationMs, title) ?: return null // [KO] coverlang
        var answered = false
        val heard = withTimeoutOrNull(transcribeLimitMs) { run.await().also { answered = true } }
        if (!answered) {
            TrackLog.i(TAG, "lyrics: transcription limit after ${transcribeLimitMs}ms", about = videoId)
            // Event-driven: the run itself reports its end, no timer or poll.
            run.invokeOnCompletion { cause ->
                if (cause == null) background.launch {
                    run.await()?.let { saveLateTranscription(videoId, key, it, recheck = cut) }
                }
            }
        }
        // [KO] herolyr: the session's transcript is the one the words refused: not this recording's lyrics.
        if (heard != null && LyricsMismatch.isRejected(videoId, heard.source, heard.lines)) {
            TrackLog.i(TAG, "lyrics: transcription refused by the heard words earlier -> not shown again", about = videoId)
            return null
        }
        return heard?.also {
            if (cut) TrackLog.i(TAG, "lyrics: transcript after a deadline-cut search -> kept, sources asked again next play", about = videoId)
            answers.put(key, Answer(it, cut = cut))
            kotlinx.coroutines.withContext(Dispatchers.IO) { LyricsDiskCache.write(key, it, recheck = cut) }
        }
    }

    internal fun questionKey(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        prioritizeSyllableSync: Boolean,
        isrc: String?,
        isVideo: Boolean,
        artistKnown: Boolean,
        alternatives: List<Pair<String, String>>,
        order: List<LyricsSource>,
        sources: Set<LyricsSource>,
        artistAliases: List<String> = emptyList(),
        bucketOverride: String? = null,
    ): String = buildString {
        append(videoId).append('\u0000').append(title).append('\u0000').append(artist)
        // A lookup made without a length may have settled on a different edit
        // than one made with it. Keep the two apart, but round the known
        // length to the nearest bucket so the next-track prefetch (catalogue
        // length) and the player (decoder length, usually a second or two
        // apart) still share it instead of falling either side of a boundary.
        // Reads also probe the neighbouring buckets (see [durationBuckets]) so
        // a pair straddling a rounded boundary still finds the same answer.
        append('\u0005').append(bucketOverride ?: durationBucket(durationMs))
        append('\u0006').append(album.orEmpty())
        append('\u0000').append(prioritizeSyllableSync).append('\u0000').append(isrc.orEmpty())
        append('\u0000').append(isVideo).append('\u0000').append(artistKnown)
        alternatives.forEach { (t, a) -> append('\u0001').append(t).append('\u0000').append(a) }
        artistAliases.forEach { append('\u0004').append(it) }
        order.forEach { append('\u0002').append(it.name) }
        sources.map { it.name }.sorted().forEach { append('\u0003').append(it) }
    }

    /**
     * How coarsely a known length identifies the recording in cache keys.
     *
     * Ten seconds is far wider than the difference between a catalogue row's
     * rounded length and the decoder's exact one, and far narrower than two
     * edits of the same song. The length is rounded to the nearest bucket so a
     * pair 1–2 s apart usually lands in the same one. An unknown length is
     * never folded into a known one: a match made without a length is the one
     * that can be the wrong edit.
     */
    private const val DURATION_BUCKET_MS = 10_000L

    /**
     * The rounded bucket and its two neighbours, in lookup order.
     *
     * Rounding alone still has boundaries: 294.999 s and 295.001 s are 2 ms
     * apart but round to different buckets. Reading the neighbouring buckets
     * as well makes any two lengths within a couple of seconds share an answer
     * whichever side of a boundary they fall. Only the middle (canonical) entry
     * is written, so a lookup stays one file; the neighbours are only probes.
     */
    internal fun durationBuckets(durationMs: Long): List<String> =
        if (durationMs <= 0L) {
            listOf("unknown")
        } else {
            val bucket = (durationMs + DURATION_BUCKET_MS / 2) / DURATION_BUCKET_MS
            listOf(bucket - 1, bucket, bucket + 1).map { it.toString() }
        }

    private fun durationBucket(durationMs: Long): String {
        val buckets = durationBuckets(durationMs)
        return buckets[buckets.lastIndex / 2]
    }

    /**
     * Every cache key a lookup with [durationMs] may reuse. The canonical key
     * is [questionKey]; the rest are the neighbouring length buckets.
     */
    private fun questionKeys(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        prioritizeSyllableSync: Boolean,
        isrc: String?,
        isVideo: Boolean,
        artistKnown: Boolean,
        alternatives: List<Pair<String, String>>,
        order: List<LyricsSource>,
        sources: Set<LyricsSource>,
        artistAliases: List<String>,
    ): List<String> = durationBuckets(durationMs).map { bucket ->
        questionKey(
            videoId, title, artist, durationMs, album, prioritizeSyllableSync, isrc, isVideo,
            artistKnown, alternatives, order, sources, artistAliases, bucketOverride = bucket,
        )
    }

    private suspend fun lookUpAll(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
        isrc: String?,
        onSourceStarted: ((LyricsSource) -> Unit)?,
        onSourceResult: ((LyricsSource, Result?, LyricsFailure?) -> Unit)?,
        onSourceCancelled: ((LyricsSource) -> Unit)?,
        isVideo: Boolean,
        alternatives: List<Pair<String, String>>,
        artistKnown: Boolean,
        artistAliases: List<String>,
        language: LyricsAiGuard.Language?,
        deadline: LookupDeadline,
    ): Result? {
        // The whole answer — retries and original-language names included —
        // kept against the whole question, so the lookup the next-track
        // prefetch made is the one the player gets, rather than the player
        // walking the same chain of misses again. A lookup still running for
        // the same question is joined rather than started twice.
        val key = questionKey(
            videoId, title, artist, durationMs, album, prioritizeSyllableSync, isrc, isVideo, artistKnown,
            alternatives, order, sources, artistAliases,
        )
        // A hit is preferred over a remembered miss, and either may live under
        // a neighbouring length bucket (see [durationBuckets]). The canonical
        // key is still the one new answers are written under.
        val readKeys = questionKeys(
            videoId, title, artist, durationMs, album, prioritizeSyllableSync, isrc, isVideo, artistKnown,
            alternatives, order, sources, artistAliases,
        )
        val heard = heardNow(videoId)
        val searchAgain: suspend () -> Result? = {
            search(
                videoId, title, artist, durationMs, album, sources, order, prioritizeSyllableSync, isrc,
                null, null, null, isVideo, alternatives, artistKnown, artistAliases, language,
            )
        }
        var remembered: Pair<String, Answer>? = null
        for (candidate in readKeys) {
            val answer = answers.get(candidate) ?: continue
            val result = answer.result
            if (result != null &&
                (scriptRejects(videoId, language, result.source, result.lines) ||
                    soundRejects(videoId, result, heard))
            ) {
                answers.remove(candidate)
                continue
            }
            if (result != null) {
                remembered = candidate to answer
                break
            }
            if (remembered == null) remembered = candidate to answer
        }
        if (remembered != null) {
            // [KO] deadline: a deadline ended that answer: this caller's is cut too, and its sheet looked for again once.
            if (remembered.second.cut) {
                deadline.cut = true
                val kept = remembered.second.result
                if (kept != null) {
                    TrackLog.i(TAG, "lyrics: ${kept.source.label} sheet came from a deadline-cut search -> sources asked again", about = videoId)
                    checkAgain(remembered.first, key, videoId, kept, searchAgain)
                }
            }
            remembered.second.result?.let { onSourceResult?.invoke(it.source, it, null) }
            return remembered.second.result
        }
        // Heard before, on any earlier day: on the device already. Shown at
        // once, and looked for again in the background only while something
        // better than what is kept could still turn up.
        if (durationMs > 0L) {
            val keptEntry = kotlinx.coroutines.withContext(Dispatchers.IO) {
                readKeys.firstNotNullOfOrNull { candidate ->
                    LyricsDiskCache.read(candidate)?.let { candidate to it }
                }
            }
            val kept = keptEntry?.second
            val keptResult = kept?.result
            if (keptEntry != null && keptResult != null &&
                (scriptRejects(videoId, language, keptResult.source, keptResult.lines) ||
                    soundRejects(videoId, keptResult, heard))
            ) {
                LyricsDiskCache.remove(keptEntry.first)
            } else if (keptEntry != null && keptResult != null) {
                answers.put(key, Answer(keptResult))
                onSourceResult?.invoke(keptResult.source, keptResult, null)
                if (LyricsDiskCache.worthCheckingAgain(kept)) {
                    checkAgain(keptEntry.first, key, videoId, keptResult, searchAgain)
                }
                return keptResult
            }
        }
        if (durationMs <= 0L) {
            return search(
                videoId, title, artist, durationMs, album, sources, order, prioritizeSyllableSync, isrc,
                onSourceStarted, onSourceResult, onSourceCancelled, isVideo, alternatives, artistKnown,
                artistAliases, language, deadline,
            )
        }
        // Everyone asking hears every provider as it starts and answers — not
        // only whoever asked first. The playback service (for the lock screen)
        // and the next-song preparation ask without listening, and usually
        // ask first; the lyrics screen joining their lookup used to hear
        // nothing until the whole of it was over, and so could not put up the
        // first usable lines while slower sources were still being waited for.
        val listener = Listener(onSourceStarted, onSourceResult, onSourceCancelled)
        val fresh = Lookup()
        val lookup = inFlight.putIfAbsent(key, fresh) ?: fresh
        lookup.join(listener)
        try {
            if (lookup === fresh) {
                val started = background.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    search(
                        videoId, title, artist, durationMs, album, sources, order, prioritizeSyllableSync, isrc,
                        lookup::started, lookup::answered, lookup::cancelled, isVideo, alternatives, artistKnown,
                        artistAliases, language, deadline,
                    ).also {
                        // [KO] deadline: an answer the deadline ended, a miss or one with no word timing, is not final.
                        val cut = deadline.cut && (it == null || LyricsDiskCache.rank(it) < 2)
                        lookup.cut = deadline.cut
                        if (cut && it != null) {
                            TrackLog.i(TAG, "lyrics: deadline-cut ${it.source.label} sheet kept for a recheck", about = videoId)
                        }
                        answers.put(key, Answer(it, cut = cut))
                        // Only answers go on disk: "nothing found" may only
                        // mean the phone was offline.
                        if (it != null) LyricsDiskCache.write(key, it, recheck = cut)
                        // [KO] herolyr: a sheet for a song another lookup missed goes to the screen.
                        if (com.music.bitchord.ko.KoLateSheet.answered(videoId, it != null) && it != null &&
                            !soundRejects(videoId, it, heardNow(videoId))
                        ) {
                            TrackLog.i(TAG, "lyrics: late sheet from ${it.source.label} after a miss -> offered to the screen", about = videoId)
                            _upgrades.tryEmit(videoId to it)
                        }
                    }
                }
                started.invokeOnCompletion { inFlight.remove(key, lookup) }
                lookup.start(started)
                started.start()
            }
            val result = lookup.await()
            if (lookup.cut) deadline.cut = true // [KO] deadline: a joined lookup's deadline cut this answer too
            // Joined at the very end, after the last provider had reported:
            // the answer itself is still news to this caller.
            if (!listener.heard && result != null) onSourceResult?.invoke(result.source, result, null)
            return result
        } finally {
            lookup.leave(listener)
        }
    }

    /**
     * Lyrics a background check found better than the ones shown for a video
     * — word-synced where only lines were kept, say — or a transcription that
     * finished after [transcribeLimitMs]: (video id, lyrics).
     */
    val upgrades: kotlinx.coroutines.flow.SharedFlow<Pair<String, Result>> get() = _upgrades
    private val _upgrades = kotlinx.coroutines.flow.MutableSharedFlow<Pair<String, Result>>(extraBufferCapacity = 4)

    /** Keys checked again this session: once is enough. */
    private val checkedAgain = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /**
     * [key] is where the kept answer lives on disk, which may be a neighbouring
     * length bucket; [memoryKey] is the canonical key the lookup answered under.
     */
    internal fun checkAgain(
        key: String,
        memoryKey: String,
        videoId: String,
        kept: Result,
        search: suspend () -> Result?,
    ) {
        if (!checkedAgain.add(key)) return
        background.launch {
            val found = try {
                search()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            // Anything a source has beats what Gemini heard, timed as well or not.
            val replacesHeard = kept.source == LyricsSource.GEMINI_TRANSCRIPT &&
                found != null && found.source != LyricsSource.GEMINI_TRANSCRIPT
            if (found != null && (replacesHeard || LyricsDiskCache.rank(found) > LyricsDiskCache.rank(kept))) {
                answers.put(key, Answer(found))
                // The canonical key is probed before a later neighbour and still
                // held the old sheet for the rest of the session.
                if (memoryKey != key) answers.put(memoryKey, Answer(found))
                LyricsDiskCache.write(key, found)
                _upgrades.tryEmit(videoId to found)
            } else {
                // Nothing better: not asked again for a while.
                LyricsDiskCache.touchChecked(key)
            }
        }
    }

    /** One caller's provider callbacks. */
    private class Listener(
        val onStarted: ((LyricsSource) -> Unit)?,
        val onResult: ((LyricsSource, Result?, LyricsFailure?) -> Unit)?,
        val onCancelled: ((LyricsSource) -> Unit)?,
    ) {
        @Volatile var heard = false
    }

    /**
     * A lookup in progress, shared by everyone asking the same question: its
     * provider events go to each of them, and one joining late is first told
     * what has happened so far.
     */
    private class Lookup {
        private val job = kotlinx.coroutines.CompletableDeferred<Deferred<Result?>>()

        /** [KO] deadline: the search ran out of its deadline; set before its answer is handed out. */
        @Volatile var cut = false

        /** Hands over the search itself, once, right after the lookup is published. */
        fun start(search: Deferred<Result?>) {
            job.complete(search)
        }
        private val listeners = ArrayList<Listener>()
        private val running = LinkedHashSet<LyricsSource>()
        private val finished = LinkedHashMap<LyricsSource, ProviderAnswer>()

        fun join(listener: Listener) {
            val (wasRunning, wasFinished) = synchronized(this) {
                listeners += listener
                running.toList() to finished.toList()
            }
            wasRunning.forEach { listener.onStarted?.invoke(it) }
            wasFinished.forEach { (source, answer) ->
                listener.heard = true
                listener.onResult?.invoke(source, answer.result, answer.failure)
            }
        }

        fun leave(listener: Listener) = synchronized(this) { listeners -= listener }

        fun started(source: LyricsSource) {
            val now = synchronized(this) {
                running += source
                listeners.toList()
            }
            now.forEach { it.onStarted?.invoke(source) }
        }

        fun answered(source: LyricsSource, result: Result?, failure: LyricsFailure?) {
            val now = synchronized(this) {
                running -= source
                finished[source] = ProviderAnswer(result, failure)
                listeners.toList()
            }
            now.forEach {
                it.heard = true
                it.onResult?.invoke(source, result, failure)
            }
        }

        fun cancelled(source: LyricsSource) {
            val now = synchronized(this) {
                running -= source
                listeners.toList()
            }
            now.forEach { it.onCancelled?.invoke(source) }
        }

        suspend fun await(): Result? = job.await().await()
    }

    /** A whole lookup's answer, a miss included, and when it was made. */
    private class Answer(
        val result: Result?,
        val at: Long = System.currentTimeMillis(),
        /** [KO] deadline: the search was ended by its deadline, so sources are asked again on the next lookup. */
        val cut: Boolean = false,
    )

    /** One provider's finished attempt: its answer, or why there is none. */
    private data class ProviderAnswer(val result: Result?, val failure: LyricsFailure?)

    /**
     * Answers by question. A miss is kept for [MISS_KEPT_MS] only — a source
     * may have been down — while a hit lasts until it is pushed out.
     */
    private val answers = object {
        private val entries = object : LinkedHashMap<String, Answer>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, Answer>) = size > 40
        }

        @Synchronized fun get(key: String): Answer? {
            val answer = entries[key] ?: return null
            if (answer.result == null && System.currentTimeMillis() - answer.at > MISS_KEPT_MS) {
                entries.remove(key)
                return null
            }
            return answer
        }

        @Synchronized fun put(key: String, answer: Answer) {
            entries[key] = answer
        }

        @Synchronized fun remove(key: String) {
            entries.remove(key)
        }
    }

    private const val MISS_KEPT_MS = 3L * 60L * 1000L

    private val inFlight = ConcurrentHashMap<String, Lookup>()

    /**
     * Where whole lookups run: not the asking coroutine's, so a listener
     * skipping a track doesn't throw away a search the prefetch (or going
     * back) would have used. Every source inside it is time-boxed, so nothing
     * here runs for long.
     */
    private val background = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /**
     * Set by the app: the lyrics heard off a video when nothing else has any
     * (Gemini, see [LyricsTranslation.transcribeVideo]) — null when that is
     * off. Lines, an empty list for "nothing is sung", or null for no answer.
     */
    @Volatile
    var transcriber: (suspend (videoId: String, durationMs: Long) -> List<LyricLine>?)? = null

    /**
     * Words heard from a video, when the app has listened to it (Deepgram or
     * Whisper) on an earlier playback. Used only to throw away a provider's
     * sheet whose lines the sound never sang; empty means no verdict.
     */
    @Volatile
    var heardWordsFor: (suspend (videoId: String) -> List<LyricsWordAlign.Heard>)? = null

    /**
     * What the app itself measured [lines] at against a video's sound on an
     * earlier playback, in percent, or null when it measured no such sheet. A
     * sheet fitted at [LyricsMismatch.MEASURED_KEEPS_PERCENT] or more is not
     * thrown away by a later, thinner listen — see [LyricsMismatch.judgeSheet].
     */
    @Volatile
    var measuredFitFor: (suspend (videoId: String, lines: List<LyricLine>) -> Int?)? = null

    /**
     * Videos the app is having lyrics written down for right now — filled in
     * by [transcriber]'s implementation as it starts and stops listening.
     *
     * The player shows a skeleton from the moment a lookup starts, and a video
     * with no lyrics anywhere spends another minute in Gemini before anything
     * comes back. Without this the panel kept drawing placeholder lines for
     * all of it and looked stuck; the UI reads this to say what is actually
     * happening. A set rather than a Boolean because a prefetch and the
     * playing track can be listened to at once, and only the track on screen
     * should be reported.
     */
    private val _transcribing = MutableStateFlow<Set<String>>(emptySet())
    val transcribing: StateFlow<Set<String>> = _transcribing.asStateFlow()

    /** Called by the app's [transcriber] as it starts and stops writing [videoId] down. */
    fun markTranscribing(videoId: String, running: Boolean) {
        _transcribing.update { if (running) it + videoId else it - videoId }
    }

    /** Transcriptions running, by video: the player, the lock screen and the next-song preparation share one. */
    private val transcriptionRuns = ConcurrentHashMap<String, Deferred<Result?>>()

    /** What was heard this session, by video — kept on disk too, under each question that led to it. */
    private val heard = object : LinkedHashMap<String, Result>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Result>) = size > 32
    }

    /**
     * The run hearing [videoId], as an answer; null for nothing. Started once
     * per video however many ask, on [background] so a skip doesn't throw away
     * a minute of listening the next play would want — and so a caller's own
     * limit ends only its wait, never the listening.
     */
    private fun transcriptionRun(videoId: String, durationMs: Long, title: String = ""): Deferred<Result?>? {
        val ask = transcriber ?: return null
        if (videoId.isBlank() || videoId.contains(':') || durationMs <= 0L) return null
        synchronized(heard) { heard[videoId] }?.let { return CompletableDeferred(it) }
        // [KO] coverlang: the row title rides in the run's context, read by the transcriber's language hint.
        val fresh = background.async(com.music.bitchord.ko.KoSungLanguage.RowTitle(title), start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val lines = try {
                ask(videoId, durationMs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            lines?.takeIf { it.isNotEmpty() }?.let { Result(LyricsSource.GEMINI_TRANSCRIPT, it) }
                ?.also { synchronized(heard) { heard[videoId] = it } }
        }
        val running = transcriptionRuns.putIfAbsent(videoId, fresh) ?: fresh
        if (running === fresh) {
            fresh.invokeOnCompletion { transcriptionRuns.remove(videoId, fresh) }
            fresh.start()
        }
        return running
    }

    /**
     * A sheet written down after [transcribeLimitMs] ended the caller's wait:
     * saved under the same question an on-time answer would use, so the next
     * play shows it at once, and offered to [upgrades] for the track still
     * playing. Anything a source has beats what Gemini heard, so a provider
     * answer that landed meanwhile is left alone.
     */
    private fun saveLateTranscription(videoId: String, key: String, late: Result, recheck: Boolean = false) {
        val kept = LyricsDiskCache.read(key)?.result
        if (kept != null && kept.source != LyricsSource.GEMINI_TRANSCRIPT) return
        if (LyricsMismatch.isRejected(videoId, late.source, late.lines)) return // [KO] herolyr
        TrackLog.i(TAG, "lyrics: late sheet kept after the ${transcribeLimitMs}ms limit", about = videoId)
        // [KO] deadline: after a deadline-cut search it waits for a recheck, like an on-time one.
        answers.put(key, Answer(late, cut = recheck))
        LyricsDiskCache.write(key, late, recheck = recheck)
        _upgrades.tryEmit(videoId to late)
    }

    private suspend fun search(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
        isrc: String?,
        onSourceStarted: ((LyricsSource) -> Unit)?,
        onSourceResult: ((LyricsSource, Result?, LyricsFailure?) -> Unit)?,
        onSourceCancelled: ((LyricsSource) -> Unit)?,
        isVideo: Boolean,
        alternatives: List<Pair<String, String>>,
        artistKnown: Boolean,
        artistAliases: List<String>,
        language: LyricsAiGuard.Language?,
        deadline: LookupDeadline = LookupDeadline(),
    ): Result? = coroutineScope {
        // The original-language name is one cheap search away and needed the
        // moment the first round comes back empty, so it is asked for now,
        // alongside that round, rather than after it.
        val nameAhead: Deferred<OriginalNames.Name?>? = when {
            !artistKnown -> async { runCatching { OriginalNames.fromTitle(title, durationMs) }.getOrNull() }
            OriginalNames.worthTrying(title, artist) ->
                async { runCatching { OriginalNames.fromYouTubeMusic(title, artist, durationMs) }.getOrNull() }
            else -> null
        }
        val owedAnswer = com.music.bitchord.ko.KoCoverLyrics.OwedAnswer<Result>(this) // [KO] lookupfix
        try {
            searchRounds(
                videoId, title, artist, durationMs, album, sources, order, prioritizeSyllableSync, isrc,
                onSourceStarted, onSourceResult, onSourceCancelled, isVideo, alternatives, artistKnown,
                artistAliases, language, deadline, nameAhead, owedAnswer,
            )
        } finally {
            nameAhead?.cancel()
            owedAnswer.cancel()
        }
    }

    private suspend fun searchRounds(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
        isrc: String?,
        onSourceStarted: ((LyricsSource) -> Unit)?,
        onSourceResult: ((LyricsSource, Result?, LyricsFailure?) -> Unit)?,
        onSourceCancelled: ((LyricsSource) -> Unit)?,
        isVideo: Boolean,
        alternatives: List<Pair<String, String>>,
        artistKnown: Boolean,
        artistAliases: List<String>,
        language: LyricsAiGuard.Language?,
        deadline: LookupDeadline,
        nameAhead: Deferred<OriginalNames.Name?>?,
        owedAnswer: com.music.bitchord.ko.KoCoverLyrics.OwedAnswer<Result>,
    ): Result? {
        val ordered = if (isVideo && LyricsSource.YOUTUBE_TRANSCRIPT in sources) {
            listOf(LyricsSource.YOUTUBE_TRANSCRIPT) + order.filterNot { it == LyricsSource.YOUTUBE_TRANSCRIPT }
        } else {
            order
        }
        // The deadline was made at the head of the whole lookup, so every name,
        // catalogue retry and the transcription fallback share it. Without it
        // a name that kept missing spent a provider budget per variant and the
        // panel never left its spinner (MA9BrvtKvhM).
        var deadlineLogged = false
        // A plain-text answer is kept, but never at the price of a synced one
        // a later name could still find: the bug's "통가사 only" was the first
        // name's plain YouTube Music answer ending the search before the
        // normalised name was ever tried.
        var fallback: Result? = null
        fun keepIfBetter(result: Result?): Result? {
            if (result == null) return null
            // YouTube Music answers by the video whatever the name: its line
            // timings must not end the search before a later name's word sync.
            val videoLines = prioritizeSyllableSync && result.source == LyricsSource.YOUTUBE_MUSIC &&
                result.lines.none { it.isWordSynced }
            val timed = result.lines.any { it.timeMs > 0 }
            if (timed && !videoLines) return result
            if (fallback == null || timed && fallback?.lines?.none { it.timeMs > 0 } == true) fallback = result
            return null
        }
        // The best a provider has actually delivered, even if the round was
        // cut off before it could be returned: what "show what we have" means.
        var seen: Result? = null
        val seenLock = Any()
        fun note(result: Result?) {
            if (result == null) return
            synchronized(seenLock) {
                val best = seen
                if (best == null || LyricsDiskCache.rank(result) > LyricsDiskCache.rank(best)) seen = result
            }
        }
        fun bestSeen(): Result? = synchronized(seenLock) { seen }
        fun deadlineResult(): Result? {
            val expired = deadline.expired()
            if (expired) deadline.cut = true // [KO] deadline: the search did not finish asking
            if (expired && !deadlineLogged) {
                deadlineLogged = true
                TrackLog.i(TAG, "lyrics: deadline after ${deadline.totalMs}ms", about = videoId)
            }
            return bestSeen() ?: fallback
        }
        val watchedResult: (LyricsSource, Result?, LyricsFailure?) -> Unit = { source, result, failure ->
            note(result)
            onSourceResult?.invoke(source, result, failure)
        }
        val variants = LyricsQueryVariants.names(title, artist, album, artistAliases)
        // The normalised original title+artist is the first name, before any
        // variant or catalogue retry.
        val primary = variants.firstOrNull() ?: LyricsQueryVariants.Name(title, artist)
        suspend fun tryName(
            nameTitle: String,
            nameArtist: String,
            nameSources: Set<LyricsSource>,
            nameOrder: List<LyricsSource> = ordered,
            cancelled: ((LyricsSource) -> Unit)? = onSourceCancelled,
        ): Result? = keepIfBetter(
            beforeLookupDeadline(deadline) {
                lyricsFor(
                    videoId, nameTitle, nameArtist, durationMs, album, nameSources, nameOrder,
                    prioritizeSyllableSync, isrc, onSourceStarted, watchedResult, cancelled,
                    language,
                )
            },
        )
        // [KO] lookupfix: the sources keyed on the video that a cut first round
        // stopped mid-question. Later rounds ask by name only, so without this
        // their answer was lost for good; they are asked once more beside them.
        var owedByVideo: Set<LyricsSource> = emptySet()
        val first = if (artistKnown) {
            tryName(primary.title, primary.artist, sources)
        } else {
            // [KO] lyricsmiss: the singer's name may not take the resolved original's time.
            val capMs = com.music.bitchord.ko.KoCoverLyrics.firstRoundMs(deadline.totalMs)
            val cutShort = java.util.concurrent.ConcurrentHashMap.newKeySet<LyricsSource>()
            com.music.bitchord.ko.KoCoverLyrics.cappedFirstRound(
                capMs = capMs,
                round = {
                    tryName(primary.title, primary.artist, sources, cancelled = { source ->
                        cutShort.add(source)
                        onSourceCancelled?.invoke(source)
                    })
                },
                onCut = {
                    owedByVideo = com.music.bitchord.ko.KoCoverLyrics.owedAfterCut(sources intersect KEYED_ON_VIDEO, cutShort)
                    keepIfBetter(bestSeen()).also { kept ->
                        val line = com.music.bitchord.ko.KoCoverLyrics.cutLine(
                            capMs,
                            kept = com.music.bitchord.ko.KoCoverLyrics.keptKind(synced = kept != null, plain = fallback != null),
                            owed = owedByVideo,
                        )
                        TrackLog.i(TAG, line, about = videoId)
                    }
                },
            )
        }
        if (first != null) return first
        if (deadline.expired()) return deadlineResult()
        // The sources keyed on the video rather than on a name were already
        // asked: they do not change with the name the search is made under.
        val byName = sources - KEYED_ON_VIDEO
        // [KO] lookupfix: what a cut round still owes is asked once, beside the
        // names and never inside their rounds: a round awaits every source, so an
        // owed one that hung again held a missing name to its budget and the
        // names after it were never asked. Its answer is taken between names
        // (never waited for there) and, last, within what the deadline has left.
        val owed = owedByVideo
        if (owed.isNotEmpty()) {
            owedAnswer.start {
                beforeLookupDeadline(deadline) {
                    lyricsFor(
                        videoId, primary.title, primary.artist, durationMs, album, owed, ordered,
                        prioritizeSyllableSync, isrc, onSourceStarted, watchedResult, onSourceCancelled,
                        language,
                    )
                }
            }
        }
        fun owedReady(): Result? = keepIfBetter(owedAnswer.ifDone())
        suspend fun askOwed(): Result? = keepIfBetter(owedAnswer.last(deadline.remainingMs()))
        if (byName.isEmpty()) return askOwed() ?: deadlineResult()
        val tried = mutableSetOf(primary.title to primary.artist)
        suspend fun retry(name: Pair<String, String>): Result? {
            owedReady()?.let { return it }
            if (!tried.add(name)) return null
            return tryName(name.first, name.second, byName) ?: owedReady()
        }
        suspend fun aheadName(): OriginalNames.Name? {
            val ahead = nameAhead ?: return null
            return beforeLookupDeadline(deadline) { ahead.await() }
        }
        // The title may name the song and a cover channel, never the record's
        // artist. Only after every name above has missed: ask the catalogue
        // which other artist has this title and search under that name.
        suspend fun retryCatalogOriginal(): Result? {
            if (!isVideo || durationMs <= 0L || deadline.expired()) return null
            val names = (listOf(title to artist) + alternatives).distinct()
            val originals = try {
                // [KO] RG2-3: a cover that never named its original asks under its channel.
                beforeLookupDeadline(deadline) { RecordingPick.find(names, durationMs, max = 2, actKnown = artistKnown) }
                    ?: emptyList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            for (original in originals) {
                if (original.title.isBlank() || original.artist.isBlank()) continue
                retry(original.title to original.artist)?.let { return it }
                retry(original.title to "")?.let { return it }
            }
            return null
        }
        val extra = com.music.bitchord.ko.KoCoverLyrics.variantsToRetry(variants.drop(1), artistKnown) // [KO] cover-lyrics
        if (extra.isNotEmpty()) {
            TrackLog.i(TAG, "lyrics: query variants for $videoId: n=${extra.size}", about = videoId)
        }
        // A cover with no original artist named: the singer was never going to
        // find it. Its swapped reading, then its title's resolved name (waited
        // for at most 2 s more), then the title alone; then the catalogue.
        if (!artistKnown) {
            // [KO] cover-lyrics: COV7 order, never the singer's names.
            com.music.bitchord.ko.KoCoverLyrics.retryWithoutArtist(
                alternatives = alternatives,
                resolve = { aheadName() },
                variants = extra,
                retry = { retry(it) },
                onResolved = { resolved, late ->
                    val line = com.music.bitchord.ko.KoCoverLyrics.logLine(title, artist, resolved, late)
                    TrackLog.i(TAG, line, about = videoId)
                },
                rowTitle = title, // [KO] herolyr
            )?.let { return it }
            retryCatalogOriginal()?.let { return it }
            askOwed()?.let { return it } // [KO] lookupfix: the owed answer, within what is left
            return deadlineResult()
        }
        // A cover's other reading — the swapped artist/song order — is sharper
        // than the title-only variant, which can find a different song of the
        // same name (11-07 5nxb792c-b4: the title alone found another song).
        for (alternative in alternatives) {
            retry(alternative)?.let { return it }
        }
        for ((index, variant) in extra.withIndex()) {
            retry(variant.title to variant.artist)?.let { found ->
                TrackLog.i(
                    TAG,
                    "lyrics: $videoId found at variant ${index + 1}/${extra.size} " +
                        "(title='${variant.title}', artist='${variant.artist}')",
                    about = videoId,
                )
                return found
            }
        }
        retryCatalogOriginal()?.let { return it }
        // Still nothing, and the name is written in Hangul: very often a Korean
        // spelling of a Japanese, Chinese or English song, which the catalogues
        // file under its own name. Ask for that name and search once more —
        // YouTube Music first, Gemini only if that doesn't do it.
        if (!OriginalNames.worthTrying(title, artist)) return deadlineResult()
        aheadName()?.let { name ->
            retry(name.title to name.artist)?.let { return it }
        }
        if (!deadline.expired()) {
            beforeLookupDeadline(deadline) { OriginalNames.fromGemini(title, artist) }?.let { name ->
                retry(name.title to name.artist)?.let { return it }
            }
        }
        return deadlineResult()
    }

    /** Sources that look a track up by its video id, whatever it is called. */
    private val KEYED_ON_VIDEO = setOf(
        LyricsSource.YOUTUBE_TRANSCRIPT,
        LyricsSource.YOUTUBE_MUSIC,
        LyricsSource.SIMP_MUSIC,
    )

    private suspend fun lyricsFor(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
        isrc: String?,
        onSourceStarted: ((LyricsSource) -> Unit)?,
        onSourceResult: ((LyricsSource, Result?, LyricsFailure?) -> Unit)?,
        onSourceCancelled: ((LyricsSource) -> Unit)?,
        language: LyricsAiGuard.Language?,
    ): Result? {
        // The last few answers, so the next track's lyrics looked up ahead of
        // time (see LyricsPrefetch) are the very lines the player then shows —
        // the same text is what lets the translation fetched with them be found.
        fun memoKey(bucket: String) = buildString {
            append(videoId).append('\u0000').append(title).append('\u0000').append(artist)
            append('\u0005').append(bucket)
            append('\u0006').append(album.orEmpty())
            append('\u0000').append(prioritizeSyllableSync)
            append('\u0000').append(isrc.orEmpty())
            order.forEach { append('\u0000').append(it.name) }
            append('\u0001')
            sources.map { it.name }.sorted().forEach { append('\u0000').append(it) }
        }
        // Probe neighbouring length buckets as well: rounding alone can still
        // split a catalogue/decoder pair that straddles a boundary.
        val memoKeys = durationBuckets(durationMs).map(::memoKey)
        val memoHit = synchronized(recent) { memoKeys.firstNotNullOfOrNull { recent[it] } }
        if (memoHit != null) {
            val heard = heardNow(videoId)
            if (!scriptRejects(videoId, language, memoHit.source, memoHit.lines) &&
                !soundRejects(videoId, memoHit, heard)
            ) {
                onSourceResult?.invoke(memoHit.source, memoHit, null)
                return memoHit
            }
            synchronized(recent) { memoKeys.forEach { recent.remove(it) } }
        }
        val found = lookUp(
            videoId, title, artist, durationMs, album, sources, order, prioritizeSyllableSync, isrc,
            onSourceStarted, onSourceResult, onSourceCancelled, language,
        )?.copy(searchedAs = title to artist)
        // Only an answer matched against a known length is worth reusing: one
        // made without it may be a looser match than the player would make.
        if (found != null && durationMs > 0L) {
            synchronized(recent) { recent[memoKeys[memoKeys.lastIndex / 2]] = found }
        }
        return found
    }

    /** The sources that can use a recording id, and so wait for [identify]. */
    private val USES_RECORDING = setOf(LyricsSource.LRC_RED, LyricsSource.LYRICS_PLUS, LyricsSource.BINI_LYRICS)

    /** What the app has heard from [videoId], or nothing when it never listened. */
    private suspend fun heardNow(videoId: String): List<LyricsWordAlign.Heard> =
        heardWordsFor?.let { provider ->
            try {
                provider(videoId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        }.orEmpty()

    /**
     * Whether [result]'s lines are words the sound did not sing — see
     * [LyricsMismatch]. A transcription made off this very video is never
     * rejected by it: it is the sound's own words, however few a lyric line
     * was recognised. A rejection is remembered per song, provider and sheet.
     */
    private suspend fun soundRejects(
        videoId: String,
        result: Result,
        heard: List<LyricsWordAlign.Heard>,
    ): Boolean {
        // [KO] herolyr: not judged by the words, but one the screen's words already refused stays refused
        // (11-19 Sltk38pDXV8: rejected, reloaded, and the kept transcript was locked again 3 ms later).
        if (result.source == LyricsSource.GEMINI_TRANSCRIPT) {
            return LyricsMismatch.isRejected(videoId, result.source, result.lines)
        }
        if (heard.size < LyricsMismatch.MIN_HEARD_WORDS) return false
        if (LyricsMismatch.isRejected(videoId, result.source, result.lines)) return true
        if (LyricsMismatch.sameWordsRejected(videoId, result.lines)) {
            TrackLog.i(TAG, "lyrics-mismatch: ${result.source.label} same words as a rejected sheet -> rejected", about = videoId)
            return true
        }
        // The alignment is a full DP table; keep it off the main thread even
        // for an in-memory answer the caller asked for on Main.
        val knownFit = measuredFitFor?.let { provider ->
            try {
                provider(videoId, result.lines)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        val verdict = withContext(Dispatchers.Default) {
            LyricsMismatch.judgeSheet(result.lines, heard, knownFit = knownFit)
        }
        if (!verdict.rejected) return false
        LyricsMismatch.rememberRejected(videoId, result.source, result.lines, verdict)
        TrackLog.i(TAG, LyricsMismatch.logLine(result.source, verdict), about = videoId)
        return true
    }

    /**
     * Whether a sheet is in the wrong language for the version the title
     * names. Rejected and remembered like [soundRejects], so the next variant
     * or provider is asked instead and the sheet is not fetched again.
     */
    private suspend fun scriptRejects(
        videoId: String,
        language: LyricsAiGuard.Language?,
        source: LyricsSource,
        lines: List<LyricLine>,
    ): Boolean {
        if (language == null) return false
        if (LyricsAiGuard.isScriptRejected(videoId, source, lines)) return true
        // Reading every character of a sheet is CPU work; keep it off the
        // caller's thread, which may be Main for an in-memory answer.
        val mismatch = withContext(Dispatchers.Default) {
            LyricsAiGuard.scriptMismatch(language, lines)
        }
        if (!mismatch) return false
        LyricsAiGuard.rememberScriptRejected(videoId, source, lines)
        TrackLog.i(TAG, "lyrics: script-mismatch provider=${source.label} title-language=$language", about = videoId)
        return true
    }

    /**
     * The most a source may take, all its requests together. One request is
     * already capped at six seconds; a source that chains several (search,
     * then details, then the file) is held to this as a whole. (PaxSenix's
     * keyed routes had 18 s; they were removed in 1.10.1, so every source
     * now has the same budget.)
     */
    @Suppress("UNUSED_PARAMETER")
    private fun budgetMs(source: LyricsSource): Long = 9_000L

    /**
     * How long the whole lookup may take, retries and catalogue searches
     * included. Between the per-source budget and the old unbounded walk of
     * every variant; on expiry the best sheet already found is returned.
     */
    internal const val LOOKUP_DEADLINE_MS = 12_000L

    /** [LOOKUP_DEADLINE_MS] as used; a seam so tests need not wait it out. */
    internal var lookupDeadlineMs = LOOKUP_DEADLINE_MS

    /** The search deadline in force, for the lyrics panel's own backstop. */
    val lookupDeadline: Long get() = lookupDeadlineMs

    // [KO] sync-test: an emulator behind the test proxy searches 3-5x slower
    // than a phone (11-02: 13 deadline hits in one emulator run, none in a
    // day on the S24), so songs lost their lyrics and could not be scored.
    // Only sync-test mode calls this; it never shortens the deadline.
    fun allowSlowTestDevice() {
        lookupDeadlineMs = maxOf(lookupDeadlineMs, SLOW_TEST_DEADLINE_MS)
    }

    private const val SLOW_TEST_DEADLINE_MS = 30_000L

    /**
     * The longest the Gemini transcription fallback is waited for, apart from
     * the search's deadline. Before 11-02 it had no bound at all. Public so a
     * screen test can shorten it; the app keeps its own matching backstop.
     */
    @Volatile
    var transcribeLimitMs = 120_000L

    internal class LookupDeadline(
        val totalMs: Long = LOOKUP_DEADLINE_MS,
        // Monotonic: a wall-clock read can jump backwards and hand the lookup
        // more time than it promised (a spinner past the deadline again).
        private val clock: () -> Long = System::nanoTime,
    ) {
        private val startedAtNs: Long = clock()

        /**
         * [KO] deadline: set when the search ran out of this time (or the answer
         * it got came from one that did), so a miss or untimed sheet it ended
         * with is not kept as final: "nothing in 12 s" may only mean slow sources.
         */
        @Volatile var cut: Boolean = false

        fun remainingMs(nowNs: Long = clock()): Long {
            val elapsedMs = (nowNs - startedAtNs) / 1_000_000L
            return (totalMs - elapsedMs).coerceIn(0L, totalMs)
        }

        fun expired(nowNs: Long = clock()): Boolean = remainingMs(nowNs) <= 0L
    }

    /** Runs [block] only while [deadline] has time left; null when it is already gone or runs out. */
    internal suspend fun <T> beforeLookupDeadline(deadline: LookupDeadline, block: suspend () -> T?): T? {
        val remaining = deadline.remainingMs()
        if (remaining <= 0L) return null
        return withTimeoutOrNull(remaining) { block() }
    }

    /** Where provider work runs, so a stuck request never holds a lookup open. */
    private val detached = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /** How long word-synced sources may keep a line-synced answer waiting. */
    private const val SYLLABLE_GRACE_MS = 8_000L

    private val recent = object : LinkedHashMap<String, Result>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Result>) = size > 32
    }

    private suspend fun lookUp(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
        isrc: String?,
        onSourceStarted: ((LyricsSource) -> Unit)?,
        onSourceResult: ((LyricsSource, Result?, LyricsFailure?) -> Unit)?,
        onSourceCancelled: ((LyricsSource) -> Unit)?,
        language: LyricsAiGuard.Language?,
    ): Result? = coroutineScope {
        val heard = heardNow(videoId)
        val sequence = (order + LyricsSource.offered)
            .distinct()
            .filter { it in sources && !it.hidden }

        // Every source but [SimpMusicLyrics] is asked for a name, and
        // YouTube's is not the name anyone catalogued. Cleaned once, here,
        // rather than by whichever source thought to do it for itself.
        val searchTitle = title.forLyricsSearch()
        val searchArtist = artist.artistForLyricsSearch()

        // Settled before anyone is asked for words, so every source that can
        // name the recording does. What the caller knows beats what we worked
        // out last time, and both beat asking again.
        val known = isrc?.takeIf { it.isNotBlank() } ?: isrcs[videoId]
        // Only the sources that can use a recording id wait for it; everyone
        // else starts at once instead of sitting out [IDENTIFY_TIMEOUT_MS].
        val identifying: Deferred<BiniLyrics.Hit?>? = if (known == null) {
            async(Dispatchers.IO) { identify(videoId, searchTitle, searchArtist, durationMs, album, sequence) }
        } else {
            null
        }
        val documents = SharedDocuments(this)

        // Every answer that has arrived, for the consensus log alone: read
        // after the winner is chosen, so it changes nothing and waits for
        // nobody.
        val answered = Collections.synchronizedList(mutableListOf<Pair<LyricsSource, Result>>()) // [KO] consensus

        // Genius is a plain text web scraper. To preserve bandwidth and avoid rate-limiting,
        // it starts lazily and is only contacted if all higher-priority synced sources miss.
        val racing: List<Pair<LyricsSource, Deferred<Result?>>> = sequence.map { source ->
            val startMode = if (source == LyricsSource.GENIUS) kotlinx.coroutines.CoroutineStart.LAZY else kotlinx.coroutines.CoroutineStart.DEFAULT
            source to async(Dispatchers.IO, start = startMode) {
                onSourceStarted?.invoke(source)
                try {
                    val hit = if (source in USES_RECORDING) identifying?.await() else null
                    val recording = known ?: hit?.isrc?.takeIf { it.isNotBlank() }
                    // Run apart and waited on with a deadline: a provider making
                    // several blocking requests in a row can't be interrupted
                    // mid-request, so it is left to finish on its own instead of
                    // holding the whole lookup past [budgetMs].
                    val work = detached.async {
                        fetch(
                            source, videoId, searchTitle, searchArtist, durationMs, album, recording, hit,
                            heard, language, documents::get,
                        )
                    }
                    val lines = try {
                        withTimeoutOrNull(budgetMs(source)) { work.await() }
                    } finally {
                        work.cancel()
                    }
                    val found = lines?.let { result(source, it) }
                    if (found != null) answered.add(source to found) // [KO] consensus
                    // A null body with a cancelled worker is the budget running
                    // out, not the provider saying it has nothing.
                    val failure = when {
                        found != null -> null
                        lines == null && work.isCancelled -> LyricsFailure.TIMEOUT
                        else -> LyricsFailure.NOT_FOUND
                    }
                    onSourceResult?.invoke(source, found, failure)
                    found
                } catch (cancelled: CancellationException) {
                    onSourceCancelled?.invoke(source)
                    throw cancelled
                } catch (error: Exception) {
                    onSourceResult?.invoke(source, null, LyricsFailure.from(error))
                    null
                }
            }
        }

        // Says afterwards whether the answer being taken is the odd one out of
        // the providers that answered, and is not allowed to say anything else:
        // the winner is already chosen when this runs.
        fun logConsensus(used: Result?) { // [KO] consensus
            val winner = used?.source ?: return
            val inHand = synchronized(answered) { answered.toList() }
            TrackLog.i(
                TAG,
                ProviderConsensus.logLine(
                    videoId,
                    winner.name,
                    ProviderConsensus.judge(
                        inHand.map { (source, answer) ->
                            ProviderConsensus.Candidate(
                                provider = source.name,
                                firstLineMs = answer.lines.firstOrNull { !it.isGap && it.timeMs > 0 }?.timeMs,
                                lines = answer.lines,
                            )
                        },
                        used = winner.name,
                    ),
                ),
                about = videoId,
            )
        }

        try {
            pick(
                racing.map { (source, job) -> source to suspend { job.await() } },
                prioritizeSyllableSync,
            ) { index ->
                // A line-synced answer is in hand. The sources still running
                // get [SYLLABLE_GRACE_MS] between them to beat it with a
                // word-synced one — all of them at once, so one slow server
                // early in the order no longer ends the wait for a faster one
                // further down that has already answered.
                // Only sources that *can* answer word by word are worth
                // the wait; a line-only one finishing later changes nothing.
                val rest = racing.drop(index + 1)
                    .filter { it.first != LyricsSource.GENIUS && it.first.wordSynced }
                wordSyncedWithin(rest, SYLLABLE_GRACE_MS)
            }.also { logConsensus(it) } // [KO] consensus
        } finally {
            // Whoever lost the race is no longer worth waiting on, and
            // coroutineScope will not return while they are still running.
            racing.forEach { it.second.cancel() }
            identifying?.cancel()
            documents.cancel()
        }
    }

    /**
     * The first word-synced result in [racing] order; failing that, the first
     * line-synced one; failing that, the first plain one. Without
     * [prioritizeSyllableSync], the first timed result wins outright.
     *
     * Plain and line-synced are kept apart: a plain result that happened to
     * arrive first must not shadow a line-synced one further down the order.
     *
     * [wordSyncedAfter] is asked once, with the place of the first line-synced
     * answer, whether a source after it beats it word by word; see
     * [wordSyncedWithin].
     */
    internal suspend fun pick(
        racing: List<Pair<LyricsSource, suspend () -> Result?>>,
        prioritizeSyllableSync: Boolean,
        wordSyncedAfter: suspend (index: Int) -> Result? = { null },
    ): Result? {
        var plain: Result? = null
        // [KO] YouTube Music's line timings stand behind every other source's, as
        // its plain text did: the order puts it ahead of the line-synced sources.
        var video: Result? = null
        for ((index, entry) in racing.withIndex()) {
            val (source, await) = entry
            // With something in hand already, Genius (plain text) is not worth asking.
            if ((plain != null || video != null) && source == LyricsSource.GENIUS) continue
            val found = runCatching { await() }.getOrNull() ?: continue
            if (found.lines.any { it.isWordSynced }) return found
            if (found.lines.any { it.timeMs > 0 }) {
                if (!prioritizeSyllableSync) return found
                if (source == LyricsSource.YOUTUBE_MUSIC) {
                    video = found
                    continue
                }
                return wordSyncedAfter(index) ?: found
            }
            if (plain == null) plain = found
        }
        return video ?: plain
    }

    /**
     * The first word-synced answer among [rest], in their order, waiting at
     * most [graceMs] for it. A source higher in the order that is still
     * running is waited for before a lower one that has answered is taken;
     * once time is up, the best that has answered wins.
     *
     * Wakes on a provider finishing, never on a clock tick: the old loop slept
     * 80 ms between looks, up to a hundred wake-ups per lookup on the battery.
     */
    internal suspend fun wordSyncedWithin(
        rest: List<Pair<LyricsSource, Deferred<Result?>>>,
        graceMs: Long,
    ): Result? {
        if (rest.isEmpty()) return null
        val better = withTimeoutOrNull(graceMs) {
            var pending = rest
            while (pending.isNotEmpty()) {
                // Answers are taken in priority order, not completion order:
                // a lower-priority word-synced answer waits while a higher
                // one is still being asked. Only the front of the list may be
                // taken; when it is still running, wait for it to finish.
                if (!pending.first().second.isCompleted) {
                    // Only the ones still running: selecting on an already
                    // finished job resumes at once, which would spin here.
                    val joined = pending.mapNotNull { (_, job) ->
                        job.takeIf { !it.isCompleted }
                    }
                    // Every job can finish between the check above and this
                    // list. A select with no clauses would wait out the whole
                    // grace; loop instead and read the now-complete answer.
                    if (joined.isEmpty()) continue
                    select<Unit> {
                        joined.forEach { it.onJoin { } }
                    }
                    continue
                }
                val (_, job) = pending.first()
                val answer = if (job.isCancelled) null else runCatching { job.await() }.getOrNull()
                if (answer != null && answer.lines.any { it.isWordSynced }) {
                    return@withTimeoutOrNull answer
                }
                pending = pending.drop(1)
            }
            null
        }
        if (better != null) return better
        // Time is up: take the best that has answered, in priority order.
        return rest.firstNotNullOfOrNull { (_, job) ->
            if (!job.isCompleted || job.isCancelled) {
                null
            } else {
                runCatching { job.await() }.getOrNull()
                    ?.takeIf { answer -> answer.lines.any { it.isWordSynced } }
            }
        }
    }

    private suspend fun fetch(
        source: LyricsSource,
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        isrc: String?,
        /** What [identify] already found, where it ran; saves a second search. */
        hit: BiniLyrics.Hit?,
        /** What the sound sang, when it has been heard; see [heardWordsFor]. */
        heard: List<LyricsWordAlign.Heard>,
        /** The language the playing title names, when it names one; see [LyricsAiGuard.namedLanguage]. */
        language: LyricsAiGuard.Language?,
        /** Fetches a document once per lookup, however many sources want it. */
        get: suspend (String) -> String?,
    ): List<LyricLine>? {
        // [KO] Only AMLL tells a 404 (an empty body) from a failure; the others get null for both, as before.
        val amllGet = get
        @Suppress("NAME_SHADOWING")
        val get: suspend (String) -> String? = { url -> amllGet(url)?.ifEmpty { null } }
        val found = when (source) {
            LyricsSource.AMLL_TTML -> AmllTtml.lyrics(title, artist, durationMs, videoId, amllGet)
            LyricsSource.LRC_RED -> LrcRed.lyrics(title, artist, durationMs, isrc, get)
            LyricsSource.BETTER_LYRICS -> BetterLyrics.lyrics(title, artist, durationMs, album)
            LyricsSource.BETTER_LYRICS_PORTATO -> BetterLyrics.portato(title, artist, durationMs, album)
            LyricsSource.LYRICS_PLUS -> LyricsPlus.lyrics(title, artist, durationMs, album, isrc)
            LyricsSource.SYNCLRC -> SyncLrc.lyrics(title, artist, durationMs)
            LyricsSource.QQ_MUSIC -> QqMusic.lyrics(title, artist, durationMs, get)
            LyricsSource.BINI_LYRICS ->
                (hit?.let { BiniLyrics.lyricsFor(it, get) }
                    ?: BiniLyrics.lyrics(title, artist, durationMs, album, isrc, get))
                    ?.also { remember(videoId, it.isrc) }
                    ?.lines
            LyricsSource.UNISON -> Unison.lyrics(title, artist, durationMs, album)
            LyricsSource.SIMP_MUSIC -> SimpMusicLyrics.lyrics(videoId, durationMs)
            LyricsSource.YOUTUBE_TRANSCRIPT -> YouTubeTranscriptLyrics.lyrics(videoId)
            LyricsSource.YOUTUBE_MUSIC -> YouTubeMusicLyrics.lyrics(videoId)
            LyricsSource.LRCLIB -> LrcLib.lyrics(title, artist, durationMs)
            LyricsSource.KUGOU -> KuGou.lyrics(title, artist, durationMs, album)
            LyricsSource.SODA -> SodaMusic.lyrics(title, artist, durationMs, get)
            LyricsSource.MEGALOBIZ -> Megalobiz.lyrics(title, artist)
            LyricsSource.GENIUS -> Genius.lyrics(title, artist)
            LyricsSource.VIBE -> VibeLyrics.lyrics(title, artist, durationMs)
            LyricsSource.BUGS -> BugsLyrics.lyrics(title, artist, durationMs)
            // Never raced: only ever the last resort of [search].
            LyricsSource.GEMINI_TRANSCRIPT -> null
        }
        // An instrumental's "pure music, please enjoy" is no lyrics, whoever relays it.
        if (found == null || KuGou.isInstrumentalNotice(found)) return null
        if (scriptRejects(videoId, language, source, found) || soundRejects(videoId, result(source, found), heard)) {
            // [KO] The id behind a refused sheet must not answer the later names of this song.
            if (source == LyricsSource.AMLL_TTML) AmllTtml.refuse(videoId, title, artist, durationMs)
            return null
        }
        return found
    }

    /**
     * Whichever source won, its lines get the same last pass: the answering
     * vocal split off the lead so it can be drawn under it. Done here rather
     * than in each parser because most of them write it as a bracket and only
     * [TtmlLyrics] knows it structurally — [withBackgroundVocals] leaves that
     * one's own split alone.
     */
    private fun result(source: LyricsSource, lines: List<LyricLine>) =
        Result(source, lines.withBackgroundVocals())

    /**
     * Longest the lookup will wait to find out which recording this is.
     *
     * Short on purpose. Knowing the recording makes every match better, but not
     * knowing it only puts things back where they were a release ago, and a
     * lyrics panel sitting empty because one host is having a slow morning is a
     * worse failure than a fuzzy match.
     */
    private const val IDENTIFY_TIMEOUT_MS = 2_500L

    /**
     * The one request made before the race: which recording is this?
     *
     * Skipped entirely when the source that answers it is switched off, and
     * given up on rather than waited out — see [IDENTIFY_TIMEOUT_MS]. What it
     * finds is remembered, so a track pays for this once rather than once per
     * lookup, and the hit is handed back so [BiniLyrics] need not search twice.
     */
    private suspend fun identify(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sequence: List<LyricsSource>,
    ): BiniLyrics.Hit? {
        if (LyricsSource.BINI_LYRICS !in sequence) return null
        val hit = withTimeoutOrNull(IDENTIFY_TIMEOUT_MS) {
            runCatching { BiniLyrics.identify(title, artist, durationMs, album) }.getOrNull()
        }
        if (hit == null) return null
        remember(videoId, hit.isrc)
        return hit
    }

    /** How many recordings to keep in hand; see [isrcs]. */
    private const val REMEMBERED = 100

    /**
     * The recording behind a video id, once something has worked it out.
     *
     * Bounded, least-recently-used, and in memory only. This is a shortcut,
     * not a store: losing it costs one fuzzy match, which is what every lookup
     * did before any of this, and keeping it on disk would mean keeping a
     * wrong answer on disk too.
     */
    private val isrcs: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(REMEMBERED, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, String>) = size > REMEMBERED
        },
    )

    private fun remember(videoId: String, isrc: String?) {
        if (isrc.isNullOrBlank() || videoId.isEmpty()) return
        isrcs.put(videoId, isrc)
    }

    /**
     * Documents fetched during one lookup, by URL, so two sources after the
     * same file make one request between them. That is the ordinary case, not
     * an edge: [BiniLyrics]' search answers with an [LrcRed] URL, and [LrcRed],
     * handed the ISRC that search found, asks for exactly that URL too.
     *
     * Each download runs in the lookup's own scope rather than the asking
     * source's, so the source that started it losing the race doesn't take
     * the other one's copy down with it; [cancel] ends whatever is left.
     */
    private class SharedDocuments(private val scope: CoroutineScope) {
        private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()

        /** [KO] An empty body is a definite 404 ([lyricsGetOrAbsent]); null is a failure. */
        suspend fun get(url: String): String? =
            inFlight.computeIfAbsent(url) { scope.async(Dispatchers.IO) { lyricsGetOrAbsent(url) } }.await()

        fun cancel() = inFlight.values.forEach { it.cancel() }
    }
}
