package com.music.bitchord.ui

import com.music.bitchord.TestFiles
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * vc246 (12-17 log): Karaoke was switched on at 00:29:35, but the 27 MB stems
 * model was only fetched at the first mic tap (00:30:00, ready 3.7 s later),
 * so the first tap waited for the download as well as the first separation.
 *
 * Source-level, like [SettingsForkRegressionTest]: the alert is Compose.
 */
class KoKaraokeEarlyModelTest {

    private val confirm = TestFiles.file("app/src/main/java/com/music/bitchord/ui/screens/KaraokeAlert.kt")
        .readText()
        .substringAfter("onConfirm = {")
        .substringBefore("onDismiss =")

    @Test
    fun switchingKaraokeOnFetchesItsModel() {
        assertTrue("the model fetch starts when Karaoke is confirmed", confirm.contains("AutomixModels.downloadKaraoke()"))
        assertTrue("the setting is still saved first", confirm.indexOf("setKaraokeFeature(true)") in 0 until confirm.indexOf("downloadKaraoke"))
    }

    @Test
    fun theEarlyFetchStaysOffUnsupportedPhones() {
        // 12-17: the user has unlimited data, so the fetch runs on any connection.
        assertTrue("no Wi-Fi-only condition", !confirm.contains("meteredConnection"))
        assertTrue("a phone too slow for Karaoke fetches nothing", confirm.contains("KaraokeDevice.unsupported.value"))
    }
}
