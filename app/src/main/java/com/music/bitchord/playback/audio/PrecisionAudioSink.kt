package com.music.bitchord.playback.audio

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.music.bitchord.BuildConfig
import com.music.bitchord.playback.AudioOutputStatus
import com.music.bitchord.playback.loopmix.LoopMixPort
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Precision audio sink intercepting decoder PCM buffers before Media3's internal
 * processing pipeline can bypass BitChord's custom DSP chain.
 *
 * Architecture:
 * - In Precision Mode (for all supported linear PCM sources):
 *   decoder PCM -> PcmBoundary.decode -> AudioBlock (Float32) -> DspChain (Spatial -> EQ -> Transition)
 *   -> PcmBoundary.encode -> delegate [DefaultAudioSink].
 *   Internal DSP precision and AudioTrack output precision are independent:
 *   - Float-capable route ([enableFloatOutput] is true and the delegate opens float natively):
 *     encodes to Float32 PCM -> delegate [DefaultAudioSink] (configured for Float32).
 *   - PCM16-only route ([enableFloatOutput] is false or unsupported by route/hardware):
 *     encodes to PCM16 -> delegate [DefaultAudioSink] (configured for PCM16).
 *
 *   Downstream, custom processors are excluded from [DefaultAudioSink]'s internal processor chain,
 *   guaranteeing ZERO duplicate processing, while SilenceSkipping and Sonic processors remain functional.
 *
 * - A multichannel bed on a route that only takes stereo ([downmixProvider]) is folded to two
 *   channels by [Downmix] before the chain, and the delegate is configured for a stereo track.
 *   A 6-channel AudioTrack is never consumed over A2DP, so the fold is what lets an Atmos bed play.
 *
 * - In Fallback/Legacy Mode (for non-linear PCM sources — a passthrough or offload
 *   bitstream): decoder buffers pass straight through to [DefaultAudioSink]. Nothing
 *   here can process a compressed stream, and nothing here pretends to.
 *
 * ## Output encoding
 *
 * [DefaultAudioSink] has exactly two linear-PCM output encodings: float, and 16-bit.
 * Its `configure` puts `ToInt16PcmAudioProcessor` in the chain for every input
 * encoding whenever float output is off, and `ToFloatPcmAudioProcessor` when it is
 * on. There is no 24-bit or 32-bit AudioTrack path through it, so asking for one
 * gets a silent downconvert rather than what was asked for — which is why
 * [resolveTargetEncoding] only ever answers float or 16-bit, however high-res the
 * route claims to be.
 *
 * Float is checked with [AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY] rather than
 * `supportsFormat`, which is too weak to be a gate: with float output disabled,
 * `getFormatSupport` rewrites a float format to 16-bit and still answers
 * SUPPORTED_WITH_TRANSCODING, so `supportsFormat` says "yes" about a track it is
 * going to downconvert.
 *
 * Threading & Buffer Contract:
 * - Steady-state execution avoids heap allocations by reusing an audio-thread-owned [AudioBlock]
 *   and a native-order [outputByteBuffer].
 * - Partial delegate consumption is fully supported: when [delegate] returns false, the exact same
 *   [outputByteBuffer] instance is retained and drained on subsequent ticks before accepting new input.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PrecisionAudioSink(
    private val delegate: AudioSink,
    val dspChain: DspChain,
    private val enableFloatOutput: Boolean,
    private val preferredOutputEncodingProvider: ((Format) -> PcmEncoding?)? = null,
    /**
     * The rate the delegate should open AudioTrack at, or null to keep the
     * decoder's rate. When this names a different rate the sink encodes to
     * 16-bit so Media3's own processor chain — where
     * [ResamplingAudioProcessor] lives — runs on the 16-bit branch. The float
     * branch bypasses that chain, so a float track on a route that cannot
     * carry its native rate would otherwise stay silent.
     */
    private val resampleRateProvider: ((Int) -> Int?)? = null,
    /**
     * Whether the current route can only take stereo, so a multichannel bed
     * has to be folded down before [dspChain] — see [Downmix]. Asked with the
     * input channel count on every [configure], the same way
     * [preferredOutputEncodingProvider] is: the route can change between
     * tracks, and this sink must not read Android state itself.
     */
    private val downmixProvider: ((Int) -> Boolean)? = null,
    /**
     * Whether this sink is the one the listener can currently hear.
     *
     * A crossfade keeps two players alive, each with its own sink, both writing
     * into the process-wide [AudioOutputStatus]. Without this the idle one wins
     * the race regularly — its `reset` publishes "not exact" over the audible
     * player's verdict, and its `configure` publishes the *next* track's format
     * as though it were the playing one. Telemetry is therefore the audible
     * sink's to write; the spare stays quiet.
     */
    private val isAudible: () -> Boolean = { true },
) : ForwardingAudioSink(delegate) {

    /** Whether the precision Float32 DSP path is currently active for the configured format. */
    var isPrecisionActive: Boolean = false
        private set

    /** The PCM encoding format of the incoming decoder buffers when precision mode is active. */
    var inputPcmEncoding: PcmEncoding? = null
        private set

    /** The target PCM encoding format written to [delegate] when precision mode is active. */
    var targetOutputEncoding: PcmEncoding? = null
        private set

    /** The format passed to the most recent [configure] invocation. */
    var activeFormat: Format? = null
        private set

    /** Whether the current stream is a multichannel bed being folded to stereo. */
    var isDownmixing: Boolean = false
        private set

    private var processCounter: Long = 0L

    /** Sample rate of the configured format, for timestamping split sub-blocks. */
    private var configuredSampleRate: Int = 0

    /**
     * Float-domain trimmer for the paths where Media3's own silence processor is
     * absent — float output, and direct output that bypasses the delegate. It
     * runs before [dspChain] so the in-place DSP stages see the compacted frames.
     */
    private val silenceSkipper = SilenceSkipper()

    private val resumeCeiling = com.music.bitchord.ko.playback.KoResumeCeiling { com.music.bitchord.data.TrackLog.d("BitChord", it) } // [KO] resume-clock
    private val sinkQueued: () -> Boolean = { hasPendingData() } // [KO] pause1212: one lambda, not one per poll

    /** The renderer's unadjusted offset for the current output stream. */
    private var outputStreamOffsetUs: Long = C.TIME_UNSET

    /** Frames skipped since the current output stream began, for position accounting. */
    private var skippedFramesForStream: Long = 0L

    private var audioBlock: AudioBlock = AudioBlock(
        channelCount = AudioBlock.DEFAULT_CHANNELS,
        capacityFrames = DEFAULT_CAPACITY_FRAMES,
    )

    /**
     * The block the decoder writes into. The same instance as [audioBlock]
     * unless the stream is being folded down, in which case [audioBlock] holds
     * the two channels the delegate plays and this one keeps the six it
     * arrived as.
     */
    private var inputBlock: AudioBlock = audioBlock

    private var outputByteBuffer: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())

    private var pendingPresentationTimeUs: Long = C.TIME_UNSET
    private var pendingAccessUnitCount: Int = 0

    /**
     * Frames already emitted from the decoder buffer currently being drained,
     * and the timestamp that identifies it.
     *
     * Kept across calls rather than per call because backpressure splits one
     * buffer over several: when the delegate refuses a sub-block, the renderer
     * hands the same partially-consumed buffer back with its *original*
     * presentation time, and a per-call counter would restart at zero and
     * re-issue a timestamp already used.
     */
    private var timestampedInputTimeUs: Long = C.TIME_UNSET
    private var framesEmittedForInput: Long = 0L
    private var accessUnitsReportedForInput: Boolean = false

    /**
     * Whether audio has flowed since the last flush — which is what tells a
     * gapless track boundary apart from a skip. Both reach [setOutputStreamOffsetUs],
     * but only a boundary arrives mid-stream, and only there is the chain's
     * "next track" the one actually starting.
     */
    private var streaming = false

    /**
     * End of the last block the DSP chain processed, in the renderer's
     * timebase — the same one [getCurrentPositionUs] answers in, so the gap
     * between the two is how far ahead of the speaker the chain is running.
     */
    private var processedEndUs: Long = C.TIME_UNSET

    // ---- The Automix loop mix (see [LoopMixPort]) -----------------------------------------

    private val loop: LoopMixPort get() = dspChain.transition.loop

    /** The port generation this sink's loop state belongs to. */
    private var loopGeneration = -1

    /** Outgoing: writing the renderer's mix and no longer consuming the song. */
    private var loopGenerating = false
    private var loopNextFrame = 0L
    private var loopNextUs = 0L

    /** Outgoing: the renderer has been fed at least once (its decks keep state from then on). */
    private var loopRendering = false

    /** Incoming: a block has been processed since it was armed. */
    private var loopInStarted = false

    /**
     * What the delegate's timeline is ahead of the track's by, µs: silence
     * inserted adds to it, frames dropped take from it. Handed to the delegate
     * so its clock runs on without a jump, and taken back off every position
     * reported, so the player still sees the true track position.
     */
    private var delegateOffsetUs = 0L

    private val loopScratch = FloatArray(AudioBlock.DEFAULT_CAPACITY_FRAMES * 2)

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        val format = audioSinkConfig.format
        activeFormat = format

        if (shouldActivatePrecision(format)) {
            val encoding = mapToPcmEncoding(format.pcmEncoding)
            if (encoding != null) {
                val sampleRate = format.sampleRate
                val inputChannels = format.channelCount
                // A route that only takes stereo gets the bed folded down here,
                // so the delegate opens a two-channel AudioTrack instead of a
                // six-channel one it will never consume. Everything downstream —
                // the DSP chain included — then runs on the stereo block.
                val downmix = isDownmixFor(format)
                val channelCount = if (downmix) 2 else inputChannels

                // 1. Configure the Float32 DSP chain
                dspChain.configure(sampleRate, channelCount)
                silenceSkipper.configure(sampleRate, channelCount)
                silenceSkipper.reset()
                outputStreamOffsetUs = C.TIME_UNSET
                skippedFramesForStream = 0L

                // 2. Ensure internal buffers are sized for max frames and channel count
                ensureBuffers(inputChannels, channelCount)
                isDownmixing = downmix
                configuredSampleRate = sampleRate

                // 3. Determine target output encoding
                val floatFormat = format.buildUpon()
                    .setPcmEncoding(C.ENCODING_PCM_FLOAT)
                    .setChannelCount(channelCount)
                    .build()
                val pcm16Format = format.buildUpon()
                    .setPcmEncoding(C.ENCODING_PCM_16BIT)
                    .setChannelCount(channelCount)
                    .build()

                val targetEncoding = resolveTargetEncoding(
                    preferred = preferredOutputEncodingProvider?.invoke(format),
                    floatFormat = floatFormat,
                )

                // 4. Configure delegate DefaultAudioSink
                val delegateFormat = format.buildUpon()
                    .setPcmEncoding(targetEncoding.toMedia3PcmEncoding())
                    .setChannelCount(channelCount)
                    .build()

                val delegateConfig = AudioSink.AudioSinkConfig.Builder(delegateFormat)
                    .setPreferredBufferSizeOverride(audioSinkConfig.preferredBufferSizeOverride)
                    .setOutputChannelMapping(audioSinkConfig.outputChannelMapping)
                    .setTimeline(audioSinkConfig.timeline)
                    .setMediaPeriodId(audioSinkConfig.mediaPeriodId)
                    .build()

                try {
                    delegate.configure(delegateConfig)
                    inputPcmEncoding = encoding
                    targetOutputEncoding = targetEncoding
                    isPrecisionActive = true
                    // The loop mix's own decks are stereo, so a folded bed is
                    // published as the bed it arrived as: automix stays off it,
                    // exactly as it did before the fold.
                    publishLoopFormat(sampleRate, inputChannels, true)
                    publishTelemetry(encoding, targetEncoding)
                    logConfig(
                        precisionActive = true,
                        inputEncoding = encoding.name,
                        sampleRate = sampleRate,
                        channelCount = channelCount,
                        targetOutputEncoding = targetEncoding.name,
                        enableFloatOutput = enableFloatOutput,
                        delegateEncoding = delegateFormat.pcmEncoding,
                    )
                    return
                } catch (e: Exception) {
                    // If the Float32 delegate config failed, try PCM16 before aborting precision
                    if (targetEncoding != PcmEncoding.PCM_16BIT) {
                        try {
                            val fallbackPcm16Config = AudioSink.AudioSinkConfig.Builder(pcm16Format)
                                .setPreferredBufferSizeOverride(audioSinkConfig.preferredBufferSizeOverride)
                                .setOutputChannelMapping(audioSinkConfig.outputChannelMapping)
                                .setTimeline(audioSinkConfig.timeline)
                                .setMediaPeriodId(audioSinkConfig.mediaPeriodId)
                                .build()
                            delegate.configure(fallbackPcm16Config)
                            inputPcmEncoding = encoding
                            targetOutputEncoding = PcmEncoding.PCM_16BIT
                            isPrecisionActive = true
                            publishLoopFormat(sampleRate, inputChannels, true)
                            publishTelemetry(encoding, PcmEncoding.PCM_16BIT)
                            logConfig(
                                precisionActive = true,
                                inputEncoding = encoding.name,
                                sampleRate = sampleRate,
                                channelCount = channelCount,
                                targetOutputEncoding = PcmEncoding.PCM_16BIT.name,
                                enableFloatOutput = enableFloatOutput,
                                delegateEncoding = pcm16Format.pcmEncoding,
                            )
                            return
                        } catch (e2: Exception) {
                            // Delegate configuration failed completely; fall back safely
                        }
                    }
                    isPrecisionActive = false
                    inputPcmEncoding = null
                    targetOutputEncoding = null
                }
            }
        }

        // Fallback / legacy mode: forward configuration unchanged. A passthrough
        // or offload bitstream reaches here, in which case nothing of ours is
        // altering samples — but nothing of ours can vouch for them either, and
        // no DSP stage can run on a stream that was never decoded to PCM.
        isPrecisionActive = false
        inputPcmEncoding = null
        targetOutputEncoding = null
        isDownmixing = false
        inputBlock = audioBlock
        configuredSampleRate = 0
        publishLoopFormat(0, 0, false)
        if (isAudible()) {
            AudioOutputStatus.publishOutputExactness(
                exact = false,
                detail = "${encodingLabel(format.pcmEncoding)} is not linear PCM",
            )
            AudioOutputStatus.publishDsp(
                decoderOutputEncoding = null,
                dspFormat = "Legacy PCM",
                dspAvailable = false,
            )
        }
        delegate.configure(audioSinkConfig)
        logConfig(
            precisionActive = false,
            inputEncoding = format.pcmEncoding.toString(),
            sampleRate = format.sampleRate,
            channelCount = format.channelCount,
            targetOutputEncoding = "NONE",
            enableFloatOutput = enableFloatOutput,
            delegateEncoding = format.pcmEncoding,
        )
    }

    override fun handleBuffer(
        inputBuffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        if (!isPrecisionActive) {
            return delegate.handleBuffer(inputBuffer, presentationTimeUs, encodedAccessUnitCount)
        }

        val inEncoding = inputPcmEncoding ?: return delegate.handleBuffer(
            inputBuffer,
            presentationTimeUs,
            encodedAccessUnitCount,
        )
        val outEncoding = targetOutputEncoding ?: return delegate.handleBuffer(
            inputBuffer,
            presentationTimeUs,
            encodedAccessUnitCount,
        )

        val channelCount = inputBlock.channelCount
        val bytesPerFrame = inEncoding.bytesPerFrame(channelCount)
        if (bytesPerFrame <= 0) return true
        streaming = true

        val port = loop
        if (port.generation != loopGeneration) adoptLoopGeneration(port)
        val outArm = port.outArm
        if (outArm != null && loopGenerating) return generateLoop(outArm, outEncoding)
        val inArm = port.inArm

        // 1. Drain pending output from previous cycle if delegate had backpressure
        if (outputByteBuffer.hasRemaining()) {
            val consumed = delegate.handleBuffer(
                outputByteBuffer,
                pendingPresentationTimeUs,
                pendingAccessUnitCount,
            )
            if (!consumed || outputByteBuffer.hasRemaining()) {
                // Delegate still busy; backpressure to renderer
                return false
            }
        }

        // 2. Output buffer is drained; process available input in blocks.
        //    A decoder buffer larger than the block capacity is split, and each
        //    sub-block carries its own timestamp: handing the delegate the same
        //    presentation time for every piece makes its expected-position check
        //    drift by one block each time, and past 200ms of accumulated drift it
        //    raises UnexpectedDiscontinuityException and resyncs the clock.
        if (presentationTimeUs != timestampedInputTimeUs) {
            timestampedInputTimeUs = presentationTimeUs
            framesEmittedForInput = 0L
            accessUnitsReportedForInput = false
        }
        while (inputBuffer.remaining() >= bytesPerFrame) {
            if (inArm != null) {
                // Lining up with the deck, while this player is still silent:
                // frames dropped, or silence written in their place.
                val shift = port.pendingShift.get()
                if (shift != 0L && canShift(inArm, presentationTimeUs)) {
                    if (shift > 0) {
                        val drop = minOf(shift, (inputBuffer.remaining() / bytesPerFrame).toLong())
                        inputBuffer.position(inputBuffer.position() + (drop * bytesPerFrame).toInt())
                        framesEmittedForInput += drop
                        delegateOffsetUs -= Util.sampleCountToDurationUs(drop, configuredSampleRate)
                        port.pendingShift.addAndGet(-drop)
                        continue
                    } else {
                        val insert = minOf(-shift, audioBlock.capacityFrames.toLong()).toInt()
                        if (!writeSilence(insert, advanceTimestamp(presentationTimeUs, framesEmittedForInput), outEncoding)) {
                            return false
                        }
                        port.pendingShift.addAndGet(insert.toLong())
                        if (outputByteBuffer.hasRemaining()) return false
                        continue
                    }
                }
            }
            val availableFrames = inputBuffer.remaining() / bytesPerFrame
            if (availableFrames <= 0) break

            val framesToRead = minOf(availableFrames, inputBlock.capacityFrames)
            val decodedFrames = PcmBoundary.decode(
                inputBuffer = inputBuffer,
                encoding = inEncoding,
                destinationBlock = inputBlock,
                maxFrames = framesToRead,
            )
            if (decodedFrames <= 0) break

            // A stereo route gets the bed folded down before the DSP chain, so
            // every stage below — and the delegate — sees two channels. The
            // frame count is the decoder's own: one output frame per input frame.
            if (isDownmixing) Downmix.mix(inputBlock, audioBlock)

            if (BuildConfig.DEBUG) {
                processCounter++
                if (processCounter == 1L || processCounter % 500L == 0L) {
                    try {
                        val count = processCounter
                        val active = isPrecisionActive
                        val inEnc = inEncoding.name
                        val outEnc = outEncoding.name
                        val frames = decodedFrames
                        Log.d(
                            TAG,
                            "handleBuffer() #$count precisionActive=$active inEnc=$inEnc outEnc=$outEnc frames=$frames",
                        )
                    } catch (_: Throwable) {
                    }
                }
            }

            val loopBlockUs = advanceTimestamp(presentationTimeUs, framesEmittedForInput)
            var tookOverHere = false
            if (outArm != null) {
                tookOverHere = spliceLoop(outArm, loopBlockUs, decodedFrames)
            } else if (inArm != null) {
                silenceUntilHandover(inArm, loopBlockUs, decodedFrames)
            }

            // [KO] float silence skip: Media3's silence processor does not run on
            // the float route, so this sink trims the block itself. Not while a
            // loop mix is splicing, whose frame count must stay as decoded.
            var outputFrameOffset = 0
            if (shouldSkipSilence() && outArm == null && inArm == null) {
                val skippedBefore = silenceSkipper.skippedFrames
                silenceSkipper.process(audioBlock)
                outputFrameOffset = silenceSkipper.firstOutputFrameOffset
                val skipped = silenceSkipper.skippedFrames - skippedBefore
                if (skipped > 0L) {
                    skippedFramesForStream += skipped
                    SilenceSkipStats.set(skippedFramesForStream, configuredSampleRate)
                    if (outputStreamOffsetUs != C.TIME_UNSET) {
                        // Keep the delegate's frame position mapped onto media time:
                        // it writes the compacted frames but is told the media
                        // timestamps of the input they replaced.
                        super.setOutputStreamOffsetUs(
                            SilenceSkipOffset.adjustedOutputStreamOffsetUs(
                                outputStreamOffsetUs = outputStreamOffsetUs,
                                skippedFrames = skippedFramesForStream,
                                sampleRate = configuredSampleRate,
                            ),
                        )
                    }
                }
            }

            // The decoder-level peak is taken before the DSP chain so the
            // output-health meter can tell a quiet passage in the file from a
            // fader, filter or AudioTrack that has turned a live signal into
            // zeroes. Sampled rather than every sample: this only needs to know
            // "audible or not".
            val health = isAudible() && audioBlock.frameCount > 0
            // [KO] Karaoke with every slider at 0 cuts the song to nothing on purpose:
            // counted as the file's own quiet, or the meter would rebuild the AudioTrack.
            val karaokeMutesAll = dspChain.karaoke.enabled && dspChain.karaoke.levels.all { it <= 0.01f }
            val decodedPeak = if (health && !karaokeMutesAll) healthPeak(audioBlock) else 0f

            // Process normalized Float32 samples through custom DSP chain
            dspChain.karaoke.blockTrackUs =
                if (loopBlockUs == C.TIME_UNSET) C.TIME_UNSET else loopBlockUs - loop.streamOffsetUs
            dspChain.process(audioBlock)

            if (health) {
                AudioOutputHealth.onBuffer(decodedFrames, decodedPeak, healthPeak(audioBlock))
            }

            val blockTimeUs = advanceTimestamp(presentationTimeUs, framesEmittedForInput)
            // A replayed tail from an earlier block begins after this block's
            // first input frame, so the emitted block needs a later timestamp.
            val outputTimeUs = if (
                outputFrameOffset != 0 &&
                blockTimeUs != C.TIME_UNSET &&
                configuredSampleRate > 0
            ) {
                blockTimeUs + Util.sampleCountToDurationUs(outputFrameOffset.toLong(), configuredSampleRate)
            } else {
                blockTimeUs
            }
            if (outputTimeUs != C.TIME_UNSET && configuredSampleRate > 0) {
                processedEndUs = outputTimeUs +
                    Util.sampleCountToDurationUs(audioBlock.frameCount.toLong(), configuredSampleRate)
            }
            // The access-unit count describes the whole decoder buffer, so it is
            // reported once, on the first piece of it that carries samples.
            val blockAccessUnits = if (accessUnitsReportedForInput) 0 else encodedAccessUnitCount
            framesEmittedForInput += decodedFrames

            // A whole sub-block can be trimmed away. Do not hand the delegate an
            // empty buffer; the media clock above has already moved past it.
            if (audioBlock.frameCount == 0) continue

            // Encode processed samples to target PCM output buffer (Float32 or PCM16)
            outputByteBuffer.clear()
            PcmBoundary.encode(
                sourceBlock = audioBlock,
                encoding = outEncoding,
                outputBuffer = outputByteBuffer,
                dither = outEncoding == PcmEncoding.PCM_16BIT && inEncoding != PcmEncoding.PCM_16BIT,
            )
            outputByteBuffer.flip()

            accessUnitsReportedForInput = true
            pendingPresentationTimeUs = outputTimeUs
            pendingAccessUnitCount = blockAccessUnits

            if (blockTimeUs != C.TIME_UNSET) pendingPresentationTimeUs = blockTimeUs + delegateOffsetUs
            if (inArm != null && blockTimeUs != C.TIME_UNSET) {
                loop.processedUs = blockTimeUs - loop.streamOffsetUs +
                    Util.sampleCountToDurationUs(decodedFrames.toLong(), configuredSampleRate)
            }
            if (tookOverHere) {
                // From here the mix is what plays: the rest of the song's input
                // stays where it is, and the renderer's blocks follow on.
                loopGenerating = true
                loopNextUs = blockTimeUs + Util.sampleCountToDurationUs(decodedFrames.toLong(), configuredSampleRate)
                loop.tookOver = true
            }

            val consumed = delegate.handleBuffer(
                outputByteBuffer,
                pendingPresentationTimeUs,
                blockAccessUnits,
            )

            if (!consumed || outputByteBuffer.hasRemaining()) {
                // Delegate could not accept all output frames in this cycle
                return false
            }
            if (tookOverHere) return false
        }

        // Drop any incomplete trailing frame bytes so we don't stall
        if (inputBuffer.remaining() in 1 until bytesPerFrame) {
            inputBuffer.position(inputBuffer.limit())
        }

        return !inputBuffer.hasRemaining() && !outputByteBuffer.hasRemaining()
    }

    /** Largest sampled magnitude in [block], for the output-health meter. */
    private fun healthPeak(block: AudioBlock): Float {
        var peak = 0f
        val step = (block.channelCount * HEALTH_SAMPLE_STRIDE).coerceAtLeast(1)
        var index = 0
        while (index < block.sampleCount) {
            val magnitude = kotlin.math.abs(block.samples[index])
            if (magnitude > peak) peak = magnitude
            index += step
        }
        return peak
    }

    /** [presentationTimeUs] moved on by [frames], or left alone when the rate is unknown. */
    private fun advanceTimestamp(presentationTimeUs: Long, frames: Long): Long {
        if (frames <= 0L || configuredSampleRate <= 0 || presentationTimeUs == C.TIME_UNSET) {
            return presentationTimeUs
        }
        return presentationTimeUs + Util.sampleCountToDurationUs(frames, configuredSampleRate)
    }

    /**
     * Called by the renderer as the output side moves onto the next stream —
     * after the outgoing track's last buffer, before the incoming one's first.
     * That is the one moment the DSP chain can switch per-track state on the
     * right sample, so a gapless boundary is passed on; a skip, which flushed
     * first, is not.
     */
    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        this.outputStreamOffsetUs = outputStreamOffsetUs
        skippedFramesForStream = 0L
        SilenceSkipStats.reset()
        silenceSkipper.reset()
        if (streaming) dspChain.onStreamBoundary()
        loop.streamOffsetUs = outputStreamOffsetUs
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }

    /**
     * Drives the float-domain skipper from the same flag as Media3's processor.
     *
     * The delegate is still told about the flag: on its 16-bit branch it owns
     * silence skipping, and this sink must not run a second skipper there.
     */
    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
        silenceSkipper.enabled = skipSilenceEnabled
        if (!skipSilenceEnabled) silenceSkipper.reset()
        super.setSkipSilenceEnabled(skipSilenceEnabled)
    }

    override fun getSkipSilenceEnabled(): Boolean = silenceSkipper.enabled

    /**
     * True only on the paths where the delegate's processor cannot run: float
     * output, or a direct output that writes the frames itself. On a PCM16
     * precision route Media3 already skips silence, so running this too would
     * cut twice.
     */
    private fun shouldSkipSilence(): Boolean =
        silenceSkipper.enabled &&
            isPrecisionActive &&
            configuredSampleRate > 0 &&
            targetOutputEncoding == PcmEncoding.PCM_FLOAT

    /**
     * Passed straight through, noting on the way how far the DSP chain is
     * running ahead of it — see
     * [com.music.bitchord.playback.TransitionFilterProcessor.leadUs]. The
     * renderer polls this on every clock tick, so the lead stays current for
     * free.
     */
    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val delegatePosition = super.getCurrentPositionUs(sourceEnded)
        if (delegatePosition == AudioSink.CURRENT_POSITION_NOT_SET) return delegatePosition
        // The delegate counts any silence the loop mix inserted, and none of the
        // frames it dropped; the player is told the track's own position.
        val position = delegatePosition - delegateOffsetUs
        val processed = processedEndUs
        if (processed != C.TIME_UNSET) {
            dspChain.transition.leadUs = (processed - position).coerceAtLeast(0L)
        }
        val port = loop
        if (port.outArm != null || port.inArm != null) {
            port.positionUs = position - port.streamOffsetUs
            port.positionNanos = System.nanoTime()
        }
        val reported = resumeCeiling.position(position, System.nanoTime(), playbackParameters.speed, allowed = !silenceSkipper.enabled && port.outArm == null && port.inArm == null, drained = resumeCeiling.heldBackUs > 0L && !hasPendingData()) // [KO] resume-clock, midsilence
        when (resumeCeiling.stall(position, System.nanoTime(), sinkQueued)) { // [KO] pause1212
            com.music.bitchord.ko.playback.KoResumeCeiling.KICK_PAUSE -> super.pause()
            com.music.bitchord.ko.playback.KoResumeCeiling.KICK_PLAY -> super.play()
        }
        // Karaoke holds the audio back a fixed amount; the player is told what is heard.
        // [KO] Taken off after the resume ceiling (which works on the delegate's own clock);
        // 0 whenever karaoke is off, so the lyric clock is unchanged then.
        return reported - dspChain.karaoke.latencyUs
    }

    override fun play() {
        resumeCeiling.play(System.nanoTime()) // [KO] resume-clock
        super.play()
    }

    override fun pause() {
        super.pause()
        resumeCeiling.pause(System.nanoTime()) // [KO] resume-clock
    }

    // ---- The Automix loop mix ---------------------------------------------------------------

    private fun publishLoopFormat(sampleRate: Int, channelCount: Int, precision: Boolean) {
        loop.sampleRate = sampleRate
        loop.channelCount = channelCount
        loop.precision = precision
    }

    /** A new arm (or a disarm): whatever the sink was doing for the last one is dropped. */
    private fun adoptLoopGeneration(port: LoopMixPort) {
        loopGeneration = port.generation
        loopGenerating = false
        loopRendering = false
        loopInStarted = false
        port.tookOver = false
        port.interrupted = false
        port.resetSplice()
    }

    /**
     * The outgoing side, block by block until the loop start: renders the mix
     * from its decks' pre-roll on, and from 25 ms before mix frame 0 crosses the
     * song's own audio over to it. True once the block reaches frame 0.
     */
    private fun spliceLoop(arm: LoopMixPort.OutArm, blockUs: Long, frames: Int): Boolean {
        if (blockUs == C.TIME_UNSET || frames <= 0 || audioBlock.channelCount != 2) return false
        val trackUs = blockUs - loop.streamOffsetUs
        val start = Math.round((trackUs - arm.takeoverUs) * arm.sampleRate / 1_000_000.0)
        val end = start + frames
        if (end <= arm.firstFrame) return false
        if (!loopRendering && start > arm.firstFrame + frames) {
            // Armed too late to pre-roll the decks: no splice at all, rather than a cut.
            loop.interrupted = true
            return false
        }
        loopRendering = true
        arm.renderer.render(start, loopScratch, 0, frames)
        val handover = (HANDOVER_SECONDS * arm.sampleRate).toLong()
        val samples = audioBlock.samples
        val port = loop
        val capture = LoopMixPort.SPLICE_CAPTURE
        for (i in 0 until frames) {
            val frame = start + i
            if (frame >= -capture && frame < 0) {
                val at = (frame + capture).toInt()
                port.spliceSong[at] = (samples[2 * i] + samples[2 * i + 1]) * 0.5f
                port.spliceDeck[at] = (loopScratch[2 * i] + loopScratch[2 * i + 1]) * 0.5f
            }
            if (frame < -handover) continue
            val keep = if (frame < 0) (-frame).toFloat() / handover else 0f
            val l = 2 * i
            samples[l] = samples[l] * keep + loopScratch[l]
            samples[l + 1] = samples[l + 1] * keep + loopScratch[l + 1]
        }
        if (end >= 0) {
            loopNextFrame = end
            port.spliceCaptured = true
            return true
        }
        return false
    }

    /**
     * The outgoing side after the takeover: the renderer's mix, block after
     * block, for as long as the delegate takes it. The song's own input is
     * never consumed again (false, always), so the renderer keeps coming back.
     */
    private fun generateLoop(arm: LoopMixPort.OutArm, outEncoding: PcmEncoding): Boolean {
        if (outputByteBuffer.hasRemaining()) {
            val consumed = delegate.handleBuffer(outputByteBuffer, pendingPresentationTimeUs, 0)
            if (!consumed || outputByteBuffer.hasRemaining()) return false
        }
        repeat(MAX_GENERATED_BLOCKS) {
            val frames = minOf(GENERATED_FRAMES, audioBlock.capacityFrames)
            audioBlock.reset(frames)
            arm.renderer.render(loopNextFrame, audioBlock.samples, 0, frames)
            loopNextFrame += frames
            dspChain.process(audioBlock)
            outputByteBuffer.clear()
            PcmBoundary.encode(sourceBlock = audioBlock, encoding = outEncoding, outputBuffer = outputByteBuffer)
            outputByteBuffer.flip()
            val blockUs = loopNextUs
            loopNextUs += Util.sampleCountToDurationUs(frames.toLong(), configuredSampleRate)
            processedEndUs = loopNextUs
            pendingPresentationTimeUs = blockUs
            pendingAccessUnitCount = 0
            val consumed = delegate.handleBuffer(outputByteBuffer, blockUs, 0)
            if (!consumed || outputByteBuffer.hasRemaining()) return false
        }
        return false
    }

    /** The incoming side: nothing heard before the handover, then 25 ms up to full. */
    private fun silenceUntilHandover(arm: LoopMixPort.InArm, blockUs: Long, frames: Int) {
        if (blockUs == C.TIME_UNSET || frames <= 0) return
        loopInStarted = true
        val rate = configuredSampleRate
        val start = blockUs - loop.streamOffsetUs
        val handoverFrames = HANDOVER_SECONDS * rate
        // Frames from the handover to this block's start (negative: still before it).
        val past = (start - arm.handoverUs) * rate / 1_000_000.0
        if (past >= handoverFrames) return
        val channels = audioBlock.channelCount
        val samples = audioBlock.samples
        for (i in 0 until frames) {
            val into = past + i
            val gain = when {
                into <= 0 -> 0f
                into >= handoverFrames -> 1f
                else -> (into / handoverFrames).toFloat()
            }
            if (gain >= 1f) break
            val base = i * channels
            for (c in 0 until channels) samples[base + c] *= gain
        }
    }

    /** Shifts are applied only while this player is silent with time to spare. */
    private fun canShift(arm: LoopMixPort.InArm, presentationTimeUs: Long): Boolean {
        if (presentationTimeUs == C.TIME_UNSET) return false
        val trackUs = advanceTimestamp(presentationTimeUs, framesEmittedForInput) - loop.streamOffsetUs
        return trackUs < arm.handoverUs - SHIFT_MARGIN_US
    }

    /** [frames] of silence, timed as the next frames on the delegate's clock. */
    private fun writeSilence(frames: Int, trackBlockUs: Long, outEncoding: PcmEncoding): Boolean {
        if (outputByteBuffer.hasRemaining()) {
            val consumed = delegate.handleBuffer(outputByteBuffer, pendingPresentationTimeUs, 0)
            if (!consumed || outputByteBuffer.hasRemaining()) return false
        }
        audioBlock.reset(frames)
        audioBlock.samples.fill(0f, 0, frames * audioBlock.channelCount)
        outputByteBuffer.clear()
        PcmBoundary.encode(sourceBlock = audioBlock, encoding = outEncoding, outputBuffer = outputByteBuffer)
        outputByteBuffer.flip()
        val blockUs = trackBlockUs + delegateOffsetUs
        delegateOffsetUs += Util.sampleCountToDurationUs(frames.toLong(), configuredSampleRate)
        pendingPresentationTimeUs = blockUs
        pendingAccessUnitCount = 0
        // Accepted or not, the frames are the delegate's now (a partial write drains next call).
        delegate.handleBuffer(outputByteBuffer, blockUs, 0)
        return true
    }

    override fun flush() {
        processedEndUs = C.TIME_UNSET
        dspChain.transition.leadUs = 0L
        loopInterrupted()
        streaming = false
        outputByteBuffer.clear()
        outputByteBuffer.flip()
        audioBlock.clear()
        pendingPresentationTimeUs = C.TIME_UNSET
        pendingAccessUnitCount = 0
        timestampedInputTimeUs = C.TIME_UNSET
        framesEmittedForInput = 0L
        accessUnitsReportedForInput = false
        silenceSkipper.reset()
        skippedFramesForStream = 0L
        SilenceSkipStats.reset()
        resumeCeiling.clear("flush") // [KO] resume-clock
        if (isPrecisionActive) {
            dspChain.flush()
        }
        delegate.flush()
        // Rebase the delegate's position clock after clearing the cut total; the
        // renderer's unadjusted offset is the one that belongs to the new stream.
        if (outputStreamOffsetUs != C.TIME_UNSET) {
            super.setOutputStreamOffsetUs(outputStreamOffsetUs)
        }
    }

    override fun reset() {
        processedEndUs = C.TIME_UNSET
        dspChain.transition.leadUs = 0L
        loopInterrupted()
        streaming = false
        processCounter = 0L
        outputByteBuffer.clear()
        outputByteBuffer.flip()
        audioBlock.clear()
        pendingPresentationTimeUs = C.TIME_UNSET
        pendingAccessUnitCount = 0
        timestampedInputTimeUs = C.TIME_UNSET
        framesEmittedForInput = 0L
        accessUnitsReportedForInput = false
        silenceSkipper.reset()
        skippedFramesForStream = 0L
        SilenceSkipStats.reset()
        outputStreamOffsetUs = C.TIME_UNSET
        resumeCeiling.clear("reset") // [KO] resume-clock
        if (isPrecisionActive) {
            dspChain.reset()
        }
        isPrecisionActive = false
        inputPcmEncoding = null
        targetOutputEncoding = null
        isDownmixing = false
        inputBlock = audioBlock
        activeFormat = null
        configuredSampleRate = 0
        if (isAudible()) {
            AudioOutputStatus.publishOutputExactness(exact = false, detail = null)
            AudioOutputStatus.publishDsp(
                decoderOutputEncoding = null,
                dspFormat = "Float32",
                dspAvailable = true,
            )
        }
        delegate.reset()
    }

    /**
     * A flush or a reset drops everything queued: a loop mix this sink had
     * started on is over (the controller reads [LoopMixPort.interrupted]).
     * One merely armed, with nothing processed yet, survives: the incoming
     * player's own start-up seek lands here.
     */
    private fun loopInterrupted() {
        val port = loop
        if ((port.outArm != null && loopRendering) || (port.inArm != null && loopInStarted)) {
            port.interrupted = true
        }
        loopGenerating = false
        loopRendering = false
        loopInStarted = false
        delegateOffsetUs = 0L
    }

    override fun handleDiscontinuity() {
        resumeCeiling.clear("stream change") // [KO] resume-clock
        delegate.handleDiscontinuity()
    }

    override fun playToEndOfStream() {
        if (isPrecisionActive && outputByteBuffer.hasRemaining()) {
            delegate.handleBuffer(outputByteBuffer, pendingPresentationTimeUs, pendingAccessUnitCount)
        }
        delegate.playToEndOfStream()
    }

    override fun isEnded(): Boolean {
        if (isPrecisionActive && outputByteBuffer.hasRemaining()) {
            return false
        }
        return delegate.isEnded()
    }

    override fun hasPendingData(): Boolean {
        if (isPrecisionActive && outputByteBuffer.hasRemaining()) {
            return true
        }
        return delegate.hasPendingData()
    }

    override fun supportsFormat(format: Format): Boolean =
        getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    /**
     * How well this sink can carry [format], which Media3 reads for more than a
     * yes/no: `MediaCodecAudioRenderer.getMediaFormat` asks about a PCM-float
     * format and requests float decoder output *only* when the answer is
     * [AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY].
     *
     * So answering SUPPORTED_DIRECTLY for float on a route that cannot open a
     * float track is not a harmless overstatement — it makes every decoder emit
     * float, including on the 16-bit speaker path. A 16-bit source then arrives
     * here as Float32 and is reported as converted-on-the-way-out, when in fact
     * the round trip through the float block recovers it exactly. The float
     * answer therefore tracks what [resolveTargetEncoding] will really do.
     */
    override fun getFormatSupport(format: Format): Int {
        if (shouldActivatePrecision(format)) {
            // What the delegate would be asked to open — two channels when the
            // bed is folded down, so the answer is about the track that will
            // really exist rather than the one the decoder produces.
            val channelCount = if (isDownmixFor(format)) 2 else format.channelCount
            val pcm16Format = format.buildUpon()
                .setPcmEncoding(C.ENCODING_PCM_16BIT)
                .setChannelCount(channelCount)
                .build()
            val floatFormat = format.buildUpon()
                .setPcmEncoding(C.ENCODING_PCM_FLOAT)
                .setChannelCount(channelCount)
                .build()
            val pcm16Playable =
                delegate.getFormatSupport(pcm16Format) != AudioSink.SINK_FORMAT_UNSUPPORTED
            val floatIsNative = floatIsNative(floatFormat)

            if (format.pcmEncoding == C.ENCODING_PCM_FLOAT) {
                return when {
                    floatIsNative -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                    pcm16Playable -> AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING
                    else -> AudioSink.SINK_FORMAT_UNSUPPORTED
                }
            }
            if (floatIsNative || pcm16Playable) {
                // PrecisionAudioSink natively consumes every supported linear PCM input
                // encoding (Float32, PCM16, PCM24, PCM32) straight into its canonical
                // Float32 AudioBlock, without requiring Media3 to transcode first.
                return AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
            }
        }
        return delegate.getFormatSupport(format)
    }

    /**
     * Whether the delegate will open a genuine float AudioTrack for [floatFormat].
     *
     * [enableFloatOutput] is checked first because `getFormatSupport` alone cannot
     * answer it: with float output off the delegate rewrites the format to 16-bit
     * and reports SUPPORTED_WITH_TRANSCODING, which is a different claim than the
     * one being made here.
     */
    private fun floatIsNative(floatFormat: Format): Boolean =
        enableFloatOutput &&
            delegate.getFormatSupport(floatFormat) == AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY

    /**
     * The encoding handed to the delegate, which is only ever float or 16-bit.
     *
     * [OutputNegotiator] can name PCM_24BIT_PACKED when a route advertises packed
     * 24-bit, and that used to be passed straight through. It cannot be honoured:
     * [DefaultAudioSink] has no 24-bit AudioTrack path, so it quietly converted the
     * result again — to 16-bit whenever float output was off — leaving a needless
     * extra quantization in the middle and a route summary claiming 24 bits that
     * were never written. A preference for more than 16 bits is therefore read as
     * what it is, a request for float, and honoured only where float is real.
     */
    private fun resolveTargetEncoding(preferred: PcmEncoding?, floatFormat: Format): PcmEncoding {
        val targetRate = runCatching { resampleRateProvider?.invoke(floatFormat.sampleRate) }.getOrNull()
        if (targetRate != null && targetRate > 0 && targetRate != floatFormat.sampleRate) {
            // The float branch of DefaultAudioSink does not run the custom
            // processor chain, so it cannot reach ResamplingAudioProcessor.
            // PCM16 keeps the buffer in the branch that does.
            return PcmEncoding.PCM_16BIT
        }
        val wantsAbove16Bit = when (preferred) {
            PcmEncoding.PCM_16BIT -> return PcmEncoding.PCM_16BIT
            PcmEncoding.PCM_FLOAT, PcmEncoding.PCM_24BIT_PACKED, PcmEncoding.PCM_32BIT -> true
            null -> enableFloatOutput
        }
        return if (wantsAbove16Bit && floatIsNative(floatFormat)) {
            PcmEncoding.PCM_FLOAT
        } else {
            PcmEncoding.PCM_16BIT
        }
    }

    /**
     * Whether [format] is a bed this route wants folded to stereo: a layout
     * [Downmix] knows, on a route that said it only takes stereo.
     */
    private fun isDownmixFor(format: Format): Boolean =
        Downmix.needs(format.channelCount) && downmixProvider?.invoke(format.channelCount) == true

    private fun shouldActivatePrecision(format: Format): Boolean {
        val sampleMimeType = format.sampleMimeType
        if (sampleMimeType != null && sampleMimeType != MimeTypes.AUDIO_RAW) return false
        if (!Util.isEncodingLinearPcm(format.pcmEncoding)) return false
        if (mapToPcmEncoding(format.pcmEncoding) == null) return false
        // Any channel layout the decoder produces, not just mono and stereo. A
        // Dolby (E-AC-3 JOC) stream decodes to 5.1, and capping this at two
        // channels was what silently dropped the whole DSP chain — equaliser
        // included — for every immersive track. Each stage handles an arbitrary
        // channel count already; the ones that are inherently stereo, like
        // spatial widening, bow out on their own.
        if (format.channelCount !in 1..MAX_CHANNELS) return false
        if (format.sampleRate <= 0) return false
        return true
    }

    private fun ensureBuffers(inputChannelCount: Int, outputChannelCount: Int) {
        if (audioBlock.channelCount != outputChannelCount) {
            audioBlock = AudioBlock(channelCount = outputChannelCount, capacityFrames = DEFAULT_CAPACITY_FRAMES)
        } else {
            audioBlock.reset(0)
        }
        // Same instance unless the two counts differ, so nothing on the
        // two-channel paths copies a block that is not being folded.
        inputBlock = if (inputChannelCount == outputChannelCount) {
            audioBlock
        } else if (inputBlock.channelCount == inputChannelCount) {
            inputBlock.also { it.reset(0) }
        } else {
            AudioBlock(channelCount = inputChannelCount, capacityFrames = DEFAULT_CAPACITY_FRAMES)
        }

        val requiredCapacity = audioBlock.capacityFrames *
            maxOf(inputChannelCount, outputChannelCount) *
            PcmEncoding.PCM_FLOAT.bytesPerSample
        if (outputByteBuffer.capacity() < requiredCapacity) {
            outputByteBuffer = ByteBuffer.allocateDirect(requiredCapacity).order(ByteOrder.nativeOrder())
        }
        outputByteBuffer.clear()
        outputByteBuffer.flip()
    }

    /**
     * Reports whether the decoder's samples survive the trip to AudioTrack.
     *
     * This is the *encoding* half of bit-exactness — whether anything is being
     * lost between [PcmBoundary] and the track. Whether the listener also has a
     * DSP stage switched on is a separate question, and the readout combines the
     * two; see `AudioPipelineDialog.bitExactVerdict`.
     *
     * The combinations that are genuinely lossless:
     *
     * - 16-bit source to a 16-bit or float track. [PcmBoundary] scales by
     *   32768, a power of two, so the float round trip recovers every original
     *   integer, and float32 holds all 16 bits with room to spare.
     * - 24-bit source to a float track. Scaled by 8388608, likewise exact, and
     *   float32 has the 24 bits of significand to hold the result.
     * - A float source to a float track, which is a copy.
     *
     * Everything else is inexact, and there are two of those worth naming. A
     * hi-res source on a route that will not open a float track gets 16-bit,
     * because Media3 offers nothing between. And **32-bit integer PCM cannot be
     * delivered exactly at all** — float32 carries 24 bits of significand, so
     * eight bits go regardless of route, and no setting in this app can change
     * that while [DefaultAudioSink] is doing the writing.
     */
    private fun publishOutputExactness(source: PcmEncoding, target: PcmEncoding) {
        // A folded bed is a mix of six channels, not the decoder's samples:
        // whatever the encoding, nothing downstream of it is bit-exact.
        if (isDownmixing) {
            AudioOutputStatus.publishOutputExactness(
                exact = false,
                detail = "5.1 folded to stereo for this route",
            )
            return
        }
        val exact = when (source) {
            PcmEncoding.PCM_16BIT ->
                target == PcmEncoding.PCM_16BIT || target == PcmEncoding.PCM_FLOAT
            PcmEncoding.PCM_24BIT_PACKED -> target == PcmEncoding.PCM_FLOAT
            PcmEncoding.PCM_FLOAT -> target == PcmEncoding.PCM_FLOAT
            // 24 bits of significand cannot hold 32.
            PcmEncoding.PCM_32BIT -> false
        }
        val sourceLabel = encodingLabel(mapFromPcmEncoding(source))
        val detail = when {
            exact -> "$sourceLabel → ${encodingLabel(mapFromPcmEncoding(target))}"
            source == PcmEncoding.PCM_32BIT ->
                "32-bit PCM exceeds what AudioTrack can carry; 8 bits lost"
            else -> "$sourceLabel → 16-bit; this route cannot open a float track"
        }
        AudioOutputStatus.publishOutputExactness(exact = exact, detail = detail)
    }

    private fun publishTelemetry(inEncoding: PcmEncoding, outEncoding: PcmEncoding) {
        if (!isAudible()) return
        publishOutputExactness(inEncoding, outEncoding)
        AudioOutputStatus.publishDsp(
            decoderOutputEncoding = encodingLabel(mapFromPcmEncoding(inEncoding)),
            dspFormat = "Float32",
            dspAvailable = true,
        )
    }

    private fun logConfig(
        precisionActive: Boolean,
        inputEncoding: String,
        sampleRate: Int,
        channelCount: Int,
        targetOutputEncoding: String,
        enableFloatOutput: Boolean,
        delegateEncoding: Int,
    ) {
        if (BuildConfig.DEBUG) {
            try {
                Log.d(
                    TAG,
                    "configure() precisionActive=$precisionActive inputEncoding=$inputEncoding sr=$sampleRate ch=$channelCount targetOutputEncoding=$targetOutputEncoding enableFloatOutput=$enableFloatOutput delegateEncoding=$delegateEncoding",
                )
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "PrecisionAudioSink"
        const val DEFAULT_CAPACITY_FRAMES: Int = 4096

        /** One in this many frames is enough for the output-health meter. */
        private const val HEALTH_SAMPLE_STRIDE: Int = 16

        /** Song <-> mix crossings: identical audio crossed this quickly is heard as one. */
        private const val HANDOVER_SECONDS = 0.025

        /** The loop mix's blocks, once it is all that plays, and how many go per call. */
        private const val GENERATED_FRAMES = 1024
        private const val MAX_GENERATED_BLOCKS = 16

        /** An alignment shift stops this far (processed) before the incoming player's handover. */
        private const val SHIFT_MARGIN_US = 300_000L

        /**
         * Widest channel layout the precision path will take on. Eight covers
         * 7.1, which is the most any decoder here produces; the cap exists so a
         * nonsense channel count cannot size a buffer without bound.
         */
        const val MAX_CHANNELS: Int = 8

        /** Human-readable name for a Media3 PCM encoding constant. */
        fun encodingLabel(pcmEncoding: Int): String = when (pcmEncoding) {
            C.ENCODING_PCM_16BIT -> "16-bit PCM"
            C.ENCODING_PCM_24BIT -> "24-bit PCM"
            C.ENCODING_PCM_32BIT -> "32-bit PCM"
            C.ENCODING_PCM_FLOAT -> "Float32"
            else -> "Non-PCM"
        }

        fun mapToPcmEncoding(pcmEncoding: Int): PcmEncoding? = when (pcmEncoding) {
            C.ENCODING_PCM_16BIT -> PcmEncoding.PCM_16BIT
            C.ENCODING_PCM_24BIT -> PcmEncoding.PCM_24BIT_PACKED
            C.ENCODING_PCM_32BIT -> PcmEncoding.PCM_32BIT
            C.ENCODING_PCM_FLOAT -> PcmEncoding.PCM_FLOAT
            else -> null
        }

        fun mapFromPcmEncoding(pcmEncoding: PcmEncoding): Int = when (pcmEncoding) {
            PcmEncoding.PCM_16BIT -> C.ENCODING_PCM_16BIT
            PcmEncoding.PCM_24BIT_PACKED -> C.ENCODING_PCM_24BIT
            PcmEncoding.PCM_32BIT -> C.ENCODING_PCM_32BIT
            PcmEncoding.PCM_FLOAT -> C.ENCODING_PCM_FLOAT
        }

        fun PcmEncoding.toMedia3PcmEncoding(): Int = mapFromPcmEncoding(this)
    }
}
