package com.music.bitchord.ui.components

import com.music.bitchord.ui.icons.SfIcons
import com.music.bitchord.ui.theme.AppType
import com.music.bitchord.ui.theme.trackingFor

import android.media.AudioFormat
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.NerdStats
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.AudioOutputStatus
import com.music.bitchord.playback.AudioRouting
import com.music.bitchord.playback.audio.LosslessOutput
import com.music.bitchord.playback.audio.bluetooth.CodecSettings
import com.music.bitchord.playback.audio.bitperfect.BitPerfectOutput
import com.music.bitchord.playback.dsd.DsdFilter
import com.music.bitchord.playback.dsd.DsdFormat
import com.music.bitchord.playback.smart.HqVerificationStore
import com.music.bitchord.ui.screens.localizedLabel
import com.music.bitchord.data.sources.SourceTrackKeys
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Whether decoded samples are reaching the output unaltered, and what is
 * altering them when they aren't.
 *
 * Worth stating outright rather than leaving to be inferred from the rows
 * above it, because it is the one claim in this dialog a listener might act
 * on, and because the app otherwise breaks bit-exactness whenever the
 * equaliser or spatial audio is switched on without saying so anywhere.
 *
 * There are two independent ways to lose it, and the ordering names the
 * *first* one in the signal chain, which is also the first thing someone
 * would change to get it back:
 *
 * 1. A DSP stage is running. Every one of these is a filter or a gain, and
 *    none of them can run and leave the output bit-exact.
 * 2. The output encoding cannot carry the source — a 24-bit stream on a route
 *    that will not open a float track, or 32-bit integer PCM, which no
 *    AudioTrack route can carry. [outputExact] is the sink's own verdict on
 *    that; see `PrecisionAudioSink.publishOutputExactness`.
 *
 * Exactness here stops at the app and at integer sample values: Android's
 * mixer may still resample what leaves it, and a lossy decoder that happens to
 * emit integer PCM (no encoder priming) is not detected. The exclusive output
 * ([bitPerfect], set under Settings → Bit-perfect output) is the one path where
 * the samples reach the DAC unchanged, and every DSP stage is bypassed there.
 * The verdict below therefore says "integer-exact", not "source lossless".
 */
internal enum class BitExactVerdict {
    DsdToPcm,
    // v1.10.1: the exclusive-output outcomes, kept as values like the rest so
    // the truth table stays testable without a Compose runtime.
    DacLimited,
    IntegerExact,
    MixerUnverified,
    NotLosslessSource,
    Loudness,
    Equalizer,
    Spatial,
    BluetoothLossy,
    Exact,
    Downstream,
}

// [KO] v1.10.1's "Direct" row wording, kept as a helper as upstream made it,
// but in Korean like the rest of this dialog's output-device rows. A direct
// AudioTrack is only *requested*; whether the mixer was really bypassed is
// not observable, so it is not reported as active any more.
internal fun directStatusText(
    bitPerfectDriver: String?,
    directPlaybackActual: Boolean,
    directPlaybackRejected: Boolean,
    directPlaybackSupported: Boolean,
): String = when {
    bitPerfectDriver != null -> "활성($bitPerfectDriver, 믹서 우회)"
    directPlaybackActual -> "요청됨(Direct AudioTrack, 믹서 우회 확인 안 됨)"
    directPlaybackRejected -> "거부됨"
    directPlaybackSupported -> "지원됨 (프레임워크 믹스)"
    else -> "지원 안 됨 (믹스 경로)"
}

/**
 * Which stage breaks bit-exactness, in signal-chain order.
 *
 * Kept as a value rather than a finished sentence so the screen can render it
 * in the app's language: this used to return "Yes" in the middle of an
 * otherwise Korean dialog, and the Korean branches could not be translated at
 * all. The ordering is unchanged — DSD first, then each DSP stage, then the
 * sink's own verdict.
 */
internal fun bitExactVerdict(
    dsd: Boolean,
    outputExact: Boolean,
    loudnessActive: Boolean,
    eqActive: Boolean,
    spatialActive: Boolean,
    bluetooth: Boolean = false,
    bluetoothCodec: String? = null,
): BitExactVerdict = when {
    // Not a fault to fix: there is no DSD output path (native DSD or DoP)
    // here, so the PCM conversion is a deviation every DSD track carries,
    // whatever the stages after it do.
    dsd -> BitExactVerdict.DsdToPcm
    loudnessActive -> BitExactVerdict.Loudness
    eqActive -> BitExactVerdict.Equalizer
    spatialActive -> BitExactVerdict.Spatial
    // aptX Lossless is the one bit-exact A2DP codec; calling it a
    // lossy re-encode here would be wrong. LDAC/LHDC pass the addon gate but are lossy.
    bluetooth && bluetoothCodec?.let(LosslessOutput::isBitExactBluetoothCodec) != true ->
        BitExactVerdict.BluetoothLossy
    outputExact -> BitExactVerdict.Exact
    else -> BitExactVerdict.Downstream
}

/**
 * The exclusive output's verdict, or null when the exclusive output is not
 * carrying this track (then [bitExactVerdict] above decides). Every DSP stage
 * is bypassed on the exclusive output, so the only question left is whether
 * the samples are integer-exact; the source's own losslessness is not
 * observable at the sink. The Android mixer request cannot be read back
 * through public APIs, so an unverified one is reported as such.
 */
internal fun bitPerfectVerdict(dsd: Boolean, bitPerfect: BitPerfectOutput.Status): BitExactVerdict? = when {
    dsd || !bitPerfect.active -> null
    bitPerfect.dacLimited -> BitExactVerdict.DacLimited
    bitPerfect.exact && bitPerfect.verified -> BitExactVerdict.IntegerExact
    bitPerfect.exact -> BitExactVerdict.MixerUnverified
    else -> BitExactVerdict.NotLosslessSource
}

@Composable
private fun BitExactVerdict.label(
    outputExactDetail: String?,
    bitPerfect: BitPerfectOutput.Status = BitPerfectOutput.Status(),
    bluetoothCodec: String? = null,
): String = when (this) {
    BitExactVerdict.DsdToPcm -> stringResource(R.string.pipeline_bit_exact_dsd)
    BitExactVerdict.DacLimited -> stringResource(
        R.string.pipeline_bit_exact_dac_limited,
        bitPerfect.sourceBits.toString(),
        rateText(bitPerfect.sourceRateHz),
        bitPerfect.deviceName.orEmpty(),
    )
    // [KO] v1.10.1 says "integer-exact", not "bit-perfect": a lossy decoder
    // that emits integer PCM is not detected at the sink.
    BitExactVerdict.IntegerExact -> "예 — ${bitPerfect.deviceName.orEmpty()}까지 정수 일치"
    // [KO] No string resource for these two v1.10.1 outcomes yet (upstream
    // wrote them as English literals); Korean literals like this dialog's
    // other output-device rows.
    BitExactVerdict.MixerUnverified -> "확인 안 됨 — Android 믹서 요청"
    BitExactVerdict.NotLosslessSource -> stringResource(R.string.pipeline_bit_exact_not_lossless)
    BitExactVerdict.Loudness -> stringResource(R.string.pipeline_bit_exact_loudness)
    BitExactVerdict.Equalizer -> stringResource(R.string.pipeline_bit_exact_eq)
    BitExactVerdict.Spatial -> stringResource(R.string.pipeline_bit_exact_spatial)
    BitExactVerdict.BluetoothLossy -> stringResource(
        R.string.pipeline_bit_exact_downstream,
        "손실 블루투스${bluetoothCodec?.let { " ($it)" }.orEmpty()} 재인코딩",
    )
    BitExactVerdict.Exact -> {
        val yes = stringResource(R.string.pipeline_bit_exact_yes)
        if (outputExactDetail.isNullOrBlank()) yes else "$yes ($outputExactDetail)"
    }
    BitExactVerdict.Downstream -> stringResource(
        R.string.pipeline_bit_exact_downstream,
        outputExactDetail ?: stringResource(R.string.pipeline_bit_exact_downstream_unknown),
    )
}

/**
 * v1.9's bit-perfect-aware wording: the exclusive output bypasses every DSP
 * stage, so the only question left there is the source and the DAC. Kept as a
 * separate overload so the shared verdict enum stays usable from tests.
 */
// [KO] Localised: v1.9 brought this back as English literals inside the Korean
// dialog. The non-bit-perfect branches reuse [BitExactVerdict.label], whose
// order (DSD, loudness, EQ, spatial, sink) is the same as the old literals'.
// v1.10.1 adds the verified/unverified exclusive split and the Bluetooth
// re-encode branch; both live in the pure functions above.
@Composable
internal fun bitExactVerdict(
    dsd: Boolean,
    bitPerfect: BitPerfectOutput.Status,
    outputExact: Boolean,
    outputExactDetail: String?,
    loudnessActive: Boolean,
    eqActive: Boolean,
    spatialActive: Boolean,
    bluetooth: Boolean = false,
    bluetoothCodec: String? = null,
): String {
    val verdict = bitPerfectVerdict(dsd, bitPerfect)
        ?: bitExactVerdict(dsd, outputExact, loudnessActive, eqActive, spatialActive, bluetooth, bluetoothCodec)
    return verdict.label(outputExactDetail, bitPerfect, bluetoothCodec)
}

/**
 * Full audio playback pipeline inspection surface, opened from the "Audio Pipeline"
 * row at the bottom of [com.music.bitchord.ui.player.AudioOutputSheet].
 *
 * Displays live, authoritative details for each stage in the audio pipeline:
 * Track Info -> Decoder -> Resampler -> DSP -> Output Device.
 *
 * Same frosted card shape as [LyricsSourcesDialog] and [UpdateAvailableDialog] —
 * header with a title and subtitle, hairline-separated groups, a full-width
 * closing action — fixed to this player's own dark palette rather than the
 * theme-adaptive one those settings dialogs use, since everything else on this
 * screen is drawn in [Color.White] alphas regardless of the app's light/dark theme.
 */
@Composable
fun AudioPipelineDialog(
    hazeState: HazeState,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    isPlaying: Boolean = false,
) {
    val nerdStats by NerdStats.current.collectAsStateWithLifecycle()
    val outputStatus by AudioOutputStatus.current.collectAsStateWithLifecycle()
    // Read from the lossless gate's own tracker, which follows every codec
    // update; the output status is only refreshed when playback reroutes.
    val losslessOutput by LosslessOutput.state.collectAsStateWithLifecycle()
    val bitPerfect by BitPerfectOutput.status.collectAsStateWithLifecycle()

    val eqEnabled by AppSettings.equalizerEnabled.collectAsStateWithLifecycle()
    val eqPreset by AppSettings.equalizerPreset.collectAsStateWithLifecycle()
    val spatialAudio by AppSettings.spatialAudio.collectAsStateWithLifecycle()
    val loudnessNormalization by AppSettings.loudnessNormalization.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val density = LocalDensity.current
    // The stored verdict is a preferences read, so it belongs off the main
    // thread. Keyed on the three identity fields rather than the whole
    // snapshot: a rate or bitrate update must not re-read the store.
    val verifiedOffsetMs by produceState<Long?>(
        initialValue = null,
        nerdStats?.mediaId,
        nerdStats?.sourceConfigId,
        nerdStats?.sourceTrackId,
    ) {
        val mediaId = nerdStats?.mediaId
        val sourceId = nerdStats?.sourceConfigId
        value = when {
            mediaId == null -> null
            // A source-backed row is its own reference, so there is nothing
            // to align it against; the verification path treats it as a
            // zero-offset match rather than decoding it against itself.
            SourceTrackKeys.parse(mediaId) != null -> 0L
            sourceId == null -> null
            else -> withContext(Dispatchers.IO) {
                HqVerificationStore.get(
                    context,
                    mediaId,
                    sourceId,
                    nerdStats?.sourceTrackId,
                )?.offsetMs
            }
        }
    }
    val isReducedMotion = remember(context) {
        try {
            val resolver = context.contentResolver
            val animScale = Settings.Global.getFloat(
                resolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1.0f,
            )
            animScale == 0f
        } catch (_: Exception) {
            false
        }
    }

    val isSignalActive = isPlaying && !isReducedMotion

    val flowAlpha by animateFloatAsState(
        targetValue = if (isSignalActive) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (isSignalActive) 450 else 320,
            easing = if (isSignalActive) LinearOutSlowInEasing else FastOutLinearInEasing,
        ),
        label = "pipelineFlowAlpha",
    )

    var pulseProgress by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(isSignalActive) {
        if (!isSignalActive) {
            pulseProgress = 0f
            return@LaunchedEffect
        }
        pulseProgress = 0f
        val anim = Animatable(0f)
        while (isActive) {
            anim.snapTo(0f)
            anim.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = 2400,
                    easing = LinearEasing,
                ),
            ) {
                pulseProgress = value
            }
        }
    }

    var columnCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val stageCenters = remember { mutableStateMapOf<Int, Offset>() }
    val interactionRadiusPx = with(density) { 24.dp.toPx() }

    val stageActivation: (Int) -> Float = { idx ->
        calculateStageActivation(idx, pulseProgress, flowAlpha, stageCenters, interactionRadiusPx)
    }
    val onStageIconPositioned: (Int, Offset) -> Unit = { idx, center ->
        // Reported on every layout pass; only a real move should redraw.
        if (stageCenters[idx] != center) stageCenters[idx] = center
    }

    AudioPopupCard(
        hazeState = hazeState,
        title = stringResource(R.string.audio_pipeline),
        subtitle = stringResource(R.string.audio_pipeline_subtitle),
        doneLabel = stringResource(R.string.done),
        onDismiss = onDismiss,
        modifier = modifier,
    ) {
        // The signal flow redraws every frame while playing. On its own
        // layer, each frame re-records just these lines rather than every
        // stage row and the frosted card they sit on.
        Spacer(
            Modifier
                .matchParentSize()
                .graphicsLayer {}
                .drawBehind {
                    drawSignalFlow(stageCenters, flowAlpha, pulseProgress, interactionRadiusPx)
                },
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned { columnCoordinates = it },
        ) {
            // 1. Track Info Stage
            val sourceName = nerdStats?.sourceName ?: "—"
            val offset = verifiedOffsetMs
            val sourceVerificationText = if (offset != null) {
                stringResource(
                    R.string.pipeline_source_verified,
                    sourceName,
                    "%+d".format(Locale.ROOT, offset),
                )
            } else {
                stringResource(R.string.pipeline_source_unverified, sourceName)
            }
            // DSD is the one source whose own rate is not the rate the
            // rest of the pipeline runs at: DsdExtractor hands the
            // renderer 176.4 kHz PCM, so every stage after this one has
            // to be told that rate instead of the DSD bit rate.
            val dsdRateHz = nerdStats?.takeIf { it.mimeType?.startsWith("audio/dsd") == true }?.sampleRateHz
            val pcmRateHz = if (dsdRateHz != null) DsdFormat.PCM_RATE else nerdStats?.sampleRateHz
            val codec = NerdStats.codecLabel(nerdStats?.mimeType) ?: nerdStats?.mimeType ?: "—"
            val format = nerdStats?.container?.let { "$codec ($it)" } ?: codec
            // A lossy codec has no bit depth of its own; the decoder's PCM
            // depth is not the source's, so it is only shown for lossless.
            val bitDepth = if (nerdStats?.isLossless == true) {
                nerdStats?.bitDepth?.let { "$it-bit" }
                    ?: nerdStats?.claimed?.bitDepth?.let { "$it-bit" }
                    ?: "—"
            } else {
                "—"
            }
            val sampleRate = nerdStats?.sampleRateHz?.let(::rateText)
                ?: nerdStats?.claimed?.sampleRateHz?.let(::rateText)
                ?: "—"
            val bitrate = nerdStats?.bitrateKbps?.let { "$it kbps" } ?: "—"
            val pcmDataRate = nerdStats?.pcmDataRateKbps?.let { "$it kbps" } ?: "—"
            val channels = when (nerdStats?.channels) {
                1 -> stringResource(R.string.mono)
                2 -> stringResource(R.string.stereo)
                null -> "—"
                else -> stringResource(
                    R.string.pipeline_surround,
                    nerdStats?.channels.toString(),
                )
            }

            PipelineRule()
            PipelineSection(
                stageIndex = 0,
                icon = SfIcons.Document,
                title = stringResource(R.string.pipeline_track_info),
                columnCoordinates = columnCoordinates,
                stageActivationProvider = stageActivation,
                onStageIconPositioned = onStageIconPositioned,
            ) {
                PipelineRow(stringResource(R.string.pipeline_source), sourceName)
                PipelineNote(sourceVerificationText)
                PipelineRow(stringResource(R.string.pipeline_format), format)
                PipelineRow(stringResource(R.string.pipeline_bit_depth), bitDepth)
                PipelineRow(stringResource(R.string.pipeline_sample_rate), sampleRate)
                PipelineRow(stringResource(R.string.pipeline_bitrate), bitrate)
                PipelineRow(stringResource(R.string.pipeline_pcm_data_rate), pcmDataRate)
                PipelineRow(stringResource(R.string.pipeline_channels), channels)
            }

            // 2. Decoder Stage
            val decoderName = if (dsdRateHz != null) {
                stringResource(R.string.pipeline_dsd_decoder)
            } else {
                outputStatus.decoderName ?: "—"
            }

            PipelineRule()
            PipelineSection(
                stageIndex = 1,
                icon = SfIcons.Memory,
                title = stringResource(R.string.pipeline_decoder),
                columnCoordinates = columnCoordinates,
                stageActivationProvider = stageActivation,
                onStageIconPositioned = onStageIconPositioned,
            ) {
                PipelineRow(stringResource(R.string.pipeline_decoder_name), decoderName)
                outputStatus.decoderOutputEncoding?.let {
                    val withRate = if (dsdRateHz != null) "$it / ${rateText(DsdFormat.PCM_RATE)}" else it
                    PipelineRow(stringResource(R.string.pipeline_format), withRate)
                }
            }

            // 3. Resampler Stage
            // For DSD this is the decimation DsdExtractor did: the one
            // step that actually changes the rate, so it is described
            // as what it is rather than as a resample, and its output
            // side is the PCM it produced, not the DSD rate.
            val inRate = dsdRateHz ?: nerdStats?.sampleRateHz
            val outRate = when {
                dsdRateHz != null -> DsdFormat.PCM_RATE
                bitPerfect.active -> bitPerfect.sampleRateHz
                else -> outputStatus.actualSampleRateHz
            }
            val isPassthrough = inRate != null && outRate != null && inRate == outRate
            val ioRateText = if (inRate != null && outRate != null) {
                "${rateText(inRate)} → ${rateText(outRate)}"
            } else if (inRate != null) {
                "${rateText(inRate)} → —"
            } else if (outRate != null) {
                "— → ${rateText(outRate)}"
            } else {
                "—"
            }
            val resamplerType = when {
                dsdRateHz != null -> stringResource(
                    R.string.pipeline_fir_decimation,
                    dsdRateHz / DsdFormat.PCM_RATE,
                    DsdFormat.tapsFor(dsdRateHz),
                )
                inRate == null || outRate == null -> "—"
                isPassthrough -> stringResource(R.string.pipeline_none)
                else -> stringResource(R.string.pipeline_resampler)
            }
            val cutoffText = if (dsdRateHz != null) rateText(DsdFilter.CUTOFF_HZ) else "—"
            val qualityText = when {
                dsdRateHz != null -> stringResource(R.string.pipeline_dsd_full_band)
                inRate == null || outRate == null -> "—"
                isPassthrough -> "원본 그대로"
                else -> "리샘플링"
            }

            PipelineRule()
            PipelineSection(
                stageIndex = 2,
                icon = SfIcons.Tune,
                title = if (dsdRateHz != null) {
                    stringResource(R.string.pipeline_dsd_to_pcm)
                } else {
                    stringResource(R.string.pipeline_resampler)
                },
                columnCoordinates = columnCoordinates,
                stageActivationProvider = stageActivation,
                onStageIconPositioned = onStageIconPositioned,
            ) {
                PipelineRow(stringResource(R.string.pipeline_io_rate), ioRateText)
                PipelineRow(stringResource(R.string.pipeline_type), resamplerType)
                PipelineRow(stringResource(R.string.pipeline_cutoff), cutoffText)
                PipelineRow(stringResource(R.string.pipeline_quality), qualityText)
            }

            // 4. DSP Stage
            val pcmFormat = outputStatus.dspFormat
            val dspRate = outputStatus.actualSampleRateHz ?: pcmRateHz
            val dspRateText = dspRate?.let(::rateText) ?: "—"
            val eqPresetText = if (eqEnabled) {
                eqPreset.localizedLabel()
            } else {
                stringResource(R.string.eq_preset_flat)
            }
            val stereoExpandText = if (spatialAudio) "250%" else "100%"
            val buffersText = outputStatus.bufferSize?.let { size ->
                val rate = outputStatus.actualSampleRateHz
                val bytesPerSample = when (outputStatus.actualEncoding) {
                    AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
                    AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                    else -> 2
                }
                val channelCount = nerdStats?.channels ?: 2
                val bytesPerFrame = bytesPerSample * channelCount
                val frames = if (bytesPerFrame > 0) size / bytesPerFrame else 0
                if (rate != null && rate > 0 && frames > 0) {
                    val ms = (frames * 1000L) / rate
                    "2x (${ms}ms, $frames frames)"
                } else {
                    "—"
                }
            } ?: "—"

            // Loudness reads before the rest of the DSP stage because
            // that is the order the samples meet them in — see
            // [DspChain] on why the level correction goes first.
            val loudnessGainText = when {
                !loudnessNormalization -> stringResource(R.string.off)
                outputStatus.loudnessGainDb == null -> "—"
                else -> stringResource(
                    R.string.loudness_gain_db,
                    "%+.1f".format(Locale.ROOT, outputStatus.loudnessGainDb),
                )
            }
            val loudnessMeasuredText = outputStatus.loudnessLufs?.let {
                stringResource(R.string.loudness_lufs, "%+.1f".format(Locale.ROOT, it))
            } ?: "—"

            PipelineRule()
            PipelineSection(
                stageIndex = 3,
                icon = SfIcons.GraphicEq,
                title = stringResource(R.string.pipeline_dsp),
                columnCoordinates = columnCoordinates,
                stageActivationProvider = stageActivation,
                onStageIconPositioned = onStageIconPositioned,
            ) {
                PipelineRow(stringResource(R.string.pipeline_pcm_format), pcmFormat)
                PipelineRow(stringResource(R.string.pipeline_sample_rate), dspRateText)
                PipelineRow(stringResource(R.string.pipeline_loudness_gain), loudnessGainText)
                PipelineRow(stringResource(R.string.pipeline_loudness_measured), loudnessMeasuredText)
                PipelineRow(stringResource(R.string.pipeline_eq_preset), eqPresetText)
                PipelineRow(stringResource(R.string.pipeline_stereo_expand), stereoExpandText)
                PipelineRow(stringResource(R.string.pipeline_buffers), buffersText)
                PipelineRow(stringResource(R.string.pipeline_output_api), outputStatus.sink.ifBlank { "AAudio" })
                // The verdict, rather than the settings. Names whichever
                // stage is altering samples — or, when none is, whether
                // the route can carry the decoder's own encoding —
                // instead of leaving the reader to infer it from four
                // rows above.
                PipelineRow(
                    stringResource(R.string.pipeline_bit_exact),
                    bitExactVerdict(
                        dsd = dsdRateHz != null,
                        bitPerfect = bitPerfect,
                        outputExact = outputStatus.outputExact,
                        outputExactDetail = outputStatus.outputExactDetail,
                        loudnessActive = loudnessNormalization && outputStatus.loudnessGainDb != null,
                        eqActive = eqEnabled,
                        spatialActive = spatialAudio,
                        bluetooth = outputStatus.routeKind == AudioRouting.Kind.BLUETOOTH,
                        bluetoothCodec = outputStatus.bluetoothTelemetry?.codecName,
                    ),
                )
            }

            // 5. Output Device Stage
            val deviceName = outputStatus.deviceName.ifBlank { "시스템 기본값" }
            val audioTrackEncoding = when (outputStatus.actualEncoding) {
                AudioFormat.ENCODING_PCM_FLOAT -> "Float32"
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM24"
                AudioFormat.ENCODING_PCM_32BIT -> "PCM32"
                AudioFormat.ENCODING_PCM_16BIT -> "PCM16"
                else -> null
            }
            val audioTrackRate = outputStatus.actualSampleRateHz
            val audioTrackText = when {
                audioTrackEncoding != null && audioTrackRate != null ->
                    "$audioTrackEncoding / ${rateText(audioTrackRate)}"
                audioTrackEncoding != null -> audioTrackEncoding
                audioTrackRate != null -> rateText(audioTrackRate)
                else -> "—"
            }

            PipelineRule()
            PipelineSection(
                stageIndex = 4,
                icon = SfIcons.VolumeUp,
                title = stringResource(R.string.pipeline_output_device),
                columnCoordinates = columnCoordinates,
                stageActivationProvider = stageActivation,
                onStageIconPositioned = onStageIconPositioned,
            ) {
                PipelineRow(stringResource(R.string.pipeline_device_name), deviceName)
                PipelineRow("경로", outputStatus.routeKind.name)
                PipelineRow("전송", bitPerfect.driver.takeIf { bitPerfect.active } ?: outputStatus.transportType.label)

                // [KO] v1.10.1's directStatusText helper (a direct AudioTrack is
                // only "requested"), with the fork's Korean wording and row label.
                val directText = directStatusText(
                    bitPerfectDriver = bitPerfect.driver.takeIf { bitPerfect.active },
                    directPlaybackActual = outputStatus.directPlaybackActual,
                    directPlaybackRejected = outputStatus.directPlaybackRejected,
                    directPlaybackSupported = outputStatus.directPlaybackSupported,
                )
                PipelineRow("직접", directText)
                PipelineRow(
                    if (bitPerfect.active) "출력" else "오디오 트랙",
                    if (bitPerfect.active) "PCM${bitPerfect.outputBits} / ${rateText(bitPerfect.sampleRateHz)}" else audioTrackText,
                )

                val mixerText = when {
                    bitPerfect.active ->
                        if (bitPerfect.dacLimited) "우회됨(DAC 최대)" else "우회됨(비트 퍼펙트)"
                    outputStatus.directPlaybackActual ->
                        "Direct AudioTrack 요청됨, 실제 경로는 별도로 확인되지 않음"
                    outputStatus.systemMixerRateHz != null -> {
                        val hal = outputStatus.halFormat
                        val mixerRate = outputStatus.systemMixerRateHz?.let(::rateText)
                        if (hal != null) {
                            "시스템 믹서 $mixerRate, 하드웨어 $hal"
                        } else {
                            "시스템 믹서 $mixerRate"
                        }
                    }
                    else -> null
                }
                mixerText?.let {
                    PipelineRow("시스템 믹서", it)
                }

                outputStatus.usbEndpointFormat?.let {
                    PipelineRow("USB 기기 성능", formatUsbCapability(it))
                    PipelineNote("연결된 USB 기기에 대해 Android가 보고한 정보입니다. 기기 성능을 나타내며 실제 재생 포맷과 다를 수 있습니다.")
                }

                if (outputStatus.routeKind == com.music.bitchord.playback.AudioRouting.Kind.BLUETOOTH) {
                    val bt = outputStatus.bluetoothTelemetry
                    outputStatus.bluetoothProfile?.let { PipelineRow("Bluetooth", it) }
                    if (bt != null && bt.isConnected) {
                        PipelineRow("코덱", if (bt.hasNamedCodec) bt.codecName else "시스템 관리")
                        bt.bitDepth?.let { PipelineRow("코덱 비트", "$it-bit") }
                        bt.sampleRateHz?.let { PipelineRow("코덱 샘플레이트", rateText(it)) }
                        PipelineRow("코덱 비트레이트", bt.bitrateLabel)
                        bt.mode?.let { PipelineRow("코덱 모드", it) }
                        val better = losslessOutput.betterBluetoothCodec
                        if (better != null && bt.hasNamedCodec) {
                            CodecUpgradeNote(current = bt.codecName, better = better)
                        }
                    } else {
                        PipelineRow("코덱", "시스템 관리")
                    }
                }

                if (outputStatus.fallbackReason != com.music.bitchord.playback.audio.FallbackReason.NONE) {
                    val fallbackText = outputStatus.fallbackDetail ?: outputStatus.fallbackReason.label
                    PipelineRow("대체 경로", fallbackText)
                }
            }
        }
    }
}

/** The signal bus, the travelling pulse and the node rings behind the five stage icons. */
private fun DrawScope.drawSignalFlow(
    stageCenters: Map<Int, Offset>,
    flowAlpha: Float,
    pulseProgress: Float,
    interactionRadiusPx: Float,
) {
    if (stageCenters.size < 5) return

    val p0 = stageCenters[0] ?: return
    val p1 = stageCenters[1] ?: return
    val p2 = stageCenters[2] ?: return
    val p3 = stageCenters[3] ?: return
    val p4 = stageCenters[4] ?: return

    val xCenter = p0.x
    val y0 = p0.y
    val y4 = p4.y
    val totalHeight = y4 - y0
    if (totalHeight <= 0f) return

    val currentFlowAlpha = flowAlpha
    val currentProgress = pulseProgress
    val stagePoints = listOf(p0, p1, p2, p3, p4)
    val nodeRadius = 11.5.dp.toPx()

    // 1. Static Node-to-Node Signal Bus Segments (~2.dp, butt caps at node rims)
    val busAlpha = if (currentFlowAlpha > 0f) 0.22f + 0.06f * currentFlowAlpha else 0.18f
    val busStroke = 2.dp.toPx()

    for (i in 0 until stagePoints.size - 1) {
        val yStart = stagePoints[i].y + nodeRadius
        val yEnd = stagePoints[i + 1].y - nodeRadius
        if (yEnd > yStart) {
            drawLine(
                color = Color.White.copy(alpha = busAlpha),
                start = Offset(xCenter, yStart),
                end = Offset(xCenter, yEnd),
                strokeWidth = busStroke,
                cap = StrokeCap.Butt,
            )

            // Subtle ambient under-glow along the bus when powered
            if (currentFlowAlpha > 0f) {
                drawLine(
                    color = Color.White.copy(alpha = 0.05f * currentFlowAlpha),
                    start = Offset(xCenter, yStart),
                    end = Offset(xCenter, yEnd),
                    strokeWidth = 4.5.dp.toPx(),
                    cap = StrokeCap.Butt,
                )
            }
        }
    }

    // 2. Dynamic Travelling Signal Pulse along Segments (When Playing)
    if (currentFlowAlpha > 0f && currentProgress <= 0.95f) {
        val pulseVisibility = if (currentProgress <= 0.85f) {
            1f
        } else {
            (1f - (currentProgress - 0.85f) / 0.10f).coerceIn(0f, 1f)
        } * currentFlowAlpha

        if (pulseVisibility > 0.01f) {
            val s = (currentProgress / 0.85f).coerceIn(0f, 1f)
            val yPulse = y0 + s * totalHeight

            val tailLength = 38.dp.toPx()
            val leadLength = 8.dp.toPx()

            for (i in 0 until stagePoints.size - 1) {
                val yStart = stagePoints[i].y + nodeRadius
                val yEnd = stagePoints[i + 1].y - nodeRadius
                if (yEnd <= yStart) continue

                val pStart = max(yStart, yPulse - tailLength)
                val pEnd = min(yEnd, yPulse + leadLength)

                if (pEnd > pStart) {
                    // A. Soft Halo Line along Segment
                    val haloBrush = Brush.verticalGradient(
                        colorStops = arrayOf(
                            0.0f to Color.Transparent,
                            0.60f to Color.White.copy(alpha = 0.14f * pulseVisibility),
                            0.88f to Color.White.copy(alpha = 0.28f * pulseVisibility),
                            1.0f to Color.Transparent,
                        ),
                        startY = yPulse - tailLength,
                        endY = yPulse + leadLength,
                    )
                    drawLine(
                        brush = haloBrush,
                        start = Offset(xCenter, pStart),
                        end = Offset(xCenter, pEnd),
                        strokeWidth = 6.dp.toPx(),
                        cap = StrokeCap.Butt,
                    )

                    // B. Brilliant Core Energy Line along Segment
                    val coreBrush = Brush.verticalGradient(
                        colorStops = arrayOf(
                            0.0f to Color.Transparent,
                            0.50f to Color.White.copy(alpha = 0.45f * pulseVisibility),
                            0.86f to Color.White.copy(alpha = 0.98f * pulseVisibility),
                            1.0f to Color.Transparent,
                        ),
                        startY = yPulse - tailLength,
                        endY = yPulse + leadLength,
                    )
                    drawLine(
                        brush = coreBrush,
                        start = Offset(xCenter, pStart),
                        end = Offset(xCenter, pEnd),
                        strokeWidth = 2.25.dp.toPx(),
                        cap = StrokeCap.Butt,
                    )

                    // C. Leading Micro-Photon Pip (when pulse head is on this segment)
                    if (yPulse in yStart..yEnd) {
                        val headCenter = Offset(xCenter, yPulse)
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = 0.35f * pulseVisibility),
                                    Color.Transparent,
                                ),
                                center = headCenter,
                                radius = 7.dp.toPx(),
                            ),
                            radius = 7.dp.toPx(),
                            center = headCenter,
                        )
                        drawCircle(
                            color = Color.White.copy(alpha = 0.98f * pulseVisibility),
                            radius = 1.75.dp.toPx(),
                            center = headCenter,
                        )
                    }
                }
            }
        }
    }

    // 3. Precision Node Anchors & White Outline Glow at Each Stage
    for (i in stagePoints.indices) {
        val stageCenter = Offset(xCenter, stagePoints[i].y)
        val act = calculateStageActivation(i, currentProgress, currentFlowAlpha, stageCenters, interactionRadiusPx)

        // A. Dark Backing Base (Seamless with card, guarantees zero bleed into icon interior)
        drawCircle(
            color = Color(0xFF131315),
            radius = nodeRadius,
            center = stageCenter,
        )

        // B. Subtle White Ambient Halo (Restrained when idle, blooms gently when active)
        val haloAlpha = 0.10f + 0.24f * act * currentFlowAlpha
        drawCircle(
            brush = Brush.radialGradient(
                colorStops = arrayOf(
                    0.0f to Color.White.copy(alpha = haloAlpha * 0.40f),
                    0.45f to Color.White.copy(alpha = haloAlpha),
                    1.0f to Color.Transparent,
                ),
                center = stageCenter,
                radius = nodeRadius + 5.dp.toPx(),
            ),
            radius = nodeRadius + 5.dp.toPx(),
            center = stageCenter,
        )

        // C. Active Outer Luminous Flare Ring (When pulse arrives)
        if (currentFlowAlpha > 0f && act > 0.02f) {
            drawCircle(
                color = Color.White.copy(alpha = 0.20f * act * currentFlowAlpha),
                radius = nodeRadius + 1.2.dp.toPx(),
                center = stageCenter,
                style = Stroke(width = 2.dp.toPx()),
            )
        }

        // D. Precision White Outline Micro-Ring (Crisp hardware boundary)
        val ringAlpha = (0.35f + 0.55f * act * currentFlowAlpha).coerceIn(0f, 1f)
        drawCircle(
            color = Color.White.copy(alpha = ringAlpha),
            radius = nodeRadius,
            center = stageCenter,
            style = Stroke(width = 1.dp.toPx()),
        )

        // E. High-Luminance Core Edge (When peak active)
        if (currentFlowAlpha > 0f && act > 0.05f) {
            drawCircle(
                color = Color.White.copy(alpha = 0.60f * act * currentFlowAlpha),
                radius = nodeRadius,
                center = stageCenter,
                style = Stroke(width = 1.5.dp.toPx()),
            )
        }
    }
}

private fun calculateStageActivation(
    stageIndex: Int,
    progress: Float,
    flowAlpha: Float,
    stageCenters: Map<Int, Offset>,
    interactionRadiusPx: Float,
): Float {
    if (flowAlpha <= 0.001f || stageCenters.size < 5) return 0f
    val p0 = stageCenters[0] ?: return 0f
    val p4 = stageCenters[4] ?: return 0f
    val totalHeight = p4.y - p0.y
    if (totalHeight <= 0f) return 0f

    val targetY = stageCenters[stageIndex]?.y ?: return 0f

    val yPulse = if (progress <= 0.85f) {
        val s = (progress / 0.85f).coerceIn(0f, 1f)
        p0.y + s * totalHeight
    } else {
        p4.y
    }

    val dy = abs(yPulse - targetY)
    if (dy > interactionRadiusPx) return 0f

    val p = 1f - (dy / interactionRadiusPx)
    val raw = (0.5f - 0.5f * kotlin.math.cos(p * Math.PI.toFloat())).coerceIn(0f, 1f)

    val absorption = if (stageIndex == 4 && progress > 0.85f) {
        if (progress >= 0.95f) 0f else 1f - ((progress - 0.85f) / 0.10f)
    } else 1f

    return (raw * absorption * flowAlpha).coerceIn(0f, 1f)
}

/** One pipeline stage: an icon, its title, and the label/value rows under it. */
@Composable
private fun PipelineSection(
    stageIndex: Int,
    icon: ImageVector,
    title: String,
    columnCoordinates: LayoutCoordinates?,
    stageActivationProvider: (Int) -> Float,
    onStageIconPositioned: (Int, Offset) -> Unit,
    content: @Composable () -> Unit,
) {
    var iconCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }

    fun reportCenter(child: LayoutCoordinates?, parent: LayoutCoordinates?) {
        if (child == null || parent == null || !child.isAttached || !parent.isAttached) return
        val center = parent.localPositionOf(
            child,
            Offset(child.size.width / 2f, child.size.height / 2f),
        )
        onStageIconPositioned(stageIndex, center)
    }

    // Covers the first pass, when the column may not have reported yet.
    LaunchedEffect(iconCoordinates, columnCoordinates) {
        reportCenter(iconCoordinates, columnCoordinates)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
    ) {
        // Left Column: Dedicated Icon / Signal Node lane (icon size strictly preserved at 15dp)
        Box(
            modifier = Modifier.size(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier
                    .size(15.dp)
                    .onGloballyPositioned { coords ->
                        iconCoordinates = coords
                        // The coordinates object never changes, so the effect
                        // above only runs once. A section growing when stats
                        // arrive moves every icon below it; track that here.
                        reportCenter(coords, columnCoordinates)
                    }
                    .graphicsLayer {
                        val act = stageActivationProvider(stageIndex)
                        alpha = (0.80f + 0.20f * act).coerceIn(0f, 1f)
                    },
            )
        }

        Spacer(Modifier.width(14.dp))

        // Right Column: Dedicated Information lane (Title + Telemetry Rows)
        Column(
            modifier = Modifier.weight(1f),
        ) {
            val upperTitle = title.uppercase()
            Text(
                text = upperTitle,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = AppType.Micro,
                    fontWeight = FontWeight.W600,
                    letterSpacing = trackingFor(upperTitle, 0.5.sp),
                ),
                color = Color.White,
                modifier = Modifier
                    .padding(top = 3.dp)
                    .graphicsLayer {
                        val act = stageActivationProvider(stageIndex)
                        alpha = (0.65f + 0.32f * act).coerceIn(0f, 1f)
                    },
            )
            Spacer(Modifier.height(7.dp))
            content()
        }
    }
}

@Composable
private fun PipelineRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp),
    ) {
        val text = buildAnnotatedString {
            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = Color.White)) {
                append("$label: ")
            }
            withStyle(SpanStyle(fontWeight = FontWeight.Normal, color = Color.White.copy(alpha = 0.82f))) {
                append(value)
            }
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = AppType.Caption,
                lineHeight = 17.sp,
            ),
        )
    }
}

/** Hairline separator between stages, indented to align with the text column and clear the signal lane. */
@Composable
internal fun PipelineRule(modifier: Modifier = Modifier.padding(start = 52.dp, end = 16.dp)) {
    Box(
        modifier
            .fillMaxWidth()
            .height(0.5.dp)
            .background(Color.White.copy(alpha = 0.14f)),
    )
}

/** Full-bleed closing action, [AlertAction]'s shape fixed to this screen's white-on-dark palette. */
@Composable
internal fun PipelineDoneAction(label: String, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(ACTION_HEIGHT)
            .background(
                if (pressed) Color.White.copy(alpha = 0.09f) else Color.Transparent,
            )
            .clickable(
                indication = null,
                interactionSource = interactionSource,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontSize = AppType.Body,
                fontWeight = FontWeight.W600,
            ),
            color = Color.White,
        )
    }
}

/**
 * The headphones offer [better] but the phone chose [current] — they picked it
 * themselves when they connected. Tapping opens Developer options, the only
 * place the codec can be switched.
 */
@Composable
private fun CodecUpgradeNote(current: String, better: String) {
    val context = LocalContext.current
    val developerOptions = remember { CodecSettings.developerOptionsEnabled(context) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 4.dp)
            .clickable { CodecSettings.open(context) },
    ) {
        Text(
            text = stringResource(R.string.bt_codec_upgrade_title, better),
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFF64B5F6),
            ),
        )
        Text(
            text = stringResource(
                if (developerOptions) R.string.bt_codec_upgrade_detail else R.string.bt_codec_upgrade_detail_enable,
                better,
                current,
            ),
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = 11.sp,
                lineHeight = 14.sp,
                color = Color.White.copy(alpha = 0.72f),
            ),
        )
    }
}

@Composable
private fun PipelineNote(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall.copy(
            fontSize = AppType.Micro,
            lineHeight = 14.sp,
            color = Color.White.copy(alpha = 0.60f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 1.dp, bottom = 4.dp),
    )
}

/** 44100 -> "44.1 kHz", 2822400 -> "2.8224 MHz". */
private fun rateText(hz: Int): String =
    NerdStats.megahertzLabel(hz) ?: "${"%.1f".format(Locale.ROOT, hz / 1000f).removeSuffix(".0")} kHz"

internal fun formatUsbCapability(raw: String): String {
    var formatted = raw
        .replace("PCM32", "PCM 32-bit")
        .replace("PCM24", "PCM 24-bit")
        .replace("PCM16", "PCM 16-bit")
        .replace("Float32", "Float 32-bit")

    val hzRegex = Regex("""(\d+)\s*Hz""")
    formatted = hzRegex.replace(formatted) { matchResult ->
        val hz = matchResult.groupValues[1].toIntOrNull()
            ?: return@replace matchResult.value
        rateText(hz)
    }
    return formatted
}
