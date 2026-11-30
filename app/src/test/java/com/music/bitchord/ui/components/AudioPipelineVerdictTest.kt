package com.music.bitchord.ui.components

import com.music.bitchord.playback.audio.bitperfect.BitPerfectOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The bit-exact readout names the first stage that alters the samples, in the
 * same order the signal meets them. The old string version returned "Yes" in
 * English inside a Korean dialog; this keeps the truth table while making the
 * label localisable.
 *
 * v1.10.1's cases (Bluetooth never bit-exact, exclusive output integer-exact
 * only when verified, direct AudioTrack only "requested", wired integer-exact
 * still positive) are asserted on the same verdict values; their sentences are
 * rendered by a composable in the app's language.
 */
class AudioPipelineVerdictTest {

    @Test
    fun dsdWinsOverEveryLaterStage() {
        assertEquals(
            BitExactVerdict.DsdToPcm,
            bitExactVerdict(
                dsd = true,
                outputExact = false,
                loudnessActive = true,
                eqActive = true,
                spatialActive = true,
            ),
        )
    }

    @Test
    fun theFirstActiveDspStageIsNamed() {
        assertEquals(
            BitExactVerdict.Loudness,
            bitExactVerdict(false, false, loudnessActive = true, eqActive = true, spatialActive = true),
        )
        assertEquals(
            BitExactVerdict.Equalizer,
            bitExactVerdict(false, false, loudnessActive = false, eqActive = true, spatialActive = true),
        )
        assertEquals(
            BitExactVerdict.Spatial,
            bitExactVerdict(false, false, loudnessActive = false, eqActive = false, spatialActive = true),
        )
    }

    @Test
    fun anIdleDspChainFallsThroughToTheSinkVerdict() {
        assertEquals(
            BitExactVerdict.Exact,
            bitExactVerdict(false, outputExact = true, loudnessActive = false, eqActive = false, spatialActive = false),
        )
        assertEquals(
            BitExactVerdict.Downstream,
            bitExactVerdict(false, outputExact = false, loudnessActive = false, eqActive = false, spatialActive = false),
        )
    }

    @Test
    fun bluetoothIsNeverReportedAsBitExact() {
        val verdict = bitExactVerdict(
            dsd = false,
            outputExact = true,
            loudnessActive = false,
            eqActive = false,
            spatialActive = false,
            bluetooth = true,
            bluetoothCodec = "LDAC",
        )
        assertEquals(BitExactVerdict.BluetoothLossy, verdict)
        assertNull(bitPerfectVerdict(dsd = false, bitPerfect = BitPerfectOutput.Status()))
    }

    @Test
    fun verifiedExclusiveOutputDoesNotClaimSourceLosslessness() {
        val verified = BitPerfectOutput.Status(
            active = true,
            deviceName = "USB DAC",
            exact = true,
            verified = true,
        )
        assertEquals(BitExactVerdict.IntegerExact, bitPerfectVerdict(dsd = false, bitPerfect = verified))
        assertEquals(
            BitExactVerdict.MixerUnverified,
            bitPerfectVerdict(dsd = false, bitPerfect = verified.copy(verified = false)),
        )
        assertEquals(
            BitExactVerdict.NotLosslessSource,
            bitPerfectVerdict(dsd = false, bitPerfect = verified.copy(exact = false)),
        )
        // DSD keeps its own verdict even on the exclusive output.
        assertNull(bitPerfectVerdict(dsd = true, bitPerfect = verified))
    }

    @Test
    fun directAudioTrackIsNotReportedAsVerifiedActive() {
        val verdict = directStatusText(
            bitPerfectDriver = null,
            directPlaybackActual = true,
            directPlaybackRejected = false,
            directPlaybackSupported = true,
        )
        assertEquals("요청됨(Direct AudioTrack, 믹서 우회 확인 안 됨)", verdict)
    }

    @Test
    fun wiredIntegerExactOutputKeepsThePositiveVerdict() {
        val verdict = bitExactVerdict(
            dsd = false,
            outputExact = true,
            loudnessActive = false,
            eqActive = false,
            spatialActive = false,
        )
        assertEquals(BitExactVerdict.Exact, verdict)
        assertNull(bitPerfectVerdict(dsd = false, bitPerfect = BitPerfectOutput.Status()))
    }
}
