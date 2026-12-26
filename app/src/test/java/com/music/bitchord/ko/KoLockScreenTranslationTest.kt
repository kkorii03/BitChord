package com.music.bitchord.ko

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Both lock screens show the translation under the lines (12-26, asked for on the v1.12 player). */
class KoLockScreenTranslationTest {
    private fun source(path: String): String =
        listOf(File(path), File("../$path")).first { it.exists() }.readText()

    @Test
    fun `the v1_12 lock screen player hands its translation to the lyrics panel`() {
        val player = source("app/src/main/java/com/music/bitchord/ui/lockscreen/LockScreenPlayer.kt")
        // Only settled lines are sent: an interim sheet would be translated for nothing.
        assertTrue(player.contains("rememberLockScreenTranslation(song.videoId, lyrics.lines.orEmpty().takeIf { lyrics.checked }.orEmpty())"))
        assertTrue(player.contains("subLines = translated,"))
        val panel = source("sharedUi/src/androidMain/kotlin/com/music/bitchord/ui/player/LockScreenNowPlaying.kt")
        assertTrue(panel.contains("subLines = subLines?.takeIf { it.size == lines?.size },"))
    }

    @Test
    fun `the lyrics lock screen uses the same translation`() {
        val screen = source("app/src/main/java/com/music/bitchord/lockscreen/LockScreenLyricsActivity.kt")
        assertTrue(screen.contains("rememberLockScreenTranslation(song?.videoId, lines)"))
        assertTrue(screen.contains("subLines = translated,"))
    }
}
