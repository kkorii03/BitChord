package com.music.bitchord.ko

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricsTranslation
import com.music.bitchord.playback.TranslationAhead
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The translation both lock screens hang small under each line: the same one
 * the player shows, usually already made ahead of time and answered from the
 * cache. Null while there is none, or when the song is already in the
 * listener's language.
 *
 * Kept per song and words, not per list: lines re-timed onto the recording
 * arrive as a new list, and the translation stays up while it follows them.
 */
@Composable
internal fun rememberLockScreenTranslation(videoId: String?, lines: List<LyricLine>): List<LyricLine>? {
    val context = LocalContext.current
    val textKey = remember(lines) { lines.joinToString("\n") { it.text } }
    var translated by remember(videoId, textKey) { mutableStateOf<List<LyricLine>?>(null) }
    LaunchedEffect(videoId, lines) {
        val id = videoId ?: return@LaunchedEffect
        if (lines.isEmpty()) return@LaunchedEffect
        val target = TranslationAhead.targetLanguage(context)
        val result = try {
            withContext(Dispatchers.IO) { LyricsTranslation.translate(id, lines, target) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        (result as? LyricsTranslation.Result.Translated)?.lines
            ?.takeIf { it.size == lines.size }
            ?.let { translated = it }
    }
    return translated
}
