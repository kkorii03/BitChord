package com.music.bitchord.ko

import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.playback.smart.HqAudioVerify.Outcome
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KoUpgradeProofRetryTest {
    @Test
    fun aDownloadTimeoutKeepsTheExistingRetryOpen() {
        val report = SourceResolver.SearchReport()
        report.noteUpgradeProof(Outcome.Unavailable(transient = true, downloadTimedOut = true))
        assertFalse(report.allConclusive)
        assertFalse(report.retryOnlyMeetsRests("demo"))
    }

    @Test
    fun aWordsDeferralOrOtherFailureDoesNotArmThePositionRetry() {
        val report = SourceResolver.SearchReport()
        report.noteUpgradeProof(Outcome.Unavailable(transient = true, waitingForYouTubeWords = true))
        report.noteUpgradeProof(Outcome.Unavailable(transient = true))
        report.noteUpgradeProof(Outcome.Mismatch)
        assertTrue(report.allConclusive)
    }

    @Test(timeout = 5_000)
    fun wordsWakeTheWaiterOnlyForItsTrack() = runBlocking {
        val events = KoYouTubeWordsReady()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { events.await("demo") { false } }
        events.kept("another track")
        assertFalse(waiting.isCompleted)
        events.kept("demo")
        waiting.await()
    }

    @Test(timeout = 5_000)
    fun wordsSavedBeforeSubscriptionStillWakeTheWaiter() = runBlocking {
        val events = KoYouTubeWordsReady()
        events.kept("demo")
        events.await("demo") { true }
    }
}
