package com.music.bitchord.ko

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * fix1208 (user, 12-08): video songs showed "품질 업그레이드 중" although a video
 * row is never upgraded. The badge lit while the row buffered with lossless
 * requested and nothing measured, or while a race mark was set for it.
 */
class KoUpgradeBadgeTest {

    @Test
    fun `a video row never says upgrading, buffering or racing`() {
        assertFalse(KoUpgradeBadge.upgrading(videoRow = true, stillRacing = false, isLoading = true, losslessRequested = true, measured = null))
        assertFalse(KoUpgradeBadge.upgrading(videoRow = true, stillRacing = true, isLoading = false, losslessRequested = false, measured = null))
        assertFalse(KoUpgradeBadge.upgrading(videoRow = true, stillRacing = true, isLoading = true, losslessRequested = true, measured = null))
    }

    @Test
    fun `an audio row keeps upstream's rule`() {
        assertTrue(KoUpgradeBadge.upgrading(videoRow = false, stillRacing = false, isLoading = true, losslessRequested = true, measured = null))
        assertTrue(KoUpgradeBadge.upgrading(videoRow = false, stillRacing = true, isLoading = false, losslessRequested = false, measured = null))
        assertFalse(KoUpgradeBadge.upgrading(videoRow = false, stillRacing = false, isLoading = true, losslessRequested = false, measured = null))
        assertFalse(KoUpgradeBadge.upgrading(videoRow = false, stillRacing = false, isLoading = false, losslessRequested = true, measured = null))
    }

    @Test
    fun `the player badge asks the rule with the row's video flag`() {
        val root = File(".").canonicalFile
        val controls = listOf("../sharedUi/", "sharedUi/", "")
            .map { File(root, "${it}src/jvmSharedMain/kotlin/com/music/bitchord/ui/player/PlayerControls.kt") }
            .first { it.exists() }
            .readText()

        assertTrue(controls.contains("videoRow = song.isVideo"))
        assertTrue(controls.contains("KoUpgradeBadge.upgrading(videoRow, stillRacing, isLoading, losslessRequested, nerdStats)"))
        assertFalse(controls.contains("(isLoading && losslessRequested && nerdStats == null) -> LosslessLabel("))
    }
}
