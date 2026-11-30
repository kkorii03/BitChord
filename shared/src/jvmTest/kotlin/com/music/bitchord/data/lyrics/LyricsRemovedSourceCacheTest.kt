package com.music.bitchord.data.lyrics

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * up1101: Musixmatch and PaxSenix were removed (upstream 1.10.1). A lookup an older build kept
 * on disk from one of them must not crash the read or take the other kept answers with it: it
 * reads as not kept (so the song is asked again), its file stays, and its neighbours still load.
 * The words are made up.
 */
class LyricsRemovedSourceCacheTest {

    private val removed = listOf("PAXSENIX", "PAXSENIX_SPOTIFY", "PAXSENIX_MUSIXMATCH", "MUSIXMATCH")

    private fun result(source: LyricsSource) =
        LyricsRepository.Result(source, listOf(LyricLine(1_000L, "made up line")))

    @Test
    fun aKeptAnswerFromARemovedSourceReadsAsNotKeptAndSparesTheOthers() {
        val previousKeep = LyricsTranslation.keepDir
        val directory = Files.createTempDirectory("bitchord-removed-source").toFile()
        LyricsTranslation.keepDir = directory
        try {
            LyricsDiskCache.write("kept", result(LyricsSource.KUGOU))
            removed.forEach { name -> LyricsDiskCache.write("old-$name", result(LyricsSource.LRCLIB)) }
            val files = File(directory, "lyrics_v1").listFiles { f -> f.name.endsWith(".json") }.orEmpty()
            assertEquals(1 + removed.size, files.size)

            // Rewrite each LRCLIB entry as an older build would have saved it from a removed source.
            val oldFiles = files.filter { "\"LRCLIB\"" in it.readText() }
            assertEquals(removed.size, oldFiles.size)
            oldFiles.zip(removed).forEach { (file, name) ->
                file.writeText(file.readText().replace("\"LRCLIB\"", "\"$name\""))
            }

            removed.forEach { name -> assertNull(LyricsDiskCache.read("old-$name"), name) }
            val kept = assertNotNull(LyricsDiskCache.read("kept")?.result)
            assertEquals(LyricsSource.KUGOU, kept.source)
            assertEquals(1_000L, kept.lines.single().timeMs)
            assertTrue(oldFiles.all { it.exists() }, "a read never deletes a kept file")
        } finally {
            LyricsTranslation.keepDir = previousKeep
            directory.deleteRecursively()
        }
    }
}
