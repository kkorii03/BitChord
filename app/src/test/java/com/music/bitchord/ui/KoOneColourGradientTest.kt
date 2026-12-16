package com.music.bitchord.ui

import com.music.bitchord.TestFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * vc246 crashed on opening the lyrics in low-power mode: the lyrics skeleton
 * drew `Brush.horizontalGradient(colors = listOf(oneColour))`, and Compose
 * throws "colors must have length of at least 2" when it draws such a brush.
 *
 * Source-level, like [SettingsForkRegressionTest]: the skeleton is Compose and
 * cannot be drawn in a JVM test. A gradient over a literal one-colour list is
 * a crash waiting for its draw, wherever it is.
 */
class KoOneColourGradientTest {

    private val oneColour = Regex(
        """Gradient\(\s*(colors\s*=\s*)?listOf\(\s*[^,()]*(\([^()]*\))?\s*\)\s*,?\s*\)""",
    )

    @Test
    fun noGradientOverASingleColour() {
        val roots = listOf("app/src/main", "sharedUi/src", "shared/src/jvmSharedMain")
            .map { TestFiles.file(it) }
            .filter { it.isDirectory }
        assertTrue("source folders not found", roots.isNotEmpty())
        val hits = roots.flatMap { root ->
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" && !it.invariantSeparatorsPath.contains("Test/") && "/test/" !in it.invariantSeparatorsPath }
                .filter { oneColour.containsMatchIn(it.readText()) }
                .map { it.relativeTo(TestFiles.repositoryRoot()).invariantSeparatorsPath }
                .toList()
        }
        assertEquals("one-colour gradients crash when drawn: $hits", emptyList<String>(), hits)
    }

    @Test
    fun lyricsSkeletonStillHasItsStillFill() {
        val src = TestFiles.file("sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/ui/player/PlayerLyrics.kt").readText()
        val skeleton = src.substringAfter("fun LyricsSkeleton(")
            .substringBefore("onDrawBehind { drawRect(brush) }")
        assertTrue(
            "low power keeps a plain fill for the skeleton bars",
            skeleton.contains("SolidColor(Color.White.copy(alpha = 0.10f))"),
        )
    }
}
