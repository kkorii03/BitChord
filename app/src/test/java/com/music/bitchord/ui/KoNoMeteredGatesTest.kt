package com.music.bitchord.ui

import com.music.bitchord.TestFiles
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 12-17 user decision: "Wi-Fi일 때만 조건있는거 다 삭제해" (unlimited mobile data).
 * Every connected network counts as unmetered, downloads and Drive backups are
 * never held for Wi-Fi, and the Wi-Fi/cellular switches are gone from Settings.
 * Low-power gates are untouched. Source-level: the parts are Android/Compose.
 */
class KoNoMeteredGatesTest {

    private fun src(path: String) = TestFiles.file(path).readText()

    private val settings = src("app/src/main/java/com/music/bitchord/data/settings/AppSettings.kt")

    @Test
    fun anyConnectionCountsAsUnmetered() {
        val watch = settings.substringAfter("private fun watchConnection(").substringBefore("registerDefaultNetworkCallback")
        assertFalse("the metered flag is not read from the OS", watch.contains("isActiveNetworkMetered"))
        assertTrue("connected = unmetered, no network = null (offline)", watch.contains("activeNetwork == null) null else false"))
    }

    @Test
    fun downloadsAreNeverWifiOnly() {
        assertFalse("a stored Wi-Fi-only choice is not loaded", settings.contains("prefs.getBoolean(KEY_WIFI_ONLY_DOWNLOADS"))
        val setter = settings.substringAfter("fun setWifiOnlyDownloads(").substringBefore("\n    }")
        assertTrue("the setter cannot turn it back on", setter.contains("wifiOnlyDownloads.value = false"))
        assertFalse(setter.contains("wifiOnlyDownloads.value = value"))
    }

    @Test
    fun driveBackupRunsOnAnyConnection() {
        val drive = src("app/src/main/java/com/music/bitchord/data/backup/DriveBackup.kt")
        assertFalse("no UNMETERED constraint", drive.contains("NetworkType.UNMETERED"))
    }

    @Test
    fun settingsShowNoWifiOrCellularSwitches() {
        val sheet = src("app/src/main/java/com/music/bitchord/ui/screens/SettingsSheet.kt")
        for (id in listOf("download_wifi_only", "animated_cover_cellular", "on_mobile_data")) {
            assertFalse("Settings row $id is gone", sheet.contains("R.string.$id)"))
        }
        val drive = src("app/src/main/java/com/music/bitchord/ui/screens/DriveBackupScreen.kt")
        assertFalse("Drive over-cellular switch is gone", drive.contains("R.string.drive_over_cellular"))
    }
}
