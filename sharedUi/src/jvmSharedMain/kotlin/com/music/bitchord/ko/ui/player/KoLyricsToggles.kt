package com.music.bitchord.ko.ui.player

import androidx.compose.runtime.Composable
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.ui.player.LyricsToggles
import com.music.bitchord.ui.player.LyricsTranslationUi

/**
 * [KO] no-romanization: upstream 1.11's [LyricsToggles] without the romanization
 * button, which the fork never offers (no pronunciation line for foreign lyrics).
 *
 * Karaoke off: the left side stays empty and the right side is the translate
 * button, the fork's layout before 1.11. Karaoke on: translate moves left, where
 * upstream puts it beside romanization, and the mic keeps the right side.
 */
@Composable
internal fun KoLyricsToggles(
    translation: LyricsTranslationUi,
    lyrics: List<LyricLine>?,
    karaoke: Boolean,
    left: Boolean,
    enabled: Boolean = true,
    onKaraokeTouch: () -> Unit = {},
) {
    when {
        left -> if (karaoke) {
            LyricsToggles(translation, lyrics, karaoke = false, left = false, enabled = enabled)
        }
        else -> LyricsToggles(translation, lyrics, karaoke, left = false, enabled = enabled, onKaraokeTouch = onKaraokeTouch)
    }
}
