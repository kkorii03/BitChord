package com.music.bitchord.ko

import com.music.bitchord.data.innertube.InnerTubeXResolver
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * itx014: InnerTubeX 0.14 never reads the 0.7 EJS-preprocessed players
 * (`innertubex_players/`, ~4 MB each, plus fix1208 `.failed` marks), and the
 * prep that wrote them is gone (KoEjsPlayerPrep's old tests went with it).
 * The folder must not stay on the phone: init clears it once, off the caller's
 * thread, and leaves the rest of filesDir alone. Fails on the old code, which
 * created and kept the folder.
 */
class KoEjsPlayerPrepTest {

    private val dir = Files.createTempDirectory("bitchord-itx-old-players").toFile()

    private val store = object : InnerTubeXResolver.ConfigStore {
        override fun getString(key: String): String? = null
        override fun getLong(key: String): Long? = null
        override fun putString(key: String, value: String) = Unit
        override fun putLong(key: String, value: Long) = Unit
    }

    @AfterTest
    fun tearDown() {
        InnerTubeXResolver.resetWarmForTest()
        dir.deleteRecursively()
    }

    private fun seedOldPlayers(): File {
        val old = File(dir, "innertubex_players").apply { mkdirs() }
        File(old, "0123456789abcdef.js").writeText("prepared player")
        File(old, "4478f82b.failed").writeText("")
        File(dir, "keep.txt").writeText("other app file")
        return old
    }

    @Test
    fun `clearing removes the old players and their failed marks only`() {
        val old = seedOldPlayers()
        InnerTubeXResolver.clearOldPlayers(dir)
        assertFalse(old.exists())
        assertTrue(File(dir, "keep.txt").exists())
    }

    @Test
    fun `init clears the old players folder in the background`() = runBlocking {
        val old = seedOldPlayers()
        InnerTubeXResolver.init(dir, store, null)
        withTimeout(10_000) { while (old.exists()) delay(20) }
        assertTrue(File(dir, "keep.txt").exists())
    }

    @Test
    fun `init with no old folder creates nothing`() {
        InnerTubeXResolver.init(dir, store, null)
        assertFalse(File(dir, "innertubex_players").exists())
    }
}
