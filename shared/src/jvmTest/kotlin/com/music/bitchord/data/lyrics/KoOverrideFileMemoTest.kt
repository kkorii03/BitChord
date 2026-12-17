package com.music.bitchord.data.lyrics

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OPT1226: phone 12-15..17, the override file had grown to 3.2MB, past the 2MB
 * cap on holding its decode, and every read decoded the whole file again:
 * 749 decodes, 737 of the same unchanged file. Reads of a big file now decode
 * once per song until the file changes, and still see every change.
 */
class KoOverrideFileMemoTest {

    private fun tempFile(): File {
        val dir = Files.createTempDirectory("lyrics-overrides-memo").toFile()
        return File(dir, LyricsOverrideFile.FILE_NAME)
    }

    /** A version-1 file over 2MB: [songs] songs of 20 long lines, [marker] in the first line of "A". */
    private fun bigJson(marker: String, songs: Int = 320): String {
        val filler = "x".repeat(400)
        val body = (0 until songs).joinToString(",") { index ->
            val id = if (index == 0) "A" else if (index == 1) "B" else "song$index"
            val lines = (0 until 20).joinToString(",") { line ->
                val text = if (index == 0 && line == 0) marker else "$filler $line"
                """{"t":${1000L * (line + 1)},"x":"$text"}"""
            }
            """"$id":{"source":"LRCLIB","savedAt":1,"kind":"recheck","lines":[$lines]}"""
        }
        return """{"version":1,"songs":{$body}}"""
    }

    private fun bigFile(marker: String = "first"): File {
        val file = tempFile()
        assertTrue(LyricsOverrideFile.restore(file, bigJson(marker)))
        assertTrue("the file must be past the 2MB cap", file.length() > 2L * 1024 * 1024)
        return file
    }

    @Test
    fun aBigFileIsDecodedOnceForRepeatedReads() {
        val file = bigFile()
        val before = LyricsOverrideFile.decodes
        assertNotNull(LyricsOverrideFile.read(file, "A"))
        assertNotNull(LyricsOverrideFile.read(file, "A"))
        assertNull(LyricsOverrideFile.read(file, "no-such-song"))
        assertNotNull(LyricsOverrideFile.read(file, "A"))
        assertEquals(1, LyricsOverrideFile.decodes - before)
    }

    @Test
    fun anotherSongWithAnOverrideIsDecodedOnceToo() {
        val file = bigFile()
        assertNotNull(LyricsOverrideFile.read(file, "A"))
        val before = LyricsOverrideFile.decodes
        assertNotNull(LyricsOverrideFile.read(file, "B"))
        assertNotNull(LyricsOverrideFile.read(file, "B"))
        assertNotNull(LyricsOverrideFile.read(file, "A"))
        assertEquals(1, LyricsOverrideFile.decodes - before)
    }

    @Test
    fun aWriteIsSeenByTheNextRead() {
        val file = bigFile()
        assertEquals("first", LyricsOverrideFile.read(file, "A")!!.lines.first().text)
        val fresh = LrcLib.parseLrc("[00:01.00]rewritten line")
        assertTrue(LyricsOverrideFile.write(file, "A", fresh, LyricsSource.LRCLIB))
        assertEquals("rewritten line", LyricsOverrideFile.read(file, "A")!!.lines.first().text)
        assertTrue(LyricsOverrideFile.remove(file, "B"))
        assertNull(LyricsOverrideFile.read(file, "B"))
    }

    @Test
    fun aChangeMadeOutsideIsSeenByTheNextRead() {
        val file = bigFile()
        assertEquals("first", LyricsOverrideFile.read(file, "A")!!.lines.first().text)
        val stamp = file.lastModified()
        file.writeText(bigJson("changed outside, longer"))
        file.setLastModified(stamp + 5_000)
        assertEquals("changed outside, longer", LyricsOverrideFile.read(file, "A")!!.lines.first().text)
    }
}
