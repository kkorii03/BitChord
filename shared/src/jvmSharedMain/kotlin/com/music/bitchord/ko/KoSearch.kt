package com.music.bitchord.ko

import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.YtMusicRepository.SearchPage
import com.music.bitchord.data.innertube.Innertube
import com.music.bitchord.data.innertube.InnertubeParser
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/** Search helpers kept out of the upstream file. */
object KoSearch {

    /** English rows looked at, and how long they may hold up a page that is already here. */
    private const val ENGLISH_ROWS = 3
    private const val ENGLISH_EXTRA_WAIT_MS = 1_500L

    /**
     * The search screen's first page, with the famous song YouTube left out put back.
     *
     * Asked in Korean (`hl=ko`), YouTube Music's Songs search sometimes drops the very song an
     * English query names: "youngblood" never returned 5 Seconds of Summer (12-23, every region
     * asked), and "Sugar" came and went between two asks. Asked in English the same song is the
     * first row. So a query in Latin letters is also asked in English beside the ordinary ask,
     * and [withEnglishRows] adds what is missing. Queries in Hangul never lost their song and
     * cost nothing extra; background searches keep calling [YtMusicRepository.searchPage].
     */
    suspend fun searchPage(query: String, filter: SearchFilter, anonymous: Boolean): Result<SearchPage> =
        searchPage(
            query, filter, Innertube.currentLanguage,
            page = { YtMusicRepository.searchPage(query, filter, anonymous) },
            english = {
                InnertubeParser.parseSearchPage(
                    Innertube.searchAnonymous(query, SearchFilter.SONGS.params, hl = "en", gl = Innertube.currentRegion),
                ).rows
            },
        )

    internal suspend fun searchPage(
        query: String,
        filter: SearchFilter,
        language: String,
        page: suspend () -> Result<SearchPage>,
        english: suspend () -> List<SearchResult>,
    ): Result<SearchPage> {
        if (!asksEnglishToo(query, filter, language)) return page()
        return coroutineScope {
            val extra = async(Dispatchers.IO) {
                try {
                    english()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList() // An extra: the ordinary page stands without it.
                }
            }
            try {
                page().map { found ->
                    val rows = withTimeoutOrNull(ENGLISH_EXTRA_WAIT_MS) { extra.await() }.orEmpty()
                    found.copy(rows = withEnglishRows(query, filter, found.rows, rows))
                }
            } finally {
                extra.cancel()
            }
        }
    }

    internal fun asksEnglishToo(query: String, filter: SearchFilter, language: String): Boolean =
        (filter == SearchFilter.SONGS || filter == SearchFilter.ALL) &&
            !language.startsWith("en", ignoreCase = true) &&
            query.any(Char::isLetter) &&
            query.none { it.isLetter() && Character.UnicodeScript.of(it.code) != Character.UnicodeScript.LATIN }

    /**
     * [rows] with each of the first [ENGLISH_ROWS] English tracks that says every word of [query]
     * and is missing, at its English rank; on the mixed page only the first one, under the top card.
     */
    internal fun withEnglishRows(
        query: String,
        filter: SearchFilter,
        rows: List<SearchResult>,
        english: List<SearchResult>,
    ): List<SearchResult> {
        val words = fold(query).split(' ').filter(String::isNotEmpty)
        if (words.isEmpty()) return rows
        val songs = rows.mapNotNull(::songOf)
        val ids = songs.mapTo(HashSet()) { it.videoId }
        val names = songs.mapTo(HashSet(), ::nameOf)
        val mixed = filter == SearchFilter.ALL
        val head = if (mixed && rows.firstOrNull().let { it != null && it !is SearchResult.Track }) 1 else 0
        val out = rows.toMutableList()
        english.filterIsInstance<SearchResult.Track>().take(if (mixed) 1 else ENGLISH_ROWS).forEachIndexed { rank, row ->
            val said = fold("${row.song.title} ${row.song.artist}")
            if (words.all { it in said } && ids.add(row.song.videoId) && names.add(nameOf(row.song))) {
                out.add((head + rank).coerceAtMost(out.size), row)
            }
        }
        return out
    }

    private fun songOf(row: SearchResult): Song? = when (row) {
        is SearchResult.TopTrack -> row.song
        is SearchResult.Track -> row.song
        is SearchResult.Browse -> null
    }

    private fun nameOf(song: Song) = fold(song.title) + "|" + fold(song.artist)

    /** Lower case, accents off, apostrophes joined ("don't" = "dont"), other punctuation a space. */
    private fun fold(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKD).lowercase(Locale.ROOT)
            .replace(JOINED, "").replace(APART, " ").trim()

    private val JOINED = Regex("""[\p{M}'’`]""")
    private val APART = Regex("""[^\p{L}\p{N}]+""")

    /**
     * The failure to report when Music answered with an empty page and the
     * youtube.com fallback failed.
     *
     * A failed fallback used to be indistinguishable from a fallback that
     * genuinely matched nothing, so the Songs/VIDEOS tabs showed "no results"
     * for a connection that never completed. An actual empty answer still stays
     * a successful empty page. When Music itself failed, its own failure is the
     * one [searchPage] reports, so nothing is chosen here.
     */
    internal fun fallbackFailureWhenMusicHasNoRows(
        music: Result<SearchPage>,
        fallback: Result<List<Song>>,
    ): Throwable? = if (music.isSuccess && fallback.isFailure) fallback.exceptionOrNull() else null
}
