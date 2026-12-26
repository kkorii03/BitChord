package com.music.bitchord.playback

import com.music.bitchord.ko.koTryAutoplayRefillBeforeStopping
import com.music.bitchord.ko.koOnCachedPrefixSettled // [KO] fix1119 F1
import com.music.bitchord.ko.koOnSavedFileReplaced // [KO] u1121 LIBRARY-3
import com.music.bitchord.ko.koCatchUpStandbyQueue // [KO] review V-3
import com.music.bitchord.ko.koSwapFromStillCurrent // [KO] review V-4
import com.music.bitchord.ko.KoSilenceReresolve // [KO] SW7ps-1
import com.music.bitchord.ko.koScheduleTranslationAhead
import com.music.bitchord.ko.koScheduleCurrentTranslationAhead
import com.music.bitchord.ko.koScheduleDownloadHealthCheck
import com.music.bitchord.ko.koLoadSkipSegmentsForCurrentTrack
import com.music.bitchord.ko.koScheduleSkipSegmentMessages
import com.music.bitchord.ko.koCancelSkipSegmentMessages
import com.music.bitchord.ko.koRefreshSkipSegmentsForSettings
import com.music.bitchord.ko.koCheckSkipSegments
import com.music.bitchord.ko.koSwitchToAlternateOrSkip
import com.music.bitchord.ko.koVerifyBlockedStartCandidate
import com.music.bitchord.ko.koWithAlternateRecording
import com.music.bitchord.ko.koReportPlaybackFailure
import com.music.bitchord.ko.koIsBotChallenge
import com.music.bitchord.ko.koPrefetchLosslessForNextPlay
import com.music.bitchord.ko.koSwapLosslessMidSong
import com.music.bitchord.ko.koArmInconclusiveRetry
import com.music.bitchord.ko.koRelookAfterFailedSwap
import com.music.bitchord.ko.koRelookAfterSlowAudition
import com.music.bitchord.ko.koLogQualityLabel
import com.music.bitchord.ko.koHqSwapDecision
import com.music.bitchord.ko.koCurrentIsSubstitute
import com.music.bitchord.ko.koCurrentPlayingVerification
import com.music.bitchord.ko.koExpectedSwapLengthMs
import com.music.bitchord.ko.koAwaitPlayerCondition
import com.music.bitchord.ko.koLosslessAheadItemAtArm
import com.music.bitchord.ko.koLogHqAhead
import com.music.bitchord.ko.koFollowSession
import com.music.bitchord.ko.koRefreshArmedIncomingLossless
import com.music.bitchord.ko.koCheckNextDownloadAhead
import com.music.bitchord.ko.koDropCoverNext

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.audiofx.AudioEffect
import android.net.Uri
import android.widget.Toast
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.music.bitchord.data.TelemetryProvenance
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.music.bitchord.playback.audio.usb.UsbDirectManager
import com.music.bitchord.playback.audio.usb.DirectUsbProbeResult
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.core.net.toUri
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationManagerCompat
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.guava.future
import com.music.bitchord.playback.audio.AudioOutputHealth
import com.music.bitchord.playback.audio.AudioSilenceRecovery
import com.music.bitchord.playback.audio.DspChain
import com.music.bitchord.playback.cast.CastController
import com.music.bitchord.playback.cast.CastPlayback
import com.music.bitchord.playback.cast.CastSink
import com.music.bitchord.playback.cast.RemoteSpeaker
import com.music.bitchord.playback.cast.Speakers
import com.music.bitchord.playback.cast.CastStream
import com.music.bitchord.playback.audio.PrecisionAudioSink
import com.music.bitchord.playback.audio.bitperfect.AndroidIdleReleaseScheduler
import com.music.bitchord.playback.audio.bitperfect.BitPerfectAudioSink
import com.music.bitchord.playback.audio.bitperfect.BitPerfectOutput
import com.music.bitchord.playback.audio.bitperfect.BitPerfectRoutingSink
import com.music.bitchord.playback.audio.bitperfect.DacVolume
import com.music.bitchord.playback.audio.bitperfect.usb.UsbDirectDevices
import com.music.bitchord.playback.audio.ResamplingAudioProcessor
import com.music.bitchord.playback.audio.SilenceSkipper
import com.music.bitchord.playback.dsd.DsdExtractorsFactory
import com.music.bitchord.playback.audio.DirectAudioProbe
import com.music.bitchord.playback.audio.OutputNegotiator
import com.music.bitchord.playback.audio.PcmEncoding
import com.music.bitchord.playback.audio.SourceDescriptor
import com.music.bitchord.playback.audio.bluetooth.BluetoothAudioTracker
import com.music.bitchord.playback.audio.bluetooth.BluetoothTelemetry
import com.music.bitchord.MainActivity
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.listentogether.partyQueueIndexOf
import com.music.bitchord.data.listentogether.partyTopUpEchoed
import com.music.bitchord.data.listentogether.partyTopUpLanded
import com.music.bitchord.data.listentogether.partyUpcomingAfter
import com.music.bitchord.data.net.BlockedStartPolicy
import com.music.bitchord.data.net.BlockedStartRescue
import com.music.bitchord.data.net.BlockedStartStep
import com.music.bitchord.data.net.SongVersionPolicy
import com.music.bitchord.data.net.LateVersionSwapPolicy
import com.music.bitchord.data.net.VersionSwapMap
import com.music.bitchord.data.model.VersionTimeMap
import com.music.bitchord.data.net.UnplayableAlternate
import com.music.bitchord.data.net.HqRetryPolicy
import com.music.bitchord.data.net.sessionScopedCacheHit
import com.music.bitchord.data.net.AUTOPLAY_MIN_QUEUED_AHEAD
import com.music.bitchord.data.net.AutoplayQueueStatus
import com.music.bitchord.data.net.autoplayTopUpNeeded
import com.music.bitchord.data.net.autoplayTopUpSelection
import com.music.bitchord.data.net.autoplayToggleResult
import com.music.bitchord.data.net.repeatModeAutoplayResult
import com.music.bitchord.R
import com.music.bitchord.data.LocalMediaRepository
import com.music.bitchord.data.OfflinePlaylists
import com.music.bitchord.data.innertube.Innertube
import com.music.bitchord.data.canvas.CanvasRepository
import com.music.bitchord.data.innertube.InnertubeParser
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.lyrics.EmbeddedLyrics
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricsOverrideStore
import com.music.bitchord.data.lyrics.LyricsRepository
import com.music.bitchord.data.lyrics.LyricsSource
import com.music.bitchord.data.model.NOTIFICATION_ART_PX
import com.music.bitchord.data.model.artworkAt
import com.music.bitchord.data.model.PlaybackSourceType
import com.music.bitchord.data.model.QueueEntryIdentity
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.download.DownloadHealth
import com.music.bitchord.download.Downloads
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import com.music.bitchord.data.Http
import com.music.bitchord.auth.SignedIn
import com.music.bitchord.data.LikeState
import com.music.bitchord.data.NerdStats
import com.music.bitchord.data.DiagnosticsState
import com.music.bitchord.data.TrackDiagnostics
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.net.ResolutionFacts
import com.music.bitchord.data.net.TrackSummaryFormat
import com.music.bitchord.data.discord.DiscordRPC
import com.music.bitchord.data.discord.discordAudioQualityLine
import com.music.bitchord.data.innertube.PlaybackTracker
import com.music.bitchord.data.stats.ListeningRecorder
import com.music.bitchord.data.stats.WriteThrottle
import com.music.bitchord.data.taste.TasteSignals
import com.music.bitchord.data.innertube.PlayerClient
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.innertube.UnplayableReason
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.model.usesDeviceLikes
import com.music.bitchord.data.model.isUnresolvedSpotify
import com.music.bitchord.data.remote.RemoteArtworkStore
import com.music.bitchord.data.scrobbling.LastFM
import com.music.bitchord.data.scrobbling.ListenBrainzManager
import com.music.bitchord.data.scrobbling.ResonanceManager
import com.music.bitchord.data.scrobbling.ScrobbleRetry
import com.music.bitchord.data.scrobbling.ScrobbleManager
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.AudioQuality
import com.music.bitchord.data.settings.permits
import com.music.bitchord.data.settings.BitPerfectMode
import com.music.bitchord.data.settings.EqualizerMode
import com.music.bitchord.data.settings.ListeningSink
import com.music.bitchord.data.settings.OutputPcmMode
import com.music.bitchord.data.settings.PrivateListening
import com.music.bitchord.data.sources.CachedRenditionBar
import com.music.bitchord.data.sources.QualityUpgradeAdvice
import com.music.bitchord.data.sources.HqQuality
import com.music.bitchord.data.sources.HqTier
import com.music.bitchord.data.sources.PlayingAudioFormat
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.SourceTrackKeys
import com.music.bitchord.data.sources.StreamFormat
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.playback.smart.AnalysisWindow
import com.music.bitchord.playback.smart.AutomixAnalysisSource
import com.music.bitchord.playback.smart.ByteLru
import com.music.bitchord.playback.smart.HqAudioVerify
import com.music.bitchord.playback.smart.SongHearing
import com.music.bitchord.startup.AppForeground
import com.music.bitchord.playback.smart.HqVerificationStore
import com.music.bitchord.playback.smart.VersionAudioAligner
import com.music.bitchord.playback.smart.VersionSwapPolicy
import com.music.bitchord.ui.player.KaraokeStatus
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.hapticsFor
import com.music.bitchord.ui.player.discardBlockedAutoMixAmbient
import com.music.bitchord.ui.player.prefetchAutoMixArtwork
import com.music.bitchord.widget.MediaWidget
import com.music.bitchord.widget.MediaWidgetSnapshot
import com.music.bitchord.wear.WearBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import com.music.bitchord.playback.karaoke.KaraokeMasks
import com.music.bitchord.playback.karaoke.TrackMasks
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import java.util.Locale
import java.util.UUID


/** Session command used by both the player UI and the media notification. */
const val ACTION_TOGGLE_AUTOPLAY = "com.music.bitchord.action.TOGGLE_AUTOPLAY"

/** Backoff before each retry of a failed bounded continuation page. */
private val BOUNDED_CONTINUATION_RETRIES_MS = longArrayOf(2_000L, 5_000L, 15_000L)

/** Session command used by album/playlist playback to install a bounded context. */
const val ACTION_START_BOUNDED_CONTEXT = "com.music.bitchord.action.START_BOUNDED_CONTEXT"
const val ACTION_CLEAR_BOUNDED_CONTEXT = "com.music.bitchord.action.CLEAR_BOUNDED_CONTEXT"
const val EXTRA_BOUNDED_CONTEXT_SONGS = "bitchord.boundedContext.songs"
const val EXTRA_BOUNDED_CONTEXT_START_INDEX = "bitchord.boundedContext.startIndex"
const val EXTRA_BOUNDED_CONTEXT_SOURCE_TITLE = "bitchord.boundedContext.sourceTitle"
const val EXTRA_BOUNDED_CONTEXT_SOURCE_TYPE = "bitchord.boundedContext.sourceType"
const val EXTRA_BOUNDED_CONTEXT_SOURCE_ID = "bitchord.boundedContext.sourceId"
const val EXTRA_BOUNDED_CONTEXT_CONTINUATION = "bitchord.boundedContext.continuation"

/** Session command used to smoothly swap the current track's version (film vs release). */
const val ACTION_SWAP_VERSION = "com.music.bitchord.action.SWAP_VERSION"
const val EXTRA_SWAP_MEDIA_ITEM = "bitchord.swap.media_item"
/** Skip the video/song alignment pass for an automatic, pre-resolved swap. */
const val EXTRA_SWAP_SKIP_ALIGNMENT = "bitchord.swap.skipAlignment"
/** [KO] review V-4: the media id the sender swapped from; a command that arrives after a skip is dropped. */
const val EXTRA_SWAP_FROM_ID = "bitchord.swap.fromId"

/** Session command used by the media notification's and the 4×1 widget's Favorite button. */
/** How long the service may stay in the foreground, paused, while the watch plays. */
private const val WATCH_SESSION_FOREGROUND_MS = 6 * 60 * 60 * 1000L

const val ACTION_TOGGLE_FAVORITE = "com.music.bitchord.action.TOGGLE_FAVORITE"

/** Session command used by the media notification's and the 4×1 widget's Shuffle button. */
const val ACTION_TOGGLE_SHUFFLE = "com.music.bitchord.action.TOGGLE_SHUFFLE"

/** Session actions exposed to Android Auto for the track that is playing. */
const val ACTION_START_STATION = "com.music.bitchord.action.START_STATION"
/** The car's Listen Together controls: start a party here, or leave the one this phone is in. */
const val ACTION_PARTY_START = "com.music.bitchord.action.PARTY_START"
const val ACTION_PARTY_LEAVE = "com.music.bitchord.action.PARTY_LEAVE"
const val ACTION_REVERT_TO_ORIGINAL = "com.music.bitchord.action.REVERT_TO_ORIGINAL"
const val ACTION_SWAP_TO_VERSION = "com.music.bitchord.action.SWAP_TO_VERSION"

/** Session commands bracketing an explicit radio queue replacement. */
const val ACTION_BEGIN_RADIO_QUEUE = "com.music.bitchord.action.BEGIN_RADIO_QUEUE"
const val ACTION_COMMIT_RADIO_QUEUE = "com.music.bitchord.action.COMMIT_RADIO_QUEUE"

/** Session command behind the player menu's "Upgrade quality". */
const val ACTION_UPGRADE_QUALITY = "com.music.bitchord.action.UPGRADE_QUALITY"

/**
 * Entries the nerd-stats bitrate caches keep. A session outlives any one
 * track, and these used to be kept for all of it: one entry per local song
 * played, and one per stream URI measured.
 */
private const val LOCAL_BITRATE_CACHE_ENTRIES = 512
private const val MEASURED_BITRATE_CACHE_ENTRIES = 64

/** Past this a quality swap's cut has been forgotten rather than measured. */
private const val SWAP_CUT_RELEVANT_MS = 30_000L


/**
 * Session command marking the span of a queue drag in the UI — see
 * [PartySync.beginQueueDrag]. Dragging a queue row sends a [Player.moveMediaItem]
 * per neighbour it crosses, same as before; what this brackets is only the
 * party publish those moves would otherwise trigger one at a time, so a jam
 * hears about the reorder once, when the row is dropped, not mid-drag.
 */
const val ACTION_QUEUE_DRAG = "com.music.bitchord.action.QUEUE_DRAG"
const val EXTRA_QUEUE_DRAG_ACTIVE = "bitchord.queueDrag.active"

/** Move an existing queue occurrence without resolving or copying its media source. */
const val ACTION_QUEUE_MOVE_TO_USER = "com.music.bitchord.action.QUEUE_MOVE_TO_USER"
const val EXTRA_QUEUE_MOVE_INDEX = "bitchord.queueMove.index"
const val EXTRA_QUEUE_MOVE_ENTRY = "bitchord.queueMove.entry"
const val EXTRA_QUEUE_MOVE_MEDIA = "bitchord.queueMove.media"

/**
 * Play a history row again from the queue screen, keeping later history as
 * history. Takes the same index/entry/media extras as [ACTION_QUEUE_MOVE_TO_USER].
 */
const val ACTION_QUEUE_REPLAY_HISTORY = "com.music.bitchord.action.QUEUE_REPLAY_HISTORY"

/** A full first page for an explicitly requested station. */
private const val INITIAL_STATION_TRACKS = 24

/**
 * How long a version switch will sit on a not-yet-downloaded opening before
 * it gives up on the head — [com.music.bitchord.playback.AudioCache.awaitAnalysisHead]
 * both starts the fetch and waits on it, so this is the wait a listener sees
 * with the bar running. Shared by the two heads, which are fetched in
 * parallel, so it bounds the pair rather than being paid twice.
 */
private const val ALIGNMENT_HEAD_TIMEOUT_MS = 20_000L

/**
 * How long the cross-correlation itself may take once both heads are on disk.
 * It is pure computation over two forty-five second windows, so a run that
 * takes this long has run into contention rather than hard work, and the
 * caller swaps without a shift instead of holding the track any longer.
 *
 * The margin exists because a result that arrives *after* this deadline is
 * discarded whole: the field log showed a measurement succeed 10 ms past a
 * tighter budget, and the swap still went out with no shift even though the
 * offset had been computed and cached. Better a longer bar than a wrong
 * second.
 */
private const val ALIGNMENT_MEASURE_TIMEOUT_MS = 30_000L

/** How long a song plays before the one after it has its lyrics translated. */
internal const val TRANSLATION_AHEAD_DELAY_MS = 12_000L

/** A player message at 30 s is the paid-AI gate; this only covers a seek/pause race. */
internal const val TRANSLATION_AHEAD_AI_GRACE_MS = 5_000L

/**
 * How long the next-song bundle waits for the incoming track's opening
 * analysis. Waiting is a suspension, not a poll; the analysis itself keeps
 * running either way and the crossfade path still uses it when it lands late.
 */
private const val NEXT_PREP_MIX_WAIT_MS = 20_000L

/**
 * The controller that draws the media notification. It is always attached
 * while the service has a session, and it never draws lyric subtitles, so it
 * does not count as a reason to keep the lyric ticker awake with the screen
 * off.
 */
private const val SYSTEM_UI_PACKAGE = "com.android.systemui"

/** A car / cast / other surface that may draw the subtitle. */
private fun MediaSession.ControllerInfo.showsMediaMetadata(): Boolean =
    packageName != SYSTEM_UI_PACKAGE

/**
 * How long after our own jump out of a segment a seek still reads as ours
 * rather than as the listener's — see the seek handling in [PlaybackService].
 */
private const val OWN_SKIP_SETTLE_MS = 1_000L

private fun Song.canStartStation(): Boolean =
    videoId.isNotBlank() &&
        !videoId.startsWith("content://") &&
        !videoId.startsWith("file://")

/**
 * Background playback via Media3. A [MediaLibraryService] gives us the media
 * notification, lockscreen/Bluetooth controls, and Android Auto surface for
 * free; UI processes attach with a MediaController.
 *
 * Queue items carry a `bitchord://watch?v=<videoId>` URI. The actual stream
 * URL is resolved lazily by [ResolvingDataSource] the moment ExoPlayer opens
 * the item — stream URLs expire after a few hours, so resolving at play time
 * (on Media3's loader thread, hence runBlocking is safe) keeps queues valid.
 *
 * A single ExoPlayer owns the queue and backs the session for the service's
 * whole life; [CrossfadeController] rides on top of it as volume automation.
 */
@UnstableApi
class PlaybackService : MediaLibraryService() {

    private var mediaSession: MediaLibrarySession? = null

    /**
     * Picks a paused song back up when headphones connect — only while this
     * service is alive with something loaded, never in a call, and only once
     * the sound is actually routed to them. See [HeadphoneResume].
     */
    /** When playback last stopped (elapsedRealtime), 0 while playing or never started. */
    @Volatile
    private var stoppedPlayingAt = 0L

    /** How recent a pause headphones connecting may resume — see [headphoneResume]. */
    private val headphoneResumeWindowMs = 30L * 60L * 1000L

    /**
     * [KO] P1-1: the last stop was the sleep timer's or another app's (audio
     * focus loss), so headphones arriving must not undo it. Cleared once
     * playback really starts again.
     */
    @Volatile
    private var headphoneResumeVetoed = false

    private val headphoneResume: HeadphoneResume by lazy {
        HeadphoneResume(this) resume@{
            if (!AppSettings.resumeOnHeadphones.value) return@resume
            val sessionPlayer = mediaSession?.player ?: return@resume
            if (sessionPlayer.currentMediaItem == null || sessionPlayer.isPlaying) return@resume
            if (sessionPlayer.playbackState == Player.STATE_ENDED) return@resume
            val audioManager = getSystemService(android.media.AudioManager::class.java)
            val mode = audioManager?.mode ?: android.media.AudioManager.MODE_NORMAL
            if (mode != android.media.AudioManager.MODE_NORMAL) return@resume
            if (!headphoneResume.onHeadphones()) return@resume
            // Only a pause that is still fresh: headphones (or a car) connecting
            // hours after the music stopped is not a request to carry on.
            // [KO] P1-1: nor a pause the sleep timer or another app made.
            if (!com.music.bitchord.ko.KoHeadphoneResumePolicy.mayResume(
                    stoppedAtMs = stoppedPlayingAt,
                    nowMs = android.os.SystemClock.elapsedRealtime(),
                    vetoed = headphoneResumeVetoed,
                    windowMs = headphoneResumeWindowMs,
                )
            ) {
                return@resume
            }
            TrackLog.d("BitChord", "headphones connected: resuming", about = sessionPlayer.currentMediaItem?.mediaId)
            if (sessionPlayer.playbackState == Player.STATE_IDLE) sessionPlayer.prepare()
            sessionPlayer.play()
        }
    }
    /** Stable identity exposed to every MediaController; delegates change on handoff. */
    private var sessionFacade: StableSessionPlayer? = null
    private val searchRanked = ConcurrentHashMap<String, List<SearchResult>>()
    private val searchEmptyAt = ConcurrentHashMap<String, Long>()
    private val songCache = ConcurrentHashMap<String, Song>()

    /**
     * Remembers [song] for the Auto browse tree and the resolution paths that
     * ask for a cached row by id.
     *
     * The cache had no ceiling, so every searched, browsed, downloaded or
     * locally scanned row stayed for the life of the process. It is an
     * optimisation only: an evicted row is resolved again exactly like one that
     * was never seen, so the oldest arbitrary entries are dropped once the size
     * reaches [MAX_SONG_CACHE_ENTRIES].
     */
    private fun cacheSong(song: Song) {
        val overflow = songCacheEvictionCount(songCache.size, MAX_SONG_CACHE_ENTRIES)
        if (overflow > 0) {
            val keys = songCache.keys.iterator()
            repeat(overflow) {
                if (!keys.hasNext()) return@repeat
                keys.next()
                keys.remove()
            }
        }
        songCache[song.videoId] = song
    }

    private fun cacheSongs(songs: List<Song>) {
        songs.forEach(::cacheSong)
    }

    /**
     * [YtMusicRepository.home] cached briefly for Android Auto's browse tree.
     *
     * Recents and Quick Picks each read the same home feed, and Auto re-runs
     * `onGetChildren` every time either folder is opened — including just
     * backing out and back in. Without this, one glance at Quick Picks after
     * Recents paid for the full three-way home fetch twice in a row, which is
     * most of what read as lag browsing the car UI. The window is short
     * enough that a pull-to-refresh-style wait for genuinely new content
     * never has to wait this long for it.
     */
    /**
     * [YtMusicRepository.recents] cached for Android Auto's browse tree.
     */
    private var cachedRecents: Pair<Long, List<Song>>? = null
    /** The session [cachedRecents] belongs to — see [sessionScopedCacheHit]. */
    private var cachedRecentsKey: String? = null
    private var cachedRecentsCookie: String? = null
    private val recentsMutex = Mutex()
    private val RECENTS_CACHE_TTL_MS = 30_000L

    /** Null when the fetch failed or timed out, which the car must not show as "no songs". */
    private suspend fun cachedRecentsSongs(): List<Song>? = recentsMutex.withLock {
        val key = Innertube.sessionKey()
        val cookie = com.music.bitchord.data.innertube.Innertube.identity
        cachedRecents?.let { (at, songs) ->
            if (sessionScopedCacheHit(cachedRecentsKey, key, at, SystemClock.elapsedRealtime(), RECENTS_CACHE_TTL_MS) &&
                songs.isNotEmpty() && cachedRecentsCookie == cookie
            ) return songs
        }
        val songs = try {
            withTimeoutOrNull(4000L) {
                // history(), not recents(): recents() turns a failed fetch into an
                // empty success, which read as "nothing played" on weak car data.
                // The tab is signed-in only, which is all recents() adds.
                YtMusicRepository.history().getOrNull()
            }
        } catch (failure: Exception) {
            TrackLog.w("BitChord", "auto recents failed: ${failure.javaClass.simpleName}")
            null
        }
        // Fetched for an account that's no longer signed in: neither kept nor shown.
        if (cookie != com.music.bitchord.data.innertube.Innertube.identity) return null
        if (!songs.isNullOrEmpty()) {
            cachedRecents = SystemClock.elapsedRealtime() to songs
            cachedRecentsKey = key
            cachedRecentsCookie = cookie
            cacheSongs(songs)
        }
        songs
    }

    /**
     * [YtMusicRepository.quickPicks] cached for Android Auto's browse tree.
     * Excludes listening history songs to guarantee strictly unique data.
     */
    private var cachedQuickPicks: Pair<Long, List<Song>>? = null
    /** The session [cachedQuickPicks] belongs to — see [sessionScopedCacheHit]. */
    private var cachedQuickPicksKey: String? = null
    private var cachedQuickPicksCookie: String? = null
    private val quickPicksMutex = Mutex()
    private val QUICK_PICKS_CACHE_TTL_MS = 60_000L
    @Volatile private var quickPicksFailedAt = Long.MIN_VALUE / 2

    /** Null when the fetch failed or timed out, as with [cachedRecentsSongs]. */
    private suspend fun cachedQuickPicksSongs(): List<Song>? = quickPicksMutex.withLock {
        val key = Innertube.sessionKey()
        val cookie = com.music.bitchord.data.innertube.Innertube.identity
        cachedQuickPicks?.let { (at, songs) ->
            if (sessionScopedCacheHit(cachedQuickPicksKey, key, at, SystemClock.elapsedRealtime(), QUICK_PICKS_CACHE_TTL_MS) &&
                songs.isNotEmpty() && cachedQuickPicksCookie == cookie
            ) return songs
        }
        // The root's prewarm and the tab's own open would otherwise each wait out
        // a full timeout on a dead connection before the downloads fallback shows.
        if (SystemClock.elapsedRealtime() - quickPicksFailedAt < FAILURE_MEMO_MS) return null
        val recentsIds = snapshotRecents().mapTo(HashSet()) { it.videoId }
        val songs = try {
            withTimeoutOrNull(4000L) {
                // The FEmusic_home page the root's prewarm has just fetched, rather than a second
                // copy; without one, quickPicks fetches it. Inside the timeout, so a dead
                // connection still falls back to downloads after 4 s, not 4 s plus home's 2.5.
                val home = cachedHomeFeed()?.shelves
                YtMusicRepository.quickPicks(excludeSongIds = recentsIds, shelves = home).getOrNull()
            }
        } catch (failure: Exception) {
            TrackLog.w("BitChord", "auto quick picks failed: ${failure.javaClass.simpleName}")
            null
        }?.takeUnless {
            // quickPicks() hides a failed home fetch as an empty success, and a real
            // home feed is never empty: so empty is a failure, whatever the network says.
            it.isEmpty()
        }
        if (songs == null) quickPicksFailedAt = SystemClock.elapsedRealtime()
        if (cookie != com.music.bitchord.data.innertube.Innertube.identity) return null
        if (!songs.isNullOrEmpty()) {
            cachedQuickPicks = SystemClock.elapsedRealtime() to songs
            cachedQuickPicksKey = key
            cachedQuickPicksCookie = cookie
            cacheSongs(songs)
        }
        songs
    }

    /**
     * [YtMusicRepository.browseSongs] for Liked Music cached for Android Auto's browse tree.
     */
    private var cachedLiked: Pair<Long, List<Song>>? = null
    private var cachedLikedCookie: String? = null
    private var cachedLikedPage: YtMusicRepository.SongPage? = null

    private class ExpiredBrowseContextException :
        IllegalArgumentException("Browse context expired; reopen the folder")

    /** A play request that found nothing to play, e.g. a voice search with no match. */
    private class NothingToPlayException : IllegalStateException("Nothing to play")

    /** A locked party listener asked for something only the host can do. */
    private class PartyLockedException : IllegalStateException("Party controls are locked")

    /** "Play music" answered by playing the queue already loaded; nothing to replace. */
    private class PlayedInPlaceException : IllegalStateException("Already queued; playing in place")

    private data class AutoBrowseContext(
        val page: YtMusicRepository.SongPage,
        val cookie: String?,
        val source: QueueSource,
    )

    // Each browse response retains its own order, even if another client browses later.
    private val autoBrowseContexts = LinkedHashMap<String, AutoBrowseContext>()

    private fun autoBrowseItems(
        songs: List<Song>,
        source: QueueSource,
        continuation: String? = null,
        cookie: String? = com.music.bitchord.data.innertube.Innertube.identity,
        withShuffle: Boolean = false,
    ): List<MediaItem> {
        if (songs.isEmpty()) return emptyList()
        val context = AutoBrowseContext(YtMusicRepository.SongPage(songs, continuation), cookie, source)
        val token = synchronized(autoBrowseContexts) {
            val existing = autoBrowseContexts.entries.firstOrNull { it.value == context }
            if (existing != null) {
                // Re-insert to refresh MRU order in LinkedHashMap
                autoBrowseContexts.remove(existing.key)
                autoBrowseContexts[existing.key] = context
                existing.key
            } else {
                UUID.randomUUID().toString().also { key ->
                    if (autoBrowseContexts.size >= 32) autoBrowseContexts.remove(autoBrowseContexts.keys.first())
                    autoBrowseContexts[key] = context
                }
            }
        }
        val rows = songs.mapIndexed { index, song ->
            song.toMediaItem().buildUpon()
                .setMediaId(autoBrowseRowId(token, index, song.videoId, source.id))
                .build()
        }
        return if (withShuffle && songs.count { !it.isUnresolvedSpotify } >= 2) listOf(shuffleRow(autoShuffleId(token, source.id))) + rows else rows
    }

    /** Explore's categories, per account; YouTube changes them rarely, so they last the session. */
    @Volatile private var cachedExplore: Pair<String?, List<com.music.bitchord.data.model.MoodGenreSection>>? = null

    /** Null when the fetch failed or timed out, as with the other car lists. */
    private suspend fun cachedExploreSections(): List<com.music.bitchord.data.model.MoodGenreSection>? {
        val identity = com.music.bitchord.data.innertube.Innertube.identity
        cachedExplore?.takeIf { it.first == identity }?.let { return it.second }
        val sections = withTimeoutOrNull(4000L) { YtMusicRepository.moodAndGenres().getOrNull() } ?: return null
        if (identity == com.music.bitchord.data.innertube.Innertube.identity && sections.isNotEmpty()) cachedExplore = identity to sections
        return sections
    }

    /**
     * "Shuffle" at the head of a song list (#856): the whole list in random order, as the
     * Shuffle button on the phone's playlist page plays it. Android Auto draws no buttons on
     * a list (its browse actions are Automotive-only), so it's the first entry, with a red
     * tile where a song has its cover, so it reads as an action rather than a track.
     */
    private fun shuffleRow(mediaId: String): MediaItem = MediaItem.Builder()
        .setMediaId(mediaId)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(getString(R.string.shuffle))
                .setArtworkUri(Uri.parse("android.resource://$packageName/${R.drawable.ic_auto_shuffle_tile}"))
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .setExtras(
                    Bundle().apply {
                        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, CONTENT_STYLE_LIST_ITEM_HINT_VALUE)
                    },
                )
                .build(),
        )
        .build()
    private val likedMutex = Mutex()
    private val LIKED_CACHE_TTL_MS = 60_000L

    private suspend fun cachedLikedSongs(): List<Song>? = likedMutex.withLock {
        val cookie = com.music.bitchord.data.innertube.Innertube.identity
        if (cookie == null) {
            cachedLiked = null
            cachedLikedPage = null
            cachedLikedCookie = null
            return null
        }
        if (cachedLikedCookie != null && cachedLikedCookie != cookie) {
            cachedLikedPage = null
            cachedLiked = null
        }
        cachedLiked?.let { (at, songs) ->
            if (SystemClock.elapsedRealtime() - at < LIKED_CACHE_TTL_MS && songs.isNotEmpty()) return songs
        }
        val page = try {
            withTimeoutOrNull(4000L) {
                val liked = YtMusicRepository.browseSongs(YtMusicRepository.LIKED_MUSIC)
                liked.getOrNull()?.takeIf { it.songs.isNotEmpty() }
                    ?: YtMusicRepository.browseSongs("LM").getOrNull()?.takeIf { it.songs.isNotEmpty() }
                    ?: run {
                        val libPlaylists = YtMusicRepository.libraryPlaylists().getOrNull()
                        val likedCard = libPlaylists?.firstOrNull {
                            it.browseId == "VLLM" || it.title.contains("liked", ignoreCase = true)
                        }
                        val likedBrowseId = likedCard?.browseId
                        if (likedBrowseId != null) {
                            YtMusicRepository.browseSongs(likedBrowseId).getOrNull()?.takeIf { it.songs.isNotEmpty() }
                        } else null
                    }
                    ?: YtMusicRepository.browseSongs("FEmusic_liked_videos").getOrNull()?.takeIf { it.songs.isNotEmpty() }
                    // Every route came back empty. If the main one failed outright that is
                    // "couldn't load" (null), not "no liked songs".
                    ?: if (liked.isFailure) null else YtMusicRepository.SongPage(emptyList(), null)
            }
        } catch (failure: Exception) {
            TrackLog.w("BitChord", "auto liked failed: ${failure.javaClass.simpleName}")
            null
        }
        // Fetched for an account that's no longer signed in: neither cached, seeded nor shown.
        if (cookie != com.music.bitchord.data.innertube.Innertube.identity) return null
        val songs = page?.songs ?: return null
        if (songs.isNotEmpty()) {
            cachedLikedPage = page
            cachedLiked = SystemClock.elapsedRealtime() to songs
            cachedLikedCookie = cookie
            cacheSongs(songs)
            LikeState.seedLiked(songs.mapTo(HashSet()) { it.videoId })
        }
        songs
    }

    private var cachedHome: Pair<Long, com.music.bitchord.data.model.HomeFeed>? = null
    /** The session [cachedHome] belongs to — see [sessionScopedCacheHit]. */
    private var cachedHomeKey: String? = null
    private var cachedHomeCookie: String? = null
    private val homeMutex = Mutex()
    private val HOME_CACHE_TTL_MS = 60_000L
    private val HOME_NETWORK_TIMEOUT_MS = 2_500L

    private suspend fun cachedHomeFeed(): com.music.bitchord.data.model.HomeFeed? = homeMutex.withLock {
        val key = Innertube.sessionKey()
        val cookie = com.music.bitchord.data.innertube.Innertube.identity
        cachedHome?.let { (at, feed) ->
            if (sessionScopedCacheHit(cachedHomeKey, key, at, SystemClock.elapsedRealtime(), HOME_CACHE_TTL_MS) &&
                cachedHomeCookie == cookie
            ) {
                return feed
            }
        }
        val feed = try {
            withTimeoutOrNull(HOME_NETWORK_TIMEOUT_MS) {
                YtMusicRepository.home().getOrNull()
            }
        } catch (failure: Exception) {
            TrackLog.w("BitChord", "auto home failed: ${failure.javaClass.simpleName}")
            null
        } ?: return null
        if (cookie != com.music.bitchord.data.innertube.Innertube.identity) return null
        cachedHome = SystemClock.elapsedRealtime() to feed
        cachedHomeKey = key
        cachedHomeCookie = cookie
        feed
    }

    private var cachedPlaylistCards: Pair<Long, List<ShelfItem>>? = null
    private var cachedPlaylistCookie: String? = null
    private val playlistsMutex = Mutex()
    private val PLAYLISTS_CACHE_TTL_MS = 60_000L

    /** Null when the fetch failed or timed out, as with [cachedRecentsSongs]. */
    private suspend fun fetchPlaylistCards(): List<ShelfItem>? = try {
        withTimeoutOrNull(3_000L) {
            YtMusicRepository.libraryPlaylists().getOrNull()
                ?: YtMusicRepository.userPlaylists().getOrNull()?.map {
                    ShelfItem(
                        title = it.title,
                        subtitle = it.subtitle,
                        thumbnailUrl = it.thumbnailUrl,
                        videoId = null,
                        browseId = "VL${it.playlistId}",
                    )
                }
        }
    } catch (failure: Exception) {
        TrackLog.w("BitChord", "auto playlists failed: ${failure.javaClass.simpleName}")
        null
    }

    private suspend fun cachedPlaylistCards(): List<ShelfItem>? = playlistsMutex.withLock {
        val cookie = com.music.bitchord.data.innertube.Innertube.identity
        if (cookie == null) {
            cachedPlaylistCards = null
            cachedPlaylistCookie = null
            return null
        }
        if (cachedPlaylistCookie != null && cachedPlaylistCookie != cookie) {
            cachedPlaylistCards = null
        }
        cachedPlaylistCards?.let { (at, cards) ->
            if (SystemClock.elapsedRealtime() - at < PLAYLISTS_CACHE_TTL_MS && cards.isNotEmpty()) return cards
        }
        val cards = fetchPlaylistCards()
        if (cookie != com.music.bitchord.data.innertube.Innertube.identity) return null
        if (!cards.isNullOrEmpty()) {
            cachedPlaylistCards = SystemClock.elapsedRealtime() to cards
            cachedPlaylistCookie = cookie
        }
        cards
    }

    /**
     * The cached rows for the listener now asking. Another session's rows are
     * no answer at all: Auto's browse tree would show them to the account that
     * just took over until the TTL ran out.
     * Upstream 1.11: after an account switch the old account's lists are not shown, even briefly.
     */
    private fun snapshotRecents(): List<Song> =
        if (cachedRecentsKey == Innertube.sessionKey()) {
            ofAccount(cachedRecents?.second, cachedRecentsCookie, com.music.bitchord.data.innertube.Innertube.identity).orEmpty()
        } else {
            emptyList()
        }

    private fun snapshotQuickPicks(): List<Song> =
        if (cachedQuickPicksKey == Innertube.sessionKey()) {
            ofAccount(cachedQuickPicks?.second, cachedQuickPicksCookie, com.music.bitchord.data.innertube.Innertube.identity).orEmpty()
        } else {
            emptyList()
        }
    // Signed out has no Liked songs or playlists of its own.
    private fun snapshotLiked(): List<Song> =
        com.music.bitchord.data.innertube.Innertube.identity?.let { ofAccount(cachedLiked?.second, cachedLikedCookie, it) }.orEmpty()
    private fun snapshotPlaylistCards(): List<ShelfItem> =
        com.music.bitchord.data.innertube.Innertube.identity?.let { ofAccount(cachedPlaylistCards?.second, cachedPlaylistCookie, it) }.orEmpty()
    // Any age is fine for an offline fallback; another account's feed is not.
    private fun snapshotHome(): com.music.bitchord.data.model.HomeFeed? =
        cachedHome?.takeIf { cachedHomeKey == Innertube.sessionKey() }?.let {
            ofAccount(it.second, cachedHomeCookie, com.music.bitchord.data.innertube.Innertube.identity)
        }

    private fun isFresh(at: Long, ttlMs: Long): Boolean =
        SystemClock.elapsedRealtime() - at < ttlMs

    private fun isRecentsFresh(): Boolean =
        snapshotRecents().isNotEmpty() && cachedRecents?.let { (at, _) -> isFresh(at, RECENTS_CACHE_TTL_MS) } == true

    private fun isQuickPicksFresh(): Boolean =
        snapshotQuickPicks().isNotEmpty() && cachedQuickPicks?.let { (at, _) -> isFresh(at, QUICK_PICKS_CACHE_TTL_MS) } == true

    private fun isLikedFresh(): Boolean =
        snapshotLiked().isNotEmpty() && cachedLiked?.let { (at, _) -> isFresh(at, LIKED_CACHE_TTL_MS) } == true

    private fun isPlaylistsFresh(): Boolean =
        snapshotPlaylistCards().isNotEmpty() && cachedPlaylistCards?.let { (at, _) -> isFresh(at, PLAYLISTS_CACHE_TTL_MS) } == true

    private fun refreshFolderInBackground(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        params: LibraryParams?,
        fetch: suspend () -> Int,
    ) {
        scope.launch(Dispatchers.IO) {
            try {
                val freshCount = fetch()
                if (freshCount > 0) {
                    withContext(Dispatchers.Main) { session.notifyChildrenChanged(browser, parentId, freshCount, params) }
                }
            } catch (failure: Exception) {
                // The existing snapshot remains usable when revalidation fails.
                TrackLog.w(
                    "BitChord",
                    "auto folder refresh failed: ${failure.javaClass.simpleName}",
                )
            }
        }
    }

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val bluetoothTracker by lazy { BluetoothAudioTracker(this) }
    private var currentAudioInputFormat: Format? = null
    private val outputDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            queueUndoRouteRevision++
            invalidateQueueUndo()
            // Plugging something in moves the music to it. Always — a choice
            // made an hour ago about the speaker is not a standing instruction
            // to ignore the headphones now going in, and there is no row in the
            // picker for "go back to following the system", so a stuck choice
            // would be a picker that had quietly broken the obvious behaviour.
            AudioRouting.forget()
            markAudioTrackReason("route-added")
            resumeAfterBluetoothAudioConnects(addedDevices)
            requestOutputReconfiguration()
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            val chosenBefore = AudioRouting.selectedId.value // [KO] btroute
            queueUndoRouteRevision++
            invalidateQueueUndo()
            // A chosen output that has been unplugged is no longer a choice.
            // Left set, its id matches nothing — and ids are reused, so it
            // would eventually match whatever device the framework hands that
            // number to next. See [AudioRouting].
            if (removedDevices.any { it.id == AudioRouting.selectedId.value }) {
                AudioRouting.forget()
            }
            pauseIfFallingToSpeaker(removedDevices, chosenBefore) // [KO] btroute
            markAudioTrackReason("route-removed")
            removedDevices.forEach { connectedBluetoothSinks.remove(it.id) }
            requestOutputReconfiguration()
        }
    }

    /**
     * [KO] btroute: headphones gone and the music would carry on out of the
     * phone's speaker. Not left to Media3's noisy broadcast alone: an output
     * rebuild at the same moment hands it to the player being released (11-20
     * 17:20, 9 s on the speaker). Runs before the rebuild is asked for, so the
     * rebuild copies the pause. See [com.music.bitchord.ko.KoHeadphoneResumePolicy.pausesOnRouteLoss].
     */
    private fun pauseIfFallingToSpeaker(removed: Array<AudioDeviceInfo>, chosenBefore: Int?) {
        val active = player ?: return
        if (!active.playWhenReady) return
        val remaining = runCatching { audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull() ?: return
        val was = AudioRouting.activeOf(remaining + removed, chosenBefore)?.let { AudioRouting.kindOf(it.type) }
        val now = resolveActiveRouteKind(resolveActiveOutputDevice())
        if (!com.music.bitchord.ko.KoHeadphoneResumePolicy.pausesOnRouteLoss(active.playWhenReady, was, now)) return
        TrackLog.i("BitChord", "route-lost: $was output gone, would play on $now; paused", about = active.currentMediaItem?.mediaId)
        active.playWhenReady = false
    }

    /**
     * The player the session is on. Swaps with [spare] at every crossfade — see
     * [adoptPlayer] — so anything reading it must read it *now* rather than
     * capturing it.
     */
    internal var player: ExoPlayer? = null // [KO] ko-playback

    /**
     * Whether the listener intentionally paused playback, so a Bluetooth
     * connection must not unexpectedly resume it. Programmatic pauses (such as
     * the becoming-noisy pause on a disconnect) do not set this.
     */
    private var manuallyPaused: Boolean = false

    private fun isBluetoothAudioOutput(info: AudioDeviceInfo): Boolean =
        info.isSink && AudioRouting.kindOf(info.type) == AudioRouting.Kind.BLUETOOTH

    /**
     * Bluetooth sinks already known to be connected. Registering
     * [outputDeviceCallback] reports every device that is connected at that
     * moment as "added", so without this, opening the app with headphones
     * already paired would start the restored queue on its own.
     */
    private val connectedBluetoothSinks = HashSet<Int>()

    private fun resumeAfterBluetoothAudioConnects(added: Array<out AudioDeviceInfo>) {
        val fresh = added.filter { isBluetoothAudioOutput(it) && connectedBluetoothSinks.add(it.id) }
        if (fresh.isEmpty()) return
        if (!AppSettings.autoPlayOnBluetoothConnection.value || manuallyPaused) return
        // [KO] P1-1: nor a stop the sleep timer or another app made (see [headphoneResumeVetoed]).
        if (headphoneResumeVetoed) return
        val p = mediaSession?.player ?: return
        if (p.currentMediaItem == null) return
        if (!p.isPlaying && p.playbackState != Player.STATE_ENDED) p.play()
    }

    /**
     * The idle player. Between transitions it holds nothing; to arm one,
     * [CrossfadeController] loads it with the queue positioned on the incoming
     * track.
     */
    internal var spare: ExoPlayer? = null // [KO] ko-playback

    internal var crossfade: CrossfadeController? = null // [KO] ko-playback

    /**
     * What the players currently in hand were built for.
     *
     * Read at construction rather than per buffer because it decides whether
     * Media3 may open a float AudioTrack at all, which cannot be changed under
     * a running renderer. Moving the setting therefore rebuilds both players.
     */
    private var configuredFloatOutput = false
    private var outputReconfigureJob: Job? = null
    private val outputReconfigureGate = OutputReconfigureGate()

    /**
     * One audio-processor set per player, because both carry per-sink state — a
     * delay line, filter memory — that two sinks cannot share.
     *
     * The `A`/`B` pair is fixed to the players that own them; [activeFilter] and
     * [spareFilter] are the *roles*, and they trade places at every handoff
     * along with the players. Everything downstream talks in roles.
     */
    private val spatialAudioProcessorA = SpatialAudioProcessor()
    private val spatialAudioProcessorB = SpatialAudioProcessor()
    private val equalizerProcessorA = EqualizerProcessor()
    private val equalizerProcessorB = EqualizerProcessor()
    private val transitionFilterA = TransitionFilterProcessor()
    private val transitionFilterB = TransitionFilterProcessor()

    /**
     * Loudness normalization, one per player like the other stages — see
     * [LoudnessProcessor] for why it stopped being a single session effect.
     * Paired to the players through [activeFilter]'s role rather than tracked
     * as roles of their own: see [activeLoudness].
     */
    internal val loudnessA = LoudnessProcessor().apply { gainFor = ::loudnessGainFor }
    internal val loudnessB = LoudnessProcessor().apply { gainFor = ::loudnessGainFor }
    private val karaokeA = KaraokeProcessor()
    private val karaokeB = KaraokeProcessor()
    private val karaokeMasks by lazy { KaraokeMasks(this) }
    private var karaokeTrack: TrackMasks? = null
    private var karaokeSilentTicks = 0
    private var loudnessRetryJob: Job? = null

    /** The platform audio session currently advertised to system audio tools. */
    private var advertisedAudioEffectSessionId: Int = C.AUDIO_SESSION_ID_UNSET

    /**
     * Whether the format currently arriving at the active player's decoder
     * is Dolby Atmos (E-AC-3 JOC). Widening a JOC stream would fight the
     * object-based mix Dolby already spatializes, so the effect is forced
     * off for as long as this is true — see [applySpatialAudioEnabled].
     */
    private var activeTrackIsDolbyAtmos = false

    private var activeFilter: TransitionFilterProcessor = transitionFilterA
    private var spareFilter: TransitionFilterProcessor = transitionFilterB

    /**
     * The loudness stage on the session player. Read off [activeFilter]'s role,
     * which every handoff, version swap and rebuild already keeps right, so the
     * two can never disagree about which sink is which.
     */
    private fun activeLoudness(): LoudnessProcessor =
        if (activeFilter === transitionFilterA) loudnessA else loudnessB

    internal fun spareLoudness(): LoudnessProcessor =
        if (activeFilter === transitionFilterA) loudnessB else loudnessA

    /** Karaoke's stage on the session player, by the same role as [activeLoudness]. */
    private fun activeKaraoke(): KaraokeProcessor =
        if (activeFilter === transitionFilterA) karaokeA else karaokeB

    /**
     * Points Karaoke at the session player's track. Only the session player's deck cuts:
     * under Karaoke nothing is mixed, so the spare never plays.
     *
     * The cut stays in the chain for as long as Karaoke is on, and a track the lyrics view
     * hasn't found word-timed lyrics for plays at level 1, which is the original exactly.
     * Gliding the level rather than taking the stage out means lyrics found a second late
     * don't move the audio.
     */
    private fun syncKaraoke() {
        val exoPlayer = player ?: return
        val on = AppSettings.karaokeEnabled.value
        val active = activeKaraoke()
        val spare = if (active === karaokeA) karaokeB else karaokeA
        spare.enabled = false
        spare.setSources(null, null)
        active.enabled = on
        if (!on) {
            active.setSources(null, null)
            karaokeTrack = null
            karaokeSongId = null
            karaokeMasks.stop()
            return
        }
        val item = exoPlayer.currentMediaItem
        if (karaokeSongId == null) karaokeSongId = item?.mediaId
        active.levels = AppSettings.karaokeMix.value.stemLevels()
        // Nothing for the next track: Karaoke goes off when it starts (see karaokeSongId),
        // and its stems are the expensive part of the whole feature.
        val (current, upcoming) = karaokeMasks.follow(item?.karaokeItem(exoPlayer.duration), null)
        karaokeTrack = current
        active.setSources(current, upcoming)
    }

    /**
     * The song Karaoke was switched on for. Karaoke is a choice made for one song: when a
     * different one starts, [onTrackBecameCurrent] switches it off rather than carry the
     * cut on into whatever plays next. The same song again (repeat one) keeps it.
     */
    private var karaokeSongId: String? = null

    /**
     * The sliders in the stem separator's order. With the vocals alone (a phone too slow for
     * the stems) only the vocal slider is shown, and everything else is the backing at 1:
     * levels saved under the stems must not quietly mute it.
     */
    private fun com.music.bitchord.ui.player.KaraokeMix.stemLevels(): FloatArray {
        val vocalsOnly = com.music.bitchord.playback.karaoke.KaraokeDevice.engine.value ==
            com.music.bitchord.playback.karaoke.KaraokeDevice.Engine.Vocals
        return FloatArray(com.music.bitchord.playback.karaoke.StemSeparator.STEMS) { 1f }.also {
            if (!vocalsOnly) {
                it[com.music.bitchord.playback.karaoke.StemSeparator.DRUMS] = drums
                it[com.music.bitchord.playback.karaoke.StemSeparator.BASS] = bass
                it[com.music.bitchord.playback.karaoke.StemSeparator.OTHER] = other
            }
            it[com.music.bitchord.playback.karaoke.StemSeparator.VOCALS] = vocals
        }
    }

    private fun MediaItem.karaokeItem(durationMs: Long): KaraokeMasks.Item? {
        val uri = localConfiguration?.uri ?: return null
        val seconds = durationMs.takeIf { it != C.TIME_UNSET && it > 0 }?.div(1000.0) ?: 0.0
        return KaraokeMasks.Item(mediaId, uri, seconds)
    }

    /** Tells the masks where the player is and the button what Karaoke is doing. */
    private fun publishKaraoke() {
        val exoPlayer = player ?: return
        val track = karaokeTrack
        track?.playheadAt(exoPlayer.currentPosition / 1000.0)
        // A tick or two of grace: the stage only reports once audio has been through it.
        karaokeSilentTicks = if (exoPlayer.isPlaying && !activeKaraoke().running) karaokeSilentTicks + 1 else 0
        AppSettings.karaokeStatus.value = when {
            track?.failed == true -> KaraokeStatus.Failed
            karaokeSilentTicks > 2 -> KaraokeStatus.NotOnThisOutput
            track?.ready == true && !karaokeMasks.awaitingModel -> KaraokeStatus.Singing
            else -> KaraokeStatus.Preparing
        }
    }

    /** Automix's DSP analyzer — see [com.music.bitchord.playback.smart.TrackAnalyzer]. */
    private val trackAnalyzer = com.music.bitchord.playback.smart.TrackAnalyzer(this, AudioCache)

    /** Buzzes when playback pauses, resumes or moves to another track. */
    private val playbackHaptics by lazy { hapticsFor(this) }

    // [KO] up111: true while [rebuildPlayersForOutput] swaps decks. Its own pause of the
    // old deck and resume of the new one are not the listener's, so they do not buzz.
    private var outputRebuildInProgress = false

    /** Shared with the crossfade's tail player, so both read the same disk cache. */
    private var mediaSourceFactory: DefaultMediaSourceFactory? = null

    /** Last sampled position of the playing track, in seconds. */
    private var lastPositionSeconds = 0L

    /**
     * Output-health state, advanced by the existing progress sampler rather
     * than a new timer. [silenceCheckFrames] is the sink's frame counter at
     * the previous tick; [silenceRecoveries] counts the recovery rungs one
     * track has climbed, [silenceStepAtMs] bounds how long each gets to
     * prove itself, and [silenceHealthySamples] is the run of healthy ticks
     * that rung has to hold for before it is cleared.
     */
    private var silenceCheckFrames = -1L
    private var silenceRecoveries = 0
    private var silenceRecoveryFor: String? = null
    private var silenceStepAtMs = 0L
    private var silenceStepInFlight: AudioSilenceRecovery.Step? = null
    private var silenceHealthySamples = 0

    /**
     * Why the next AudioTrack initialization is expected, for the log line
     * that event writes. Media3 does not say what asked for a new track, and
     * a mid-song recreation with no reason in the log is what made this bug
     * hard to place.
     */
    private var audioTrackReason: String? = null
    private var audioTrackReasonAtMs = 0L

    /** When the current track was chosen, for the time-to-first-audio log. */
    internal var trackSelectedAt: Long? = null

    /**
     * The row [trackSelectedAt] belongs to. A PLAYLIST_CHANGED transition for
     * the same row (a source/version swap) must not restart the first-audio
     * clock, or a track that finally sounds after a blocked-start rescue is
     * reported as 0 ms because its clock was reset a moment before the sound.
     * That hold only lasts while the first start can still be running — see
     * [BlockedStartPolicy.stillSameSelection]. Held past it, the clock reported
     * an idle gap between songs as the next one's time to first audio.
     */
    private var selectedTrackMediaId: String? = null

    /**
     * Keeps music-only from answering a deliberate tap with silence, and from
     * reading its own skips as one — see
     * [com.music.bitchord.data.net.SongVersionPolicy.mvWithoutAudioVerdict].
     */
    private val listenerMoves = ListenerMoves()

    /** The track the one-line summary will be about when it stops being current. */
    private var summarySong: Song? = null

    /** Its queue origin, route and first sound, gathered while it plays. */
    private var summarySource: String = "none"
    private var summaryResolve: String = "direct"
    private var summaryFirstAudioMs: Long? = null

    /** Set when the track is left for a reason other than the queue advancing. */
    private var summaryEndedOverride: String? = null

    /**
     * The last track that actually made a sound, which is how [recoverFrom]
     * tells "this never started" from "this died in the middle".
     *
     * Deliberately a mediaId rather than a flag that gets cleared on every
     * transition. A retry *is* a seek, so a transition fires for it — the same
     * trap [recoveries] fell into — and a flag cleared there would make a track
     * that failed twenty seconds in look like a track that never began, which is
     * precisely the case that must not be skipped past. Holding the id instead
     * means the queue moving to a different track invalidates it for free, and
     * nothing has to be cleared anywhere.
     *
     * The one thing it is deliberately wrong about: a track played earlier in
     * the session and returned to — by repeat-one, by the previous button —
     * still counts as audible, so a later failure to start it is only retried
     * and not skipped. That errs towards leaving the listener where they are,
     * which is the safe direction for a queue.
     */
    private var audibleMediaId: String? = null
    @Volatile private var audibleStreamId: String? = null

    /**
     * How many tracks in a row have been skipped for a plain playback error,
     * reset the moment anything actually plays — see [MAX_CONSECUTIVE_SKIPS].
     */
    private var consecutiveErrorSkips = 0

    /**
     * How many definitive refusals in a row have moved the queue, reset the
     * moment anything actually plays. A verdict is normally allowed straight
     * past a bad row, but a duplicated row or repeat-one can hand the same id
     * back after every skip — see [UnplayableRecovery.allowsVerdictSkip].
     */
    internal var consecutiveVerdictSkips = 0

    /**
     * The track whose playback failure has already been shown to the listener.
     *
     * One failed track raises its error several times on the way to being
     * skipped — a retry per attempt, then the verdict — and a toast for each
     * would read as the app failing over and over. Keyed by media id, so a
     * different track failing afterwards still gets its own message.
     */
    internal var reportedPlaybackFailureId: String? = null

    private var scrobbleManager: ScrobbleManager? = null
    private var listenBrainzSong: Song? = null

    private var listenBrainzStartMs: Long = 0L

    private var listenBrainzDurationMs: Long? = null

    /**
     * The percentage-threshold scrobble timer for the current track.
     *
     * Fires [fireResonanceThreshold] once per play. [resonanceCountedStartMs]
     * is the start time ([listenBrainzStartMs]) of the play it already counted,
     * so a pause/resume cycle never counts it twice, and the end-of-track,
     * queue-end and shutdown submits skip it. The outbox cannot dedupe those:
     * a delivered listen leaves the queue, so a second copy would be sent too.
     */
    private var resonanceThresholdJob: Job? = null
    private var resonanceCountedStartMs: Long = 0L

    /** Whether the play that began at [startMs] was already counted at its threshold. */
    private fun resonanceAlreadyCounted(startMs: Long): Boolean =
        startMs > 0L && resonanceCountedStartMs == startMs

    /**
     * The gateway connection publishing what's playing to Discord, or null when
     * the feature is off or no account is connected. See [DiscordRPC].
     */
    private var discordRpc: DiscordRPC? = null

    /**
     * The in-flight presence push. Held so the next one can cancel it: the
     * pushes hit the network — the artwork has to be mirrored onto Discord's CDN
     * before the activity can name it — and a skipped-through queue would
     * otherwise land its presences in whatever order the requests happened to
     * finish in, leaving the profile on a track the listener passed seconds ago.
     */
    private var discordUpdateJob: Job? = null

    /**
     * Whether a presence has been published and not yet taken down.
     *
     * Tracked because [KizzyRPC.close] — which is what clears the card — opens a
     * gateway connection first if one isn't already up. Clearing unconditionally
     * would therefore dial Discord for the sole purpose of sending it nothing,
     * every time playback paused without a presence ever having been set.
     */
    private var discordPresenceUp = false

    internal val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /** Canonical context owner for the active local bounded album/playlist. */
    private val boundedContextRegistry = ContextRegistry { snapshot ->
        scope.launch {
            val window = boundedContextWindow ?: return@launch
            if (snapshot.contextToken != boundedContextToken) return@launch
            val before = window.canonicalSize
            val shuffled = window.isShuffleEnabled
            window.extendTo(snapshot.songs.size, shuffleIntoUpcoming = shuffled)
            val appended = window.canonicalSize - before
            if (appended > 0) {
                TrackLog.i(
                    "BitChord",
                    "queue: appended n=$appended" + if (shuffled) " shuffled" else "",
                )
            }
            boundedContextRequest?.let { BoundedContextRequests.publish(it, snapshot) }
            player?.let(::saveBoundedContextSnapshot)
            scheduleBoundedContextTopUp()
            if (autoplayNeedsContinuationTerminalRecheck(snapshot.continuationState)) {
                // The playlist can run out of continuation while its last row
                // is already current, so no item transition is left to give
                // AutoPlay its usual chance. Reconsider it on this terminal
                // event instead of polling.
                loadAutoplayForCurrentTrack()
            }
        }
    }

    internal var boundedContextWindow: QueueWindow? = null
    private var boundedContextToken: String? = null
    private var boundedContextSource: QueueSource? = null
    private var boundedContextRequest: BoundedContextRequests.Request? = null
    private var boundedCanonicalJob: Job? = null
    private var boundedContinuationJob: Job? = null
    private var boundedTopUpJob: Job? = null
    /** Coalesced bounded edits waiting for CrossfadeController settlement. */
    private var boundedEditState = BoundedQueueEditState()

    private val localBitrateCache = ByteLru<String, Int>(LOCAL_BITRATE_CACHE_ENTRIES) { 1 }

    /** [measuredStreamKbps]'s answers, keyed by rendition URI, and the ones still being read. */
    private val measuredBitrateCache = ByteLru<String, Int>(MEASURED_BITRATE_CACHE_ENTRIES) { 1 }
    private val measuringBitrate: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * One thread for the sampler's bookkeeping (listening record, recent
     * position) so that disk, prefs and JSON never run on the main thread and
     * still arrive in the order the ticks were taken. A single thread rather
     * than [Dispatchers.IO] because ordering is the point: a sample landing
     * after the pause that closed the track would resurrect it.
     */
    private val progressWork: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "bitchord-progress").apply { isDaemon = true }
    }

    private fun postProgressWork(block: () -> Unit) {
        runCatching { progressWork.execute { block() } }
    }

    /**
     * A queue snapshot waiting for the sampler thread.
     *
     * [items] is the persisted window only — the queue itself is read on the
     * main thread, where the player lives — and everything expensive about the
     * snapshot (turning them into songs, the JSON, the prefs write) happens
     * when this runs. One is pending at a time and a newer one replaces it,
     * which is the whole point: a playlist edit can raise a dozen timeline
     * callbacks in a row and only the last state is worth writing.
     */
    private class QueueSnapshot(
        val items: List<MediaItem>,
        val index: Int,
        val positionMs: Long,
        val immediate: Boolean,
    )

    private val queueSnapshotLock = Any()
    private var pendingQueueSnapshot: QueueSnapshot? = null
    private var queueSnapshotRunning = false

    private fun requestQueueSnapshot(snapshot: QueueSnapshot) {
        val start = synchronized(queueSnapshotLock) {
            pendingQueueSnapshot = snapshot
            if (queueSnapshotRunning) {
                false
            } else {
                queueSnapshotRunning = true
                true
            }
        }
        if (start) postProgressWork(::drainQueueSnapshots)
    }

    private fun drainQueueSnapshots() {
        while (true) {
            val next = synchronized(queueSnapshotLock) {
                val snapshot = pendingQueueSnapshot
                pendingQueueSnapshot = null
                if (snapshot == null) queueSnapshotRunning = false
                snapshot
            } ?: return
            // Best effort: one failed write must not leave the next snapshot
            // waiting for a drain that already gave up.
            runCatching {
                val songs = next.items.map { it.toSong() }
                if (next.immediate) {
                    LastPlayed.saveQueueImmediately(songs, next.index, next.positionMs)
                } else {
                    LastPlayed.saveQueue(songs, next.index, next.positionMs)
                }
            }
        }
    }

    /** Last format the nerd-stats card was built from, so the sampler can skip a rebuild. */
    private var lastNerdStatsKey: Any? = null

    /**
     * Whether the player is making sound, as the sampler reads it.
     *
     * The sampler used to wake every five seconds for the whole life of the
     * service, whatever the player was doing: a timer that cost battery while
     * paused, in a service people leave paused for hours. The ticks only mean
     * anything while audio is coming out, so this flag parks the loop between
     * play and pause instead ([onIsPlayingChanged] is the only writer).
     */
    private val samplerPlaying = MutableStateFlow(false)

    /** [KO] The same parking flag for a remote speaker (Cast, the watch), set by its own events. */
    private val remoteSamplerPlaying = MutableStateFlow(false)

    /**
     * Thins the routine "where was the playhead" writes to one per half
     * minute. Pause, track change and service stop still write immediately,
     * so nothing on disk is older than the last of those events.
     */
    private val playbackStateThrottle = WriteThrottle(PLAYBACK_STATE_SAVE_MS)

    /**
     * The screen turning back on is the only event that can make lyric metadata
     * wanted again after [lyricMetadataWanted] stopped the ticker while off.
     *
     * Also screen off, on and unlocked, for the lock screen player: up over the
     * keyguard when the screen goes off mid-song, gone again once the phone
     * unlocks. See LockScreenController, which does nothing with its setting off.
     */
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val service = this@PlaybackService
            // Buffering counts as playing: the listener asked for sound. A
            // paused track counts too, if the listener asked for that.
            val playing = player?.let {
                it.mediaItemCount > 0 && (it.playWhenReady || AppSettings.lockScreenWhenPaused.value)
            } == true
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    PowerState.update(true)
                    startLyricsTicker()
                    com.music.bitchord.ui.lockscreen.LockScreenController.onScreenOn(service, playing)
                }
                Intent.ACTION_SCREEN_OFF -> {
                    PowerState.update(false)
                    if (!lyricMetadataWanted()) stopLyricsTicker()
                    com.music.bitchord.ui.lockscreen.LockScreenController.onScreenOff(service, playing)
                }
                Intent.ACTION_USER_PRESENT -> com.music.bitchord.ui.lockscreen.LockScreenController.onUserPresent()
            }
        }
    }

    /**
     * The stream resolver the player's own data source runs, kept so a Cast
     * receiver can be handed the URL it would have produced — see
     * [resolveForCast]. Null until [onCreate] has built it.
     */
    private var streamResolver: ResolvingDataSource.Resolver? = null

    /**
     * What plays on a Cast receiver, when the music is on one. The phone's
     * player keeps the queue and is held paused; this is what the session
     * player answers with in the meantime. See [CastPlayback].
     */
    private val castPlayback = CastPlayback(
        scope = scope,
        localPlayer = { player },
        resolve = ::resolveForCast,
        say = { message -> Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show() },
    )

    /**
     * The BitChord watch app as the speaker — the same model as Cast: the phone
     * keeps the queue paused, the watch plays it and owns the clock. See
     * [WearBridge.createSpeaker].
     */
    private val watchSpeaker by lazy {
        WearBridge.createSpeaker(this, scope, localPlayer = { player }, onChanged = { publishWidgetState() })
    }

    /**
     * The BitChord desktop app on the same network as the speaker — Cast's
     * model again, over BitChord Connect. See [com.music.bitchord.connect.PcSpeaker].
     */
    private val pcSpeaker by lazy {
        com.music.bitchord.connect.LanConnect.createSpeaker(localPlayer = { player }, onChanged = { publishWidgetState() })
    }

    /** Every remote speaker, as the one the session player reports. */
    private val speakers by lazy { Speakers(listOf(castPlayback, watchSpeaker, pcSpeaker)) }

    /**
     * Binds playback to a Listen Together party, when there is one.
     *
     * Here rather than in the UI because a party has to outlive the app
     * being backgrounded and the screen going off — see [PartySync].
     */
    private var partySync: PartySync? = null

    /** Commands exposed as the secondary buttons on the media notification. */
    private val boundedContextCommand = SessionCommand(ACTION_START_BOUNDED_CONTEXT, Bundle.EMPTY)
    private val clearBoundedContextCommand = SessionCommand(ACTION_CLEAR_BOUNDED_CONTEXT, Bundle.EMPTY)
    private val favoriteCommand = SessionCommand(ACTION_TOGGLE_FAVORITE, Bundle.EMPTY)
    private val autoplayCommand = SessionCommand(ACTION_TOGGLE_AUTOPLAY, Bundle.EMPTY)
    private val shuffleCommand = SessionCommand(ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY)
    private val startStationCommand = SessionCommand(ACTION_START_STATION, Bundle.EMPTY)
    private val partyStartCommand = SessionCommand(ACTION_PARTY_START, Bundle.EMPTY)
    private val partyLeaveCommand = SessionCommand(ACTION_PARTY_LEAVE, Bundle.EMPTY)
    private val revertToOriginalCommand = SessionCommand(ACTION_REVERT_TO_ORIGINAL, Bundle.EMPTY)
    private val swapToVersionCommand = SessionCommand(ACTION_SWAP_TO_VERSION, Bundle.EMPTY)
    private val beginRadioQueueCommand = SessionCommand(ACTION_BEGIN_RADIO_QUEUE, Bundle.EMPTY)
    private val commitRadioQueueCommand = SessionCommand(ACTION_COMMIT_RADIO_QUEUE, Bundle.EMPTY)
    private val upgradeQualityCommand = SessionCommand(ACTION_UPGRADE_QUALITY, Bundle.EMPTY)
    private val swapVersionCommand = SessionCommand(ACTION_SWAP_VERSION, Bundle.EMPTY)
    private val queueDragCommand = SessionCommand(ACTION_QUEUE_DRAG, Bundle.EMPTY)
    private val queueMoveToUserCommand = SessionCommand(ACTION_QUEUE_MOVE_TO_USER, Bundle.EMPTY)
    private val queueReplayHistoryCommand = SessionCommand(ACTION_QUEUE_REPLAY_HISTORY, Bundle.EMPTY)
    private val queueMoveMutex = Mutex()
    private val queueRemoveUndoCommand = SessionCommand(ACTION_QUEUE_REMOVE_WITH_UNDO, Bundle.EMPTY)
    private val queueRemoveEntriesUndoCommand = SessionCommand(ACTION_QUEUE_REMOVE_ENTRIES_WITH_UNDO, Bundle.EMPTY)
    private val queueClearUndoCommand = SessionCommand(ACTION_QUEUE_CLEAR_WITH_UNDO, Bundle.EMPTY)
    private val queueUndoCommand = SessionCommand(ACTION_QUEUE_UNDO, Bundle.EMPTY)

    private data class QueueUndoFingerprint(
        val player: ExoPlayer,
        val items: List<MediaItem>,
        val currentIndex: Int,
        val repeatMode: Int,
        val playWhenReady: Boolean,
        val contextToken: String?,
        val contextRegistryToken: String?,
        val contextVersion: Long?,
        val window: QueueWindowSnapshot?,
        val edits: BoundedQueueEditState,
        val source: QueueSource?,
        val sourceConfigs: List<*>,
        val routeRevision: Long,
        val castActive: Boolean,
        val watchActive: Boolean,
        val outputId: Int?,
        val selectedOutputId: Int?,
        val partyCode: String?,
        val partyQueueSeq: Long,
        val partyPlaybackSeq: Long,
        val partyPlaybackQueueSeq: Long,
        val controlsLocked: Boolean,
    )

    private data class QueueUndoEdit(
        val token: String,
        val before: QueueUndoFingerprint,
        val positionMs: Long,
        val removedCurrent: Boolean,
        val after: QueueUndoFingerprint,
        val expiresAt: Long,
    )

    /** Only a matching restoration event batch may bypass pruning/cursor advancement. */
    private data class QueueUndoRestoreBatch(val player: ExoPlayer, val items: List<MediaItem>, val index: Int) {
        var applying = true
        val settled = CompletableDeferred<Unit>()
        fun matches(active: ExoPlayer): Boolean = player === active &&
            active.currentMediaItemIndex == index && active.mediaItemCount == items.size &&
            items.indices.all { active.getMediaItemAt(it) === items[it] }
    }

    private var queueUndoEdit: QueueUndoEdit? = null
    private var queueUndoExpiryJob: Job? = null
    private var queueUndoRestoreBatch: QueueUndoRestoreBatch? = null
    private var queueUndoRouteRevision = 0L
    private var queueUndoInvalidationRevision = 0L
    private var queueUndoMutationSettled: CompletableDeferred<Unit>? = null

    private var favoriteActionJob: Job? = null
    private var stationActionJob: Job? = null
    internal var autoplayLoadJob: Job? = null
    internal var autoplaySeed: String? = null

    /**
     * The unplayable end-of-queue track AutoPlay is refilling behind. When the
     * refill appends, the timeline callback moves to it; no timer is used.
     */
    internal var pendingAutoplayAdvanceFor: String? = null

    /**
     * The item this refill actually appended. The timeline callback only
     * advances when this exact id becomes the next item, so an unrelated
     * queue edit (or a refill that appends nothing) cannot silently skip the
     * failed track.
     */
    internal var pendingAutoplayAdvanceTarget: String? = null

    /** Identifies the newest refill so a cancelled load cannot clear its marker. */
    private var autoplayRefillGeneration = 0

    /** Index in the live queue represented by entry zero of the persisted window. */
    private var persistedQueueStart = 0

    /**
     * The last repeat mode seen, so [onRepeatModeChanged] can tell which
     * direction the change went in: the callback reports where the player has
     * arrived, and leaving repeat-all is the half that has to restore.
     */
    private var lastRepeatMode = Player.REPEAT_MODE_OFF

    /**
     * Every song AutoPlay has offered or played this service instance, kept
     * only so "don't repeat suggestions" has something to check against once
     * a song scrolls out of the live queue or the queue itself is replaced.
     * Never persisted — a fresh process means a fresh session.
     */
    private val sessionSongHistory = mutableListOf<Song>()

    /**
     * Video ids AutoPlay has already played or queued in this service session.
     *
     * Kept separately from [sessionSongHistory] because the "don't repeat
     * suggestions" preference only controls the latter. Session de-duplication
     * itself is not optional: without it a top-up can re-offer a favourite that
     * just left the queue and land it immediately after the seed.
     * [KO] P1-4: with the preference off only the most recent ids are passed
     * (see [com.music.bitchord.ko.KoAutoplaySessionExclusion]).
     */
    private val autoplaySessionIds = LinkedHashSet<String>()

    /**
     * The track that most recently reached its end, if any.
     *
     * Kept for AutoPlay's second radio seed: the station that follows what the
     * listener actually finished is a better statement of where they are than
     * the current track alone. Never persisted — a fresh process starts with
     * nothing completed. A track the listener skipped past is not set here,
     * because a skip is the opposite of a completion.
     */
    private var lastCompletedSong: Song? = null

    private var serviceLyricsJob: Job? = null
    /** The one health check for the downloaded file now playing. */
    internal var downloadHealthJob: Job? = null
    internal var translationAheadJob: Job? = null
    internal var currentTranslationAheadJob: Job? = null
    private var serviceLyrics: List<LyricLine>? = null
    /** The song [serviceLyrics] belong to: the previous track's lines never time against the next one. */
    private var serviceLyricsFor: String? = null
    private var lastPublishedSubtitle: String? = null
    private var lyricsTickerJob: Job? = null

    /**
     * SponsorBlock's segments for the track now playing — see [SkipSegments].
     * Empty until the lookup lands, and for tracks with none.
     */
    internal var skipSegments: List<SkipSegment> = emptyList()

    /** Which video [skipSegments] belongs to, so a message never reads the last track's. */
    internal var skipSegmentsVideoId: String? = null

    /** Segments already jumped out of, or deliberately left alone, this playback. */
    internal val skippedSegmentIds = mutableSetOf<String>()

    /** The in-flight lookup. Playback never waits for it. */
    internal var skipSegmentsJob: Job? = null

    internal val skipSegmentMessages = mutableListOf<PlayerMessage>()

    /** When the listener last seeked by hand, and where that landing was. */
    internal var lastManualSeekAtMs = 0L
    internal var lastManualSeekPositionMs = 0L

    /** Where our own jump landed, so its seek is not mistaken for a manual one. */
    internal var skipSeekAtMs = 0L
    internal var skipSeekTargetMs = -1L

    /**
     * Everything the service books against the player it is currently on.
     *
     * A field rather than an anonymous object registered once, because the
     * session moves between two players at every crossfade — see [adoptPlayer]
     * — and this has to move with it. It is attached to exactly one player at a
     * time: the one [player] names.
     */
    private val playbackListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            val activePlayer = this@PlaybackService.player ?: return
            if (player === activePlayer) updateAudioEffectSession(activePlayer)
            // A queue edit changes what "next" means. Re-snapshot on the
            // timeline event; the bundle cancels itself only when the row it
            // was preparing is no longer the one that will play.
            if (player === activePlayer && activePlayer.isPlaying &&
                events.contains(Player.EVENT_TIMELINE_CHANGED)
            ) {
                // A transition leaves isPlaying true for a moment while the
                // incoming row has not made a sound. Starting the next row's
                // read-ahead there put its slow InnerTubeX walk beside the
                // current row's own, which is the cold start this guard
                // prevents. The first-sound callback schedules it instead.
                val heardCurrent = activePlayer.currentMediaItem?.mediaId?.let {
                    it == audibleMediaId
                } == true
                if (heardCurrent) {
                    // Read-ahead follows the queue edit too, so the bundle's
                    // high-quality step has the same next row to wait on.
                    prefetchAround(activePlayer)
                    scheduleNextPrep(activePlayer)
                }
            }
            if (player === activePlayer) {
                queueUndoMutationSettled?.complete(Unit)
                queueUndoRestoreBatch?.takeIf { it.matches(activePlayer) }?.settled?.complete(Unit)
            }
            checkQueueUndoValidity()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            PlaybackActivity.onPlayingChanged(isPlaying)
            // The automatic high-quality pass waits for this event rather than
            // polling; a pause is when its host slots become free.
            if (!isPlaying && !PlaybackActivity.active) {
                com.music.bitchord.download.HqLibraryUpgrade.onPlaybackStopped(this@PlaybackService)
            }
            stoppedPlayingAt = if (isPlaying) 0L else android.os.SystemClock.elapsedRealtime()
            if (isPlaying) headphoneResumeVetoed = false // [KO] P1-1
            // Wakes or parks the sampler; see [samplerPlaying].
            samplerPlaying.value = isPlaying
            // The player this fired on, which is by definition the one the
            // session is currently pointed at.
            val exoPlayer = player ?: return
            updateWakeMode(exoPlayer)
            // The only number that describes what a listener actually
            // waits through. Every other timing in this app measures one
            // leg of getting a track started — a resolve, a client walk, an
            // extraction — and a leg being fast has repeatedly turned out
            // to say nothing about whether sound arrived quickly, because
            // the legs that were measured were the ones running in the
            // background for tracks nobody was waiting on.
            if (isPlaying) {
                trackSelectedAt?.let { selectedAt ->
                    val tookMs = BlockedStartPolicy.firstAudioMs(
                        selectedAtMs = selectedAt,
                        nowMs = SystemClock.elapsedRealtime(),
                        alreadyAudible = false,
                    ) ?: return@let
                    TrackLog.d(
                        "BitChord",
                        "TIMING first audio: ${tookMs}ms since track selected" +
                            com.music.bitchord.ko.KoFirstAudioSplit.suffix(selectedAt, selectedAt + tookMs), // [KO] cold2
                        about = exoPlayer.currentMediaItem?.mediaId,
                    )
                    if (summarySong?.videoId == exoPlayer.currentMediaItem?.mediaId) {
                        summaryFirstAudioMs = tookMs
                    }
                    trackSelectedAt = null
                }
                // Sound is out of the speaker, so whatever happens to this track
                // from here is a failure mid-song. Also the one thing that can
                // say the queue is not simply unplayable end to end.
                audibleMediaId = exoPlayer.currentMediaItem?.mediaId
                audibleStreamId = exoPlayer.currentMediaItem?.let { it.localConfiguration?.uri?.getQueryParameter("v") ?: it.mediaId }
                consecutiveErrorSkips = 0
                consecutiveVerdictSkips = 0
                // Sound is out, so the rows after this one can be prepared
                // without competing with the current row's own lookup.
                scheduleUpcomingSongVersions(exoPlayer)
            }
            if (isPlaying) registerCurrentPlay()
            // Nothing to read ahead for while paused, and a pause is often
            // the last thing that happens before the process goes idle.
            if (isPlaying) prefetchAround(exoPlayer) else cancelPrefetch()
            // The one-row bundle for the next track, after read-ahead has
            // started so its high-quality half is already in flight. A pause
            // leaves it alone: its work is already under way, and cancelling
            // here would only make the resume start the same steps again.
            if (isPlaying) scheduleNextPrep(exoPlayer)
            if (isPlaying) lookForBetterCopy(exoPlayer)
            if (isPlaying) verifyBlockedStartCandidate(exoPlayer)
            updateSmartBufferHold(exoPlayer)
            // Buffering begins when the track actually plays, not when it is
            // merely cued: a paused queue restored at boot should not spend
            // data on a song nobody has started.
            if (isPlaying) maybeStartSmartBuffer()
            savePlaybackState(exoPlayer)
            // Not strictly needed for the glyph — onPlayWhenReadyChanged has
            // already flipped that — but this is where hasNext/hasPrevious and
            // the artwork are known to be settled.
            publishWidgetState()

            val song = exoPlayer.currentMediaItem?.toSong()
            val durationMs = exoPlayer.duration.takeIf { it > 0 }
            scrobbleManager?.onPlayerStateChanged(isPlaying, song, durationMs)

            // The listening record has to be told a pause happened, not merely
            // stop being told about play: its sampler measures the gap between
            // ticks, and an unclosed one across a pause is an afternoon on the
            // lock screen arriving as an afternoon of listening. Queued on the
            // same single thread as the samples, after them.
            // A pause keeps what this playthrough has already earned: only a
            // track change starts the count again. See [ListeningRecorder.onPaused].
            if (!isPlaying) postProgressWork { ListeningRecorder.onPaused() }
            if (!isPlaying) resonanceThresholdJob?.cancel()

            // ListenBrainz: "now playing" on play/resume too, not just on
            // transition — a track started from idle or resumed from pause
            // otherwise stays silent on the site. Private mode must not even
            // remember the track here: onDestroy closes out whatever this
            // field holds when the service stops.
            if (isPlaying && song != null &&
                PrivateListening.allows(ListeningSink.SCROBBLING, AppSettings.privateListening.value)
            ) {
                if (listenBrainzSong?.videoId != song.videoId || listenBrainzStartMs == 0L) {
                    listenBrainzSong = song
                    listenBrainzStartMs = System.currentTimeMillis()
                    listenBrainzDurationMs = durationMs
                } else if (listenBrainzDurationMs == null) {
                    listenBrainzDurationMs = durationMs
                }
                submitListenBrainzPlayingNow(song, exoPlayer.currentPosition, durationMs)
                submitResonancePlayingNow(song, exoPlayer.currentPosition, durationMs)
            }

            // Discord: a pause has to clear the presence, not just stop
            // refreshing it. Discord's countdown runs on its own clock from the
            // timestamps it was given, so a presence left up while paused goes
            // on advancing through a song that has stopped — and finishes it.
            if (isPlaying) {
                pushDiscordPresence(exoPlayer)
                startLyricsTicker()
                checkSkipSegments()
                scheduleSkipSegmentMessages()
            } else {
                clearDiscordPresence()
                stopLyricsTicker()
            }
        }

        /**
         * A speed change moves every future line boundary in wall-clock time,
         * so the pending wake-up is recomputed rather than left on the old
         * rate's timing.
         */
        override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
            if (player?.isPlaying == true) startLyricsTicker()
        }

        /**
         * The one callback the home-screen widget can be driven from.
         *
         * `onIsPlayingChanged` is too late by seconds: this app resolves a
         * stream before it can buffer one, and for a YouTube track that means a
         * NewPipe extraction, all of which happens with `isPlaying` still false.
         * A widget keyed on that answers a tap on play by leaving the play glyph
         * exactly where it was — the control reads as broken, and the obvious
         * response is to tap it again. `playWhenReady` flips on the command, not
         * on the audio, which is what the media notification shows too.
         */
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            TrackLog.d(
                "BitChord",
                "cmd: ${if (playWhenReady) "resume" else "pause"} from ${playReason(reason)}",
                about = player?.currentMediaItem?.mediaId,
            )
            if (playWhenReady) com.music.bitchord.ko.KoFirstAudioSplit.pressed(trackSelectedAt, SystemClock.elapsedRealtime()) // [KO] cold2
            // A pause or resume the listener asked for, or one that arrived
            // from a headset, the notification or audio focus. The queue
            // running out is not a pause: the next track is about to arrive.
            if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM && !outputRebuildInProgress) {
                playbackHaptics.playPlayback(if (playWhenReady) Haptic.Resume else Haptic.Pause)
            }
            // The audio controller may use an end-of-item hold to hand off late.
            if (!playWhenReady && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                crossfade?.cancelAutoMixVisual()
            }
            // Something started the phone's own player while a receiver is the
            // speaker — an internal path, since the session player's door
            // already sends a listener's play to the receiver. The phone goes
            // quiet again and the receiver is asked instead.
            player?.let(::updateWakeMode)
            if (!playWhenReady) cancelLateHandover("paused") // [KO] late-swap
            if (com.music.bitchord.ko.KoHeadphoneResumePolicy.vetoesPause(playWhenReady, reason)) {
                headphoneResumeVetoed = true // [KO] P1-1
            }
            if (playWhenReady) player?.let(speakers::onLocalStartedPlaying)
            publishWidgetState(playing = playWhenReady)
            // The only place the *reason* can be read. A party has to tell a
            // pause the listener asked for from one another app imposed, and
            // [Player] does not keep the answer around to be asked later.
            partySync?.onPlayWhenReadyChanged(playWhenReady, reason)
        }

        /**
         * A seek is the one change to a playing track that no other callback
         * reports, and the only one Discord cannot work out for itself: its bar
         * is drawn from two absolute instants, so moving the playhead without
         * sending new ones leaves the profile counting down from where the
         * listener no longer is.
         */
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            val exoPlayer = player ?: return
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                invalidateQueueUndo()
                lastSeekAt = SystemClock.elapsedRealtime()
                // Remember where the listener put the playhead. A jump into a
                // SponsorBlock segment made by hand is left alone for a moment
                // rather than pulled straight back out — see [checkSkipSegments].
                // Our own jump out of a segment also arrives here and is not
                // the listener asking for anything.
                val now = SystemClock.elapsedRealtime()
                val ours = skipSeekTargetMs >= 0L &&
                    now - skipSeekAtMs < OWN_SKIP_SETTLE_MS &&
                    abs(newPosition.positionMs - skipSeekTargetMs) < OWN_SKIP_SETTLE_MS
                if (ours) {
                    skipSeekTargetMs = -1L
                } else {
                    lastManualSeekAtMs = now
                    lastManualSeekPositionMs = newPosition.positionMs
                }
                if (exoPlayer.isPlaying) pushDiscordPresence(exoPlayer)
                // A seek moved the playhead, so the line that is current now
                // and the next boundary after it are both new. Paused, there is
                // no next boundary to wait for — just the one subtitle update.
                if (exoPlayer.isPlaying) startLyricsTicker() else updateLyricSubtitle()
                // The watch extrapolates its progress ring from the last
                // position it was given, the same way Discord does.
                WearBridge.republish(this@PlaybackService, exoPlayer)
            }
            scheduleSkipSegmentMessages()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            invalidateQueueUndo()
            // The player this fired on, which is by definition the one the
            // session is currently pointed at.
            val exoPlayer = player ?: return
            updateWakeMode(exoPlayer)
            cancelLateHandover("row changed", keepFor = mediaItem?.mediaId) // [KO] late-swap
            // The new track's subtitle and queue title now, not on the next lyric tick:
            // that ticker only runs while playing, so a change while paused kept the old ones.
            updateLyricSubtitle()
            // A quality swap replaces the playing item, which Media3
            // reports here as a playlist change — indistinguishable, from
            // this callback's point of view, from the queue moving on. It
            // is not the queue moving on: it is the same song, at the same
            // position, from a better source. Letting the bookkeeping below
            // run for it scrobbled the track twice, wrote a second history
            // entry, resubmitted it to ListenBrainz and closed out its
            // play count mid-play — all of which happened, and all of which
            // are invisible until someone reads their listening history.
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED &&
                mediaItem?.mediaId != null &&
                mediaItem.mediaId == swappingMediaId
            ) {
                swappingMediaId = null
                // The hearing gates read this: without it the copy now playing was
                // "no longer wanted" all song (11-09 phone 6rS7OUGXUik). // [KO] swap-hear
                DiagnosticsState.currentSwapId = mediaItem.mediaId
                // A song-version swap puts another id on this row. AutoPlay's
                // job seeded with the old id drops its answer once it sees the
                // new one, and nothing else asks again, so a one-song queue
                // (a song played from search) stopped at its end (11-03 Creep).
                if (autoplaySeed != mediaItem.mediaId) loadAutoplayForCurrentTrack()
                // The swapped row's loader asks the direct-source gate for the
                // new video id, and only [driveDirectWindow] tells the gate what
                // is playing — from the playing tick, which never comes before
                // the first note. A before-audio song version was therefore held
                // 'until it is within 25s of playing' forever (11-03 Read My Mind,
                // 32 s of silence under '품질 업그레이드 중').
                if (DirectSourceGate.isActive()) driveDirectWindow()
                // The track id is the same but the rendition under it is not:
                // an upgrade, revert or fallback changed the playback URI and
                // the stream. Restart the copy for the new one instead of
                // leaving the old copy registered for a stream nothing reads.
                maybeStartSmartBuffer()
                return
            }

            // A forced high-quality start that never reached a first note is
            // stale once the queue moves on: a later play of the same id must
            // not be verified against bytes from this abandoned item. The swap
            // above is the one transition that keeps it (same id, same row).
            mediaItem?.mediaId?.let { current ->
                blockedStartCandidates.keys.removeIf { it != current }
            }

            // A skip someone asked for: a headset button, the notification or
            // the watch (an in-app press has already buzzed, and the gate in
            // playPlayback drops this echo of it). Not the queue moving on by
            // itself or a repeat-one loop: a buzz at the end of every song is
            // the phone vibrating on the desk for no one. The first item of a
            // freshly loaded playlist is not a change, and a quality swap was
            // already sent back above.
            if (!isQueueUndoRestoring(exoPlayer) &&
                mediaItem != null &&
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
            ) {
                playbackHaptics.playPlayback(Haptic.TrackChange)
            }

            // A receiver, if it is the speaker, is put on whatever became
            // current — or it is the one that moved, and this is the phone
            // catching up, which [CastPlayback] tells apart by track.
            // A queue inverse loads the receiver explicitly with the saved clock/play state.
            // Do not let the ordinary transition path race it with a zero-position load.
            if (!isQueueUndoRestoring(exoPlayer)) speakers.onLocalTransition(mediaItem, reason)

            // No crossfade case to allow for here any more. A blended advance
            // never reaches this callback — the incoming track starts as the
            // *first* item of the other player — so it is booked by
            // [adoptPlayer] instead, and what is left arriving here is only ever
            // ExoPlayer moving the queue on by itself, a repeat, or a skip.
            onTrackBecameCurrent(
                mediaItem,
                previousEnded = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT,
                reason = reason,
            )
            // Prune consumed USER_QUEUE entries when playback enters CONTEXT,
            // keeping the timeline clean and ensuring REPEAT_MODE_ALL loops only CONTEXT items.
            if (!isQueueUndoRestoring(exoPlayer)) QueueCoordinator.consumePlayedUserQueue(exoPlayer)

            // The queue moving on by itself. Nobody pressed anything, but it
            // is still this device deciding what the party plays next, and no
            // other path reports it: an automatic advance never passes through
            // the session wrapper. A skip does pass through it, and is reported
            // there; publishing is debounced, so being told twice costs nothing.
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                partySync?.onLocalIntent()
            }
            autoplayLoadJob?.cancel()
            autoplayLoadJob = null
            autoplaySeed = null
            AutoplayQueueStatus.clear()
            loadAutoplayForCurrentTrack()
            // Lyrics are loaded by [onTrackBecameCurrent], which every way a
            // track becomes current goes through. Asking again here started a
            // second lookup for the track the first one had just started --
            // one of the two was cancelled, but it had already scheduled its
            // translation-ahead pass and, with a settled cache, could finish
            // and publish twice.
            if (exoPlayer.isPlaying) startLyricsTicker()
            refreshCustomLayouts()
        }

        /**
         * A failed stream is not a failed track: nothing else in this
         * service ever calls [Player.prepare] again, so before this
         * existed a single read error left the player in `STATE_IDLE` for
         * good. The notification kept the song on it, the play button kept
         * being pressed, and nothing happened — which is exactly what a
         * broken app looks like from the outside.
         */
        override fun onPlayerError(error: PlaybackException) {
            crossfade?.cancelAutoMixVisual()
            // The player this fired on, which is by definition the one the
            // session is currently pointed at.
            val exoPlayer = player ?: return
            TrackLog.w(
                "BitChord",
                "error: ${error.errorCodeName} (${error.errorCode}) on ${exoPlayer.currentMediaItem?.mediaId}",
                about = exoPlayer.currentMediaItem?.mediaId,
            )
            // The forced high-quality item failed before its first note; its
            // candidate must not outlive that stream and verify a later play.
            exoPlayer.currentMediaItem?.mediaId?.let(blockedStartCandidates::remove)
            recoverFrom(error, exoPlayer)
        }

        // Nothing follows the last track, so there is no transition to
        // pause on — the queue simply runs out and the timer is spent.
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_IDLE) crossfade?.cancelAutoMixVisual()
            // The player this fired on, which is by definition the one the
            // session is currently pointed at.
            val exoPlayer = player ?: return
            PlaybackActivity.onBufferingChanged(state == Player.STATE_BUFFERING)
            if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) cancelLateHandover("stopped") // [KO] late-swap
            // [KO] first-audio: the load leg of the wait, on the same clock as
            // `TIMING first audio` — track selected → the media period is ready
            // to render. Whatever is left in that figure is the decoder and the
            // AudioTrack, which are the device's and not ours.
            if (state == Player.STATE_READY) {
                logFirstAudioLoadLeg(exoPlayer.currentMediaItem?.mediaId)
            }
            if (state != Player.STATE_BUFFERING && !exoPlayer.isPlaying) {
                com.music.bitchord.download.HqLibraryUpgrade.onPlaybackStopped(this@PlaybackService)
            }
            if (state == Player.STATE_READY && !songVersionController.isResolvingBeforeAudio) {
                // A local file's own length is known from here, which is the
                // first moment a legacy download can be judged without reading
                // anything. Still before sound: a row already audible is left
                // alone, exactly as every other version decision is.
                val item = exoPlayer.currentMediaItem
                val song = item?.toSong()
                if (item != null && song != null &&
                    !SongVersionPolicy.hasMadeFirstSound(item.mediaId, audibleMediaId)
                ) {
                    streamLongDownloadedSong(
                        exoPlayer,
                        item.mediaId,
                        song,
                        AudioCache.isOffline(),
                        exoPlayer.duration.takeIf { it > 0L },
                    )
                }
            }
            // A stall is the one moment the background copy must get out of
            // the way; a resumed track is when it may continue.
            updateSmartBufferHold(exoPlayer)
            if (state == Player.STATE_ENDED) {
                SleepTimer.cancel()
                // The queue ran dry: this track's smart-buffered copy is done.
                // Cancel any in-flight copy and retire the current one; a
                // reader still closing keeps its pin until it does so.
                val endedId = smartBufferFor ?: exoPlayer.currentMediaItem?.mediaId
                smartBufferJob?.cancel()
                smartBufferJob = null
                smartBufferFor = null
                smartBufferUri = null
                SmartTrackBuffer.setHolding(false)
                endedId?.let { id ->
                    SmartTrackBuffer.unmarkManifestTracked(id)
                    manifestTracked.remove(id)
                }
                SmartTrackBuffer.forget(endedId)
                // The queue ran dry, so no transition will ever close the last
                // track out. The recommendation store hears the same fact: a
                // track that reached its end was completed, even if the
                // sampler never saw four fifths of it.
                exoPlayer.currentMediaItem?.toSong()?.let(ListeningRecorder::onEnded)
                // The queue ran dry, so no transition will ever close the last
                // track out. Without this its history entry keeps whatever
                // watchtime the 30-second sampler happened to have reported and
                // is never marked finished — so the one play most likely to be
                // a full, deliberate listen is the one recorded as abandoned.
                PlaybackTracker.onPlaybackFinished()
                if (summarySong != null) {
                    summaryEndedOverride = summaryEndedOverride ?: "natural"
                    logTrackSummary(true)
                }
                lastPositionSeconds = 0
                // The last track finished with nothing after it, so no
                // transition will ever close it out. Scrobble it now.
                val lastSong = listenBrainzSong
                if (lastSong != null && listenBrainzStartMs > 0L) {
                    val lastStart = listenBrainzStartMs
                    val lastDuration = listenBrainzDurationMs
                        ?: exoPlayer.duration.takeIf { it > 0 }
                    submitListenBrainzFinished(lastSong, lastStart, lastDuration)
                    if (!resonanceAlreadyCounted(lastStart)) {
                        submitResonanceFinished(lastSong, lastStart, lastDuration)
                    }
                    resonanceThresholdJob?.cancel()
                }
                listenBrainzSong = null
                listenBrainzStartMs = 0L
                listenBrainzDurationMs = null
                // A missed/empty AutoPlay response can let the last queued
                // track finish before anything is appended. There will be no
                // item transition to run the ordinary refill path, so give the
                // still-enabled empty queue another chance here.
                refreshAutoplayIfQueueEmpty()
            }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            invalidateQueueUndo()
            val previous = lastRepeatMode
            lastRepeatMode = repeatMode
            // The player button persists its own change in MainActivity, but
            // Android Auto and a car's own controls set the mode on the
            // session directly. (The phone notification's custom layout has
            // only favorite and shuffle — see [notificationButtons].) Without
            // this, car-side changes worked for the current run and came back
            // as the old mode after a restart.
            if (PlaybackParametersMath.shouldPersistRepeatMode(AppSettings.repeatMode.value, repeatMode)) {
                AppSettings.setRepeatMode(repeatMode)
            }
            TrackLog.d(
                "BitChord",
                "mode: repeat=${DiagnosticsState.repeatLabel(repeatMode)} (was ${DiagnosticsState.repeatLabel(previous)})",
            )
            speakers.onLocalRepeatChanged(repeatMode)
            player?.let { WearBridge.republish(this@PlaybackService, it) }
            // Repeat-one makes the "next" track this one again.
            player?.let { activeLoudness().nextMediaId = nextMediaIdOf(it) }
            // Repeat-all and AutoPlay are mutually exclusive, as they are in
            // Apple Music: repeat-all loops the queue as it stands, while
            // AutoPlay keeps extending it. Choosing repeat-all therefore turns
            // AutoPlay off and remembers whether it was on; releasing repeat-all
            // puts that choice back. Tracks AutoPlay already queued stay where
            // they are — a mode change must not discard the listener's queue.
            //
            // Done here rather than in the UI that used to do it because this
            // is the only place that sees the *previous* mode, including a
            // change made by a car's own controls.
            val party = ListenTogether.state.value
            val autoplayBeforeRepeatModeChange = autoplayEnabled(party)
            val repeatAutoplay = repeatModeAutoplayResult(
                previousRepeatMode = previous,
                repeatMode = repeatMode,
                autoplay = autoplayBeforeRepeatModeChange,
                heldAutoplay = AppSettings.autoplayBeforeRepeatAll.value,
            )
            AppSettings.applyAutoplayState(
                value = repeatAutoplay.autoplay,
                beforeRepeatAll = repeatAutoplay.heldAutoplay,
            )
            if (party.inParty && repeatAutoplay.autoplay != autoplayBeforeRepeatModeChange) {
                // The party owns AutoPlay while connected; changing the local
                // preference alone would draw one state and behave as another.
                ListenTogether.setAutoplay(repeatAutoplay.autoplay)
            }
            if (repeatMode == Player.REPEAT_MODE_ALL && boundedContextWindow != null) {
                // A bounded context may retain physical history before its
                // final current item. Materialise the logical next cycle
                // before native repeat-all can wrap into that history.
                // The scheduler defers this append while crossfade owns
                // the players and applies it at settlement.
                scheduleBoundedContextTopUp()
            }
            // Turning repeat-all back off can leave the current item at the end
            // of the queue, which is the same trigger as a normal transition.
            // Leaving repeat-one or repeat-all has to release the seed first:
            // it is still latched to the track that was looping, and the reload
            // below would otherwise be skipped as same-seed, leaving the queue
            // empty even though AutoPlay is on again.
            if (repeatModeSeedShouldClear(previous, repeatMode)) {
                autoplayLoadJob?.cancel()
                autoplayLoadJob = null
                autoplaySeed = null
                AutoplayQueueStatus.clear()
            }
            loadAutoplayForCurrentTrack()
        }

        /**
         * AutoPlay appends to the queue after the transition that ran it
         * dry, so the track to read ahead for often only exists once the
         * timeline has changed.
         */
        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            // The player this fired on, which is by definition the one the
            // session is currently pointed at.
            val exoPlayer = player ?: return
            checkQueueUndoValidity()
            pendingAutoplayAdvanceFor?.let { pending ->
                if (exoPlayer.currentMediaItem?.mediaId != pending) {
                    pendingAutoplayAdvanceFor = null
                    pendingAutoplayAdvanceTarget = null
                } else {
                    val nextId = if (exoPlayer.hasNextMediaItem()) {
                        exoPlayer.getMediaItemAt(exoPlayer.currentMediaItemIndex + 1).mediaId
                    } else {
                        null
                    }
                    val target = pendingAutoplayAdvanceTarget
                    when {
                        // Only the item this refill appended may move the
                        // queue off the failed track.
                        target != null && nextId == target -> {
                            pendingAutoplayAdvanceFor = null
                            pendingAutoplayAdvanceTarget = null
                            TrackLog.w(
                                "BitChord",
                                "autoplay: refilled after $pending could not play; continuing",
                                about = pending,
                            )
                            exoPlayer.seekToNextMediaItem()
                            exoPlayer.prepare()
                        }
                        // A queue edit put something else next. That is the
                        // listener's item, not the refill, so disarm rather
                        // than skip over it.
                        target != null && nextId != null -> {
                            pendingAutoplayAdvanceFor = null
                            pendingAutoplayAdvanceTarget = null
                        }
                        // The party path arms before the target is known and
                        // only records it after topUpPartyAutoplay waits for
                        // the server echo. PartySync can append the party's
                        // next item during that wait, so adopt it here or the
                        // failed track is never left.
                        target == null && nextId != null -> {
                            val party = ListenTogether.state.value
                            val partyNext = if (party.inParty) {
                                partyUpcomingAfter(party.queue, party.playback, pending)
                                    .firstOrNull()?.videoId
                            } else {
                                null
                            }
                            pendingAutoplayAdvanceFor = null
                            pendingAutoplayAdvanceTarget = null
                            if (partyNext == nextId) {
                                TrackLog.w(
                                    "BitChord",
                                    "autoplay: party refilled after $pending could not play; continuing",
                                    about = pending,
                                )
                                exoPlayer.seekToNextMediaItem()
                                exoPlayer.prepare()
                            }
                        }
                    }
                }
            }
            DiagnosticsState.queueSize = exoPlayer.mediaItemCount
            DiagnosticsState.queueIndex = exoPlayer.currentMediaItemIndex
            DiagnosticsState.nextTrackId = nextMediaIdOf(exoPlayer)
            syncKaraoke()
            // Whether or not it is playing: a held video buffers until this answers.
            convertVideosAround(exoPlayer)
            if (exoPlayer.isPlaying) prefetchAround(exoPlayer)
            // A queue edit can change what follows gaplessly, and the loudness
            // stage switches to that track on its own at the boundary.
            activeLoudness().nextMediaId = nextMediaIdOf(exoPlayer)
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                crossfade?.checkAutoMixVisualTimeline(exoPlayer)
                speakers.onLocalQueueChanged()
                saveQueueSnapshot(exoPlayer)
                refreshCustomLayouts()
                // Queue edits can remove AutoPlay's whole tail while leaving
                // its old seed memoized. Detect that state at its source and
                // make the current track eligible for a fresh load.
                refreshAutoplayIfQueueEmpty()
                koDropCoverNext() // [KO] autoplay-cover: a drop put off until the queue could take it
            }
        }
    }

    /** Registered alongside [playbackListener], and moved with it. */
    private val formatListener = object : AnalyticsListener {
        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            // Taken off the event's own window rather than off the player,
            // so it names the track this format arrived for even if the
            // queue has moved on again since. See [audioFormatFor].
            audioFormatFor = eventTime.mediaId()
            // Ground truth for a real-device listening test: this is the
            // renderer's own Format, straight off the decoder with none of
            // the app's caching/upgrade logic in between, so it's the one
            // line that can prove a "hi-res" session never quietly slid
            // onto a lower-rate stream mid-track. `adb logcat -s DECODE:I`.
            val measured = format.measure()
            val khz = measured.sampleRateHz
                ?.let { "%.1fkHz".format(Locale.ROOT, it / 1000.0) } ?: "?kHz"
            val kbps = format.bitrate.takeIf { it > 0 }
                ?.let { "${it / 1000}kbps" } ?: "bitrate n/a"
            val depth = measured.bitDepth?.let { "${it}-bit" } ?: "?-bit"
            val channels = measured.channels?.let { "${it}ch" } ?: "?ch"
            TrackLog.i(
                "DECODE",
                "$audioFormatFor <- ${format.sampleMimeType} $khz $kbps $depth $channels",
                about = audioFormatFor,
            )
            activeTrackIsDolbyAtmos = NerdStats.isDolbyAtmosMime(format.sampleMimeType)
            applySpatialAudioEnabled()
            // Before the publish: a mid-song swap replaces the source while the
            // player is paused, and the renderer's own audioFormat can still
            // name the stream that was replaced. This event's Format is the one
            // the new decoder was just configured with.
            currentAudioInputFormat = format
            publishNerdStats()
            applyOutputRoute(reason = "format")
        }

        /**
         * The seam, measured rather than described. This fires when the
         * audio track starts putting samples out again after the sink was
         * flushed, which for a quality swap is the exact instant the music
         * comes back — and the gap between it and the swap is the only
         * number that says whether any of the work above paid off. Every
         * other timing here brackets a fetch, and a fetch being fast has
         * repeatedly said nothing about whether the listener heard a hole.
         */
        override fun onAudioPositionAdvancing(
            eventTime: AnalyticsListener.EventTime,
            playoutStartSystemTimeMs: Long,
        ) {
            val sinceCut = swapCutAgeMs() ?: return
            swapCutAt = null
            TrackLog.d(
                "BitChord",
                "swap seam: ${sinceCut}ms of silence",
                about = eventTime.mediaId(),
            )
        }

        /**
         * The three legs the seam breaks into, logged separately because
         * they have entirely different fixes: getting the new source
         * loaded and past the load control's gate, standing a decoder up,
         * and opening an audio track. Only the first is ours to shorten.
         */
        override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
            val sinceCut = swapCutAgeMs() ?: return
            if (state == Player.STATE_READY) {
                TrackLog.d(
                    "BitChord",
                    "swap leg: ready ${sinceCut}ms after the cut",
                    about = eventTime.mediaId(),
                )
            }
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            AudioOutputStatus.publishDecoder(decoderName)
            TrackLog.i(
                "AUDIO_OUT",
                "decoder=$decoderName initialized in ${initializationDurationMs}ms",
                about = eventTime.mediaId(),
            )
            val sinceCut = swapCutAgeMs() ?: return
            TrackLog.d(
                "BitChord",
                "swap leg: $decoderName stood up in ${initializationDurationMs}ms, " +
                    "${sinceCut}ms after the cut",
                about = eventTime.mediaId(),
            )
        }

        override fun onAudioTrackInitialized(
            eventTime: AnalyticsListener.EventTime,
            audioTrackConfig: AudioSink.AudioTrackConfig,
        ) {
            AudioOutputStatus.publishAudioTrack(
                encoding = audioTrackConfig.encoding,
                sampleRateHz = audioTrackConfig.sampleRate,
                bufferSize = audioTrackConfig.bufferSize,
            )
            val now = SystemClock.elapsedRealtime()
            val reason = audioTrackReason
                ?.takeIf { now - audioTrackReasonAtMs <= AUDIO_TRACK_REASON_TTL_MS }
                ?: "media3-reconfigure"
            audioTrackReason = null
            TrackLog.i(
                "AUDIO_OUT",
                "AudioTrack ${audioTrackConfig.sampleRate}Hz encoding=${audioTrackConfig.encoding} " +
                    "reason=$reason",
                about = eventTime.mediaId(),
            )
            // A sink that was torn down and stood back up mid-song must not
            // leave the session muted. Outside any transition the only correct
            // gain is unity and both filters are open; inside one the
            // controller owns the fader.
            val live = player
            val transitioning = HqSwapPolicy.transitionOwnsPlayer(
                crossfadeActive = crossfade?.isTransitioning() == true,
                versionSwapActive = versionSwapJob?.isActive == true,
                losslessSwapActive = hqSwapOwnsStandby || hqSwappingMediaId != null,
            )
            if (live != null && !transitioning) {
                if (live.volume <= 0.01f) {
                    TrackLog.w(
                        "AUDIO_OUT",
                        "AudioTrack recreated at volume=${live.volume} reason=$reason; restoring gains",
                        about = eventTime.mediaId(),
                    )
                }
                recoverAudibleGains()
            }
        }

    }

    /**
     * Which track an analytics event is about, taken off the event's own window.
     *
     * The player has moved on by the time some of these arrive — a format
     * change for the outgoing track lands after the transition — so its
     * `currentMediaItem` names the wrong one. The event carries the timeline it
     * was raised against, which does not.
     */
    private fun AnalyticsListener.EventTime.mediaId(): String? = timeline
        .takeIf { windowIndex < it.windowCount }
        ?.getWindow(windowIndex, Timeline.Window())
        ?.mediaItem
        ?.mediaId

    /**
     * [KO] first-audio — the load leg, in the same units as `TIMING first audio`.
     *
     * That one figure says a listener waited N seconds; it never says which leg
     * spent them. Measured on the 11-05 emulator smoke, the 8.1s after a resolve
     * came back split into ~5s of fetching the first bytes and ~2.5s of standing
     * a decoder up, and only the first is anything this app can shorten. Logged
     * at most once per start: [trackSelectedAt] is cleared when the sound
     * arrives, so a rebuffer later in the same track says nothing here.
     */
    private fun logFirstAudioLoadLeg(mediaId: String?) {
        val selectedAt = trackSelectedAt ?: return
        if (mediaId == null || mediaId != selectedTrackMediaId) return
        TrackLog.d(
            "BitChord",
            "TIMING loaded: ${SystemClock.elapsedRealtime() - selectedAt}ms since track selected",
            about = mediaId,
        )
    }

    override fun onCreate() {
        super.onCreate()

        if (com.music.bitchord.data.innertube.Innertube.cookie == null) {
            com.music.bitchord.data.innertube.Innertube.cookie = com.music.bitchord.auth.AuthStore(this).cookie
        }

        // First, because everything below assumes it is standing up fresh and
        // one of the two ways this service starts does not give it that.
        //
        // A cold start runs in a new process, where the session-scoped state
        // these two hold is empty anyway. A *warm* one doesn't: closing the app
        // destroys the service while Android keeps the process to reuse, so
        // without this a second service inherits the first one's idea of what
        // was playing and what has already been asked about. That cost the
        // reported bug all three of its symptoms — a badge reading "Lossless"
        // over a player holding no bytes, and a track that had been upgraded to
        // FLAC playing its cached Opus with no second look, permanently, because
        // its id was still recorded as answered. Both are documented where the
        // state lives.
        NerdStats.forgetLastSession()
        lastNerdStatsKey = null
        localBitrateCache.clear()
        measuredBitrateCache.clear()
        QualityUpgrade.forgetLastSession()
        // The process can be reused after a service stop, so the decoder ledger
        // starts empty; and a service started with the screen already off has
        // to know that before the first crossfade tick asks.
        DecoderMonitor.clear()
        PowerState.initialize(this)
        com.music.bitchord.lockscreen.LockScreenLyrics.attach(this) { player?.currentMediaItem != null }
        // The lyric ticker is off while the screen is off and nothing is
        // showing lines; this is what tells it the screen came back.
        runCatching {
            val screenFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT) // the lock screen player
            }
            ContextCompat.registerReceiver(
                this,
                screenStateReceiver,
                screenFilter,
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.onFailure { Log.w("BitChord", "screen state receiver: ${it.message}") }
        headphoneResume.attach()
        // Anything a previous service left is for the track it was playing,
        // not for this one; see [SmartTrackBuffer.init].
        SmartTrackBuffer.init(this)

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(CHANNEL_ID)
                .setChannelName(R.string.playback_channel_name)
                .build()
                .apply { setSmallIcon(R.drawable.ic_notification_logo) },
        )

        // Both the player screen and notification route their Shuffle command
        // here. Observe its state so either surface's icon follows the queue
        // edit once that single service-side transaction has completed.
        scope.launch {
            QueueShuffle.enabled
                .collectLatest { enabled ->
                    refreshCustomLayouts()
                    publishWidgetState()
                    liveSessionPlayer()?.onShuffleChanged(enabled)
                }
        }
        // While the watch is the speaker this process serves its audio, and a
        // paused service drops out of the foreground after ten minutes — after
        // which Android may freeze the process mid-stream. Held up for the
        // length of the session instead.
        scope.launch {
            WearBridge.watchSession.collect { onWatch ->
                setForegroundServiceTimeoutMs(
                    if (onWatch) WATCH_SESSION_FOREGROUND_MS else DEFAULT_FOREGROUND_SERVICE_TIMEOUT_MS,
                )
            }
        }
        // Karaoke on and off, its sliders, and whether it runs on the stems or the vocals
        // alone; while on, the masks are kept ahead of the playhead and the button told what
        // is happening.
        scope.launch {
            combine(
                AppSettings.karaokeEnabled,
                AppSettings.karaokeMix,
                com.music.bitchord.playback.karaoke.KaraokeDevice.engine,
            ) { _, _, _ -> }.collectLatest {
                syncKaraoke()
                while (AppSettings.karaokeEnabled.value) {
                    publishKaraoke()
                    delay(KARAOKE_TICK_MS)
                }
                AppSettings.karaokeStatus.value = KaraokeStatus.Off
            }
        }
        // A phone that can't run even the vocal model: off, and the button says why.
        scope.launch {
            com.music.bitchord.playback.karaoke.KaraokeDevice.unsupported.collect { unsupported ->
                if (unsupported) AppSettings.karaokeEnabled.value = false
            }
        }
        // Signing in or out adds or removes Like everywhere at once.
        scope.launch {
            SignedIn.state(this@PlaybackService)
                .drop(1)
                .collectLatest {
                    refreshCustomLayouts()
                    publishWidgetState()
                }
        }
        scope.launch {
            LikeState.overrides
                .map { it[player?.currentMediaItem?.mediaId] }
                .distinctUntilChanged()
                .collectLatest {
                    refreshCustomLayouts()
                    publishWidgetState()
                }
        }
        // A device file's heart, liked from the app, the notification or a widget.
        scope.launch {
            OfflinePlaylists.liked
                .map { liked -> player?.currentMediaItem?.toSong()?.localUri?.let { it in liked } }
                .distinctUntilChanged()
                .collectLatest {
                    refreshCustomLayouts()
                    publishWidgetState()
                }
        }
        scope.launch {
            // Every resolve reads the ceiling afresh, but not everything that
            // plays is resolved afresh — see [onCeilingLowered].
            var previous = AppSettings.effectiveAudioQuality
            combine(
                AppSettings.audioQualityWifi,
                AppSettings.audioQualityCellular,
                AppSettings.meteredConnection,
                AppSettings.streamCeilingOverride,
            ) { _, _, _, _ -> AppSettings.effectiveAudioQuality }
                .distinctUntilChanged()
                .collect { ceiling ->
                    val lost = SourceKind.entries.filter { previous.permits(it) && !ceiling.permits(it) }
                    previous = ceiling
                    if (lost.isNotEmpty()) onCeilingLowered(ceiling, lost)
                }
        }

        bluetoothTracker.start()
        scope.launch {
            // A codec change (LDAC 24-bit ↔ SBC) can flip float output on or off,
            // which needs a sink rebuild, not just a route refresh. Any other real
            // change — codec name, sample rate — still refreshes the route, so the
            // readout follows it; only the update timestamp is ignored, and the
            // list of codecs the headphones offer, which changes nothing that
            // plays (the pipeline reads that from [LosslessOutput] instead).
            bluetoothTracker.telemetry
                .map { it.copy(lastUpdatedMs = 0L, selectableCodecs = emptyList()) }
                .distinctUntilChanged()
                .collect { requestOutputReconfiguration() }
        }

        val streamResolver = ResolvingDataSource.Resolver { dataSpec ->
            // Which track everything below is for, said once, because none of
            // it would otherwise know: this runs on ExoPlayer's loader thread
            // with a DataSpec and nothing else, and the work it starts — the
            // source ladder, the module sandbox, a client walk — logs from
            // places several layers deep that have no idea whose bytes they
            // are fetching. Read-ahead means the track being resolved here is
            // usually *not* the one playing, which is exactly why the lines
            // have to say. See [TrackLog.about].
            val about = TrackLog.about(mediaIdIn(dataSpec.uri))
            // A source-backed track is resolved by whichever source can serve
            // it, which is not necessarily the one it was queued from — see
            // [SourceResolver.resolve]. Handled ahead of the YouTube path
            // because these carry no `v` parameter and would otherwise fall
            // straight through unresolved.
            if (dataSpec.uri.authority == "source") {
                // Direct Source Stream: an addon row is held until it is about
                // to play, the same as a YouTube one — see [DirectSourceGate].
                mediaIdIn(dataSpec.uri)?.let { id -> runBlocking(about) { DirectSourceGate.awaitOpen(id) } }
                val directYouTube =
                    dataSpec.uri.getQueryParameter(DIRECT_YOUTUBE_PARAMETER) == "1"
                val stream = runBlocking(about) {
                    withTimeout(RESOLVE_TIMEOUT_MS) {
                        if (directYouTube) {
                            SourceResolver.youtubeFallback(SourceResolver.targetIn(dataSpec.uri))
                        } else {
                            SourceResolver.resolve(dataSpec.uri)
                        }
                    }
                } ?: throw java.io.IOException(
                    if (directYouTube) {
                        "No YouTube audio fallback matched ${dataSpec.uri.getQueryParameter("n")}"
                    } else {
                        "No enabled source could serve ${dataSpec.uri.getQueryParameter("n")}"
                    },
                )
                val configId = dataSpec.uri.getQueryParameter("s")
                val sourceName = if (directYouTube) {
                    "YouTube"
                } else {
                    stream.sourceConfigId?.let { SourceRegistry.config(it)?.displayName }
                        ?: configId?.let { SourceRegistry.config(it)?.displayName }
                        ?: "Source"
                }
                val trackParam = dataSpec.uri.getQueryParameter("t")
                val fullMediaId = mediaIdIn(dataSpec.uri)
                NerdStats.onSourceStream(fullMediaId ?: trackParam, stream.format, sourceName)
                if (fullMediaId != null) {
                    NerdStats.recordSource(fullMediaId, sourceName)
                }
                NerdStats.recordSource(trackParam, sourceName)
                return@Resolver dataSpec.buildUpon()
                    .setUri(Uri.parse(stream.url))
                    .setHttpRequestHeaders(
                        if (directYouTube) StreamResolver.mediaHeadersFor(stream.url)
                        else stream.headers,
                    )
                    .build()
            }
            val videoId = dataSpec.uri.getQueryParameter("v")
                ?: return@Resolver dataSpec
            // Direct Source Stream holds every playback open of a track that
            // is neither playing nor next inside the window: read-ahead and
            // ExoPlayer's own early preparation of the next item alike. Not
            // Automix's Opus reads, which measure the next track ahead of time
            // on purpose and never touch an addon.
            val analysisRead = AutomixAnalysisSource.requestsYouTubeOpus(
                dataSpec.uri.getQueryParameter(AutomixAnalysisSource.OPUS_QUERY_PARAMETER),
            )
            if (!analysisRead) runBlocking(about) { DirectSourceGate.awaitOpen(videoId) }
            // An explicit rollback is not a preference for a different
            // candidate: it means this exact YouTube rendition, immediately.
            // Answer it before StreamChoice, the module race and a pending
            // upgrade can put another source back under the listener.
            if (dataSpec.uri.getQueryParameter(DIRECT_YOUTUBE_PARAMETER) == "1") {
                QualityUpgrade.forget(videoId)
                StreamChoice.forget(videoId)
                NerdStats.clearDeclared(videoId)
                NerdStats.recordSource(videoId, "YouTube")
                val streamUrl = try {
                    runBlocking(about) {
                        withTimeout(RESOLVE_TIMEOUT_MS) { StreamResolver.resolve(videoId) }
                    }
                } catch (e: TimeoutCancellationException) {
                    throw java.io.IOException("Direct YouTube resolution timed out for $videoId", e)
                }
                val headers = StreamResolver.mediaHeadersFor(streamUrl)
                TrackLog.d("BitChord", "serving original YouTube version for $videoId", about = videoId)
                return@Resolver dataSpec.buildUpon()
                    .setUri(Uri.parse(streamUrl))
                    .setHttpRequestHeaders(headers)
                    .build()
            }
            // Automix owns a base-cache Opus rendition. It must bypass the
            // playback race winner (JioSaavn, a module, or a lossless upgrade)
            // and resolve directly to YouTube for this analysis-only request.
            if (analysisRead) {
                NerdStats.recordSource(videoId, "YouTube")
                val streamUrl = try {
                    runBlocking(about) {
                        withTimeout(RESOLVE_TIMEOUT_MS) { StreamResolver.resolve(videoId) }
                    }
                } catch (e: TimeoutCancellationException) {
                    throw java.io.IOException("Automix Opus resolution timed out for $videoId", e)
                }
                val headers = StreamResolver.mediaHeadersFor(streamUrl)
                return@Resolver dataSpec.buildUpon()
                    .setUri(Uri.parse(streamUrl))
                    .setHttpRequestHeaders(headers)
                    .build()
            }
            // An upgraded item carries a marker and its stream has already
            // been found — see [QualityUpgrade]. Answered before anything
            // else, and without re-resolving: this exact URL is what the
            // player was told it was getting when it agreed to the swap.
            // [KO] MUZO-CACHE-1: parked streams and pins are per id, not per row. A
            // row not known to be an audio track is never handed Muzo's.
            val muzoBarredRow = com.music.bitchord.ko.KoMuzoCacheGate.barred(
                dataSpec.uri.getQueryParameter("n"),
                dataSpec.uri.getQueryParameter(com.music.bitchord.ko.KoMuzoRow.PARAM),
            )
            QualityUpgrade.forcedStream(dataSpec.uri)
                ?.takeUnless { muzoBarredRow && com.music.bitchord.ko.KoMuzo.isMuzo(it) }
                ?.let { upgraded ->
                if (com.music.bitchord.ko.KoMuzo.isGone(upgraded)) throw com.music.bitchord.ko.KoMuzo.goneResponse(dataSpec)
                // An audition opens this same stream before a note of the one
                // playing has been touched — see [auditionUpgrade] — so what it
                // is about to be handed describes a swap that has not happened
                // and may never. Recording it here would light "Lossless" over
                // the lossy stream still coming out of the speaker. The real
                // open, moments later, records it.
                val proving = QualityUpgrade.isAuditioning(videoId)
                val sourceName = upgraded.sourceConfigId?.let { SourceRegistry.config(it)?.displayName }
                    ?: "Upgrade"
                if (com.music.bitchord.ko.KoCacheFill.recordsServedUpgrade(proving)) { // [KO] a cache fill is not the player
                    NerdStats.onSourceStream(videoId, upgraded.format, sourceName)
                    NerdStats.recordSource(videoId, sourceName)
                }
                // Logged because the alternative — a swap that silently never
                // reached its stream — is indistinguishable in the logs from
                // one that reached it and got nothing back, and the two have
                // opposite fixes.
                TrackLog.d(
                    "BitChord",
                    "${if (proving) "auditioning" else "serving"} upgraded $videoId " +
                        "from ${Uri.parse(upgraded.url).host} " +
                        "at ${dataSpec.position} (${upgraded.format.summary})",
                    about = videoId,
                )
                return@Resolver dataSpec.buildUpon()
                    .setUri(Uri.parse(upgraded.url))
                    .setHttpRequestHeaders(upgraded.headers)
                    .build()
            }
            // The item still says it is an upgrade, but the parked stream is
            // gone (a rate-limited host, a process that forgot it). Resolving
            // the plain queue URI from here is how an accepted upgrade used to
            // return to YouTube with nothing in the log saying why.
            if (QualityUpgrade.isUpgradedRendition(dataSpec.uri.toString())) {
                TrackLog.w(
                    "BitChord",
                    "upgraded $videoId has no parked stream; resolving its rendition again",
                    about = videoId,
                )
            }
            // A downloaded copy is *not* substituted here, deliberately. This
            // point is inside the HTTP-only half of the chain — below
            // DefaultDataSource, which has already given up on dispatching by
            // scheme, and below the cache bypass that keeps local files from
            // being written to disk a second time. A content:// URI returned
            // from here reaches OkHttp, which refuses it as a malformed URL.
            // Which copy of a track to play is settled where the item is built
            // instead: see [Song.toMediaItem].
            // Whoever is already filling this track's cache entry keeps it.
            // Everything below decides between servers holding *different
            // files*, and this method is called again for every re-open of a
            // track — including the continuation fetch when playback runs off
            // the end of the cached bytes. Deciding afresh each time is how
            // the middle of an MP4 ended up appended to a WebM. See
            // [StreamChoice].
            val serving = StreamChoice.of(videoId)
            // The pinned URL is too old to trust, and the entry it was filling
            // may be only part of a file. Check the marker even when a
            // read-ahead has already remembered a replacement: consuming it
            // only after a successful discard keeps a key still held by a live
            // reader from being continued by the next rendition.
            if (StreamChoice.hasExpired(videoId)) {
                val discarded = runBlocking(about) {
                    AudioCache.discard(
                        Uri.parse("bitchord://watch?v=$videoId"),
                        keepComplete = true,
                    )
                }
                if (!discarded) {
                    throw java.io.IOException(
                        "cache entry for $videoId is still in use after its stream choice expired",
                    )
                }
                StreamChoice.consumeExpired(videoId)
            }
            // [KO] MUZO-CACHE-1: see [com.music.bitchord.ko.KoMuzoCacheGate.step].
            if (muzoBarredRow) {
                val muzoKey = dataSpec.key ?: AudioCache.cacheKeyOf(dataSpec.uri)
                val muzoStep = com.music.bitchord.ko.KoMuzoCacheGate.step(
                    barred = true,
                    diverted = com.music.bitchord.ko.KoMuzoCacheGate.isDiverted(muzoKey),
                    muzoPinned = serving != null && com.music.bitchord.ko.KoMuzo.isMuzo(serving),
                    marked = QualityUpgrade.cacheTag(dataSpec.uri) != null,
                    heldByYouTube = { AudioCache.heldByYouTube(muzoKey) },
                    holdsNothing = { AudioCache.holdsNothing(muzoKey) },
                )
                when (muzoStep) {
                    com.music.bitchord.ko.KoMuzoCacheGate.Step.PROCEED -> Unit
                    com.music.bitchord.ko.KoMuzoCacheGate.Step.REFUSE ->
                        throw java.io.IOException("muzo: $videoId is no audio row; its entry is not Muzo's to continue")
                    com.music.bitchord.ko.KoMuzoCacheGate.Step.YOUTUBE, com.music.bitchord.ko.KoMuzoCacheGate.Step.REPIN -> {
                        val repin = muzoStep == com.music.bitchord.ko.KoMuzoCacheGate.Step.REPIN
                        val streamUrl = try {
                            runBlocking(about) {
                                withTimeout(RESOLVE_TIMEOUT_MS) { StreamResolver.resolve(videoId) }
                            }
                        } catch (e: TimeoutCancellationException) {
                            throw java.io.IOException("Stream resolution timed out for $videoId", e)
                        }
                        val headers = StreamResolver.mediaHeadersFor(streamUrl)
                        NerdStats.recordSource(videoId, "YouTube")
                        // A diverted entry leaves the pin to the shared entry it continues.
                        if (repin) StreamChoice.remember(videoId, SourceStream(streamUrl, headers = headers), substituted = false)
                        TrackLog.d("BitChord", "muzo: $videoId is no audio row; serving YouTube into $muzoKey (repin=$repin)", about = videoId)
                        return@Resolver dataSpec.buildUpon()
                            .setUri(Uri.parse(streamUrl))
                            .setHttpRequestHeaders(headers)
                            .build()
                    }
                }
            }
            if (serving != null && com.music.bitchord.ko.KoCachedPrefixStart.refusesSplice(videoId, QualityUpgrade.cacheTag(dataSpec.uri) != null || dataSpec.uri.getQueryParameter(AudioCache.WATCH_READ_PARAM) != null)) throw java.io.IOException("cold-prefix: $videoId moved onto the addon's own rendition; its YouTube entry is not continued by it") // [KO] fix1119 F1
            if (serving != null) {
                if (com.music.bitchord.ko.KoMuzo.isGone(serving)) throw com.music.bitchord.ko.KoMuzo.goneResponse(dataSpec)
                // What the stream claims to be, restated on every open rather
                // than only on the one that chose it.
                //
                // The race below is what used to report this, and it was enough
                // while the race was the only way a substitution could be made.
                // Read-ahead now pins one before the track is reached, so a
                // warmed track arrives *here* on its very first open and never
                // reaches the race at all — leaving the player with a 320kbps
                // stream and nothing on record saying so, and the quality badge
                // reading blank until the decoder got far enough to measure it
                // for itself.
                //
                // Only when the format states something. A plain YouTube choice
                // is remembered with an empty one, and writing that over a
                // claim some other path made would be worse than saying nothing.
                val sourceName = serving.sourceConfigId?.let { SourceRegistry.config(it)?.displayName }
                    ?: if (StreamChoice.isSubstitute(videoId)) "Module" else "YouTube"
                if (serving.format != StreamFormat()) {
                    NerdStats.onSourceStream(videoId, serving.format, sourceName)
                }
                NerdStats.recordSource(videoId, sourceName)
                // Read-ahead can pin JioSaavn's quick 320kbps answer before
                // this track becomes current.  It is the right answer for an
                // immediate start, but it is not the final quality verdict:
                // returning here used to bypass [resolveWithModulePriority],
                // the only path which calls [QualityUpgrade.settledForLess].
                // Consequently a warmed track displayed its high-quality
                // source but never kept the upgrading state or asked the
                // module for its lossless copy.
                //
                // Only substituted, non-lossless choices need this. A pinned
                // YouTube URL has no source result to promote, and a lossless
                // module result already satisfies the request.
                // Direct Source Stream plays the addon's answer as final: no
                // second look, no mid-song swap.
                if (!DirectSourceGate.isActive() &&
                    StreamChoice.isSubstitute(videoId) &&
                    !HqQuality.isLosslessTier(serving.format) &&
                    QualityUpgrade.couldStillUpgrade(videoId, dataSpec.uri)
                ) {
                    val pending = QualityUpgrade.settledForLess(
                        mediaId = videoId,
                        target = SourceResolver.targetIn(dataSpec.uri),
                        playing = serving.format,
                        servedBy = serving.sourceConfigId,
                    )
                    if (!pending) NerdStats.onLosslessRaceEnd(videoId)
                }
                return@Resolver dataSpec.buildUpon()
                    .setUri(Uri.parse(serving.url))
                    .setHttpRequestHeaders(serving.headers)
                    .build()
            }
            // A track queued from YouTube may be held by a source the user
            // ranked above it — see [SourceResolver.substituteForYouTube] and
            // [raceYouTubeOrModule]. Only worth the extra lookup when
            // something actually outranks YouTube; otherwise this is the
            // plain resolve every build before this one made.
            if (!SourceResolver.canSubstituteForYouTube()) {
                val streamUrl = try {
                    runBlocking(about) {
                        withTimeout(RESOLVE_TIMEOUT_MS) { StreamResolver.resolve(videoId) }
                    }
                } catch (e: TimeoutCancellationException) {
                    throw java.io.IOException("Stream resolution timed out for $videoId", e)
                }
                // googlevideo names the client that minted the URL inside the
                // URL itself, and compares it against the request that comes
                // back for the bytes. A mismatch is answered with a throttled
                // trickle or a 403 rather than an error worth the name, so the
                // fetch is dressed as whatever the URL says it should be.
                val headers = StreamResolver.mediaHeadersFor(streamUrl)
                // Recorded even though only one server can answer here: a
                // source enabled from Settings mid-track flips the branch
                // above under a half-filled cache entry, and the entry would
                // then be finished by a different file.
                NerdStats.recordSource(videoId, "YouTube")
                StreamChoice.remember(videoId, SourceStream(streamUrl, headers = headers), substituted = false)
                return@Resolver dataSpec.buildUpon()
                    .setUri(Uri.parse(streamUrl))
                    .setHttpRequestHeaders(headers)
                    .build()
            }
            // The entry already holds YouTube's own bytes, from a play nothing in
            // this process remembers — a restart, or a [StreamChoice] that has
            // expired. This open is where those bytes run out, so it is
            // YouTube's to finish: the race below can hand the rest of the file
            // to a module, streamed into the middle of a WebM. See
            // [AudioCache.heldByYouTube].
            //
            // The better copy still gets its hearing, the way every other
            // YouTube start does: marked for the second look, which swaps it in
            // under the music. Direct Source Stream has settled this before the
            // cache was read — see [AudioCache.playbackFactory].
            if (AudioCache.heldByYouTube(dataSpec.key ?: AudioCache.cacheKeyOf(dataSpec.uri))) {
                val streamUrl = try {
                    runBlocking(about) {
                        withTimeout(RESOLVE_TIMEOUT_MS) { StreamResolver.resolve(videoId) }
                    }
                } catch (e: TimeoutCancellationException) {
                    throw java.io.IOException("Stream resolution timed out for $videoId", e)
                }
                val headers = StreamResolver.mediaHeadersFor(streamUrl)
                NerdStats.recordSource(videoId, "YouTube")
                StreamChoice.remember(videoId, SourceStream(streamUrl, headers = headers), substituted = false)
                if (QualityUpgrade.couldStillUpgrade(videoId, dataSpec.uri)) {
                    val pending = QualityUpgrade.settledForLess(
                        mediaId = videoId,
                        target = SourceResolver.targetIn(dataSpec.uri),
                        playing = NerdStats.pickedBitrateKbps(videoId)?.let { StreamFormat(kbps = it) },
                    )
                    if (!pending) NerdStats.onLosslessRaceEnd(videoId)
                }
                return@Resolver dataSpec.buildUpon()
                    .setUri(Uri.parse(streamUrl))
                    .setHttpRequestHeaders(headers)
                    .build()
            }
            val won = try {
                runBlocking(about) {
                    withTimeout(RESOLVE_TIMEOUT_MS) {
                        resolveWithModulePriority(
                            videoId = videoId,
                            target = SourceResolver.targetIn(dataSpec.uri),
                        )
                    }
                }
            } catch (e: TimeoutCancellationException) {
                throw java.io.IOException("Stream resolution timed out for $videoId", e)
            }
            when (won) {
                is Resolved.Module -> {
                    val sourceName = won.stream.sourceConfigId?.let { SourceRegistry.config(it)?.displayName }
                        ?: "Module"
                    NerdStats.onSourceStream(videoId, won.stream.format, sourceName)
                    NerdStats.recordSource(videoId, sourceName)
                    StreamChoice.remember(videoId, won.stream, substituted = true)
                    dataSpec.buildUpon()
                        .setUri(Uri.parse(won.stream.url))
                        .setHttpRequestHeaders(won.stream.headers)
                        .build()
                }
                // A module could have served this and didn't — it missed, its
                // server was slow, or the lookup ran out of budget. The last
                // of those is worth chasing rather than accepting: measured
                // here, a module's stream URL arrived 66ms after the live path
                // gave up on it, and the difference between a FLAC and a
                // YouTube Opus stream came down to that. The second look has
                // no such deadline, so what was nearly in hand is asked for
                // again while the fallback plays.
                is Resolved.YouTube -> {
                    NerdStats.recordSource(videoId, "YouTube")
                    val headers = StreamResolver.mediaHeadersFor(won.url)
                    StreamChoice.remember(videoId, SourceStream(won.url, headers = headers), substituted = false)
                    dataSpec.buildUpon()
                        .setUri(Uri.parse(won.url))
                        .setHttpRequestHeaders(headers)
                        .build()
                }
            }
        }

        this.streamResolver = streamResolver

        // No user agent on the factory: the right one depends on which client
        // minted the URL, so it is set per request below. Setting it here as
        // well would not override that — OkHttpDataSource *appends* the
        // factory's agent after the request's, and the fetch would go out
        // carrying two contradictory User-Agent headers.
        fun resolvingFactory(reopenManifests: Boolean) = ResolvingDataSource.Factory(
            // Innermost, so it chunks the real googlevideo URL the resolver
            // above has already substituted in — see [ChunkedDataSource] for
            // why an open-ended read of one is worth avoiding.
            ChunkedDataSource.Factory(
                // Telegram streams arrive here as an internal scheme after the
                // resolver above has chosen them, so they are routed before
                // any HTTP client sees the URI.
                TelegramDataSource.RoutingFactory(ProxyAwareDataSourceFactory()),
                STREAM_CHUNK_BYTES,
            ) { videoId ->
                player?.takeIf { it.currentMediaItem?.mediaId == videoId }?.currentPosition
            },
        ) { dataSpec ->
            // Wrapped rather than folded into the resolver above so the record
            // is made in one place for every branch of it, and made from what
            // the resolver *returned* rather than from what each branch meant
            // to return. Nothing above this line knows what is really on the
            // end of a `bitchord://` URI and nothing below it knows which
            // track's bytes it is fetching; this is the seam where both are in
            // hand. See [StreamContainer].
            streamResolver.resolveDataSpec(dataSpec).also { resolved ->
                val resolvedUrl = resolved.uri.toString()
                val mediaId = mediaIdIn(dataSpec.uri)
                // The resolver seam is the one place where the virtual
                // playback URI and the stream the player actually opens are
                // both in hand. Smart Track Buffering copies exactly this
                // stream for this URI (including forced/automatic upgrades,
                // source-backed rows and plain URLs), and refuses to hand over
                // a copy made from any other rendition.
                val described = mediaId?.let { StreamChoice.of(it) }
                    ?.takeIf { it.url == resolvedUrl }
                    ?: QualityUpgrade.forcedStream(dataSpec.uri)
                        ?.takeIf { it.url == resolvedUrl }
                val previousResolved = SmartTrackBuffer.resolvedStreamOf(dataSpec.uri.toString())?.url
                SmartTrackBuffer.recordResolvedStream(
                    playbackUri = dataSpec.uri.toString(),
                    url = resolvedUrl,
                    headers = resolved.httpRequestHeaders,
                    format = described?.format,
                    durationSec = described?.durationSec,
                )
                // [KO] Silent while the setting is off. While it is on, the stream
                // just named is the only thing the copy may be made from, so this
                // is also what starts it (or restarts one made from another).
                if (AppSettings.smartTrackBuffering.value && previousResolved != resolvedUrl) {
                    val playbackUri = dataSpec.uri.toString()
                    scope.launch { onSmartBufferSource(playbackUri) }
                    TrackLog.d(
                        "BitChord",
                        "smart buffer source: ${SmartBufferProtocol.describeUrl(dataSpec.uri.toString())} -> " +
                            "${SmartBufferProtocol.describeUrl(resolvedUrl)} " +
                            "(${described?.format?.summary ?: "format unknown"})",
                        about = mediaId,
                    )
                }
                mediaId?.let {
                    StreamContainer.served(it, resolvedUrl)
                    if (reopenManifests && DirectSourceGate.isActive() &&
                        dataSpec.uri.scheme == "bitchord" && dataSpec.uri.host == "watch" &&
                        QualityUpgrade.cacheTag(dataSpec.uri) == null &&
                        !StreamContainer.hasManifestReopenMarker(dataSpec.uri.toString()) &&
                        StreamContainer.isManifest(resolvedUrl)
                    ) {
                        // Media3 has already chosen the source for the virtual URI.
                        // Rebuild it with the declared MIME before opening the URL.
                        throw ManifestSourceRequired()
                    }
                }
                // The same seam tells the cache whose file it is writing, which
                // decides whether the entry outlives the track — see
                // [AudioCache.Origin].
                AudioCache.recordServed(dataSpec, resolvedUrl)
            }
        }
        // Read-ahead resolves streams through the same chain the player does.
        // smb:// tracks read straight off the share below the cache (so they
        // cache and seek like HTTP); everything else flows as before, and the
        // YouTube resolver never sees a scheme it cannot answer.
        // The cache's own upstream reads ahead for *other* tracks (the next
        // one, automix analysis, a share), so it never files a segment under
        // the track being buffered: that would download the next track's
        // audio as if it belonged to this one.
        val defaultDataSourceFactory = SmartTrackBuffer.DataSourceFactory(
            SmbDataSource.RoutingFactory(
                DefaultDataSource.Factory(this, resolvingFactory(reopenManifests = false)),
            ),
            enabled = { AppSettings.smartTrackBuffering.value },
        )
        AudioCache.setUpstream(defaultDataSourceFactory)
        // DsdExtractorsFactory: the stock extractors plus DSF/DFF, which Media3
        // cannot open at all. A DSD file leaves the extractor as float PCM.
        val playbackDataSourceFactory = SmartTrackBuffer.DataSourceFactory(
            SmbDataSource.RoutingFactory(
                DefaultDataSource.Factory(this, resolvingFactory(reopenManifests = true)),
            ),
            mediaIdProvider = { smartBufferFor },
            renditionKeyProvider = { smartBufferUri },
            enabled = { AppSettings.smartTrackBuffering.value },
        )
        mediaSourceFactory = DefaultMediaSourceFactory(
            MusicOnlyPlayback.holdingFactory(AudioCache.playbackFactory(playbackDataSourceFactory, ::awaitingFirstSound)),
            DsdExtractorsFactory(),
        )
            .setLoadErrorHandlingPolicy(PermanentAwareLoadErrorPolicy())
        // The watch, when it is the speaker, reads tracks through this same chain.
        WearBridge.attachStreams(AudioCache.playbackFactory(defaultDataSourceFactory))

        configuredFloatOutput = shouldEnableFloatOutput()
        val exoPlayer = buildPlayer(
            spatialAudioProcessorA,
            equalizerProcessorA,
            transitionFilterA,
            loudnessA,
            karaokeA,
            ownsSession = true,
        )
        val sparePlayer = buildPlayer(
            spatialAudioProcessorB,
            equalizerProcessorB,
            transitionFilterB,
            loudnessB,
            karaokeB,
            ownsSession = false,
        )
        player = exoPlayer
        spare = sparePlayer
        // Both sinks feed the same session id, so the system equalizer and any
        // other effect attached to the app applies to whichever player happens
        // to be audible. Without it a crossfade would audibly change EQ halfway
        // through, and again at every handoff.
        sparePlayer.audioSessionId = exoPlayer.audioSessionId
        audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?.filter(::isBluetoothAudioOutput)
            ?.mapTo(connectedBluetoothSinks) { it.id }
        audioManager?.registerAudioDeviceCallback(outputDeviceCallback, null)
        applyOutputRoute()

        AppSettings.audioSessionId.value = exoPlayer.audioSessionId
        applySettings(exoPlayer)
        applySettings(sparePlayer)
        observeSettings()
        observeScrobbling()
        observeDiscord()
        watchSleepTimer()
        // The queue snapshot (and the bounded-context blob beside it) is read
        // and decoded off the main thread; the player is touched only once the
        // snapshot is in hand. The listener and session below still come up
        // first, so a restore that lands later is an ordinary timeline change.
        scope.launch {
            val restored = restoreQueue(exoPlayer)
            // A link looked up while this landed is not overruled by it (MusicLink.linkStillWanted).
            if (restored == QueueRestore.RESTORED) MusicLink.noteRestored(exoPlayer.currentMediaItem?.mediaId)
            when {
                restored == QueueRestore.RESTORED -> publishWidgetState()
                queueRestoreSavesEmptyWidget(restored) -> {
                    MediaWidgetSnapshot.save(this@PlaybackService, MediaWidgetSnapshot.EMPTY)
                    MediaWidget.refresh(this@PlaybackService)
                }
            }
        }
        // History pings fire once a track is actually audible — both when
        // playback starts and when the queue moves on while already playing.
        lastRepeatMode = exoPlayer.repeatMode
        exoPlayer.addListener(playbackListener)
        // After the player exists and before the session is built: the
        // session's wrapper reports the user's actions to it.
        partySync = PartySync(scope) { player }.also { it.start() }
        // AutoPlay has one shared supplier in a party. The host supplies it
        // while connected; if they disappear, the lowest stable connected member
        // ID takes over. That election is deterministic on every phone, so two
        // listeners never append different recommendations at once.
        scope.launch {
            ListenTogether.state
                .map { state -> Triple(state.code, state.playback.autoplayEnabled, autoplaySupplierId(state)) }
                .distinctUntilChanged()
                .collectLatest { (code, enabled, supplierId) ->
                    if (code != null && enabled && supplierId == ListenTogether.state.value.you?.memberId) {
                        autoplayLoadJob?.cancel()
                        autoplayLoadJob = null
                        autoplaySeed = null
                        AutoplayQueueStatus.clear()
                        loadAutoplayForCurrentTrack()
                    }
                }
        }
        // In a car or not, from the platform: see inCar.
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            carConnectionReceiver,
            android.content.IntentFilter(CAR_CONNECTION_UPDATED),
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
        )
        refreshCarConnection()
        scope.launch {
            ListenTogether.state
                .map { s ->
                    listOf(s.code, s.maxMembers, s.connection == ListenTogether.Connection.LIVE) +
                        s.members.map { listOf(it.memberId, it.displayName, it.connected, it.isHost, it.avatarUrl) }
                }
                .distinctUntilChanged()
                .collect {
                    mediaSession?.notifyChildrenChanged(MEDIA_MORE_ID, Int.MAX_VALUE, null)
                    mediaSession?.notifyChildrenChanged(MEDIA_PARTY_ID, Int.MAX_VALUE, null)
                    mediaSession?.notifyChildrenChanged(MEDIA_PARTY_LISTENERS_ID, Int.MAX_VALUE, null)
                }
        }
        scope.launch {
            var wasInParty = ListenTogether.state.value.inParty
            ListenTogether.state
                .map { it.inParty }
                .distinctUntilChanged()
                .collect { inParty ->
                    if (wasInParty && !inParty) rebuildBoundedContextAfterParty()
                    // A party ended elsewhere must not leave Leave armed for the next one.
                    partyLeaveArmedUntil = 0L
                    // The car's Radio and Revert come and go with the party.
                    refreshCustomLayouts()
                    mediaSession?.notifyChildrenChanged(MEDIA_MORE_ID, Int.MAX_VALUE, null)
                    wasInParty = inParty
                }
        }
        loadAutoplayForCurrentTrack()

        // Only the analytics listener reports the format the audio renderer was
        // configured with. Treated as a trigger rather than a source: the
        // publisher reads the format off the player, so it can't go stale
        // against the track the bitrate is looked up for.
        exoPlayer.addAnalyticsListener(formatListener)

        reportProgress()

        val controller = createCrossfadeController()
        crossfade = controller
        QueueShuffle.isCrossfadeTransitioning = { crossfade?.isTransitioning() == true }
        controller.start()
        // A verified lossless copy can land after the next transition was
        // armed but before its blend starts. The standby is then still holding
        // the lossy copy; re-arm it on the event rather than polling for one.
        scope.launch {
            // [KO] nextprep fix 3: a late Direct proof held for the next row is the same event.
            kotlinx.coroutines.flow.merge(
                StreamChoice.revisions.drop(1),
                com.music.bitchord.ko.KoLateDirectProof.landed.drop(1),
            ).collect {
                refreshArmedIncomingLossless()
            }
        }
        scope.launch { com.music.bitchord.ko.KoCachedPrefixStart.settled.collect { koOnCachedPrefixSettled(it) } } // [KO] fix1119 F1
        scope.launch { com.music.bitchord.ko.downloads.KoDownloadPipeline.replaced.collect { koOnSavedFileReplaced(it) } } // [KO] u1121 LIBRARY-3

        val initialSessionPlayer = newSessionPlayer(exoPlayer, controller)
        val facade = StableSessionPlayer(initialSessionPlayer, artwork = ::squareStills, shownParameters = ::carSpeed, reportOwnJumps = { !inCar })
        sessionFacade = facade
        StableSessionPlayer.running = facade
        mediaSession = MediaLibrarySession.Builder(
            this,
            facade,
            MediaLibraryCallback(),
        )
            .setId(SESSION_ID)
            .setSessionActivity(sessionActivity())
            .setSessionExtras(transportSlotReservations())
            // Media3 otherwise republishes the platform playback state every 3 s while playing,
            // and Android Auto redraws its queue list from the top on each one: a driver who
            // scrolled to see what's next was thrown back up. Controllers extrapolate position
            // themselves, and seeks, track changes and pauses still send a fresh one.
            .setPeriodicPositionUpdateEnabled(false)
            .build()
        refreshCustomLayouts()

        // Last, so a receiver that outlived the app is adopted by a service
        // whose queue is already restored.
        CastController.ensureStarted(this)
        CastController.attach(castPlayback)
    }

    /**
     * Keeps Previous and Next in their places even while there is nowhere to go.
     *
     * Without these, Media3 converts the custom layout by moving its first
     * button into the Back slot when Previous is unavailable, and into the
     * Forward slot when Next is: on the last song of a queue, or a single song
     * opened from a link, that was Favorite, sitting exactly where Next was.
     * System UI follows the same two keys when it lays out the platform
     * session. Phones whose panels hold their button positions turned a tap on
     * "Next" into a Like on YouTube Music. With them set, an unavailable
     * Previous or Next just leaves its slot empty or disabled.
     *
     * Queue edits copy [MediaSession.getSessionExtras] before adding to them,
     * so these stay set for the life of the session.
     */
    private fun transportSlotReservations() = Bundle().apply {
        putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_PREV, true)
        putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_NEXT, true)
    }

    /** The active deck's wrapper, behind the session's stable facade. */
    private val activeSessionPlayer: SessionPlayer?
        get() = sessionFacade?.current as? SessionPlayer

    private fun newSessionPlayer(player: Player, crossfade: CrossfadeController) = SessionPlayer(
        player,
        crossfade,
        applicationContext,
        onUserIntent = { invalidateQueueUndo(); partySync?.onLocalIntent() },
        onQueueUndoRouteChanged = { queueUndoRouteRevision++; invalidateQueueUndo() },
        onListenerMove = { listenerMoves.note(SystemClock.elapsedRealtime()) },
        onQueueReplaced = { songVersionController.resetSkippedOfficialMv() },
        onManualPlaybackState = { playing -> manuallyPaused = !playing },
        deferPlayToParty = { partySync?.shouldDeferPlay() == true },
        lockedTransport = { playing -> partySync?.onLockedTransport(playing) == true },
        cast = speakers,
        onShuffleRequest = ::toggleShuffleFromSession,
        onRemotePlayback = { remoteSamplerPlaying.value = speakers.active && speakers.isPlaying },
        onLockedRefusal = ::reportPartyLocked,
        getSubtitle = { lastPublishedSubtitle },
        onUserAdvance = ::noteTasteSkip,
        onBoundedRowsRemoved = ::noteBoundedContextRowsRemoved,
        onBoundedRowsMoved = ::noteBoundedContextRowsMoved,
    )

    /**
     * Records a listener leaving a track, for the recommendation store.
     *
     * Called only from [SessionPlayer]'s skip commands, which is the one path
     * every surface a listener can press goes through — the app, the
     * notification, a headset and Android Auto. An automatic advance, a
     * repeat, a crossfade handoff and [recoverFrom]'s retry all move the
     * underlying player directly, so none of them is mistaken for a skip.
     * [TasteSignals.onUserAdvance] decides whether the playhead was early
     * enough to count.
     */
    private fun noteTasteSkip(surface: Player) {
        val item = surface.currentMediaItem ?: return
        TasteSignals.onUserAdvance(
            item.toSong(),
            surface.currentPosition,
            surface.duration.takeIf { it > 0L },
        )
    }

    /**
     * Moves the controller-visible facade to the new deck. MediaSession keeps
     * the same Player object, so commands at the handoff boundary resolve
     * against the current delegate rather than a demoted SessionPlayer.
     */
    private fun switchSessionPlayer(player: Player, crossfade: CrossfadeController) {
        val next = newSessionPlayer(player, crossfade)
        // The incoming deck carries its own playlist metadata, the car's queue title;
        // set it right before the session first reads that deck. Callers have already
        // made it [player], which updateLyricSubtitle writes to.
        updateLyricSubtitle()
        val facade = sessionFacade
        if (facade != null) {
            facade.switchTo(next)
        } else {
            val replacement = StableSessionPlayer(next, artwork = ::squareStills, shownParameters = ::carSpeed, reportOwnJumps = { !inCar })
            sessionFacade = replacement
            StableSessionPlayer.running = replacement
            mediaSession?.player = replacement
        }
    }

    /**
     * [KO] up1101: the live [SessionPlayer] behind the facade. The session's
     * player is the [StableSessionPlayer] now, so the old
     * `mediaSession?.player as? SessionPlayer` casts silently answered null.
     */
    private fun liveSessionPlayer(): SessionPlayer? =
        (sessionFacade?.current ?: mediaSession?.player) as? SessionPlayer

    /**
     * The stream a Cast receiver can open for [item], or null when there is none
     * it can: a file on this phone, or a source that needs headers the
     * receiver cannot send. Runs the same resolver the player's own data source
     * does, so the receiver is handed the URL the phone would have played.
     */
    private suspend fun resolveForCast(item: MediaItem): CastStream? = withContext(Dispatchers.IO) {
        val uri = item.localConfiguration?.uri ?: return@withContext null
        val resolver = streamResolver ?: return@withContext null
        // Ungated: the receiver plays items this player is not on.
        val resolved = com.music.bitchord.ko.KoMuzo.forCast(DirectSourceGate.ungated { resolver.resolveDataSpec(DataSpec(uri)) }, item.mediaId) // [KO] muzo: the receiver cannot send the key
        if (resolved.scheme == "http" || resolved.scheme == "https") {
            CastStream(resolved.toString(), CastPlayback.mimeTypeOf(resolved))
        } else {
            // The item's URI may be a local/offline path for a downloaded track.
            // Fall back to resolving the remote stream URL using the same path
            // non-downloaded tracks use, so the receiver gets an HTTP URL it can
            // reach — see #1085. Only allow this when the videoId is a known
            // downloaded YouTube id (key in Downloads.saved); reject external
            // local files whose videoId is a content:// URI that cannot resolve.
            val fallback = if (uri.scheme == "content" || uri.scheme == "file") {
                item.mediaId.takeIf { it.isNotBlank() }?.let { vid ->
                    if (Downloads.saved.value.containsKey(vid)) "bitchord://watch?v=$vid" else null
                }
            } else null
            if (fallback != null) {
                runCatching {
                    com.music.bitchord.ko.KoMuzo.forCast(DirectSourceGate.ungated { resolver.resolveDataSpec(DataSpec(fallback.toUri())) }, item.mediaId) // [KO] muzo
                        .takeIf { it.scheme == "http" || it.scheme == "https" }
                }.getOrNull()?.let { url ->
                    CastStream(url.toString(), CastPlayback.mimeTypeOf(url))
                }
            } else null
        }
    }

    private var autoMixArtworkJob: Job? = null
    private var autoMixArtworkGeneration: Long? = null

    private fun allowsAutoMixArtwork(generation: Long, mini: Boolean = false): Boolean =
        AppSettings.autoMixArtwork.value.allows(AppSettings.smartFadeEnabled.value, generation, mini)

    private fun allowsAnyAutoMixArtwork(generation: Long): Boolean =
        allowsAutoMixArtwork(generation) || allowsAutoMixArtwork(generation, mini = true)

    private fun prefetchAutoMixIncoming(item: MediaItem) {
        autoMixArtworkJob?.cancel()
        // The incoming song's Canvas and cover are only for the phone's transition animation.
        // With no BitChord screen showing (in a car, the phone in a pocket) nobody sees them,
        // and the Canvas lookup searches Apple Music and the community manifest every transition.
        val uiVisible = androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentState
            .isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
        val coverGeneration = AutoMixVisualFeed.state.value?.takeIf {
            uiVisible && it.phase == AutoMixVisualPhase.ARMED && allowsAnyAutoMixArtwork(it.generation)
        }?.generation
        autoMixArtworkGeneration = coverGeneration
        if (coverGeneration == null) return
        autoMixArtworkJob = scope.launch {
            // [KO] battery: nobody sees a hidden app's transition. Opening the app
            // while the mix is still armed prepares it then; otherwise the next arm cancels this.
            AppForeground.foreground.first { it }
            if (AutoMixVisualFeed.pending(coverGeneration)?.phase != AutoMixVisualPhase.ARMED ||
                !allowsAnyAutoMixArtwork(coverGeneration)
            ) return@launch
            val song = item.toSong()
            // Canvas resolution is independent of still-art extraction and decoding.
            launch {
                if (allowsAutoMixArtwork(coverGeneration) &&
                    AppSettings.animatedCanvas.value &&
                    !AppSettings.lowPower.value && // [KO] battery
                    (AppSettings.meteredConnection.value != true || AppSettings.canvasOverCellular.value)
                ) {
                    // The repository handles provider settings and caches both hits and settled misses.
                    CanvasRepository.canvasFor(song)
                }
            }

            try {
                val artUrl = song.thumbnailUrl ?: if (
                    song.videoId.startsWith("webdav:") || song.videoId.startsWith("smb:")
                ) {
                    withContext(Dispatchers.IO) { RemoteArtworkStore.resolveArt(this@PlaybackService, song) }
                } else {
                    null
                }
                if (artUrl != null) {
                    prefetchAutoMixArtwork(
                        this@PlaybackService, artUrl, coverGeneration,
                        prepareCover = { allowsAutoMixArtwork(it) },
                        prepareMiniCover = { allowsAutoMixArtwork(it, mini = true) },
                    ) { generation ->
                        AutoMixVisualFeed.pending(generation)?.phase == AutoMixVisualPhase.ARMED
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("BitChord", "AutoMix artwork prefetch failed", e)
            }
        }
    }

    private fun createCrossfadeController() = CrossfadeController(
            scope,
            active = { requireNotNull(player) },
            standby = { requireNotNull(spare) },
            onHandoff = ::adoptPlayer,
            analysisFor = { item -> trackAnalyzer.analysisFor(item.mediaId) },
            canMix = { outgoingItem, incomingItem ->
                CrossfadeArmPolicy.canMix(
                    crossfadeFormatFor(outgoingItem, outgoing = true),
                    crossfadeFormatFor(incomingItem, outgoing = false),
                )
            },
            requestAnalysis = { item, durationMs, window ->
                item.localConfiguration?.uri?.let { uri ->
                    trackAnalyzer.request(item.mediaId, uri, durationMs / 1000.0, window)
                }
            },
            // "Incoming" and "outgoing" here are session roles, not players:
            // the session player's sink and the spare's. The controller maps
            // its two tracks onto them according to which side of the
            // mid-blend handoff it is on — so these read the role fields fresh
            // on every call rather than closing over an instance that will
            // have changed hands.
            filters = object : TransitionFilters {
                override fun incoming(lowPassHz: Float, highPassHz: Float) =
                    activeFilter.setCutoffs(lowPassHz, highPassHz)

                override fun outgoing(lowPassHz: Float, highPassHz: Float) =
                    spareFilter.setCutoffs(lowPassHz, highPassHz)

                override fun incomingLeadMs(): Long = activeFilter.leadUs / 1000

                override fun outgoingLeadMs(): Long = spareFilter.leadUs / 1000

                override fun incomingEq(lowDb: Float, midDb: Float, highDb: Float) =
                    activeFilter.setEq(lowDb, midDb, highDb)

                override fun outgoingEq(lowDb: Float, midDb: Float, highDb: Float) =
                    spareFilter.setEq(lowDb, midDb, highDb)

                override fun incomingEcho(delaySeconds: Float, send: Float, dry: Float) =
                    activeFilter.setEcho(delaySeconds, send, dry)

                override fun outgoingEcho(delaySeconds: Float, send: Float, dry: Float) =
                    spareFilter.setEcho(delaySeconds, send, dry)

                override fun parkEchoes() {
                    transitionFilterA.parkEcho()
                    transitionFilterB.parkEcho()
                }
            },
            analysisRunningFor = { item -> trackAnalyzer.isAnalysing(item.mediaId) },
            analysisTimeMs = { item -> trackAnalyzer.analysisTimeMs(item.mediaId) },
            analysisWindowMeasured = { item, window -> trackAnalyzer.hasWindow(item.mediaId, window) },
            // The standby is still the spare when this runs — it only becomes
            // the session player at the handoff — so the incoming track is
            // levelled on its own sink before it renders a frame, and the
            // outgoing track keeps its own gain for the rest of the blend.
            onArmIncoming = { item, nextId -> spareLoudness().track(item.mediaId, nextId) },
            // A next track whose lossless copy was verified ahead is opened as
            // that copy from the first frame, rather than buffering Opus and
            // handing it over before the upgrade lands.
            prepareIncomingItem = { item ->
                losslessAheadItem(item)?.also { logHqAhead(item.mediaId) } ?: item
            },
            onArmAutoMixIncoming = ::prefetchAutoMixIncoming,
            // Both sinks, not a role: the trim is about what the pair sums to.
            onBlendHeadroom = { trim ->
                loudnessA.setBlendTrim(trim)
                loudnessB.setBlendTrim(trim)
            },
            onSettled = {
                // A blend is over: whoever it left as the session must stand at
                // full gain with both filters open. finish() already sets the
                // incoming side to 1, but doing it here as well is what makes
                // the settled state a rule the recovery path can rely on rather
                // than a side effect of one function's ordering.
                recoverAudibleGains()
                // A route or PCM-mode change that arrived mid-blend was parked
                // instead of polling; this settled event is its wake-up.
                outputReconfigureGate.settledRequest()?.let { requestOutputReconfiguration(rebuild = it) } // [KO] C5a-1
                com.music.bitchord.ko.KoCachedPrefixStart.onBlendSettled() // [KO] review2 R2-2
                if (boundedEditState.hasPendingEdits) {
                    scope.launch {
                        applyDeferredBoundedQueueEdit()
                    }
                }
            },
            versionSwapActive = {
                // [KO] Nor while the sleep timer turns the player down: a blend owns its volume.
                versionSwapJob?.isActive == true || hqSwapOwnsStandby || sleepFading
            },
            // Direct Source Stream fetches the next track only in the last
            // seconds before the blend, so the marker waits for its audio:
            // a window shown over a track that may still fall back to YouTube
            // promises a blend that could start late or not at all.
            // The same for a next track still waiting to become its audio version.
            nextStreamReady = { item ->
                !MusicOnlyPlayback.wants(item) &&
                    (!DirectSourceGate.isActive() || DirectSourceGate.isStreamReady(item))
            },
            screenOn = { PowerState.screenOn },
            mixWaveform = { item, durationMs, from, to, bins ->
                item.localConfiguration?.uri?.let { uri ->
                    trackAnalyzer.mixWaveform(item.mediaId, uri, durationMs / 1000.0, from, to, bins)
                }
            },
        )

    /**
     * Whether Like is offered for [item] — the player's own rule, so no surface
     * shows a heart the player doesn't: there has to be an account to record it
     * against, unless it uses device likes, which are kept in the
     * device's own Liked playlist instead (see [OfflinePlaylists]).
     */
    private fun canLike(item: MediaItem?): Boolean =
        item != null && (SignedIn.state(this).value || item.toSong().usesDeviceLikes(signedIn = false))

    /** Whether [item] is liked, by whichever of the two records owns it. */
    private fun isLiked(item: MediaItem?): Boolean {
        val song = item?.toSong() ?: return false
        // Downloaded YouTube tracks retain their account identity.
        return if (song.usesDeviceLikes(SignedIn.state(this).value)) {
            OfflinePlaylists.isLiked(song)
        } else {
            LikeState.overrides.value[song.videoId] == LikeStatus.LIKE
        }
    }

    /**
     * The rating the notification star should draw, with the same persisted
     * fallback the widget uses. Reading the snapshot only when this process has
     * no override keeps a normal tap from touching preferences at all.
     */
    private fun sessionFavoriteStatus(videoId: String?): LikeStatus {
        val override = videoId?.let { LikeState.overrides.value[it] }
        val persisted = if (videoId != null && override == null) {
            MediaWidgetSnapshot.load(this)
        } else {
            null
        }
        return SessionFavoriteState.status(videoId, override, persisted)
    }

    /** Favorite and Shuffle: the only actions shown on the phone notification. */
    private fun notificationButtons(forCar: Boolean = false): List<CommandButton> {
        val current = player?.currentMediaItem
        val liked = isLiked(current)
        // The icon constant tells controllers like Android Auto what the button
        // means; the custom drawable swaps Material's sharp star for the
        // player's rounded one on the notification itself.
        val favorite = if (!canLike(current)) null else CommandButton.Builder(
            if (liked) CommandButton.ICON_STAR_FILLED else CommandButton.ICON_STAR_UNFILLED,
        )
            .setCustomIconResId(if (liked) R.drawable.ic_notification_star_filled else R.drawable.ic_notification_star)
            .setSessionCommand(favoriteCommand)
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .setDisplayName(getString(if (liked) R.string.remove_from_liked else R.string.like))
            .build()
        val shuffleEnabled = QueueShuffle.enabled.value
        val shuffle = CommandButton.Builder(
            if (shuffleEnabled) {
                CommandButton.ICON_SHUFFLE_ON
            } else {
                CommandButton.ICON_SHUFFLE_OFF
            },
        )
            // The player's own crossed strands, as with the star above; Previous
            // and Next follow it through res/drawable-anydpi-v4/media3_icon_*.
            // Android Auto dims only disabled buttons, so in the car "off" is the plain
            // strands and "on" gains a dot, as other car media apps mark a toggle.
            .setCustomIconResId(
                when {
                    forCar && shuffleEnabled -> R.drawable.ic_auto_shuffle_on
                    forCar || shuffleEnabled -> R.drawable.ic_notification_shuffle
                    else -> R.drawable.ic_notification_shuffle_off
                },
            )
            .setSessionCommand(shuffleCommand)
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .setDisplayName(getString(if (shuffleEnabled) R.string.shuffle_off else R.string.shuffle_on))
            .build()
        return listOfNotNull(favorite, shuffle)
    }

    /**
     * Adds Radio and the party for Android Auto. Revert to original stays on the phone:
     * on a wide screen every button shows as an unlabelled icon, and a bare ↻ reads as
     * repeat to a driver.
     */
    private fun carButtons(): List<CommandButton> {
        // In a party the queue is shared: Radio acts on this player alone,
        // behind PartySync's back, so it's left out there.
        if (ListenTogether.state.value.inParty) {
            val armed = SystemClock.elapsedRealtime() < partyLeaveArmedUntil
            return notificationButtons(forCar = true) + CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                .setCustomIconResId(if (armed) R.drawable.ic_auto_party_leave_confirm else R.drawable.ic_auto_party_leave)
                .setSessionCommand(partyLeaveCommand)
                .setSlots(CommandButton.SLOT_OVERFLOW)
                .setDisplayName(getString(if (armed) R.string.auto_party_leave_confirm else R.string.listen_together_leave))
                .build()
        }
        val current = player?.currentMediaItem?.toSong()
        val station = current
            ?.takeIf { it.canStartStation() }
            ?.let {
                CommandButton.Builder(CommandButton.ICON_RADIO)
                    .setSessionCommand(startStationCommand)
                    .setSlots(CommandButton.SLOT_OVERFLOW)
                    .setDisplayName(getString(R.string.start_radio))
                    .build()
            }
        // SharePlay's place in the car: start a party from Now Playing, then passengers
        // scan its QR under Library > Listen together. Signed in only, as parties are.
        val party = if (!ListenTogether.hasServer || !ListenTogether.canJoin()) null else {
            // A sleeping party server can take a while to answer; the button shows it's on it.
            val creating = partyStartJob?.isActive == true
            CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                .setCustomIconResId(if (creating) R.drawable.ic_auto_party_creating else R.drawable.ic_auto_party_start)
                .setSessionCommand(partyStartCommand)
                .setSlots(CommandButton.SLOT_OVERFLOW)
                .setDisplayName(getString(if (creating) R.string.listen_together_creating else R.string.listen_together_create))
                .build()
        }
        return notificationButtons(forCar = true) + listOfNotNull(station, party)
    }

    /**
     * Whether this phone is in a car: projecting to Android Auto, or itself an Android
     * Automotive head unit. The platform's own answer (the car-connection provider and its
     * update broadcast, what androidx.car.app's CarConnection reads), not the session's
     * controllers: Android Auto browses through a legacy connection that never reports
     * connecting, and its controller is dropped after five idle minutes mid-drive.
     */
    @Volatile private var inCar = false

    private val carConnectionReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refreshCarConnection()
    }

    private fun refreshCarConnection() {
        scope.launch(Dispatchers.IO) {
            val connected = packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_AUTOMOTIVE) ||
                runCatching {
                    contentResolver.query(CAR_CONNECTION_URI, arrayOf(CAR_CONNECTION_STATE), null, null, null)
                        ?.use { it.moveToFirst() && it.getInt(0) != CAR_CONNECTION_NONE }
                }.getOrNull() == true
            withContext(Dispatchers.Main) {
                if (connected == inCar) return@withContext
                inCar = connected
                // The car's buttons, and the plain artist line in place of lyrics; see updateLyricSubtitle.
                refreshCustomLayouts()
                updateLyricSubtitle()
            }
        }
    }

    /**
     * Pushes the current button state to every surface: Favorite/Shuffle on
     * the phone, plus Radio/Revert while a car is connected.
     *
     * The phone's media panel, Android Auto and a car's own media centre all
     * read the platform session's custom actions, and Media3 has one slot for
     * those that both the broadcast layout and the notification controller's
     * override write into: whichever lands last wins. So both get the same
     * list. A broadcast that always carried the car buttons put Start radio
     * and Revert on the phone's panel and made its buttons flicker between
     * two and four, depending on which write a playback update caught.
     */
    private fun refreshCustomLayouts() {
        val session = mediaSession ?: return
        val buttons = if (!inCar) notificationButtons() else carButtons()
        // Media3 republishes the platform playback state on every call, changed or not, and
        // Android Auto redraws its queue from the top on each one. This runs on every timeline
        // change and like-state lookup, several times around a song change, a mix's finish
        // among them, so a driver who had scrolled the queue was thrown back up again.
        val controller = session.getMediaNotificationControllerInfo()
        if (buttons == publishedButtons && session === publishedButtonsSession && controller === publishedButtonsController) return
        publishedButtons = buttons
        publishedButtonsSession = session
        publishedButtonsController = controller
        // Media button preferences, not the deprecated custom layout. Every button sits in
        // the overflow slot, which is what Media3 made of the custom layout here anyway:
        // Previous and Next are always reserved (see the session extras), so nothing else
        // may take the back or forward slots. Same buttons, same places, current API.
        session.setMediaButtonPreferences(buttons)
        // The broadcast reaches the notification controller and the platform
        // session too, but only this per-controller call republishes the
        // platform playback state straight away.
        controller?.let { session.setMediaButtonPreferences(it, buttons) }
    }

    /** What [refreshCustomLayouts] last published, and to which session and notification controller. */
    private var publishedButtons: List<CommandButton>? = null
    private var publishedButtonsSession: MediaSession? = null
    private var publishedButtonsController: MediaSession.ControllerInfo? = null

    /**
     * Replaces everything around the current track with its YouTube Music
     * radio. The playing item itself is retained, so asking from Android Auto
     * does not restart the song or lose the current position.
     */
    private fun startStationFromSession() {
        // A party's queue is PartySync's; a station here would only drift from it.
        if (ListenTogether.state.value.inParty) return
        val originalPlayer = player ?: return
        val currentItem = originalPlayer.currentMediaItem ?: return
        val seed = currentItem.toSong().takeIf { it.canStartStation() } ?: return
        val originalManualQueue = (0 until originalPlayer.mediaItemCount)
            .map { originalPlayer.getMediaItemAt(it) }
            .filterNot { it.fromAutoplay }
            .map { it.mediaId }

        stationActionJob?.cancel()
        stationActionJob = scope.launch {
            val radioSeed = seed.copy(radioName = seed.title)
            val related = loadAutoplayTracks(
                existing = listOf(radioSeed),
                seedSong = radioSeed,
                limit = INITIAL_STATION_TRACKS,
                sessionSong = lastCompletedSong,
            ).getOrElse {
                TrackLog.w(
                    "BitChord",
                    "Android Auto station failed: ${it.message}",
                    about = seed.videoId,
                )
                return@launch
            }
            if (related.isEmpty()) return@launch

            val activePlayer = player ?: return@launch
            val activeManualQueue = (0 until activePlayer.mediaItemCount)
                .map { activePlayer.getMediaItemAt(it) }
                .filterNot { it.fromAutoplay }
                .map { it.mediaId }
            if (activePlayer.currentMediaItem?.mediaId != currentItem.mediaId ||
                activeManualQueue != originalManualQueue
            ) {
                return@launch
            }

            beginRadioQueue()
            val currentIndex = activePlayer.currentMediaItemIndex
            // Station first, old tail after, so the current track is never
            // briefly last and AutoPlay does not append this radio again.
            activePlayer.addMediaItems(currentIndex + 1, related.map { it.toMediaItem() })
            val oldTail = currentIndex + 1 + related.size
            if (oldTail < activePlayer.mediaItemCount) {
                activePlayer.removeMediaItems(oldTail, activePlayer.mediaItemCount)
            }
            if (currentIndex > 0) activePlayer.removeMediaItems(0, currentIndex)
            saveQueueSnapshotImmediately(activePlayer)
        }
    }

    internal var versionSwapJob: Job? = null
    private var versionSwapGeneration = 0

    /**
     * Seamlessly transitions between two versions/sources of the same track
     * (e.g. switching between YouTube film/video audio and release FLAC/streaming audio)
     * using a smooth equal-power crossfade across the two ExoPlayers so there is zero
     * audible stutter, gap, pause or loading hiccup.
     */
    private fun smoothSwapCurrentTrackVersion(
        targetMediaItem: MediaItem,
        onSwapCommitted: (() -> Unit)? = null,
        skipAlignment: Boolean = false,
        /**
         * Set for the automatic handover of an audible video to its late song
         * version ([lateSwapToVersion]), which has already measured a trusted
         * offset: only that offset is used, the exact row and every
         * [LateVersionSwapPolicy] rule are re-checked at each step, and every
         * path that would otherwise land on an unaligned second, a gap or a
         * changed play state stops instead and leaves the video playing.
         */
        lateHandover: LateHandover? = null,
    ) {
        val activePlayer = player ?: return
        val currentIndex = activePlayer.currentMediaItemIndex
        if (currentIndex !in 0 until activePlayer.mediaItemCount) return
        val currentItem = activePlayer.currentMediaItem ?: return
        if (lateHandoverStops(lateHandover)) return
        // Listen Together plays the one track every member has, and a version
        // swap is a purely local choice about which cut of it to hear — see
        // [ListenTogether]'s own note on why Automix stays off in a party for
        // the same reason. The toggle is hidden client-side for this, but the
        // command can still arrive from a controller that predates the hide.
        if (ListenTogether.state.value.inParty) {
            TrackLog.d("BitChord", "version swap ignored: in a Listen Together party", about = currentItem.mediaId)
            return
        }
        // Never while Automix is mid-blend or a lossless mid-song swap owns
        // the standby: all three fades share the same active/standby pair, and
        // starting this one would tear the standby player away from a
        // transition already using it. The reverse — Automix arming while a
        // version swap is running — is guarded symmetrically in
        // [createCrossfadeController], and the lossless path now refuses while
        // this job is active (see [hqSwapDecision]).
        if (!HqSwapPolicy.versionSwapMayStart(
                crossfadeActive = crossfade?.isTransitioning() == true,
                losslessSwapActive = hqSwapOwnsStandby || hqSwappingMediaId != null,
            )
        ) {
            TrackLog.d(
                "BitChord",
                "version swap deferred: another swap owns the standby",
                about = currentItem.mediaId,
            )
            lateHandover?.let { logLateHandoverRefused(it, "another swap owns the standby") }
            return
        }
        // A receiver or watch owns the audio path; swapping the local player
        // underneath it would restart/desync the remote stream.
        if (shouldDeferVersionSwap(remoteSpeakerActive = speakers.active)) {
            TrackLog.d("BitChord", "version swap deferred: remote speaker is active", about = currentItem.mediaId)
            lateHandover?.let { logLateHandoverRefused(it, "remote speaker is active") } // [KO]
            return
        }

        val sourceSong = currentItem.toSong()
        val targetSong = targetMediaItem.toSong()
        // YouTube's own map for an officially paired cut needs nothing fetched
        // or measured, so it is used whether or not smart alignment is on and
        // the measurement is skipped (upstream 77634fb60, lost in the v1.9 merge).
        val officialMap = officialTimeMap(activePlayer, sourceSong.videoId, targetSong) // [KO] version-map
        // An automatic queue resolution already chose the song version before
        // playback; it asks for no measuring pass, so the playing track is
        // never held while a cut is compared.
        val smartAlignEnabled = officialMap == null && (
            lateHandover != null ||
                (AppSettings.smartVersionAlignment.value && !skipAlignment)
            )
        // The bar's sheen still covers a mapped swap (standby buffering and the
        // fade); a switch back to the version it came from would otherwise
        // show only the fade, too short to read as a switch.
        val holdsSwitchBar = smartAlignEnabled || (officialMap != null && !skipAlignment)
        TrackLog.d(
            "BitChord",
            "queue: replace n=1 at=$currentIndex size=${activePlayer.mediaItemCount} " +
                "by=version (${sourceSong.videoId} -> ${targetMediaItem.mediaId})",
            about = currentItem.mediaId,
        )

        versionSwapJob?.cancel()
        val generation = ++versionSwapGeneration
        markAudioTrackReason("version-swap")
        versionSwapJob = scope.launch(Dispatchers.Main) {
            val mediaId = targetMediaItem.mediaId
            // The spare this job arms, and whether the swap adopted it. A job
            // cancelled mid-prepare or mid-blend owns it still: left alone it
            // keeps decoding the old song at zero volume.
            var swapStandby: ExoPlayer? = null
            var swapAdopted = false
            swappingMediaId = mediaId
            if (holdsSwitchBar) {
                AppSettings.versionAlignmentInProgress.value = true
            }
            try {
                val startPosition = activePlayer.currentPosition
                val wasPlayingBeforeAlign = activePlayer.playWhenReady
                val alignmentOffsetMs: Long? = if (smartAlignEnabled) {
                    prepareVersionAlignment(
                        sourceSong,
                        targetSong,
                        startPosition,
                        ignoreScreen = lateHandover != null,
                    )
                } else {
                    0L
                }
                // Where a moment of the playing cut lands in the other one. A
                // measured offset is one shift for the whole track; YouTube's
                // map is per stretch, so a skit mid-video maps correctly too.
                val targetMs = targetSong.durationMillis().takeIf { it > 0L }
                val alignedPosition: (Long) -> Long = if (officialMap != null) {
                    { pos -> VersionSwapMap.positionMs(officialMap, pos, targetMs) }
                } else {
                    { pos -> VersionSwapMap.offsetPositionMs(pos, alignmentOffsetMs ?: 0L, targetMs) }
                }
                if (officialMap != null) {
                    val mapped = alignedPosition(startPosition)
                    VersionAudioAligner.publishPhase(
                        VersionAudioAligner.beginAttempt(sourceSong.videoId, targetSong.videoId),
                        VersionAudioAligner.CutPhase.ALIGNED,
                        mapped - startPosition,
                    )
                    TrackLog.d(
                        "BitChord",
                        "version swap using YouTube's time map: ${startPosition}ms -> ${mapped}ms " +
                            "segments=${officialMap.segments.size}",
                        about = sourceSong.videoId,
                    )
                }

                if (player !== activePlayer ||
                    activePlayer.currentMediaItemIndex != currentIndex ||
                    activePlayer.currentMediaItem?.mediaId != sourceSong.videoId
                ) {
                    swappingMediaId = null
                    lateHandover?.let { logLateHandoverRefused(it, "row changed") }
                    return@launch
                }

                // A refusal means the measured recordings are not the same
                // song. Keep the current item exactly as it was (the caller
                // may have paused it while resolving), and never apply the
                // target. A late handover never paused anything, so a pause
                // the listener made meanwhile is theirs and stays.
                if (alignmentOffsetMs == null) {
                    if (lateHandover == null && wasPlayingBeforeAlign && !activePlayer.playWhenReady) {
                        activePlayer.play()
                    }
                    swappingMediaId = null
                    lateHandover?.let { logLateHandoverRefused(it, "recordings do not match") }
                    return@launch
                }

                // The listener did not ask for a late handover, so the "swap
                // anyway with no shift" fallback of [prepareVersionAlignment]
                // is not good enough: only an offset the aligner trusted (and
                // cached) is used, and the row, the rules and the song's end
                // are checked again.
                if (lateHandover != null) {
                    val trusted = VersionAudioAligner.getCachedOffsetMs(sourceSong.videoId, targetSong.videoId)
                    val refusal = if (officialMap != null) {
                        lateHandoverRefusal(lateHandover) ?: songEndRefusal(activePlayer, 0L, targetSong, officialMap)
                    } else if (trusted == null) {
                        LateVersionSwapPolicy.Refusal.NOT_MEASURED.reason
                    } else {
                        lateHandoverRefusal(lateHandover) ?: songEndRefusal(activePlayer, trusted, targetSong)
                    }
                    if (refusal != null) {
                        swappingMediaId = null
                        logLateHandoverRefused(lateHandover, refusal)
                        return@launch
                    }
                }

                val standbyPlayer = spare
                // Crossfade is unconditional: the setting that used to gate it
                // is gone, so the only thing that can decline the fade is having
                // no standby player to fade with.
                val canCrossfade = standbyPlayer != null &&
                    (activePlayer.isPlaying || activePlayer.playbackState == Player.STATE_READY)

                if ((!canCrossfade || standbyPlayer == null) && lateHandover != null) {
                    // A direct replace while playing is a gap the listener did
                    // not ask for; the video keeps playing instead.
                    swappingMediaId = null
                    logLateHandoverRefused(lateHandover, "no standby to cross-fade with")
                    return@launch
                }
                if (!canCrossfade || standbyPlayer == null) {
                    val pos = alignedPosition(activePlayer.currentPosition)
                    val wasPlaying = activePlayer.playWhenReady
                    // [KO] F1: the transition below is skipped as a swap, so nothing
                    // else books it; as [swapCurrentToVersion], one listen carried over.
                    koCarryListenAcrossVersionSwap(sourceSong.videoId, targetSong, durationMs = null)
                    activePlayer.replaceMediaItem(currentIndex, targetMediaItem)
                    activePlayer.seekTo(currentIndex, pos)
                    if (wasPlaying) activePlayer.play()
                    onSwapCommitted?.invoke()
                    refreshCustomLayouts()
                    swappingMediaId = null
                    return@launch
                }

                // Build replacement playlist for standby player
                val newItems = (0 until activePlayer.mediaItemCount).map { i ->
                    if (i == currentIndex) targetMediaItem else activePlayer.getMediaItemAt(i)
                }
                val wasPlaying = activePlayer.playWhenReady
                val alignedStartPos = alignedPosition(activePlayer.currentPosition)

            // Reset and configure standby player
            swapStandby = standbyPlayer
            standbyPlayer.stop()
            standbyPlayer.clearMediaItems()
            standbyPlayer.skipSilenceEnabled = activePlayer.skipSilenceEnabled
            standbyPlayer.repeatMode = activePlayer.repeatMode
            standbyPlayer.shuffleModeEnabled = false
            // The listener's speed, not the active player's: straight after an
            // Advanced Automix blend the active player is still easing off its
            // beatmatch stretch, and copying that would keep it for good.
            standbyPlayer.applyPlaybackSpeed(AppSettings.playbackSpeed.value)
            standbyPlayer.volume = 0f
            standbyPlayer.setMediaItems(newItems, currentIndex, alignedStartPos)
            spareLoudness().track(mediaId, nextMediaIdOf(standbyPlayer))
            standbyPlayer.playWhenReady = false
            standbyPlayer.prepare()

            // Wait for standby to buffer and reach STATE_READY in the background
            // A late handover waits longer: the video keeps playing meanwhile,
            // so nobody hears the wait. On the emulator a standby had its
            // decoder up after 4 s and was still not ready at 7 s, and the
            // measured handover was thrown away (round-score 9, 99a).
            val timeoutAt = SystemClock.elapsedRealtime() +
                if (lateHandover != null) LateVersionSwapPolicy.STANDBY_WAIT_MS else 7_000L
            var isReady = false
            while (isActive && SystemClock.elapsedRealtime() < timeoutAt) {
                if (player !== activePlayer ||
                    activePlayer.currentMediaItemIndex != currentIndex ||
                    lateHandoverStops(lateHandover)
                ) {
                    // Active player moved to another track or was changed (or,
                    // for a late handover, the row or a rule changed).
                    standbyPlayer.stop()
                    standbyPlayer.clearMediaItems()
                    standbyPlayer.volume = 1f
                    swappingMediaId = null
                    return@launch
                }

                if (standbyPlayer.playbackState == Player.STATE_READY) {
                    isReady = true
                    break
                }
                if (standbyPlayer.playbackState == Player.STATE_IDLE && standbyPlayer.playerError != null) {
                    break
                }
                delay(20)
            }

            if (!isReady) {
                if (lateHandover == null) {
                    TrackLog.w("BitChord", "version swap standby player failed to prepare, applying directly", about = mediaId)
                }
                standbyPlayer.stop()
                standbyPlayer.clearMediaItems()
                standbyPlayer.volume = 1f
                swappingMediaId = null
                if (lateHandover != null) {
                    logLateHandoverRefused(lateHandover, "standby did not prepare")
                    return@launch
                }
                val pos = alignedPosition(activePlayer.currentPosition)
                // [KO] F1: as [swapCurrentToVersion]: the replace's own transition is
                // this same listen, booked once by the call below as a version swap.
                val swappedFrom = currentItem.mediaId.takeIf { it != mediaId }
                if (swappedFrom != null) swappingMediaId = mediaId
                activePlayer.replaceMediaItem(currentIndex, targetMediaItem)
                activePlayer.seekTo(currentIndex, pos)
                if (wasPlaying) activePlayer.play()
                onSwapCommitted?.invoke()
                onTrackBecameCurrent(
                    targetMediaItem,
                    previousEnded = false,
                    reason = Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED,
                    alreadyAudible = true,
                    versionSwapFrom = swappedFrom, // [KO] F1
                )
                refreshCustomLayouts()
                return@launch
            }

            // Sync playback position with exact live position right before starting playback on standby
            val livePos = activePlayer.currentPosition
            val targetLivePos = alignedPosition(livePos)
            standbyPlayer.seekTo(currentIndex, targetLivePos)

            val willPlay = wasPlaying && activePlayer.playWhenReady
            if (willPlay) {
                // Start it right away rather than waiting the seek out first:
                // the outgoing player keeps running through every one of these
                // steps, so each moment the incoming one spends frozen before
                // its audio actually starts is a moment it enters the fade
                // behind — a few hundred reads as a doubled word rather than
                // as an alignment.
                standbyPlayer.play()
                val runningTimeout = SystemClock.elapsedRealtime() + 600L
                while (isActive && !standbyPlayer.isPlaying && SystemClock.elapsedRealtime() < runningTimeout) {
                    delay(10)
                }
                if (standbyPlayer.isPlaying) {
                    // Now that it is producing audio — still at zero volume —
                    // put it exactly where the outgoing player is *now*. The
                    // near-seek lands inside the buffer it already holds, so
                    // the drift accumulated above collapses to this seek's own
                    // resume time, which is the one part that cannot go.
                    standbyPlayer.seekTo(currentIndex, alignedPosition(activePlayer.currentPosition))
                    val resyncTimeout = SystemClock.elapsedRealtime() + 300L
                    while (isActive && standbyPlayer.playbackState != Player.STATE_READY && SystemClock.elapsedRealtime() < resyncTimeout) {
                        delay(10)
                    }
                }
            } else {
                // Paused swap: nothing is running on either side, so the first
                // seek is already exact — it only has to finish before the
                // fade adopts the player.
                val seekTimeout = SystemClock.elapsedRealtime() + 400L
                while (isActive && standbyPlayer.playbackState != Player.STATE_READY && SystemClock.elapsedRealtime() < seekTimeout) {
                    delay(10)
                }
            }

            // Smooth equal-power crossfade transition (~550ms audio morph)
            val swapCrossfadeMs = 550L
            val fadeStart = SystemClock.elapsedRealtime()
            if (!holdsSwitchBar) {
                AppSettings.smartMixInProgress.value = true
            }

            try {
                while (isActive) {
                    val elapsed = SystemClock.elapsedRealtime() - fadeStart
                    val progress = (elapsed.toFloat() / swapCrossfadeMs).coerceIn(0f, 1f)

                    if (player !== activePlayer ||
                        activePlayer.currentMediaItemIndex != currentIndex ||
                        lateHandoverStops(lateHandover)
                    ) {
                        standbyPlayer.stop()
                        standbyPlayer.clearMediaItems()
                        standbyPlayer.volume = 1f
                        activePlayer.volume = 1f
                        swappingMediaId = null
                        return@launch
                    }

                    if (standbyPlayer.playWhenReady != activePlayer.playWhenReady) {
                        standbyPlayer.playWhenReady = activePlayer.playWhenReady
                    }

                    val inGain = sin(progress * (PI / 2.0)).toFloat()
                    val outGain = cos(progress * (PI / 2.0)).toFloat()
                    standbyPlayer.volume = inGain
                    activePlayer.volume = outGain
                    // The same headroom a crossfade takes, and for the same
                    // reason — see [LoudnessProcessor]. More so here: two
                    // versions of one song line up peak for peak.
                    val swapTrim = 1f / sqrt((inGain + outGain).coerceAtLeast(1f))
                    loudnessA.setBlendTrim(swapTrim)
                    loudnessB.setBlendTrim(swapTrim)

                    if (progress >= 1f) break
                    delay(16)
                }

                // [KO] review V-3: the standby holds the queue as it was before the
                // wait; "play next", autoplay or a next row's MV->song made since went
                // to the active player. Catch up now, nothing suspends before the adopt.
                val queueEdits = koCatchUpStandbyQueue(activePlayer, standbyPlayer, currentIndex)
                if (queueEdits == null) {
                    // [KO] review V-3: the standby ran off the swapped row; adopting it
                    // would put another row on air. Keep the current version playing.
                    standbyPlayer.stop()
                    standbyPlayer.clearMediaItems()
                    standbyPlayer.volume = 1f
                    activePlayer.volume = 1f
                    swappingMediaId = null
                    TrackLog.w("BitChord", "version swap dropped: standby left row $currentIndex", about = mediaId)
                    lateHandover?.let { logLateHandoverRefused(it, "standby left the row") }
                    return@launch
                }
                if (queueEdits.head || queueEdits.tail) {
                    TrackLog.d(
                        "BitChord",
                        "version swap: queue edited during swap, caught up head=${queueEdits.head} tail=${queueEdits.tail}",
                        about = mediaId,
                    ) // [KO] review V-3
                }

                // Adopt incoming player cleanly
                val handedOverAtMs = activePlayer.currentPosition
                adoptPlayerForVersionSwap(outgoing = activePlayer, incoming = standbyPlayer)
                swapAdopted = true
                if (lateHandover != null) {
                    TrackLog.i(
                        "BitChord",
                        "song version: ${lateHandover.videoId} -> $mediaId late swap done " +
                            "mv=${handedOverAtMs}ms song=${standbyPlayer.currentPosition}ms " +
                            (if (officialMap != null) "via=map" else "offset=${alignmentOffsetMs}ms"),
                        about = lateHandover.videoId,
                    )
                }
                onSwapCommitted?.invoke()
            } finally {
                loudnessA.setBlendTrim(1f)
                loudnessB.setBlendTrim(1f)
                if (!holdsSwitchBar) {
                    AppSettings.smartMixInProgress.value = false
                }
            }
            } finally {
                if (generation == versionSwapGeneration) {
                    AppSettings.versionAlignmentInProgress.value = false
                }
                // Cancelled by a newer switch or a skip: the standby was never
                // adopted, so it is still the spare and still decoding the old
                // song. A cancel mid-blend also leaves the outgoing player at
                // the gain the fade had already taken off it.
                if (HqSwapPolicy.standbyMustBeReleased(
                        armed = swapStandby != null,
                        adopted = swapAdopted,
                    )
                ) {
                    swapStandby?.let { standby ->
                        standby.stop()
                        standby.clearMediaItems()
                        standby.volume = 1f
                        activePlayer.volume = 1f
                        if (swappingMediaId == mediaId) swappingMediaId = null
                    }
                }
            }
        }
    }

    /**
     * Fetches the other cut's opening and measures its offset against the
     * playing one. Playback stays on the current version until this returns.
     *
     * Returns `0` — no shift — rather than refusing the switch: a swap landing
     * on the wrong second beats staying put. What it never does is return `0`
     * silently. [VersionAudioAligner.status] walks fetch → measure → result
     * the whole way through and stays at the result once the swap lands, so
     * stats for nerds can say which of the three happened and what the shift
     * came out as.
     */
    /**
     * One measurement per pair, shared by every caller that asks for it, and
     * launched on [scope] rather than on whichever caller asked first.
     *
     * That is the whole point: [versionSwapJob] gets cancelled every time a
     * newer switch outranks it or the listener backs out, and before this the
     * FFT pass cancelled with it — so backing out of a switch and asking for
     * it again a moment later paid for the decode and the correlation twice.
     * A caller that stops waiting now only stops *waiting*; the pass keeps
     * running here and still lands in [VersionAudioAligner]'s cache for
     * whoever asks next, including a caller that never existed yet when this
     * was started.
     */
    private val versionAlignmentMeasurements =
        ConcurrentHashMap<Pair<Pair<String, String>, Boolean>, Deferred<Long?>>()

    private fun measureVersionAlignmentAsync(
        sourceSong: Song,
        targetSong: Song,
        ignoreScreen: Boolean = false,
        /** The late handover passes its own whole-pass budget; see [lateSwapToVersion]. */
        measureTimeoutMs: Long = ALIGNMENT_MEASURE_TIMEOUT_MS,
    ): Deferred<Long?> {
        val sourceId = sourceSong.videoId
        val targetId = targetSong.videoId
        // Folded per screen rule too: a screen-bound pass that gives up with
        // the screen off must not answer for one that measures regardless.
        val key = (sourceId to targetId) to ignoreScreen
        VersionAudioAligner.getCachedOffsetMs(sourceId, targetId)?.let { return CompletableDeferred(it) }
        versionAlignmentMeasurements[key]?.let { return it }
        val deferred = scope.async(Dispatchers.Main) {
            try {
                val sourceUri = Uri.parse(sourceSong.localUri ?: AutomixAnalysisSource.opusUri(sourceId))
                val targetUri = Uri.parse(targetSong.localUri ?: AutomixAnalysisSource.opusUri(targetId))
                withContext(Dispatchers.IO) {
                    // Together rather than one after the other: two independent
                    // range reads that the sequential version made the listener pay
                    // for in series, on top of a wait they were already in.
                    val sourceHead = async {
                        sourceSong.localUri != null ||
                            AudioCache.awaitAnalysisHead(sourceUri, ALIGNMENT_HEAD_TIMEOUT_MS)
                    }
                    val targetHead = async {
                        targetSong.localUri != null ||
                            AudioCache.awaitAnalysisHead(targetUri, ALIGNMENT_HEAD_TIMEOUT_MS)
                    }
                    val sourceReady = sourceHead.await()
                    val targetReady = targetHead.await()
                    if (!sourceReady || !targetReady) {
                        // Carried on to the measurement anyway: the aligner opens
                        // whatever opening is largest on disk, and a short one
                        // still correlates better than not trying at all.
                        TrackLog.w(
                            "BitChord",
                            "version alignment head short on disk (source=$sourceReady, " +
                                "target=$targetReady) for '${sourceSong.title}'",
                            sourceId,
                        )
                    }
                }
                withTimeoutOrNull(measureTimeoutMs) {
                    VersionAudioAligner.findOffsetMs(
                        context = this@PlaybackService,
                        sourceSong = sourceSong,
                        targetSong = targetSong,
                        ignoreScreen = ignoreScreen,
                    )
                }
            } finally {
                // The cache entry [VersionAudioAligner] wrote on success is the
                // one that matters from here on; this map only exists to fold
                // concurrent askers into the one pass actually running.
                versionAlignmentMeasurements.remove(key)
            }
        }
        versionAlignmentMeasurements[key] = deferred
        return deferred
    }

    /**
     * Returns the shift to apply, `0` when nothing could be measured (the old
     * "swap anyway" behaviour), or `null` when the measurement says the two
     * recordings do not match. The null is the refusal: the caller leaves the
     * current item playing and the pair is remembered so the same hopeless
     * decode is not tried again this process.
     */
    private suspend fun prepareVersionAlignment(
        sourceSong: Song,
        targetSong: Song,
        currentPosMs: Long,
        /** Measure with the screen off too — the late handover only, see [LateHandover]. */
        ignoreScreen: Boolean = false,
    ): Long? {
        val sourceId = sourceSong.videoId
        val targetId = targetSong.videoId

        if (VersionAudioAligner.isRejected(sourceId, targetId)) {
            logVersionSwapRefused(sourceSong, targetSong, VersionAudioAligner.getConfidence(sourceId, targetId))
            return null
        }

        VersionAudioAligner.getCachedOffsetMs(sourceId, targetId)?.let { cached ->
            val confidence = VersionAudioAligner.getConfidence(sourceId, targetId)
            if (confidence != null && !VersionSwapPolicy.shouldSwap(confidence)) {
                VersionAudioAligner.reject(sourceId, targetId)
                logVersionSwapRefused(sourceSong, targetSong, confidence)
                return null
            }
            val cachedToken = VersionAudioAligner.beginAttempt(sourceId, targetId)
            VersionAudioAligner.publishPhase(
                cachedToken,
                VersionAudioAligner.CutPhase.ALIGNED,
                cached,
                fromCache = true,
            )
            return cached
        }

        val token = VersionAudioAligner.beginAttempt(sourceId, targetId)
        try {
            VersionAudioAligner.publishPhase(token, VersionAudioAligner.CutPhase.FETCHING)
            val deferred = measureVersionAlignmentAsync(sourceSong, targetSong, ignoreScreen)
            VersionAudioAligner.publishPhase(token, VersionAudioAligner.CutPhase.MEASURING)
            val measured = deferred.await()
            val confidence = VersionAudioAligner.getConfidence(sourceId, targetId)
            if (confidence != null && !VersionSwapPolicy.shouldSwap(confidence)) {
                VersionAudioAligner.reject(sourceId, targetId)
                logVersionSwapRefused(sourceSong, targetSong, confidence)
                VersionAudioAligner.publishPhase(token, VersionAudioAligner.CutPhase.FAILED)
                return null
            }
            if (measured == null) {
                TrackLog.w(
                    "BitChord",
                    "version alignment found nothing to measure for '${sourceSong.title}'; switching with no shift",
                    sourceId,
                )
                VersionAudioAligner.publishPhase(token, VersionAudioAligner.CutPhase.FAILED)
                return 0L
            }
            VersionAudioAligner.publishPhase(token, VersionAudioAligner.CutPhase.ALIGNED, measured)
            return measured
        } catch (e: CancellationException) {
            // Outranked by a second switch, or the service went away mid-measure.
            // Left as it stands, the status line would keep reporting a swap
            // that is never going to land. The measurement itself is
            // unaffected — see [measureVersionAlignmentAsync].
            VersionAudioAligner.publishPhase(token, VersionAudioAligner.CutPhase.FAILED)
            throw e
        }
    }


    private fun logVersionSwapRefused(sourceSong: Song, targetSong: Song, confidence: Double?) {
        TrackLog.w(
            "BitChord",
            "version swap refused: ${sourceSong.title} -> ${targetSong.title} conf=${confidence ?: -1.0}",
            sourceSong.videoId,
        )
    }

    /**
     * Credits [incoming]'s configured audio format to its own current track,
     * for a player taken over mid-play (upstream a58cc106c).
     *
     * [formatListener] reports a format once, when the renderer is configured,
     * and the incoming player configured its renderer during the blend, while
     * the listener was still on the outgoing one. So [audioFormatFor] went on
     * naming the outgoing track, and [adoptCachedTrack] (which refuses a format
     * not credited to the track asking) never gave a track entered by blend or
     * swap from the disk cache its second look or "Upgrading quality".
     * A renderer with no format yet credits nothing; its callback is still to come.
     */
    private fun adoptFormatOf(incoming: ExoPlayer) {
        if (incoming.audioFormat == null) return
        audioFormatFor = incoming.currentMediaItem?.mediaId
    }
    internal fun adoptPlayerForVersionSwap(outgoing: ExoPlayer, incoming: ExoPlayer) {
        val swappedFrom = outgoing.currentMediaItem?.mediaId // [KO] F1: read before the outgoing item is cleared
        setSessionOwner(outgoing, owns = false)
        setSessionOwner(incoming, owns = true)

        outgoing.removeListener(playbackListener)
        outgoing.removeAnalyticsListener(formatListener)

        player = incoming
        spare = outgoing
        crossfade?.koFollowSession("version swap") // [KO] crossfade-follow

        val heldFilter = activeFilter
        activeFilter = spareFilter
        spareFilter = heldFilter

        incoming.addListener(playbackListener)
        incoming.addAnalyticsListener(formatListener)
        adoptFormatOf(incoming)

        // This is also the lyrics' jump announcement, once: Media3 (1.11
        // MediaSessionImpl.setPlayerInternal) sends the new player's state with
        // fresh position infos, and the controller reports that as
        // onPositionDiscontinuity(AUTO_TRANSITION), which PlayerConnection counts
        // in PlaybackPosition.seeks. Adding a seek here would announce it twice.
        // [KO] up1101: with upstream's StableSessionPlayer facade the session's
        // Player no longer changes; the facade's invalidateState sees the new
        // deck's timeline (new period uids) and SimpleBasePlayer reports that
        // jump itself, still once.
        switchSessionPlayer(incoming, requireNotNull(crossfade))
        // The version swap installs a new live player; the controller must not
        // keep listening to the retired one for seeks/errors/end-of-media.
        // ([KO] koFollowSession above already moved it; this is then a no-op.)
        crossfade?.listenTo(incoming)

        incoming.volume = 1f
        outgoing.stop()
        outgoing.clearMediaItems()
        outgoing.volume = 1f

        swappingMediaId = null
        refreshCustomLayouts()

        onTrackBecameCurrent(
            incoming.currentMediaItem,
            previousEnded = false,
            reason = Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED,
            alreadyAudible = true,
            versionSwapFrom = swappedFrom, // [KO] F1
        )
    }

    /** Reopens the current song through YouTube and remembers that choice. */
    private fun revertCurrentToOriginal() {
        val activePlayer = player ?: return
        val index = activePlayer.currentMediaItemIndex
        if (index !in 0 until activePlayer.mediaItemCount) return
        val song = activePlayer.currentMediaItem?.toSong() ?: return
        if (!song.hasYouTubeOriginal() ||
            song.localUri != null ||
            OriginalVersion.isPinned(song.videoId)
        ) {
            return
        }

        OriginalVersion.pin(song.videoId)
        TrackLog.i(
            "BitChord",
            "reverting ${song.videoId} to the original YouTube upload at the listener's request",
            about = song.videoId,
        )
        // On YouTube's clock: the copy being left may be a verified substitute
        // whose moments sit at offset + rate x YouTube. Read before the item goes.
        val raw = activePlayer.currentPosition
        val playing = currentPlayingVerification(song.videoId)
        val position = HqSwapPolicy.revertPositionMs(
            positionMs = raw,
            playingOffsetMs = playing?.offsetMs,
            playingRate = playing?.rate,
            substitute = koCurrentIsSubstitute(song.videoId),
        ) ?: raw.also {
            TrackLog.w(
                "BitChord",
                "revert: ${song.videoId} plays a substitute with no verified clock; reopening YouTube at the raw ${it}ms",
                about = song.videoId,
            )
        }
        val wasPlaying = activePlayer.isPlaying
        swappingMediaId = song.videoId
        activePlayer.replaceMediaItem(index, song.toDirectYouTubeMediaItem())
        activePlayer.seekTo(index, position)
        if (wasPlaying) activePlayer.play()
        refreshCustomLayouts()
    }

    /**
     * Swaps the current track to an alternate version (video/audio).
     * This is called from the UI when the user wants to switch between
     * video and audio versions of a track.
     */
    private fun swapCurrentToVersion(args: Bundle) {
        val activePlayer = player ?: return
        val index = activePlayer.currentMediaItemIndex
        if (index !in 0 until activePlayer.mediaItemCount) return
        val song = activePlayer.currentMediaItem?.toSong() ?: return

        val targetVideoId = args.getString("targetVideoId")
        val targetIsVideo = args.getBoolean("targetIsVideo", false)

        if (targetVideoId == null || targetVideoId == song.videoId) return

        val position = activePlayer.currentPosition
        val wasPlaying = activePlayer.isPlaying
        // The new item has a different id, so the transition callback must be
        // told to treat it as the same listen, not a new track to record.
        swappingMediaId = targetVideoId

        // Create the target song with the appropriate flags
        val targetSong = song.copy(
            videoId = targetVideoId,
            isVideo = targetIsVideo,
            isVideoOrigin = if (targetIsVideo) false else song.isVideoOrigin,
        )
        // Also tells PlaybackTracker, as the line here did; before the replace,
        // so the local record's rename is queued ahead of the new id's ticks.
        koCarryListenAcrossVersionSwap(song.videoId, targetSong, durationMs = null) // [KO] F1

        activePlayer.replaceMediaItem(index, targetSong.toMediaItem())
        activePlayer.seekTo(index, position)
        if (wasPlaying) activePlayer.play()
        refreshCustomLayouts()
    }

    private fun queueUndoFingerprint(): QueueUndoFingerprint? {
        val raw = player ?: return null
        val party = ListenTogether.state.value
        val context = boundedContextRegistry.snapshot()
        return QueueUndoFingerprint(
            player = raw,
            items = (0 until raw.mediaItemCount).map(raw::getMediaItemAt),
            currentIndex = raw.currentMediaItemIndex,
            repeatMode = raw.repeatMode,
            playWhenReady = if (speakers.active) speakers.playWhenReady else raw.playWhenReady,
            contextToken = boundedContextToken,
            contextRegistryToken = context?.contextToken,
            contextVersion = context?.version,
            window = boundedContextWindow?.snapshot(),
            edits = boundedEditState,
            source = boundedContextSource,
            sourceConfigs = SourceRegistry.configs.value.toList(),
            routeRevision = queueUndoRouteRevision,
            castActive = castPlayback.active,
            watchActive = watchSpeaker.active,
            outputId = resolveActiveOutputDevice()?.id,
            selectedOutputId = AudioRouting.selectedId.value,
            partyCode = party.code,
            partyQueueSeq = party.queue.seq,
            partyPlaybackSeq = party.playback.seq,
            partyPlaybackQueueSeq = party.playback.queueSeq,
            controlsLocked = party.controlsLocked,
        )
    }

    private fun invalidateQueueUndo() {
        queueUndoInvalidationRevision++
        queueUndoEdit = null
        queueUndoExpiryJob?.cancel()
        queueUndoExpiryJob = null
        QueueScreenUndo.clear()
    }

    private fun checkQueueUndoValidity() {
        val edit = queueUndoEdit ?: return
        if (SystemClock.elapsedRealtime() >= edit.expiresAt ||
            crossfade?.isTransitioning() == true || versionSwapJob?.isActive == true ||
            queueUndoFingerprint() != edit.after
        ) invalidateQueueUndo()
    }

    internal fun isQueueUndoRestoring(raw: ExoPlayer): Boolean = queueUndoRestoreBatch?.let {
        it.player === raw && (it.applying || it.matches(raw))
    } == true

    private suspend fun settleQueueUndoEdit(): Boolean = withTimeoutOrNull(5_000L) {
        versionSwapJob?.join()
        if (crossfade?.isTransitioning() == true) crossfade?.onSkipRequested()
        while (crossfade?.isTransitioning() == true || versionSwapJob?.isActive == true) delay(16L)
        true
    } ?: false

    private fun queueEntryIdentities(args: Bundle): List<QueueEntryIdentity>? {
        val mediaIds = args.getStringArrayList(EXTRA_QUEUE_BULK_MEDIA_IDS) ?: return null
        val entryIds = args.getStringArrayList(EXTRA_QUEUE_BULK_ENTRY_IDS) ?: return null
        val hasEntryIds = args.getBooleanArray(EXTRA_QUEUE_BULK_ENTRY_ID_PRESENT) ?: return null
        val occurrences = args.getIntArray(EXTRA_QUEUE_BULK_OCCURRENCES) ?: return null
        if (mediaIds.isEmpty() || mediaIds.size != entryIds.size ||
            mediaIds.size != hasEntryIds.size || mediaIds.size != occurrences.size
        ) return null
        if (mediaIds.indices.any {
                mediaIds[it].isBlank() || occurrences[it] < 0 ||
                    (hasEntryIds[it] && entryIds[it].isEmpty()) ||
                    (!hasEntryIds[it] && entryIds[it].isNotEmpty())
            }
        ) return null
        return mediaIds.indices.map { index ->
            QueueEntryIdentity(
                mediaIds[index],
                entryIds[index].takeIf { hasEntryIds[index] },
                occurrences[index],
            )
        }
    }

    private fun resolveQueueEntryIndices(
        before: QueueUndoFingerprint,
        identities: List<QueueEntryIdentity>,
        window: QueueWindow?,
    ): List<Int> {
        val candidates = HashMap<Pair<String, String?>, MutableList<Int>>()
        before.items.forEachIndexed { index, item ->
            candidates.getOrPut(item.mediaId to item.queueEntryId) { mutableListOf() } += index
        }
        val requested = HashSet<QueueEntryIdentity>()
        val indices = mutableListOf<Int>()
        identities.forEach { identity ->
            if (!requested.add(identity)) return@forEach
            // Keyed by both ids, so the row found is that entry's occurrence.
            val index = candidates[identity.mediaId to identity.queueEntryId]
                ?.getOrNull(identity.occurrence) ?: return@forEach
            val item = before.items[index]
            if (index > before.currentIndex && item.queueTier == QueueTier.CONTEXT) {
                val canonicalIndex = item.canonicalIndex
                val cycleId = item.contextCycleId
                // [KO] A row the window no longer holds (an unbounded queue, or one already
                // passed in a shuffled cycle) is still a row the listener asked to remove.
                if (window != null && canonicalIndex != null && cycleId != null) {
                    window.exclude(QueueWindowEntry(canonicalIndex, cycleId))
                }
            }
            indices += index
        }
        return indices.sorted()
    }

    private fun sameQueueUndoRoute(
        before: QueueUndoFingerprint,
        current: QueueUndoFingerprint,
    ): Boolean = before.player === current.player &&
        before.contextToken == current.contextToken &&
        before.contextRegistryToken == current.contextRegistryToken &&
        before.source == current.source &&
        before.sourceConfigs == current.sourceConfigs &&
        before.routeRevision == current.routeRevision &&
        before.castActive == current.castActive &&
        before.watchActive == current.watchActive &&
        before.outputId == current.outputId &&
        before.selectedOutputId == current.selectedOutputId &&
        before.partyCode == current.partyCode &&
        before.controlsLocked == current.controlsLocked

    private suspend fun finishQueueUndoRemoval(
        before: QueueUndoFingerprint,
        raw: ExoPlayer,
        oldPosition: Long,
        removedCurrent: Boolean,
        mutationSettled: CompletableDeferred<Unit>,
        removedCount: Int,
        undoable: Boolean, // [KO]
        messageForCount: (Int) -> String,
    ): Boolean {
        partySync?.onLocalIntent()
        saveQueueSnapshotImmediately(raw)
        if (!undoable) { // [KO]
            if (queueUndoMutationSettled === mutationSettled) queueUndoMutationSettled = null
            return true
        }
        val synchronousAfter = queueUndoFingerprint() ?: return true
        val settlingRevision = queueUndoInvalidationRevision
        // Complete the transition's own bounded refill before publishing the baseline.
        // External intent, navigation, route/party/source changes still reject the inverse.
        boundedTopUpJob?.join()
        val settled = withTimeoutOrNull(1_000L) { mutationSettled.await(); true } ?: false
        if (queueUndoMutationSettled === mutationSettled) queueUndoMutationSettled = null
        if (!settled) return true
        delay(1L)
        val after = queueUndoFingerprint() ?: return true
        if (queueUndoInvalidationRevision != settlingRevision ||
            after != synchronousAfter.copy(items = after.items, window = after.window, edits = after.edits) ||
            after.edits.contextGeneration != synchronousAfter.edits.contextGeneration ||
            !isQueueUndoSubsequence(synchronousAfter.items, after.items)
        ) return true
        val token = UUID.randomUUID().toString()
        val edit = QueueUndoEdit(
            token, before, oldPosition, removedCurrent, after,
            SystemClock.elapsedRealtime() + 4_500L,
        )
        queueUndoEdit = edit
        QueueScreenUndo.publish(QueueUndoNotice(token, messageForCount(removedCount)))
        queueUndoExpiryJob = scope.launch {
            while (queueUndoEdit === edit) {
                delay(minOf(100L, (edit.expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(1L)))
                checkQueueUndoValidity()
            }
        }
        return true
    }

    /**
     * [KO] The undoable removals edit the raw player, past [SessionPlayer]: the
     * bounded window hears of the rows here, as it does for the wrapper's own
     * removals. Undo restores the window from its snapshot.
     */
    private fun noteQueueUndoRowsRemoved(before: QueueUndoFingerprint, indices: List<Int>, window: QueueWindow?) {
        TrackLog.d("BitChord", "queue: remove n=${indices.size} at=${indices.first()} size=${before.items.size} undoable by=ui")
        val rows = indices.filter { it >= before.currentIndex }.map(before.items::get)
        val playing = before.items.getOrNull(before.currentIndex)
            ?.takeIf { before.currentIndex !in indices && it.queueTier == QueueTier.CONTEXT }
            ?.let(QueueShuffle::getCanonicalIndex)
        // The playing row's copy in the next repeat cycle leaves alone: excluding
        // its track would take the row still playing with it.
        val (copies, others) = rows.partition {
            playing != null && it.queueTier == QueueTier.CONTEXT && QueueShuffle.getCanonicalIndex(it) == playing
        }
        copies.forEach { item ->
            val cycleId = item.contextCycleId
            if (playing != null && cycleId != null) window?.exclude(QueueWindowEntry(playing, cycleId))
        }
        noteBoundedContextRowsRemoved(others)
    }

    /**
     * [KO] Whether rows [indices] can go without ending the blend or version
     * swap under way, as a plain removal always could: both standby players
     * follow the raw edit. Settling first cut the song off mid-blend, and
     * waited out a swap to then drop the tap. Such an edit offers no undo: its
     * snapshot would be of a player about to be swapped out.
     */
    private fun queueEditableInFlight(before: QueueUndoFingerprint, indices: List<Int>): Boolean =
        (crossfade?.isTransitioning() == true || versionSwapJob?.isActive == true) &&
            indices.all { it > before.currentIndex }

    private suspend fun removeQueueEntriesWithUndo(args: Bundle): Boolean {
        if (ListenTogether.state.value.controlsLocked) return false
        val requested = queueUndoFingerprint() ?: return false
        val identities = queueEntryIdentities(args) ?: return false
        val live = queueEditableInFlight(requested, resolveQueueEntryIndices(requested, identities, null)) // [KO]
        if (!live && !settleQueueUndoEdit()) return false
        val before = queueUndoFingerprint() ?: return false
        if (!sameQueueUndoRoute(requested, before) || ListenTogether.state.value.controlsLocked) return false
        if (before.window != null &&
            (before.contextToken != before.contextRegistryToken || boundedContextWindow == null)
        ) return false

        val contextWindow = before.window?.let { QueueWindow.restore(it) }
        val indices = resolveQueueEntryIndices(before, identities, contextWindow)
        if (indices.isEmpty()) return false
        val raw = before.player
        val oldPosition = (if (speakers.active) speakers.positionMs else raw.currentPosition).coerceAtLeast(0L)
        val removedCurrent = before.currentIndex in indices
        invalidateQueueUndo()
        boundedContextWindow = contextWindow
        val mutationSettled = CompletableDeferred<Unit>()
        queueUndoMutationSettled = mutationSettled
        try {
            var end = indices.size
            while (end > 0) {
                var start = end - 1
                while (start > 0 && indices[start - 1] == indices[start] - 1) start--
                raw.removeMediaItems(indices[start], indices[end - 1] + 1)
                end = start
            }
        } catch (error: Exception) {
            queueUndoMutationSettled = null
            boundedContextWindow = before.window?.let { QueueWindow.restore(it) }
            throw error
        }
        val removedCount = before.items.size - raw.mediaItemCount
        if (removedCount <= 0) {
            queueUndoMutationSettled = null
            boundedContextWindow = before.window?.let { QueueWindow.restore(it) }
            return false
        }
        noteQueueUndoRowsRemoved(before, indices, boundedContextWindow) // [KO]
        return finishQueueUndoRemoval(
            before = before,
            raw = raw,
            oldPosition = oldPosition,
            removedCurrent = removedCurrent,
            mutationSettled = mutationSettled,
            removedCount = removedCount,
            undoable = !live, // [KO]
            messageForCount = { count ->
                resources.getQuantityString(R.plurals.queue_removed_count, count, count)
            },
        )
    }

    /** Same native remove/clear semantics as before; only this command records an inverse. */
    private suspend fun removeQueueWithUndo(args: Bundle, clear: Boolean): Boolean {
        if (ListenTogether.state.value.controlsLocked) return false
        val requested = queueUndoFingerprint() ?: return false
        val requestedIndex = args.getInt(EXTRA_QUEUE_MOVE_INDEX, -1)
        if (!clear) {
            val item = requested.items.getOrNull(requestedIndex) ?: return false
            if (item.mediaId != args.getString(EXTRA_QUEUE_MOVE_MEDIA) ||
                item.queueEntryId != args.getString(EXTRA_QUEUE_MOVE_ENTRY)
            ) return false
        }
        val live = queueEditableInFlight(requested, if (clear) emptyList() else listOf(requestedIndex)) // [KO]
        if (!live && !settleQueueUndoEdit() || queueUndoFingerprint() != requested) return false
        val before = queueUndoFingerprint() ?: return false
        if (before.window != null && before.contextToken != before.contextRegistryToken) return false
        val raw = before.player
        val indices = if (clear) {
            (before.currentIndex + 1 until before.items.size).filter {
                before.items[it].queueTier == QueueTier.USER_QUEUE
            }
        } else listOf(requestedIndex)
        if (indices.isEmpty()) return false
        val oldPosition = (if (speakers.active) speakers.positionMs else raw.currentPosition).coerceAtLeast(0L)
        val removedCurrent = before.currentIndex in indices
        invalidateQueueUndo()
        val mutationSettled = CompletableDeferred<Unit>()
        queueUndoMutationSettled = mutationSettled
        try {
            if (clear) QueueCoordinator.clearUserQueue(raw) else raw.removeMediaItem(requestedIndex)
        } catch (error: Exception) {
            queueUndoMutationSettled = null
            throw error
        }
        if (raw.mediaItemCount == before.items.size) {
            queueUndoMutationSettled = null
            boundedContextWindow = before.window?.let { QueueWindow.restore(it) }
            return false
        }
        val removedCount = before.items.size - raw.mediaItemCount
        if (!clear) noteQueueUndoRowsRemoved(before, indices, boundedContextWindow) // [KO]
        return finishQueueUndoRemoval(
            before = before,
            raw = raw,
            oldPosition = oldPosition,
            removedCurrent = removedCurrent,
            mutationSettled = mutationSettled,
            removedCount = removedCount,
            undoable = !live, // [KO]
            messageForCount = {
                if (clear) getString(R.string.queue_cleared)
                else getString(
                    R.string.queue_removed_song,
                    before.items[requestedIndex].mediaMetadata.title?.toString().orEmpty(),
                )
            },
        )
    }

    /** Whether reinsertion alone can recover the snapshot without touching the decoder/clock. */
    private fun isQueueUndoSubsequence(held: List<MediaItem>, original: List<MediaItem>): Boolean {
        var next = 0
        original.forEach { if (next < held.size && held[next] === it) next++ }
        return next == held.size
    }

    private suspend fun undoQueueEdit(args: Bundle): Boolean {
        checkQueueUndoValidity()
        val edit = queueUndoEdit ?: return false
        if (args.getString(EXTRA_QUEUE_UNDO_TOKEN) != edit.token) return false
        if (!settleQueueUndoEdit()) return false
        checkQueueUndoValidity()
        if (queueUndoEdit !== edit) return false
        val raw = player ?: return false
        val before = edit.before
        val restoredWindow = before.window?.let { QueueWindow.restore(it) }
        val reinsertOnly = !edit.removedCurrent &&
            isQueueUndoSubsequence(edit.after.items, before.items)
        val position = if (edit.removedCurrent) edit.positionMs else
            (if (speakers.active) speakers.positionMs else raw.currentPosition).coerceAtLeast(0L)
        invalidateQueueUndo() // Consume before any callbacks: an inverse is never itself undoable.
        boundedTopUpJob?.cancel()
        boundedTopUpJob = null
        boundedContextWindow = restoredWindow
        boundedEditState = before.edits
        val batch = QueueUndoRestoreBatch(raw, before.items, before.currentIndex)
        queueUndoRestoreBatch = batch
        try {
            if (reinsertOnly) {
                var index = 0
                while (index < before.items.size) {
                    if (index < raw.mediaItemCount && raw.getMediaItemAt(index) === before.items[index]) {
                        index++
                    } else {
                        val start = index
                        val nextHeld = if (index < raw.mediaItemCount) raw.getMediaItemAt(index) else null
                        while (index < before.items.size && before.items[index] !== nextHeld) index++
                        raw.addMediaItems(start, before.items.subList(start, index))
                    }
                }
            } else {
                // Never use the session wrapper's indexed seek: that is a semantic jump.
                raw.setMediaItems(before.items, before.currentIndex, position)
                raw.prepare()
                raw.playWhenReady = !speakers.active && before.playWhenReady
                if (speakers.active &&
                    !speakers.restoreQueueCurrent(raw.currentMediaItem, position, before.playWhenReady)
                ) return false
            }
            // Keep the guard through the queued onEvents batch, not just the setters.
            batch.applying = false
            val settled = withTimeoutOrNull(1_000L) { batch.settled.await(); true } ?: false
            if (!settled) return false
            if (!batch.matches(raw) || player !== raw) return false
            saveQueueSnapshotImmediately(raw)
            partySync?.onLocalIntent()
            return true
        } finally {
            if (queueUndoRestoreBatch === batch) queueUndoRestoreBatch = null
        }
    }

    /**
     * A queue-screen tap on a history row. Outside a party and a bounded
     * context, the row is played again at the playhead (see
     * [QueueCoordinator.replayFromHistory]). A bounded context's cursor follows
     * its CONTEXT rows' source order and a party's queue is the server's, so
     * there it stays the plain backward seek it always was. False means the
     * row could not be found or the caller should fall back to that seek.
     */
    private suspend fun replayFromHistory(args: Bundle): Boolean {
        if (ListenTogether.state.value.controlsLocked || ListenTogether.state.value.inParty) return false
        val before = mediaSession?.player ?: return false
        val requestedIndex = args.getInt(EXTRA_QUEUE_MOVE_INDEX, -1)
        val entryId = args.getString(EXTRA_QUEUE_MOVE_ENTRY)
        val mediaId = args.getString(EXTRA_QUEUE_MOVE_MEDIA)
        val candidates = (0 until before.mediaItemCount).filter { index ->
            val candidate = before.getMediaItemAt(index)
            candidate.mediaId == mediaId && candidate.queueEntryId == entryId
        }
        val originalIndex = if (entryId != null) {
            candidates.singleOrNull() ?: candidates.firstOrNull { it == requestedIndex }
        } else candidates.firstOrNull { it == requestedIndex }
        if (originalIndex == null || originalIndex >= before.currentMediaItemIndex) return false
        val original = before.getMediaItemAt(originalIndex)
        if (boundedContextWindow != null && original.queueTier == QueueTier.CONTEXT) return false
        val contextGeneration = boundedEditState.contextGeneration
        // A standby owns a snapshot of the old running order. Settle it before
        // editing, then reacquire the player in case the handoff adopted it.
        if (!settleQueueUndoEdit() || ListenTogether.state.value.controlsLocked ||
            ListenTogether.state.value.inParty || boundedEditState.contextGeneration != contextGeneration
        ) return false
        val activePlayer = liveSessionPlayer() ?: return false
        val from = (0 until activePlayer.mediaItemCount)
            .filter { activePlayer.getMediaItemAt(it) === original }.singleOrNull() ?: return false
        if (!activePlayer.replayFromHistory(from)) return false
        player?.let(::saveQueueSnapshotImmediately)
        return true
    }

    private suspend fun moveQueueEntryToUser(args: Bundle): Boolean {
        if (ListenTogether.state.value.controlsLocked) return false
        val before = mediaSession?.player ?: return false
        val requestedIndex = args.getInt(EXTRA_QUEUE_MOVE_INDEX, -1)
        val entryId = args.getString(EXTRA_QUEUE_MOVE_ENTRY)
        val mediaId = args.getString(EXTRA_QUEUE_MOVE_MEDIA)
        val candidates = (0 until before.mediaItemCount).filter { index ->
            val candidate = before.getMediaItemAt(index)
            candidate.mediaId == mediaId && candidate.queueEntryId == entryId
        }
        val originalIndex = if (entryId != null) {
            candidates.singleOrNull() ?: candidates.firstOrNull { it == requestedIndex }
        } else candidates.firstOrNull { it == requestedIndex }
        if (originalIndex == null || originalIndex == before.currentMediaItemIndex) return false
        val original = before.getMediaItemAt(originalIndex)
        val wasHistory = originalIndex < before.currentMediaItemIndex
        val contextGeneration = boundedEditState.contextGeneration
        val partyCode = ListenTogether.state.value.code
        // A standby owns a snapshot of the old running order. Settle it before
        // editing, then reacquire the player in case the handoff adopted it.
        if (!settleQueueUndoEdit() || ListenTogether.state.value.controlsLocked ||
            ListenTogether.state.value.code != partyCode || boundedEditState.contextGeneration != contextGeneration
        ) return false
        val activePlayer = mediaSession?.player ?: return false
        val from = (0 until activePlayer.mediaItemCount)
            .filter { activePlayer.getMediaItemAt(it) === original }.singleOrNull() ?: return false
        if (from == activePlayer.currentMediaItemIndex ||
            (from < activePlayer.currentMediaItemIndex) != wasHistory
        ) return false
        val item = activePlayer.getMediaItemAt(from)
        val timeline = (0 until activePlayer.mediaItemCount).map { activePlayer.getMediaItemAt(it).toSong() }
        val insertion = QueueCoordinator.findUserQueueInsertionIndex(
            timeline = timeline,
            currentIndex = activePlayer.currentMediaItemIndex,
            isNext = AppSettings.swipeToPlayNext.value,
        )
        val target = if (from < insertion) insertion - 1 else insertion
        if (item.queueTier == QueueTier.USER_QUEUE && from == target) return false
        val window = boundedContextWindow
        if (!wasHistory && item.queueTier == QueueTier.CONTEXT && window != null &&
            !ListenTogether.state.value.inParty
        ) {
            if (boundedContextToken == null ||
                boundedContextRegistry.snapshot()?.contextToken != boundedContextToken
            ) return false
            val canonicalIndex = item.canonicalIndex ?: return false
            val cycleId = item.contextCycleId ?: return false
            // The canonical index identifies this source occurrence, even when
            // other source positions have the same media id. Filtering this
            // cycle prevents refill/refresh from recreating the promoted row.
            val excluded = window.snapshot().excludedEntries
            val lastPlannedOccurrence = cycleId > window.cycleId &&
                (0 until window.canonicalSize).none { index ->
                    index != canonicalIndex && QueueWindowEntry(index, cycleId) !in excluded
                }
            // Materialization and commit admit only the immediately following
            // cycle. Retain its last source occurrence rather than strand refill;
            // the move still succeeds, so this one occurrence can appear twice.
            if (!lastPlannedOccurrence &&
                !window.exclude(QueueWindowEntry(canonicalIndex, cycleId))
            ) return false
        }
        // This is the session's native player, not a controller round-trip through
        // resolveMediaItems: retain canonical metadata, URI, and occurrence identity.
        activePlayer.replaceMediaItem(from, QueueShuffle.withQueueMetadata(item, newTier = QueueTier.USER_QUEUE))
        if (from != target) activePlayer.moveMediaItem(from, target)
        if (from == target) {
            val entryId = item.queueEntryId
            if (entryId != null) {
                mediaSession?.let { session ->
                    val extras = Bundle(session.sessionExtras)
                    val revision = extras.getLong(EXTRA_QUEUE_REFRESH_REVISION, 0L) + 1L
                    extras.putLong(EXTRA_QUEUE_REFRESH_REVISION, revision)
                    extras.putString(EXTRA_QUEUE_REFRESH_ENTRY_ID, entryId)
                    extras.putString(EXTRA_QUEUE_REFRESH_MEDIA_ID, item.mediaId)
                    extras.putString(EXTRA_QUEUE_REFRESH_TIER, QueueTier.USER_QUEUE.name)
                    session.setSessionExtras(extras)
                }
            }
        }
        // Retiering the first context row can leave its index unchanged; that
        // still counts as an explicit queue edit for a listening party.
        partySync?.onLocalIntent()
        player?.let(::saveQueueSnapshotImmediately)
        return true
    }

    private fun toggleShuffleFromSession() {
        if (ListenTogether.state.value.controlsLocked) {
            reportPartyLocked()
            return
        }
        crossfade?.cancelAutoMixVisual()
        val window = boundedContextWindow
        if (window != null && !ListenTogether.state.value.inParty) {
            val target = !(boundedEditState.desiredShuffle ?: window.isShuffleEnabled)
            boundedEditState = BoundedQueueEdits.requestShuffle(
                boundedEditState,
                desiredShuffle = target,
            )
            TrackLog.d(
                "BitChord",
                "cmd: shuffle ${if (target) "on" else "off"} from notification",
                about = player?.currentMediaItem?.mediaId,
            )
            if (crossfade?.isTransitioning() != true) applyDeferredBoundedQueueEdit()
            return
        }
        // A party's queue is the server's, not the album last played here.
        // A stale canonical order would let turning shuffle off splice that
        // album back in whenever the party plays one of its tracks.
        if (ListenTogether.state.value.inParty) QueueShuffle.clearCanonicalContext()
        player?.let(QueueShuffle::toggle)
        refreshCustomLayouts()
    }

    /**
     * Latest desired shuffle state wins. Nothing logical is mutated until the
     * actual crossfade settlement callback; thus the outgoing and standby
     * queues cannot be based on different generations of the logical order.
     */
    private fun applyDeferredBoundedQueueEdit() {
        val exoPlayer = player ?: return
        val window = boundedContextWindow ?: return
        if (ListenTogether.state.value.inParty || crossfade?.isTransitioning() == true) return
        val settlement = BoundedQueueEdits.settle(
            state = boundedEditState,
            settledGeneration = boundedEditState.contextGeneration,
        )
        val edit = settlement.edit ?: return
        boundedEditState = settlement.state
        boundedContextAnchor(exoPlayer)?.let { anchor ->
            if (window.currentCanonicalIndex != anchor) window.jumpTo(anchor)
        }
        if (edit.desiredShuffle != null) {
            window.setShuffle(edit.desiredShuffle, shuffleSeed = Random.nextLong())
            QueueShuffle.setEnabled(edit.desiredShuffle)
            AppSettings.setShuffleEnabled(edit.desiredShuffle)
            replaceBoundedUpcoming(exoPlayer, window)
        }
        if (edit.refresh) replaceBoundedUpcoming(exoPlayer, window)
        if (edit.topUp) {
            applyBoundedContextTopUp()
        }
        refreshCustomLayouts()
    }

    /** Replace only the bounded upcoming tail, retaining current/history and tiers. */
    private fun replaceBoundedUpcoming(exoPlayer: ExoPlayer, window: QueueWindow) {
        val snapshot = boundedContextRegistry.snapshot() ?: return
        if (snapshot.contextToken != boundedContextToken) return
        window.extendTo(snapshot.songs.size)
        val from = exoPlayer.currentMediaItemIndex + 1
        if (from < 0) return
        val existing = (from until exoPlayer.mediaItemCount).map(exoPlayer::getMediaItemAt)
        val users = existing.filter { it.queueTier == QueueTier.USER_QUEUE }
        val autoplay = existing.filter { it.queueTier == QueueTier.AUTOPLAY }
        val existingContext = existing.filter { it.queueTier == QueueTier.CONTEXT }
            .associateBy { QueueWindowEntry(it.canonicalIndex ?: -1, it.contextCycleId ?: window.cycleId) }
        val context = BoundedQueuePlanner.physicalUpcoming(
            window = window,
            repeatAll = exoPlayer.repeatMode == Player.REPEAT_MODE_ALL &&
                BoundedQueuePlanner.canRepeat(snapshot.continuationState),
        ).map { entry ->
            existingContext[entry] ?: boundedMediaItem(
                snapshot.songs[entry.canonicalIndex], entry.canonicalIndex, entry.cycleId,
            )
        }
        QueueShuffle.replaceChanged(exoPlayer, from, exoPlayer.mediaItemCount, users + context + autoplay)
    }

    /**
     * Installs the first bounded window for an album/playlist request.  The
     * complete list stays in [boundedContextRegistry]; only the bounded plan is
     * converted to Media3 items.  This command is intentionally handled by the
     * service so the physical edit uses the raw ExoPlayer and never trips the
     * PartySync user-intent path.
     */
    private fun startBoundedContext(args: Bundle) {
        val requestToken = args.getString(EXTRA_BOUNDED_CONTEXT_SONGS) ?: return
        val request = BoundedContextRequests.take(requestToken) ?: return
        val result = prepareBoundedContext(request) ?: return
        val exoPlayer = player ?: return
        crossfade?.cancelAutoMixVisual()
        exoPlayer.setMediaItems(result.mediaItems, result.startIndex, result.startPositionMs)
        saveBoundedContextSnapshot(exoPlayer)
        exoPlayer.prepare()
        exoPlayer.play()
        scheduleUpcomingSongVersions(exoPlayer)
    }

    // Must run on the player/application thread. Does not set the player's queue.
    private fun prepareBoundedContext(
        request: BoundedContextRequests.Request,
    ): MediaSession.MediaItemsWithStartPosition? {
        val exoPlayer = player ?: return null
        if (CastController.state.value.casting || castPlayback.active) {
            request.handoffToken?.let(BoundedContextRequests::discard)
            return null
        }
        BoundedContextPersistence.clearImmediately()
        boundedEditState = BoundedQueueEdits.invalidateContext(boundedEditState)

        val source = request.source
        val requestedSongs = request.songs
            .filterNot { it.isUnresolvedSpotify }
            .map { it.copy(
                queueTier = QueueTier.CONTEXT,
                playbackSource = source.title,
                playbackSourceType = source.type,
                playbackSourceId = source.id,
            ) }
        if (requestedSongs.isEmpty()) return null

        // request.startIndex counts the unfiltered list; each unresolved row dropped
        // before it shifts the tapped song down one.
        val requestedIndex = request.songs.take(request.startIndex.coerceAtLeast(0))
            .count { !it.isUnresolvedSpotify }
            .coerceIn(requestedSongs.indices)
        val selectedKey = requestedSongs[requestedIndex].contextEntryKey()
        val contextToken = "${source.type.name}:${source.id.orEmpty()}:${UUID.randomUUID()}"
        val registered = boundedContextRegistry.register(
            contextToken = contextToken,
            sourceKey = "${source.type.name}:${source.id.orEmpty()}",
            browseId = source.id,
            songs = requestedSongs,
            continuationToken = request.continuationToken,
        )
        val selectedIndex = registered.songs.indexOfFirst { it.contextEntryKey() == selectedKey }
            .takeIf { it >= 0 } ?: 0
        val shuffle = request.shuffle
        // A fresh seed per start: the default one is fixed, which gave the
        // same album the same "shuffled" order every time it was played.
        val window = QueueWindow(registered.songs.size, shuffleSeed = Random.nextLong())
            .startAt(selectedIndex, shuffle)

        boundedContinuationJob?.cancel()
        boundedContextWindow = window
        boundedContextToken = contextToken
        boundedContextSource = source
        boundedContextRequest = request
        BoundedContextRequests.publish(request, registered)

        val currentIndex = exoPlayer.currentMediaItemIndex
        val upcoming = if (currentIndex in 0 until exoPlayer.mediaItemCount) {
            (currentIndex + 1 until exoPlayer.mediaItemCount).map { exoPlayer.getMediaItemAt(it) }
        } else {
            emptyList()
        }
        val userQueue = upcoming.filter { it.queueTier == QueueTier.USER_QUEUE }.map(MediaItem::toSong)
        val repeatAll = exoPlayer.repeatMode == Player.REPEAT_MODE_ALL
        val plan = BoundedQueuePlanner.buildInitialPlan(
            contextSnapshot = registered,
            selectedIndex = selectedIndex,
            queueWindow = window,
            preservedUserQueue = userQueue,
            // A new playlist/album does not inherit the previous queue's
            // recommendations: those would otherwise sit directly after the
            // first window and play before this collection had finished.
            existingAutoplay = emptyList(),
            repeatAll = repeatAll,
        )

        // Off the main thread: this is the one step here that scales with the
        // whole list, and [toMediaItem] stats every downloaded track. Shuffle
        // toggled before it lands reads the player's own rows, then this replaces them.
        boundedCanonicalJob?.cancel()
        QueueShuffle.clearCanonicalContext()
        boundedCanonicalJob = scope.launch(Dispatchers.Default) {
            val canonicalItems = registered.songs.mapIndexed { index, song ->
                val canonical = song.copy(queueEntryId = "context:$contextToken:$index")
                QueueShuffle.withQueueMetadata(
                    canonical.toMediaItem(),
                    newEntryId = canonical.queueEntryId,
                    newCanonicalIndex = index,
                    newTier = QueueTier.CONTEXT,
                )
            }
            if (isActive) QueueShuffle.setCanonicalContext(canonicalItems)
        }

        val items = boundedMediaItems(plan, window)
        val start = plan.history.size
        startBoundedContinuationLoading(contextToken)
        return MediaSession.MediaItemsWithStartPosition(
            ImmutableList.copyOf(items), start.coerceIn(items.indices), 0L,
        )
    }

    /** Clears local bounded state before a non-context queue replaces the player. */
    private fun clearBoundedContext() {
        boundedEditState = BoundedQueueEdits.invalidateContext(boundedEditState)
        boundedContextRequest?.handoffToken?.let(BoundedContextRequests::discard)
        boundedCanonicalJob?.cancel()
        boundedCanonicalJob = null
        boundedContinuationJob?.cancel()
        boundedContinuationJob = null
        boundedTopUpJob?.cancel()
        boundedTopUpJob = null
        boundedContextRegistry.register(
            contextToken = "cleared:${UUID.randomUUID()}",
            sourceKey = "cleared",
            browseId = null,
            songs = emptyList(),
            continuationToken = null,
        )
        BoundedContextPersistence.clearImmediately()
        boundedContextWindow = null
        boundedContextToken = null
        boundedContextSource = null
        boundedContextRequest = null
        QueueShuffle.clearCanonicalContext()
    }

    /** Follows the continuation independently of the detail-page lifecycle. */
    private fun startBoundedContinuationLoading(contextToken: String) {
        boundedContinuationJob?.cancel()
        boundedContinuationJob = scope.launch {
            var failures = 0
            while (isActive && boundedContextToken == contextToken) {
                val request = boundedContextRegistry.claimContinuation(contextToken) ?: return@launch
                val page = withContext(Dispatchers.IO) {
                    YtMusicRepository.moreSongs(request.continuationToken).getOrNull()
                }
                if (page == null) {
                    // fail() leaves the token claimable. A single dropped
                    // request used to end loading for good, leaving both the
                    // queue and the page cut short; retry with backoff, then
                    // hand the walk back to the detail page.
                    boundedContextRegistry.fail(request)
                    if (++failures > BOUNDED_CONTINUATION_RETRIES_MS.size) {
                        boundedContextRequest?.handoffToken?.let(BoundedContextRequests::release)
                        return@launch
                    }
                    delay(BOUNDED_CONTINUATION_RETRIES_MS[failures - 1])
                    continue
                }
                failures = 0
                val source = boundedContextSource
                val songs = page.songs.map { song ->
                    if (source == null) song else song.copy(
                        queueTier = QueueTier.CONTEXT,
                        playbackSource = source.title,
                        playbackSourceType = source.type,
                        playbackSourceId = source.id,
                    )
                }
                val result = boundedContextRegistry.complete(
                    request,
                    ContinuationPage(songs = songs, continuationToken = page.continuation),
                )
                if (result.status != ContinuationResultStatus.COMPLETED) return@launch
            }
        }
    }

    private fun scheduleBoundedContextTopUp() {
        if (player?.let(::isQueueUndoRestoring) == true) return
        if (boundedContextWindow == null || boundedContextToken == null) return
        boundedEditState = BoundedQueueEdits.requestTopUp(boundedEditState)
        if (boundedTopUpJob?.isActive == true) return
        boundedTopUpJob = scope.launch {
            if (ListenTogether.state.value.inParty) return@launch
            if (crossfade?.isTransitioning() == true) {
                return@launch
            }
            applyBoundedContextTopUp()
            boundedEditState = boundedEditState.copy(topUpPending = false)
        }
    }

    private fun applyBoundedContextTopUp() {
        val exoPlayer = player ?: return
        val window = boundedContextWindow ?: return
        val snapshot = boundedContextRegistry.snapshot() ?: return
        if (snapshot.contextToken != boundedContextToken) return
        window.extendTo(snapshot.songs.size, shuffleIntoUpcoming = window.isShuffleEnabled)
        val currentIndex = boundedContextAnchor(exoPlayer) ?: window.currentCanonicalIndex ?: return
        if (window.currentCanonicalIndex != currentIndex) {
            window.jumpTo(currentIndex)
        }
        if (window.isShuffleEnabled) {
            replaceBoundedUpcoming(exoPlayer, window)
            scheduleUpcomingSongVersions(exoPlayer)
            return
        }
        val now = exoPlayer.currentMediaItemIndex
        val afterCurrent = if (now in 0 until exoPlayer.mediaItemCount) {
            (now + 1 until exoPlayer.mediaItemCount).map { exoPlayer.getMediaItemAt(it) }
        } else emptyList()
        val existingEntries = afterCurrent
            .filter { it.queueTier == QueueTier.CONTEXT }
            .mapNotNull { item ->
                val canonicalIndex = QueueShuffle.getCanonicalIndex(item) ?: return@mapNotNull null
                QueueWindowEntry(canonicalIndex, item.contextCycleId ?: window.cycleId)
            }
        val repeatAll = exoPlayer.repeatMode == Player.REPEAT_MODE_ALL &&
            BoundedQueuePlanner.canRepeat(snapshot.continuationState)
        val additions = BoundedQueuePlanner.topUpEntries(
            window = window,
            materialized = existingEntries,
            repeatAll = repeatAll,
        )
        if (additions.isEmpty()) return
        val autoplayIndex = (now + 1 until exoPlayer.mediaItemCount)
            .firstOrNull { exoPlayer.getMediaItemAt(it).queueTier == QueueTier.AUTOPLAY }
            ?: exoPlayer.mediaItemCount
        val items = additions.map { entry ->
            boundedMediaItem(snapshot.songs[entry.canonicalIndex], entry.canonicalIndex, entry.cycleId)
        }
        exoPlayer.addMediaItems(autoplayIndex, items)
        TrackLog.i(
            "BitChord",
            "queue: window +${additions.size} from ${boundedContextSource?.title.orEmpty()} " +
                "(loaded ${existingEntries.size + additions.size} of ${window.canonicalSize})",
        )
        scheduleUpcomingSongVersions(exoPlayer)
    }

    private fun boundedContextAnchor(exoPlayer: ExoPlayer): Int? {
        val current = exoPlayer.currentMediaItem
        if (current?.queueTier == QueueTier.CONTEXT) {
            QueueShuffle.getCanonicalIndex(current)?.let { return it }
        }
        val currentIndex = exoPlayer.currentMediaItemIndex
        for (index in currentIndex - 1 downTo 0) {
            val item = exoPlayer.getMediaItemAt(index)
            if (item.queueTier == QueueTier.CONTEXT) {
                QueueShuffle.getCanonicalIndex(item)?.let { return it }
            }
        }
        return null
    }

    private fun syncBoundedContextCursor(exoPlayer: ExoPlayer, mediaItem: MediaItem?) {
        if (isQueueUndoRestoring(exoPlayer)) return
        val window = boundedContextWindow ?: return
        if (ListenTogether.state.value.inParty) return
        if (mediaItem?.queueTier != QueueTier.CONTEXT) return
        val canonicalIndex = QueueShuffle.getCanonicalIndex(mediaItem) ?: return
        val cycle = mediaItem.contextCycleId
        if (cycle != null) {
            if (!window.commit(QueueWindowEntry(canonicalIndex, cycle))) {
                TrackLog.d(
                    "BitChord",
                    "queue: bounded commit ignored canonical=$canonicalIndex cycle=$cycle " +
                        "active=${window.cycleId}",
                )
            }
        } else if (window.currentCanonicalIndex != canonicalIndex) {
            window.jumpTo(canonicalIndex)
        }
    }

    /** Re-establishes the local bounded projection after PartySync gives up ownership. */
    private fun rebuildBoundedContextAfterParty() {
        val exoPlayer = player ?: return
        val window = boundedContextWindow ?: return
        val snapshot = boundedContextRegistry.snapshot() ?: return
        if (snapshot.contextToken != boundedContextToken) return
        val anchor = boundedContextAnchor(exoPlayer)
        if (anchor == null || anchor !in snapshot.songs.indices) {
            // The party may have replaced the queue with tracks that have no
            // local canonical identity. Preserve that queue rather than reset
            // playback into an unproven bounded reconstruction.
            clearBoundedContext()
            return
        }
        if (window.currentCanonicalIndex != anchor) window.jumpTo(anchor)
        // Shuffle toggled in the party cleared this; the projection needs it back.
        QueueShuffle.setCanonicalContext(
            snapshot.songs.mapIndexed { index, song ->
                val canonical = song.copy(queueEntryId = "context:${snapshot.contextToken}:$index")
                QueueShuffle.withQueueMetadata(
                    canonical.toMediaItem(),
                    newEntryId = canonical.queueEntryId,
                    newCanonicalIndex = index,
                    newTier = QueueTier.CONTEXT,
                )
            },
        )
        boundedEditState = BoundedQueueEdits.requestRefresh(boundedEditState)
        if (crossfade?.isTransitioning() != true) applyDeferredBoundedQueueEdit()
    }

    private fun boundedMediaItems(plan: BoundedContextPlan, window: QueueWindow): List<MediaItem> {
        val canonical = plan.canonicalContext
        val history = plan.history.map { song ->
            boundedMediaItem(song, canonical.indexOfFirst { it.contextEntryKey() == song.contextEntryKey() }, window.cycleId)
        }
        val current = boundedMediaItem(plan.current, plan.currentCanonicalIndex, window.cycleId)
        val user = plan.userQueue.map { it.copy(queueEntryId = it.queueEntryId ?: UUID.randomUUID().toString()).toMediaItem() }
        val context = plan.contextUpcoming.map { entry ->
            boundedMediaItem(canonical[entry.canonicalIndex], entry.canonicalIndex, entry.cycleId)
        }
        val autoplay = plan.autoplay.map { it.copy(queueEntryId = it.queueEntryId ?: UUID.randomUUID().toString()).toMediaItem() }
        return history + listOf(current) + user + context + autoplay
    }

    private fun boundedMediaItem(song: Song, canonicalIndex: Int, cycleId: Long): MediaItem {
        val entry = song.copy(
            queueTier = QueueTier.CONTEXT,
            queueEntryId = "window:${UUID.randomUUID()}",
        )
        return QueueShuffle.withQueueMetadata(
            entry.toMediaItem(),
            newEntryId = entry.queueEntryId,
            newCanonicalIndex = canonicalIndex,
            newTier = QueueTier.CONTEXT,
            newContextCycleId = cycleId,
        )
    }

    /**
     * The song-version decisions (video -> catalogue release), the first-sound
     * hold and the late-version measurement live in [SongVersionController].
     * These delegates keep this service's call sites unchanged.
     */
    private val songVersionController by lazy {
        SongVersionController(
            context = this@PlaybackService,
            scope = scope,
            currentPlayer = { player },
            currentAudibleMediaId = { audibleMediaId },
            setSwappingMediaId = { swappingMediaId = it },
            onVersionInstalled = {
                loadLyricsForCurrentTrack()
                loadSkipSegmentsForCurrentTrack()
            },
            lateVersionRefusal = ::lateVersionRefusal,
            swapAudibleToVersion = ::lateSwapToVersion,
        )
    }

    /** The live answer to [LateVersionSwapPolicy.refusal] for this service. */
    private fun lateVersionRefusal(
        exoPlayer: ExoPlayer,
        mediaId: String,
        video: Song,
        version: Song,
        audible: Boolean,
    ): LateVersionSwapPolicy.Refusal? = LateVersionSwapPolicy.refusal(
        musicOnly = MusicOnlyPlayback.isActive(),
        inParty = ListenTogether.state.value.inParty,
        casting = CastController.state.value.casting || castPlayback.active,
        listenerKeptVideo = MusicOnlyPlayback.showsPicture(mediaId),
        listenerChoseOriginal = OriginalVersion.isPinned(mediaId),
        rowStillCurrent = player === exoPlayer && exoPlayer.currentMediaItem?.mediaId == mediaId,
        isSongVersion = SongVersionPolicy.isSongVersionOf(video, version),
        videoPositionMs = exoPlayer.currentPosition,
        videoDurationMs = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L },
        audible = audible,
        sameUpload = version.videoId == mediaId,
        smartAlignment = AppSettings.smartVersionAlignment.value,
        lowPower = AppSettings.lowPower.value,
        mapped = officialTimeMap(exoPlayer, mediaId, version) != null, // [KO] version-map
    )

    /**
     * YouTube's own time map from [sourceId] (the row [exoPlayer] is playing)
     * to [target], when [VersionSwapMap.usable] trusts it against both
     * lengths; null means the swap measures (or refuses) as before.
     */
    private fun officialTimeMap(exoPlayer: ExoPlayer, sourceId: String, target: Song): VersionTimeMap? =
        VersionSwapMap.usable(
            YtMusicRepository.versionTimeMap(sourceId, target.videoId),
            sourceDurationMs = exoPlayer.duration.takeIf {
                it != C.TIME_UNSET && it > 0L && exoPlayer.currentMediaItem?.mediaId == sourceId
            },
            targetDurationMs = target.durationMillis(),
        )

    /** The late handover's own measuring pass, and the (video, version) pair it is for. */
    private var lateHandoverJob: Job? = null
    private var lateHandoverFor: Pair<String, String>? = null

    /** True once [lateHandoverJob] has handed off to the fade, which [cancelLateHandover] leaves alone. */
    private var lateHandoverSwapping = false

    /**
     * Hands an audible music video over to the song version that was found
     * only after it started — see [LateVersionSwapPolicy].
     *
     * Two steps, so the shared swap machinery is held only for seconds:
     * 1. measure the alignment here, on its own job, without touching
     *    [versionSwapJob], [swappingMediaId] or the standby player — Automix,
     *    the lossless swap and music-only conversion run normally meanwhile;
     * 2. with a trusted offset in the aligner's cache, re-check everything
     *    against the live player and run [smoothSwapCurrentTrackVersion],
     *    which finds the offset cached and re-checks again at every step.
     *
     * Returns the job that ends when the handover is done, refused or
     * cancelled (null when none started); the caller measures the video's
     * lyrics after it, so the two decodes do not fight over the gate.
     */
    private fun lateSwapToVersion(
        exoPlayer: ExoPlayer,
        mediaId: String,
        video: Song,
        version: Song,
    ): Job? {
        val pair = mediaId to version.videoId
        // The late lookup, the post-audio retry and music-only's own late
        // answer can all answer for one row, even with different releases.
        // The first pass keeps going: restarting it threw a half-done
        // measurement away.
        if (lateHandoverFor?.first == mediaId && lateHandoverJob?.isActive == true) {
            if (lateHandoverFor != pair) {
                TrackLog.d(
                    "BitChord",
                    "song version: $mediaId -> ${version.videoId} late swap folded into " +
                        "the running one for ${lateHandoverFor?.second}",
                    about = mediaId,
                )
            }
            return lateHandoverJob
        }
        if (lateHandoverFor == pair && versionSwapJob?.isActive == true && swappingMediaId == version.videoId) {
            return versionSwapJob
        }
        val item = exoPlayer.currentMediaItem?.takeIf { it.mediaId == mediaId } ?: return null
        val row = LateHandoverRow.of(item)
        // The whole pass — both heads and both decodes — must end before the
        // playhead passes the measured opening, where the handover would be
        // refused anyway. Measured from here, not per step: the 20 s + 30 s
        // design bound was per step and the decodes ignored it, so passes ran
        // 36-328 s (round-score 9).
        val budgetMs = LateVersionSwapPolicy.passBudgetMs(
            exoPlayer.currentPosition,
            exoPlayer.playbackParameters.speed,
        )
        val replacement = QueueShuffle.withQueueMetadata(
            version.asMusicOnlyOf(video).toMediaItem(),
            newCanonicalIndex = item.canonicalIndex,
            newContextCycleId = item.contextCycleId,
        )
        // [KO] version-map: YouTube's own map needs no measuring pass.
        val map = officialTimeMap(exoPlayer, mediaId, replacement.toSong())
        TrackLog.i(
            "BitChord",
            "song version: $mediaId -> ${version.videoId} late swap starting at mv=${exoPlayer.currentPosition}ms " +
                (if (map != null) "via=map" else "budget=${budgetMs}ms"),
            about = mediaId,
        )
        val handover = LateHandover(exoPlayer, row, video, version)
        cancelLateHandover("another row's late version")
        lateHandoverFor = pair
        lateHandoverSwapping = false
        lateHandoverJob = scope.launch(Dispatchers.Main) {
            val source = item.toSong()
            val target = replacement.toSong()
            var measuredInTime = true
            if (map == null &&
                !VersionAudioAligner.isRejected(source.videoId, target.videoId) &&
                VersionAudioAligner.getCachedOffsetMs(source.videoId, target.videoId) == null
            ) {
                // Screen off too: one bounded pass, only with smart alignment
                // on and low power off — both checked above. The listener in a
                // pocket is the one who would otherwise hear the MV for the
                // whole song.
                val measuring = measureVersionAlignmentAsync(
                    source,
                    target,
                    ignoreScreen = true,
                    measureTimeoutMs = budgetMs,
                )
                try {
                    measuredInTime = withTimeoutOrNull(budgetMs) {
                        measuring.await()
                        true
                    } == true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    TrackLog.w("BitChord", "late swap alignment failed: ${failure.message}", about = mediaId)
                } finally {
                    // The pass lives on the service scope so concurrent askers
                    // fold into it; nobody else asks with the screen rule off,
                    // so the one that stops waiting here stops the decode too.
                    if (!measuring.isCompleted) measuring.cancel()
                }
            }
            val confidence = VersionAudioAligner.getConfidence(source.videoId, target.videoId)
            val trusted = VersionAudioAligner.getCachedOffsetMs(source.videoId, target.videoId)
                .takeUnless { VersionAudioAligner.isRejected(source.videoId, target.videoId) }
            if (map == null && trusted == null) {
                val reason = when {
                    confidence != null && !VersionSwapPolicy.shouldSwap(confidence) ->
                        "recordings do not match conf=$confidence"
                    !measuredInTime ->
                        "${LateVersionSwapPolicy.Refusal.NOT_MEASURED.reason} within ${budgetMs}ms"
                    else -> LateVersionSwapPolicy.Refusal.NOT_MEASURED.reason
                }
                logLateHandoverRefused(handover, reason)
                return@launch
            }
            val refusal = lateHandoverRefusal(handover)
                ?: songEndRefusal(exoPlayer, trusted ?: 0L, target, map)
                ?: "another swap is running".takeIf {
                    versionSwapJob?.isActive == true || crossfade?.isTransitioning() == true
                }
            if (refusal != null) {
                logLateHandoverRefused(handover, refusal)
                return@launch
            }
            // The same bookkeeping as music-only's own conversion: the player
            // menu's switch back to the video returns to this row.
            YtMusicRepository.rememberVideoVersion(version.videoId, video)
            val before = versionSwapJob
            lateHandoverSwapping = true
            smoothSwapCurrentTrackVersion(replacement, lateHandover = handover)
            // Held until the fade has committed or stopped, so the caller's
            // lyrics measurement follows it; the swap re-checks its own rules
            // and is not cancelled from here.
            versionSwapJob?.takeIf { it !== before }?.join()
        }
        return lateHandoverJob
    }

    /**
     * Why the late handover must stop now, read from the live player: another
     * player, another row (a revert to the original keeps the id but not the
     * URI — see [LateHandoverRow]), or any [LateVersionSwapPolicy] refusal.
     */
    private fun lateHandoverRefusal(handover: LateHandover, withPosition: Boolean = true): String? {
        val activePlayer = player ?: return "player changed"
        if (activePlayer !== handover.player) return "player changed"
        if (!handover.row.matches(activePlayer.currentMediaItem)) return "row changed"
        val refusal = lateVersionRefusal(
            activePlayer,
            handover.row.mediaId,
            handover.video,
            handover.version,
            true,
        ) ?: return null
        // Inside the standby wait and the fade the playhead is not a reason to
        // stop: it was checked once with the trusted offset, and stopping a
        // started fade over it would be the very jump this avoids.
        if (!withPosition && refusal in lateHandoverPositionRefusals) return null
        return refusal.reason
    }

    /** The song's own end, with the video's length standing in when the song's is unknown. */
    private fun songEndRefusal(
        exoPlayer: ExoPlayer,
        offsetMs: Long,
        target: Song,
        /** [KO] version-map: YouTube's own map, used instead of [offsetMs] when present. */
        map: VersionTimeMap? = null,
    ): String? {
        val songMs = target.durationMillis().takeIf { it > 0L }
        if (map != null) {
            val start = VersionSwapMap.positionMs(map, exoPlayer.currentPosition, songMs)
            // An unknown runtime is read off the map's last shared stretch.
            val endMs = songMs ?: map.segments.last().let { it.toStartMs + it.durationMs }
            return LateVersionSwapPolicy.Refusal.NEAR_END.reason.takeIf {
                LateVersionSwapPolicy.mappedSongStartMs(start, endMs) == null
            }
        }
        val songOrVideoMs = songMs
            ?: exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L }?.plus(offsetMs)
        return LateVersionSwapPolicy.Refusal.NEAR_END.reason.takeIf {
            LateVersionSwapPolicy.songStartMs(exoPlayer.currentPosition, offsetMs, songOrVideoMs) == null
        }
    }

    /**
     * Stops a late handover's measuring pass, and with it the pass's decodes,
     * on the events that make it pointless: the row changed or was skipped,
     * playback paused or stopped, the service is going away. One line says
     * so; before, the next row's handover cancelled it with nothing in the
     * log (round-score 9, 102b). Event-driven: called from player callbacks.
     * The fade itself ([versionSwapJob]) re-checks its own rules and is not
     * touched here.
     */
    private fun cancelLateHandover(reason: String, keepFor: String? = null) {
        val job = lateHandoverJob ?: return
        if (!job.isActive || lateHandoverSwapping) return
        val (videoId, versionId) = lateHandoverFor ?: return
        if (keepFor != null && keepFor == videoId) return
        TrackLog.i(
            "BitChord",
            "song version: $videoId -> $versionId late swap cancelled ($reason)",
            about = videoId,
        )
        job.cancel()
    }

    private fun logLateHandoverRefused(handover: LateHandover, reason: String) {
        TrackLog.i(
            "BitChord",
            "song version: ${handover.row.mediaId} -> ${handover.version.videoId} late swap refused ($reason)",
            about = handover.row.mediaId,
        )
    }

    /**
     * True (after logging why) when the late handover must stop at this step.
     * A manual swap passes null and is never stopped by it.
     */
    private fun lateHandoverStops(handover: LateHandover?): Boolean {
        if (handover == null) return false
        val reason = lateHandoverRefusal(handover, withPosition = false) ?: return false
        logLateHandoverRefused(handover, reason)
        return true
    }

    /**
     * What [smoothSwapCurrentTrackVersion] needs for a late automatic
     * handover: the listener did not ask for it, so a trusted alignment is
     * required, the exact row is re-checked at every step, and every refusal
     * leaves the video playing as it is.
     */
    private class LateHandover(
        val player: ExoPlayer,
        val row: LateHandoverRow,
        val video: Song,
        val version: Song,
    ) {
        val videoId: String get() = row.mediaId
    }

    private val lateHandoverPositionRefusals = setOf(
        LateVersionSwapPolicy.Refusal.PAST_MEASURED_OPENING,
        LateVersionSwapPolicy.Refusal.NEAR_END,
    )

    private fun scheduleUpcomingSongVersions(exoPlayer: ExoPlayer) =
        songVersionController.scheduleUpcomingSongVersions(exoPlayer)

    private fun resolveSongVersionBeforeAudio(
        exoPlayer: ExoPlayer,
        mediaItem: MediaItem?,
        alreadyAudible: Boolean,
        userAsked: Boolean,
    ) = songVersionController.resolveSongVersionBeforeAudio(
        exoPlayer,
        mediaItem,
        alreadyAudible,
        userAsked,
    )

    private fun streamLongDownloadedSong(
        exoPlayer: ExoPlayer,
        mediaId: String,
        song: Song,
        offline: Boolean,
        fileDurationMs: Long?,
    ): Boolean = songVersionController.streamLongDownloadedSong(
        exoPlayer,
        mediaId,
        song,
        offline,
        fileDurationMs,
    )

    private fun toggleAutoplayFromNotification() {
        val party = ListenTogether.state.value
        // A locked guest's toggle would flip their own saved AutoPlay and then be refused
        // by the server; refuse it here, with the host-only notice, before either.
        if (party.controlsLocked) {
            reportPartyLocked()
            return
        }
        val current = autoplayEnabled(party)
        val repeatMode = player?.repeatMode ?: AppSettings.repeatMode.value
        val decision = autoplayToggleResult(
            autoplay = current,
            repeatMode = repeatMode,
            heldAutoplay = AppSettings.autoplayBeforeRepeatAll.value,
        )
        if (decision.autoplay && decision.repeatMode != repeatMode) {
            // Release repeat-all before writing AutoPlay on: the repeat callback
            // may then restore the held value first, and the write below has
            // the last word.
            AppSettings.setRepeatMode(decision.repeatMode)
            player?.repeatMode = decision.repeatMode
        }
        AppSettings.applyAutoplayState(
            value = decision.autoplay,
            beforeRepeatAll = decision.heldAutoplay,
        )
        if (party.inParty) {
            // The party owns this setting while connected. The state frame
            // wakes whichever connected member currently won the supplier
            // election, including after the host has become unreachable.
            ListenTogether.setAutoplay(decision.autoplay)
        }
        if (decision.autoplay) {
            autoplayLoadJob?.cancel()
            autoplayLoadJob = null
            autoplaySeed = null
            AutoplayQueueStatus.clear()
            loadAutoplayForCurrentTrack()
        } else if (!party.inParty) {
            autoplayLoadJob?.cancel()
            autoplayLoadJob = null
            autoplaySeed = null
            AutoplayQueueStatus.clear()
            dropAutoplayTracksFromQueue()
        }
        refreshCustomLayouts()
    }

    /**
     * Adds [songs] to the session's "already suggested" list, once each.
     *
     * The list exists to stop a station re-offering something that has played
     * or been queued, so a second copy of the same video id buys nothing and
     * made it grow every time the top-up was considered for the same track.
     */
    private fun rememberSessionSongs(songs: List<Song>) {
        if (!AppSettings.dontRepeatSuggestions.value) return
        val seen = sessionSongHistory.mapTo(HashSet()) { it.videoId }
        for (song in songs) {
            if (seen.add(song.videoId)) sessionSongHistory += song
        }
    }

    /**
     * Tops the queue back up to [MAX_QUEUED_AUTOPLAY] AutoPlay-suggested tracks
     * ahead of whatever is currently playing. Run on every track change rather
     * than only once the queue runs dry, so a freshly played suggestion is
     * replaced by a new one appended after the ones still waiting instead of
     * everything arriving in one burst at the end of the queue.
     */
    internal fun loadAutoplayForCurrentTrack() {
        val exoPlayer = player
        if (exoPlayer == null) {
            TrackLog.d("BitChord", "autoplay: skip reason=no-player")
            return
        }
        if (isQueueUndoRestoring(exoPlayer)) return
        val party = ListenTogether.state.value
        val current = exoPlayer.currentMediaItem?.toSong()
        if (current == null) {
            TrackLog.d("BitChord", "autoplay: skip reason=no-current-song")
            return
        }
        // Every track after the current one, not just AutoPlay's own tail.
        // Counting only suggestions meant ten were topped back up to ten on
        // every change, so a station was fetched for nearly every track played
        // even when the queue had minutes left. Five tracks ahead is enough
        // that the listener cannot reach the end before the next change, which
        // considers the top-up again.
        val queuedAhead = if (party.inParty) {
            if (partyQueueIndexOf(party.queue, party.playback, current.videoId) >= 0) {
                partyUpcomingAfter(party.queue, party.playback, current.videoId).size
            } else {
                0
            }
        } else {
            (exoPlayer.currentMediaItemIndex + 1 until exoPlayer.mediaItemCount).count()
        }
        val enabled = autoplayEnabled(party)
        val repeatAll = exoPlayer.repeatMode == Player.REPEAT_MODE_ALL
        val repeatOne = exoPlayer.repeatMode == Player.REPEAT_MODE_ONE
        val supplier = if (party.inParty) autoplaySupplierId(party) else null
        if (!autoplayTopUpNeeded(
                enabled = enabled,
                repeatAll = repeatAll,
                queuedAhead = queuedAhead,
                minAhead = if (!party.inParty && videoRadioEnabledFor(current)) {
                    VIDEO_RADIO_MIN_QUEUED_AHEAD
                } else {
                    AUTOPLAY_MIN_QUEUED_AHEAD
                },
            ) ||
            (party.inParty && supplier != party.you?.memberId)
        ) {
            // Named rather than silent: the measured "top-ups that added
            // nothing" were mostly this gate, and an unlogged skip is
            // indistinguishable from a station that failed to answer.
            TrackLog.d(
                "BitChord",
                "autoplay: skip seed=${current.videoId} enabled=$enabled " +
                    "repeat=${if (repeatAll) "all" else if (repeatOne) "one" else "off"} " +
                    "ahead=$queuedAhead supplier=${supplier ?: "-"} " +
                    "you=${party.you?.memberId ?: "-"}",
                about = current.videoId,
            )
            return
        }
        if (boundedContextWindow != null && !boundedAutoplayEligible(exoPlayer)) {
            TrackLog.d(
                "BitChord",
                "autoplay: skip seed=${current.videoId} reason=bounded-context",
                about = current.videoId,
            )
            return
        }
        autoplaySessionIds += current.videoId
        rememberSessionSongs(listOf(current))
        // In a party the server's queue is the one being topped up, and this
        // player's copy of it lags behind by however long reconcile is held off
        // — read from the copy, a batch that had already landed counted as
        // missing and the same station was sent again.
        val queuedAutoplay = partyAutoplayWaiting(party, current.videoId)
            ?: (exoPlayer.currentMediaItemIndex + 1 until exoPlayer.mediaItemCount)
                .count { exoPlayer.getMediaItemAt(it).fromAutoplay }
        val needed = MAX_QUEUED_AUTOPLAY - queuedAutoplay
        if (needed <= 0) {
            TrackLog.d(
                "BitChord",
                "autoplay: skip seed=${current.videoId} reason=tail-full queued=$queuedAutoplay",
                about = current.videoId,
            )
            return
        }
        if (autoplaySeed == current.videoId) {
            TrackLog.d(
                "BitChord",
                "autoplay: skip seed=${current.videoId} reason=same-seed",
                about = current.videoId,
            )
            return
        }
        autoplaySeed = current.videoId
        autoplayLoadJob = scope.launch {
            val generation = ++autoplayRefillGeneration
            var appended = false
            try {
            var remaining = needed
            var emptyRefreshesRemaining = MAX_AUTOPLAY_EMPTY_REFRESHES
            var seedBack = 0 // [KO] autoplay-retry: how far back along the queue the station is seeded
            while (isActive) {
                val activePlayer = player ?: return@launch
                val activeParty = ListenTogether.state.value
                if (!autoplayEnabled(activeParty) ||
                    activePlayer.repeatMode == Player.REPEAT_MODE_ALL ||
                    activePlayer.currentMediaItem?.mediaId != current.videoId ||
                    (activeParty.inParty && autoplaySupplierId(activeParty) != activeParty.you?.memberId)
                ) {
                    TrackLog.d(
                        "BitChord",
                        "autoplay: dropped seed=${current.videoId} now=${activePlayer.currentMediaItem?.mediaId}",
                        about = current.videoId,
                    )
                    return@launch
                }
                val queueSongs = (0 until activePlayer.mediaItemCount)
                    .map { activePlayer.getMediaItemAt(it).toSong() } +
                    activeParty.queue.items.takeIf { activeParty.inParty }.orEmpty().map { it.toSong() }
                val existing = if (AppSettings.dontRepeatSuggestions.value) {
                    queueSongs + sessionSongHistory
                } else {
                    queueSongs
                }
                val result = loadAutoplayTracks(
                    existing = existing,
                    seedSong = (activePlayer.currentMediaItemIndex - seedBack)
                        .takeIf { seedBack > 0 && it in 0 until activePlayer.mediaItemCount }
                        ?.let { activePlayer.getMediaItemAt(it).toSong() } ?: current,
                    limit = remaining,
                    sessionSong = lastCompletedSong,
                    // [KO] P1-4: the whole session only with "don't repeat" on.
                    sessionIds = com.music.bitchord.ko.KoAutoplaySessionExclusion.excludedIds(
                        dontRepeat = AppSettings.dontRepeatSuggestions.value,
                        sessionIds = autoplaySessionIds,
                        currentId = current.videoId,
                    ),
                )
                val resolved = result.getOrElse {
                    TrackLog.w(
                        "BitChord",
                        "notification autoplay failed: ${it.message}",
                        about = current.videoId,
                    )
                    emptyList()
                }
                val latestPlayer = player ?: return@launch
                val latestParty = ListenTogether.state.value
                if (!autoplayEnabled(latestParty) ||
                    latestPlayer.repeatMode == Player.REPEAT_MODE_ALL ||
                    latestPlayer.currentMediaItem?.mediaId != current.videoId ||
                    (latestParty.inParty && autoplaySupplierId(latestParty) != latestParty.you?.memberId)
                ) {
                    return@launch
                }
                // The row only reports a miss after a request really came back
                // with nothing. A network failure is not a zero-song answer,
                // and an earlier miss stops holding as soon as songs arrive.
                if (result.isSuccess && resolved.isEmpty()) {
                    AutoplayQueueStatus.markEmpty(current.videoId)
                } else {
                    AutoplayQueueStatus.clearEmpty(current.videoId)
                }
                if (resolved.isNotEmpty()) {
                    if (latestParty.inParty) {
                        // Do not mutate ExoPlayer directly here. The server's
                        // state broadcast reconciles every device atomically,
                        // including this one, and keeps the AutoPlay section
                        // identical for all listeners.
                        val landed = topUpPartyAutoplay(current.videoId, resolved)
                        if (landed == null) {
                            TrackLog.w(
                                "BitChord",
                                "party did not take AutoPlay's tracks; releasing the seed to retry",
                                about = current.videoId,
                            )
                            // Nothing was queued, so these are still unheard and
                            // must not be written off as already suggested.
                            autoplaySeed = null
                            return@launch
                        }
                        // Only the rows the server actually accepted count as
                        // suggested. The rest are still unheard and may be
                        // offered again on the next top-up.
                        autoplaySessionIds += landed.map { it.videoId }
                        rememberSessionSongs(landed)
                        // The server echo names what is now queued; advance only
                        // onto the item it actually put next.
                        val armed = pendingAutoplayAdvanceFor == current.videoId
                        val partyNext = if (armed) {
                            val now = ListenTogether.state.value
                            partyUpcomingAfter(now.queue, now.playback, current.videoId)
                                .firstOrNull()?.videoId
                        } else {
                            null
                        }
                        if (armed) pendingAutoplayAdvanceTarget = partyNext
                        appended = !armed || partyNext != null
                    } else {
                        // The queue may have changed while the radio request
                        // was out — a station landing behind it is the usual
                        // case — so check against what is queued now, not the
                        // snapshot the batch was picked against.
                        val queuedNow = (0 until latestPlayer.mediaItemCount)
                            .map { latestPlayer.getMediaItemAt(it).toSong() }
                        val room = MAX_QUEUED_AUTOPLAY -
                            (latestPlayer.currentMediaItemIndex + 1 until latestPlayer.mediaItemCount)
                                .count { latestPlayer.getMediaItemAt(it).fromAutoplay }
                        val fresh = resolved
                            .filterNot { song -> queuedNow.any { QueueBuilder.isSameRecording(it, song) } }
                            .take(room.coerceAtLeast(0))
                        if (fresh.isNotEmpty()) {
                            if (pendingAutoplayAdvanceFor == current.videoId) {
                                pendingAutoplayAdvanceTarget = fresh.first().videoId
                            }
                            latestPlayer.addMediaItems(fresh.map { it.toMediaItem() })
                            appended = true
                            autoplaySessionIds += fresh.map { it.videoId }
                            rememberSessionSongs(fresh)
                            TrackLog.i(
                                "BitChord",
                                "queue: autoplay-append n=${fresh.size} at=${latestPlayer.mediaItemCount - fresh.size} " +
                                    "size=${latestPlayer.mediaItemCount} by=autoplay",
                            )
                            scheduleUpcomingSongVersions(latestPlayer)
                        } else {
                            TrackLog.d(
                                "BitChord",
                                "autoplay: nothing new seed=${current.videoId} " +
                                    "resolved=${resolved.size} room=$room",
                                about = current.videoId,
                            )
                        }
                    }
                    return@launch
                }

                // Empty and failed responses used to leave [autoplaySeed]
                // latched to this track, suppressing every later callback and
                // leaving AutoPlay visibly on with no queue. While the current
                // item is genuinely the end of the queue, make a delayed fresh
                // request. Keep it bounded: a radio with no usable unique songs
                // must not turn into a permanent background polling loop.
                val at = latestPlayer.currentMediaItemIndex
                if (at < 0 || at != latestPlayer.mediaItemCount - 1) {
                    TrackLog.d(
                        "BitChord",
                        "autoplay: empty seed=${current.videoId} at=$at " +
                            "size=${latestPlayer.mediaItemCount} retry=later",
                        about = current.videoId,
                    )
                    return@launch
                }
                if (emptyRefreshesRemaining <= 0) {
                    // [KO] autoplay-retry: this song's station is empty; seed
                    // from an earlier song before giving up (upstream seedBack).
                    val back = autoplayNextSeedBack(at, seedBack, latestParty.inParty)
                    if (back != null) {
                        seedBack = back
                        TrackLog.d(
                            "BitChord",
                            "autoplay: empty seed=${current.videoId} retry=seed-back $back",
                            about = current.videoId,
                        )
                        delay(AUTOPLAY_EMPTY_REFRESH_DELAY_MS)
                        remaining = MAX_QUEUED_AUTOPLAY
                        continue
                    }
                    // The retries are spent; release the latch so the next
                    // event (a queue edit, pause/resume, or a terminal
                    // continuation) can ask again instead of stopping forever
                    // at "same-seed". Only the newest load may clear a seed.
                    if (generation == autoplayRefillGeneration) {
                        autoplaySeed = autoplaySeedAfterExhaustedRetries(
                            seed = autoplaySeed,
                            currentVideoId = current.videoId,
                            retriesRemaining = emptyRefreshesRemaining,
                        )
                    }
                    TrackLog.d(
                        "BitChord",
                        "autoplay: empty seed=${current.videoId} retry=exhausted",
                        about = current.videoId,
                    )
                    return@launch
                }
                emptyRefreshesRemaining--
                delay(AUTOPLAY_EMPTY_REFRESH_DELAY_MS)
                remaining = MAX_QUEUED_AUTOPLAY
            }
            } finally {
                // A refill that appended nothing must not leave the failed
                // track armed: any later queue edit would then look like the
                // promised next item. Only the newest load may disarm it, so
                // a cancelled one cannot clear a fresh refill's marker.
                if (!appended &&
                    generation == autoplayRefillGeneration &&
                    pendingAutoplayAdvanceFor == current.videoId
                ) {
                    pendingAutoplayAdvanceFor = null
                    pendingAutoplayAdvanceTarget = null
                }
            }
        }
    }

    /**
     * How many AutoPlay tracks the party already has waiting after [videoId],
     * or null outside a party or while its queue does not hold that track yet.
     */
    private fun partyAutoplayWaiting(party: ListenTogether.State, videoId: String): Int? {
        if (!party.inParty) return null
        if (partyQueueIndexOf(party.queue, party.playback, videoId) < 0) return null
        return partyUpcomingAfter(party.queue, party.playback, videoId).count { it.fromAutoplay }
    }

    /** One party top-up at a time; see [topUpPartyAutoplay]. */
    private val partyAutoplayLock = Mutex()

    /**
     * Sends [suggestions] to the party and waits for them to come back.
     *
     * A control is a request, not a write, and the server does refuse these: a
     * queue already at its upcoming limit, or a party locked to a host this
     * device is not. The refusal comes back on a frame nothing here is waiting
     * for, so the party's own copy of the queue is the only confirmation — and
     * what this returns.
     *
     * Serialised, and the send-and-wait not cancellable, because a track change
     * cancels the load in flight and starts another: the second used to read
     * the party before the first batch had echoed, find nothing waiting, and
     * send the same station again — every suggestion twice, on every device.
     * Holding the lock until the echo means the next top-up reads a queue that
     * already has these in it, and filters against it.
     *
     * Returns the rows the server actually accepted, or null when the echo
     * never came. The party queue keeps its history, so an id that was played
     * earlier is already present: the confirmation has to be a *new*
     * occurrence, or a refused add looked accepted and its rows were written
     * off as suggested forever.
     */
    private suspend fun topUpPartyAutoplay(
        currentId: String,
        suggestions: List<Song>,
    ): List<Song>? = partyAutoplayLock.withLock {
        withContext(NonCancellable) {
            val party = ListenTogether.state.value
            val waiting = partyUpcomingAfter(party.queue, party.playback, currentId)
            val waitingIds = waiting.mapTo(HashSet()) { it.videoId }
            val fresh = autoplayTopUpSelection(
                suggestions = suggestions,
                waitingIds = waitingIds,
                waitingAutoplay = waiting.count { it.fromAutoplay },
                maxAutoplay = MAX_QUEUED_AUTOPLAY,
            )
            if (fresh.isEmpty()) return@withContext emptyList<Song>()
            val before = party.queue.items
            // Not sent (no live socket) is not a request waiting on an
            // echo: report failure at once rather than spending the whole
            // echo timeout on a control that never left this device.
            if (!ListenTogether.queueAdd(fresh.map { it.toPartyTrack(0L) })) {
                return@withContext null
            }
            val added = fresh.first().videoId
            val echoed = withTimeoutOrNull(PARTY_QUEUE_ECHO_TIMEOUT_MS) {
                ListenTogether.state.first { state ->
                    partyTopUpEchoed(before, added, state.queue.items)
                }
            }
            if (echoed == null) return@withContext null
            // The server truncates the batch to the party's remaining slots, so
            // only the rows whose occurrences actually appear are queued. Report
            // that subset: the caller writes off exactly these as suggested and
            // may retry the rows the server refused.
            val landedIds = partyTopUpLanded(
                before = before,
                suggestions = fresh.map { it.videoId },
                after = echoed.queue.items,
            )
            val pools = fresh.groupByTo(HashMap()) { it.videoId }
                .mapValuesTo(HashMap()) { it.value.toMutableList() }
            landedIds.mapNotNull { id -> pools[id]?.removeFirstOrNull() }
        }
    }

    /** AutoPlay tracks ahead of the current one as of the last queue edit. */
    private var autoplayAheadSeen = 0

    /** Re-arms AutoPlay when an external queue edit empties or shrinks its tail. */
    private fun refreshAutoplayIfQueueEmpty() {
        val exoPlayer = player ?: return
        if (isQueueUndoRestoring(exoPlayer)) return
        val aheadNow = (exoPlayer.currentMediaItemIndex + 1 until exoPlayer.mediaItemCount)
            .count { exoPlayer.getMediaItemAt(it).fromAutoplay }
        // Removing some of AutoPlay's tracks leaves a non-empty tail, which the
        // empty-tail check below misses; a shrunken tail needs topping up too.
        val tailShrank = aheadNow < autoplayAheadSeen
        autoplayAheadSeen = aheadNow
        if (!autoplayQueueNeedsRefresh(
                enabled = autoplayEnabled(ListenTogether.state.value),
                repeatAll = exoPlayer.repeatMode == Player.REPEAT_MODE_ALL,
                currentIndex = exoPlayer.currentMediaItemIndex,
                itemCount = exoPlayer.mediaItemCount,
                loadInProgress = autoplayLoadJob?.isActive == true,
            ) && !(tailShrank && aheadNow < MAX_QUEUED_AUTOPLAY &&
                autoplayEnabled(ListenTogether.state.value) &&
                exoPlayer.repeatMode != Player.REPEAT_MODE_ALL &&
                autoplayLoadJob?.isActive != true)
        ) {
            return
        }
        autoplayLoadJob = null
        autoplaySeed = null
        AutoplayQueueStatus.clear()
        loadAutoplayForCurrentTrack()
    }

    internal fun boundedAutoplayEligible(exoPlayer: ExoPlayer): Boolean {
        val window = boundedContextWindow ?: return true
        val snapshot = boundedContextRegistry.snapshot() ?: return false
        if (snapshot.contextToken != boundedContextToken) return false
        boundedContextAnchor(exoPlayer)?.let { anchor ->
            if (window.currentCanonicalIndex != anchor) window.jumpTo(anchor)
        }
        return BoundedQueuePlanner.autoplayEligible(
            window = window,
            continuationState = snapshot.continuationState,
            repeatAll = exoPlayer.repeatMode == Player.REPEAT_MODE_ALL,
        )
    }

    /** @see autoplayEnabledFor — shared with the player, which draws the toggle. */
    internal fun autoplayEnabled(party: ListenTogether.State): Boolean =
        autoplayEnabledFor(party, AppSettings.autoplay.value)

    /**
     * Takes back what AutoPlay queued and hasn't played yet — what switching
     * AutoPlay off means for a queue it has already been extending. Removed
     * from the bottom up so the indexes ahead of each removal still hold, and
     * handed back in queue order for the one caller that intends to put them
     * in again.
     */
    private fun dropAutoplayTracksFromQueue(): List<MediaItem> {
        val exoPlayer = player ?: return emptyList()
        val dropped = mutableListOf<MediaItem>()
        for (index in exoPlayer.mediaItemCount - 1 downTo exoPlayer.currentMediaItemIndex + 1) {
            val item = exoPlayer.getMediaItemAt(index)
            if (!item.fromAutoplay) continue
            dropped += item
            exoPlayer.removeMediaItem(index)
        }
        return dropped.reversed()
    }

    private fun toggleFavoriteFromNotification(videoId: String) {
        favoriteActionJob?.cancel()
        val previous = sessionFavoriteStatus(videoId)
        val target = if (previous == LikeStatus.LIKE) {
            LikeStatus.INDIFFERENT
        } else {
            LikeStatus.LIKE
        }

        // Match the player UI: update both surfaces immediately, then reconcile
        // the optimistic state with YouTube in the background.
        LikeState.set(videoId, target)
        com.music.bitchord.connect.LanConnect.announceLike(videoId, target)
        refreshCustomLayouts()
        favoriteActionJob = scope.launch {
            YtMusicRepository.rate(videoId, target)
                .onSuccess {
                    // The listener's decision, now that YouTube accepted it —
                    // the optimistic like and its rollback are UI, not taste.
                    TasteSignals.onRated(
                        videoId,
                        player?.currentMediaItem?.takeIf { it.mediaId == videoId }?.toSong(),
                        target,
                    )
                    if (target == LikeStatus.LIKE) {
                        val playing = player?.currentMediaItem
                            ?.takeIf { it.mediaId == videoId }
                            ?.toSong()
                        com.music.bitchord.download.LikedAutoDownload.onLiked(videoId, playing)
                    } else if (previous == LikeStatus.LIKE) {
                        com.music.bitchord.download.LikedAutoDownload.onUnliked(videoId)
                    }
                }
                .onFailure {
                    LikeState.set(videoId, previous)
                    com.music.bitchord.connect.LanConnect.announceLike(videoId, previous)
                    refreshCustomLayouts()
                    TrackLog.w("BitChord", "notification favorite failed: ${it.message}", about = videoId)
                }
        }
    }

    /**
     * Both players, built identically. Only [ownsSession] differs, and only at
     * construction — it moves at every handoff, see [setSessionOwner].
     *
     * They share the media source factory, so whichever one is arming reads from
     * the same on-disk cache the other is playing out of rather than
     * re-resolving a stream URL for audio that is already local.
     */
    private fun buildPlayer(
        spatial: SpatialAudioProcessor,
        equalizer: EqualizerProcessor,
        filter: TransitionFilterProcessor,
        loudness: LoudnessProcessor,
        karaoke: KaraokeProcessor,
        ownsSession: Boolean,
    ): ExoPlayer = ExoPlayer.Builder(this)
        .setRenderersFactory(silenceSkippingRenderers(spatial, equalizer, filter, loudness, karaoke))
        .setMediaSourceFactory(requireNotNull(mediaSourceFactory))
        .setLoadControl(farBufferingLoadControl())
        .setAudioAttributes(AUDIO_ATTRIBUTES, /* handleAudioFocus = */ ownsSession)
        .setHandleAudioBecomingNoisy(ownsSession)
        // Keeps the CPU awake while this player is playing. Normal output gets
        // that from Android's audio server, but direct USB and AAudio exclusive
        // feed the DAC from this process, and without it a screen-off phone
        // suspends mid-track and the stream underruns.
        .setWakeMode(C.WAKE_MODE_LOCAL)
        // Back restarts the track once you're this far into it; only a
        // press before that steps to the previous one.
        .setMaxSeekToPreviousPositionMs(BACK_RESTARTS_AFTER_MS)
        .build()
        .also { it.addAnalyticsListener(DecoderTrackingListener(if (ownsSession) "player-a" else "player-b")) }

    /**
     * Reports each renderer decoder's life to [DecoderMonitor].
     *
     * Separate from [formatListener], which only ever rides the session player:
     * the standby and the silent audition have decoders too, and those are
     * precisely the ones that run beside playback without being heard.
     */
    private class DecoderTrackingListener(
        private val playerLabel: String,
    ) : AnalyticsListener {
        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            DecoderMonitor.start("$playerLabel:$decoderName")
        }

        override fun onAudioDecoderReleased(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
        ) {
            DecoderMonitor.stop("$playerLabel:$decoderName")
        }
    }

    /**
     * Moves the session onto the player the crossfade has just started the
     * incoming track on. This is the whole of the handoff: no seek, no
     * re-buffer, and no audio rendered twice.
     *
     * Order matters in one place — focus is released on the outgoing player
     * *before* the incoming one asks for it, so the app never holds two focus
     * requests at once and never briefly holds none.
     */
    private fun adoptPlayer(outgoing: ExoPlayer, incoming: ExoPlayer) {
        setSessionOwner(outgoing, owns = false)
        setSessionOwner(incoming, owns = true)

        outgoing.removeListener(playbackListener)
        outgoing.removeAnalyticsListener(formatListener)
        // The fields move before the listeners are attached, so anything the
        // first callback reads already describes the new arrangement.
        player = incoming
        spare = outgoing
        val heldFilter = activeFilter
        activeFilter = spareFilter
        spareFilter = heldFilter
        incoming.addListener(playbackListener)
        incoming.addAnalyticsListener(formatListener)
        adoptFormatOf(incoming)

        switchSessionPlayer(incoming, requireNotNull(crossfade))

        // The queue moving on used to arrive here as an item transition on the
        // one player that owned the queue. It cannot any more — the incoming
        // track started as its own player's *first* item, which fires on a
        // player nothing was listening to yet — so the bookkeeping that hung off
        // that callback is driven explicitly instead. Without this the crossfade
        // would silently stop scrobbling, stop writing history, stop honouring
        // "sleep after this song" and stop reading ahead.
        onTrackBecameCurrent(
            incoming.currentMediaItem,
            previousEnded = true,
            reason = Player.MEDIA_ITEM_TRANSITION_REASON_AUTO,
            alreadyAudible = true,
        )
        // A blended advance never reaches the listener-driven prune above: do
        // it here so consumed USER_QUEUE rows cannot be replayed by repeat-all.
        // [KO] same queue-undo guard as the listener path.
        if (!isQueueUndoRestoring(incoming)) QueueCoordinator.consumePlayedUserQueue(incoming)

        // A crossfade starts the incoming item on the player that was idle, so
        // it never delivers onMediaItemTransition to playbackListener. Keep
        // AutoPlay's refill on the same track-change path as the ordinary
        // player transition: otherwise the initial suggestions are consumed
        // one by one and a long background session eventually runs dry.
        autoplayLoadJob?.cancel()
        autoplayLoadJob = null
        autoplaySeed = null
        loadAutoplayForCurrentTrack()
    }

    /**
     * Only one player may handle audio focus at a time.
     *
     * Two focus-handling players in one process fight each other: the standby
     * taking focus as it starts would have Media3 pause the player that lost it,
     * cutting the outgoing track dead instead of fading it. Focus follows the
     * session, and so does "becoming noisy" — unplugging headphones should pause
     * the song you are listening to, which is whichever one the session is on.
     */
    private fun setSessionOwner(target: ExoPlayer, owns: Boolean) {
        target.setAudioAttributes(AUDIO_ATTRIBUTES, /* handleAudioFocus = */ owns)
        target.setHandleAudioBecomingNoisy(owns)
        if (owns) updateWakeMode(target) else target.setWakeMode(C.WAKE_MODE_NONE)
    }

    /**
     * Holds the CPU — and for a stream, the radio — only while this player is
     * actually meant to be playing.
     *
     * A downloaded copy is [C.WAKE_MODE_LOCAL]: it reads from disk and needs
     * no Wi-Fi lock. A stream is [C.WAKE_MODE_NETWORK], so a screen-off buffer
     * is not starved by the CPU or radio sleeping. Paused means
     * [C.WAKE_MODE_NONE]; ExoPlayer releases the lock on its own when
     * `playWhenReady` turns false, but lowering the mode keeps a later state
     * change from re-acquiring it for a track nobody is hearing.
     */
    private fun updateWakeMode(exoPlayer: ExoPlayer) {
        val item = exoPlayer.currentMediaItem
        val mode = when {
            !exoPlayer.playWhenReady || item == null -> C.WAKE_MODE_NONE
            isLocalPlayback(item.mediaId, item) -> C.WAKE_MODE_LOCAL
            else -> C.WAKE_MODE_NETWORK
        }
        exoPlayer.setWakeMode(mode)
    }

    /**
     * Publishes the standard music-session lifecycle used by system and
     * third-party audio controllers. Keep the session open while playback is
     * preparing as well as while it is audible, so an effect can attach before
     * the first decoded buffer reaches the output device.
     */
    private fun updateAudioEffectSession(activePlayer: ExoPlayer) {
        val sessionId = activePlayer.audioSessionId
        val shouldAdvertise = activePlayer.playWhenReady &&
            (activePlayer.playbackState == Player.STATE_BUFFERING ||
                activePlayer.playbackState == Player.STATE_READY) &&
            sessionId != C.AUDIO_SESSION_ID_UNSET && sessionId > 0

        if (!shouldAdvertise) {
            closeAudioEffectSession()
            return
        }
        if (advertisedAudioEffectSessionId == sessionId) return

        closeAudioEffectSession()
        advertisedAudioEffectSessionId = sessionId
        sendBroadcast(
            Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION).apply {
                putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionId)
                putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
                putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
            },
        )
    }

    private fun closeAudioEffectSession() {
        val sessionId = advertisedAudioEffectSessionId
        if (sessionId == C.AUDIO_SESSION_ID_UNSET) return

        advertisedAudioEffectSessionId = C.AUDIO_SESSION_ID_UNSET
        sendBroadcast(
            Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION).apply {
                putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionId)
                putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
            },
        )
    }

    /**
     * Where a tap on the session lands. Media3 uses this both as the media
     * notification's contentIntent and as the session activity handed to the
     * platform MediaSession.
     *
     * This is not cosmetic on One UI: Samsung's Now Bar / Live Notification
     * chip is a launcher for the session, so a session that advertises nowhere
     * to go is skipped and only the plain shade notification survives. Same
     * reason the notification itself was previously un-tappable.
     */
    private fun sessionActivity(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            // MainActivity is singleTask, so this resumes the existing task
            // rather than stacking a second copy of the UI.
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun registerCurrentPlay() {
        player?.currentMediaItem?.mediaId?.let(PlaybackTracker::onPlaying)
    }

    /**
     * [KO] F1: a song-version swap (an MV or cover-video row handing over to its
     * song version mid-play, or back) is the same listen under a new id. The
     * open YouTube history entry, the local record, the pending scrobble and
     * ListenBrainz's listen move to [to] rather than one listen being closed and
     * a second started. Last.fm and ListenBrainz are re-told "now playing" so
     * they name the version now heard. False when this is not such a swap.
     */
    private fun koCarryListenAcrossVersionSwap(fromVideoId: String?, to: Song?, durationMs: Long?): Boolean {
        if (fromVideoId == null || to == null || fromVideoId == to.videoId) return false
        PlaybackTracker.onVersionSwapped(fromVideoId, to.videoId)
        // On the sampler's thread, after the ticks already queued for the old id.
        postProgressWork { ListeningRecorder.onVersionSwapped(fromVideoId, to) }
        scrobbleManager?.onVersionSwapped(to)
        // Null while scrobbling is not allowed, as the new-track path leaves it.
        if (listenBrainzSong != null) {
            listenBrainzSong = to
            if (durationMs != null) listenBrainzDurationMs = durationMs
            if (listenBrainzStartMs > 0L) submitListenBrainzPlayingNow(to, 0L, listenBrainzDurationMs)
        }
        TrackLog.d("BitChord", "listen: version swap $fromVideoId -> ${to.videoId} kept as one listen", about = to.videoId)
        return true
    }

    /** Remembers the facts the one-line summary will need when this track ends. */
    private fun startTrackSummary(
        song: Song?,
        alreadyAudible: Boolean,
        previousId: String? = summarySong?.videoId,
        previousFirstAudio: Long? = summaryFirstAudioMs,
        previousEnded: Boolean = false,
    ) {
        summarySong = song
        if (song == null) {
            summarySource = "none"
            summaryResolve = "direct"
            summaryFirstAudioMs = null
            return
        }
        summarySource = TrackDiagnostics.sourceLabel(song)
        val route = ResolutionFacts.routeFor(song.videoId)
        summaryResolve = if (song.localUri != null) "cache" else route ?: "direct"
        // A track served whole from the disk cache resolves nothing, so it has
        // no route to report. The cache index is read off the main thread, and
        // only for the track still current when the answer arrives.
        if (song.localUri == null && route == null) {
            val videoId = song.videoId
            scope.launch {
                val cached = withContext(Dispatchers.IO) {
                    runCatching { AudioCache.holds(videoId) }.getOrDefault(false)
                }
                if (cached && summarySong?.videoId == videoId) summaryResolve = "cache"
            }
        }
        // A crossfaded track has been sounding since before it became current.
        // A same-row refresh (a version/source swap) must keep the measurement
        // already taken; overwriting it with 0 is how the 10-31 summary said
        // firstAudio=0 on a track the listener waited 32 seconds to hear.
        summaryFirstAudioMs = BlockedStartPolicy.summaryFirstAudioMs(
            previousVideoId = previousId,
            currentVideoId = song.videoId,
            previousFirstAudioMs = previousFirstAudio,
            alreadyAudible = alreadyAudible,
            previousEnded = previousEnded,
        )
    }

    /**
     * Writes the outgoing track's one line. Everything in it was already known
     * — the route from [ResolutionFacts], the lyrics from [TrackDiagnostics],
     * the rest from this service — so this adds no work of its own.
     */
    private fun logTrackSummary(previousEnded: Boolean) {
        val song = summarySong ?: return
        val lyrics = TrackDiagnostics.summaryLyricsFor(song.videoId) // [KO] G1: next-prep's fact for a background play
        val ended = summaryEndedOverride ?: if (previousEnded) "natural" else "skipped"
        TrackLog.i(
            "BitChord",
            TrackSummaryFormat.format(
                id = song.videoId,
                title = song.title,
                video = song.isVideo,
                source = summarySource,
                resolve = summaryResolve,
                firstAudioMs = summaryFirstAudioMs,
                playedSeconds = lastPositionSeconds,
                lyrics = lyrics?.provider ?: "none",
                sync = lyrics?.sync ?: "none",
                shiftMs = lyrics?.shiftMs,
                matchPercent = lyrics?.matchPercent,
                manualOffsetMs = lyrics?.manualOffsetMs ?: 0L,
                ended = ended,
            ),
            about = song.videoId,
        )
        summarySong = null
        summaryFirstAudioMs = null
        summaryEndedOverride = null
    }

    /**
     * Everything that has to happen when a different song becomes the one
     * playing: history, scrobbles, ListenBrainz, the sleep timer, read-ahead
     * and the second look for a better copy.
     *
     * Called from two places, and it has to be, because there are now two ways
     * for the current song to change. ExoPlayer's own item transition covers
     * the ordinary ones — the queue advancing, a skip, a repeat. A crossfade
     * covers none of them: the incoming track starts life as the *first* item
     * of the other player, which fires a transition on a player nothing is
     * listening to yet, so [adoptPlayer] calls this by hand at the handoff.
     * Before that split existed this logic lived inside the callback, and
     * moving to two players would have silently stopped every crossfaded track
     * from being scrobbled, recorded, or read ahead for.
     *
     * @param previousEnded whether the song being replaced ran to its end, as
     *   opposed to being skipped past. Only an ended song is a listen.
     * @param alreadyAudible whether the track was already sounding when it
     *   became current, which is only true of a crossfade handoff.
     */
    private fun onTrackBecameCurrent(
        mediaItem: MediaItem?,
        previousEnded: Boolean,
        reason: Int,
        alreadyAudible: Boolean = false,
        versionSwapFrom: String? = null, // [KO] F1: the id a song-version swap replaced; same listen
    ) {
        val exoPlayer = player ?: return
        // Also reached by an Automix blend's player handover, which the
        // active player's own transition callback does not report.
        cancelLateHandover("row changed", keepFor = mediaItem?.mediaId) // [KO] late-swap
        // A crossfade hands over a track that has been sounding already, and a
        // gapless auto advance keeps the same decoder running across the item
        // boundary: Media3 never reports isPlaying false there, so
        // onIsPlayingChanged cannot mark the new row. Treat both as already
        // sounding so read-ahead and the next-row bundle are not held back
        // until some later event. A skip into a buffering row is not ended, so
        // it still waits for its first sound.
        var alreadySounding = rowAlreadySounding(
            alreadyAudible = alreadyAudible,
            previousEnded = previousEnded,
            isPlaying = exoPlayer.isPlaying,
        )
        // Any transition settles the pending refill: the queue either moved
        // on, or the same id is current again and must not stay armed. Left
        // set, a later replay of the failed track with something queued after
        // it was silently auto-skipped by the timeline callback.
        pendingAutoplayAdvanceFor = null
        pendingAutoplayAdvanceTarget = null
        // A lossless swap hands the same song to the other player. It must not
        // close the outgoing play, start a second one, or count the listen
        // twice; only the audio source changed.
        val sameTrackSwap = mediaItem?.mediaId != null && mediaItem.mediaId == hqSwappingMediaId
        // A download marked against the outgoing track must not keep the next
        // track's read-ahead waiting on a host nobody is fetching from any
        // more. A track that ended by itself is the exception: its player has
        // just let go of the cache entry, so the whole-rendition pass is about
        // to run and the next track should wait for it. A skip cancels that
        // work outright.
        if (!previousEnded) {
            HqHostTracker.endAllExcept(mediaItem?.mediaId)
            AudioCache.cancelWholeRenditionsExcept(mediaItem?.mediaId)
        }
        // The outgoing track's story ends here. Its own lines are already in
        // the log; this is the one line that ties them together for a reader
        // who was not watching while it played.
        //
        // The line clears the summary fields, so the same-row refresh's
        // measurement has to be captured first. Handing it to
        // [startTrackSummary] below is what keeps a version/source swap from
        // reporting firstAudio=0 for a track that already sounded.
        val outgoingSummaryId = summarySong?.videoId
        val outgoingFirstAudioMs = summaryFirstAudioMs
        if (!sameTrackSwap) logTrackSummary(previousEnded)
        // Another song: Karaoke goes off, and [syncKaraoke] below takes the cut out.
        if (AppSettings.karaokeEnabled.value && karaokeSongId != null && mediaItem?.mediaId != karaokeSongId) {
            AppSettings.karaokeEnabled.value = false
        }
        syncKaraoke()
        syncBoundedContextCursor(exoPlayer, mediaItem)
        if (boundedContextWindow != null && !ListenTogether.state.value.inParty) {
            saveBoundedContextSnapshot(exoPlayer)
        }
        currentAudioInputFormat = null
        NerdStats.onTrackTransition(mediaItem?.mediaId)
        // A rendition discarded and fetched again comes back under the same
        // URI, so a size measured for the last track isn't kept past it.
        measuredBitrateCache.clear()
        AudioOutputStatus.onTrackTransition()
        AudioOutputHealth.reset()
        // The entry this track is read from now counts as played — the only
        // kind the Cached songs folder lists. See [AudioCache.Origin].
        mediaItem?.let { AudioCache.notePlayed(it.toSong(), it.localConfiguration?.uri) }
        // Where the Santa cap's in-order playlist has got to, for its next tap.
        ChristmasProgress.onTrackBecameCurrent(this, mediaItem)
        scheduleForeignCachePurge()
        mediaItem?.mediaId?.let { id ->
            resolveLocalBitrate(id, mediaItem)
        }

        // A crossfade handoff never fires [formatListener] for the entering
        // track — [CrossfadeController] starts its decoder during ARMING,
        // while the listener is still on the outgoing player, and it isn't
        // reattached until this handoff, by which point the format has
        // already been reported once and won't be again. The claim from
        // source resolution stands in until the decoder itself confirms or
        // corrects it — see [formatListener]'s onAudioInputFormatChanged.
        activeTrackIsDolbyAtmos = NerdStats.declaredFormat(mediaItem?.mediaId)?.isDolbyAtmos == true
        applySpatialAudioEnabled()

        // A genuinely different track, so the gain is re-read for it. A
        // quality upgrade never reaches here — it returns early in
        // [Player.Listener.onMediaItemTransition] via [swappingMediaId] — which
        // is precisely what carries the applied gain across the swap.
        setupLoudness(mediaItem?.mediaId)
        scheduleLoudnessRetry(mediaItem?.mediaId)

        // Keep a real, bounded history in the player rather than merely hiding
        // old rows in Compose. MediaController mirrors the playlist across the
        // session boundary, persistence snapshots it, and crossfade duplicates
        // it onto the standby player, so letting completed entries accumulate
        // made every one of those paths progressively more expensive.
        val expiredHistory = queueHistoryTrimCount(exoPlayer.currentMediaItemIndex)
        if (expiredHistory > 0 && !isQueueUndoRestoring(exoPlayer)) {
            if (boundedContextWindow != null) {
                // In bounded mode the logical QueueWindow owns repeat/cycle
                // state. The player timeline only retains the recent history;
                // rotating expired rows would reintroduce them ahead of the
                // logical cursor and make a cycle look unconsumed.
                exoPlayer.removeMediaItems(0, expiredHistory)
            } else if (exoPlayer.repeatMode == Player.REPEAT_MODE_ALL) {
                // Repeat-all still means the whole queue. Rotate history that
                // has fallen out of the visible 25-song window to the end
                // instead of deleting it; it becomes upcoming again in the
                // same order and the loop can continue indefinitely.
                exoPlayer.rotateExpiredHistory(expiredHistory)
                TrackLog.d(
                    "BitChord",
                    "queue: move n=$expiredHistory at=0 to=${exoPlayer.mediaItemCount - 1} " +
                        "size=${exoPlayer.mediaItemCount} by=history",
                )
            } else {
                exoPlayer.removeMediaItems(0, expiredHistory)
                TrackLog.d(
                    "BitChord",
                    "queue: remove n=$expiredHistory at=0 " +
                        "size=${exoPlayer.mediaItemCount} by=history",
                )
            }
        }
        scheduleBoundedContextTopUp()
        resolveSongVersionBeforeAudio(
            exoPlayer,
            mediaItem,
            alreadyAudible,
            userAsked = listenerMoves.consume(
                automatic = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT,
                nowMs = SystemClock.elapsedRealtime(),
            ),
        )
        // A song-version hold pauses a row that a gapless advance otherwise
        // looks and sounds like it has already started. The hold is decided
        // above, so the audibility hint has to be settled afterwards: a held
        // row must not be marked audible, must not lose its wait clock, and
        // must not start read-ahead until its first real sound.
        alreadySounding = rowSoundingAfterVersionHold(
            alreadySounding = alreadySounding,
            versionHeld = songVersionController.isHoldingFirstSound,
        )
        scheduleUpcomingSongVersions(exoPlayer)
        // A *different* track is a clean slate for [recoverFrom], and so is the
        // same track becoming current for any reason other than that method's
        // own retry. The distinction is the whole of the reported loading loop.
        //
        // This was an unconditional clear, on the reasoning that the count exists
        // to stop one broken stream looping rather than to hold a grudge for the
        // session — and that reasoning is right about the listener pressing play
        // again, which is why it is kept below. What it missed is that "a track
        // became current" is not the same event as "something other than the
        // retry happened": ExoPlayer fires a transition for PLAYLIST_CHANGED and
        // for SEEK, and [recoverFrom]'s recovery *is* a seek — so the counter was
        // reset by the very retries it was counting. The report shows four resets
        // in 2m41s, each followed by a fresh "attempt 1", eight failures against
        // a budget of two, and roughly twenty-seven full resolve walks for one
        // unplayable track. [retryingMediaId] is the one case that must not
        // reset; everything else still does.
        val becameCurrent = mediaItem?.mediaId
        if (becameCurrent == null || becameCurrent != retryingMediaId) {
            recoveries.clear()
            // A different track gets a fresh mid-play recovery budget. A retry
            // of this one does not, which is what keeps a refused URL from
            // starting a second full round.
            becameCurrent?.let(StreamRefusalRecovery::clear)
        }
        retryingMediaId = null

        // One line for every way a track can become current: an ordinary
        // transition, a crossfade handoff and a version swap all pass through
        // here. `meta` names what is missing from the item, which is how a
        // black player with an empty title is told apart from a cover that
        // simply failed to load.
        val played = mediaItem?.toSong()
        // Refreshing the same track's summary is safe: it does not write the
        // outgoing line, it only updates which source the still-playing track
        // will report when it actually ends. The measurement captured before
        // the outgoing line was cleared is passed along so a same-row refresh
        // cannot overwrite it with zero.
        startTrackSummary(
            played,
            alreadySounding,
            previousId = outgoingSummaryId,
            previousFirstAudio = outgoingFirstAudioMs,
            previousEnded = previousEnded,
        )
        TrackLog.i(
            "BitChord",
            "play: -> ${played?.title?.take(80).orEmpty()} - ${played?.artist?.take(80).orEmpty()} " +
                "(${mediaItem?.mediaId}) idx=${exoPlayer.currentMediaItemIndex}/${exoPlayer.mediaItemCount} " +
                "reason=${transitionReason(reason)} meta=${missingMeta(played)}",
            about = mediaItem?.mediaId,
        )
        com.music.bitchord.ko.KoHeapTrend.onTrackChange(this, "track=${mediaItem?.mediaId}") // [KO] oom1119
        DiagnosticsState.currentTrackId = mediaItem?.mediaId
        DiagnosticsState.nextTrackId = nextMediaIdOf(exoPlayer)
        DiagnosticsState.currentTitle = played?.title
        DiagnosticsState.queueSize = exoPlayer.mediaItemCount
        DiagnosticsState.queueIndex = exoPlayer.currentMediaItemIndex
        DiagnosticsState.repeatMode = exoPlayer.repeatMode
        DiagnosticsState.shuffle = QueueShuffle.enabled.value

        // Where the wait starts, for the log in onIsPlayingChanged — unless
        // there was no wait. A crossfaded track has been audible for as long as
        // it has been current, so `onIsPlayingChanged` will never fire for it
        // and an armed timer would sit there until some unrelated buffering
        // blip tripped it, reporting a wait of seconds for a track that started
        // instantly. Measured one at 16871ms.
        //
        // A same row arriving again keeps its clock only while that first
        // start can still be running — see [BlockedStartPolicy.stillSameSelection].
        // Kept across an idle gap, it reported the gap as the row's wait.
        val selectionId = mediaItem?.mediaId
        val sameUnheardSelection = BlockedStartPolicy.stillSameSelection(
            sameRow = selectionId != null && selectionId == selectedTrackMediaId,
            elapsedSinceSelectionMs = trackSelectedAt?.let {
                SystemClock.elapsedRealtime() - it
            },
        )
        if (alreadySounding) {
            // A same-row source/version refresh can arrive with the audible
            // hint while the row has still never sounded. Keeping its clock is
            // what makes the eventual first-audio figure describe the whole
            // wait instead of the few milliseconds since the refresh.
            if (!sameUnheardSelection) trackSelectedAt = null
            selectedTrackMediaId = selectionId
        } else if (!sameUnheardSelection) {
            selectedTrackMediaId = selectionId
            trackSelectedAt = SystemClock.elapsedRealtime()
        }
        if (alreadySounding) {
            TrackLog.d(
                "BitChord",
                "TIMING first audio: 0ms, the crossfade covered it",
                about = mediaItem?.mediaId,
            )
            // The other way a track becomes audible. `onIsPlayingChanged` never
            // fires across a crossfade handoff — the incoming track has been
            // sounding since before it was current — so without this a blended
            // advance would leave every track looking like it never started.
            audibleMediaId = mediaItem?.mediaId
            audibleStreamId = mediaItem?.let { it.localConfiguration?.uri?.getQueryParameter("v") ?: it.mediaId }
            consecutiveErrorSkips = 0
            consecutiveVerdictSkips = 0
            // The crossfaded track never reports playing, so its look-ahead
            // is scheduled here instead.
            scheduleUpcomingSongVersions(exoPlayer)
            scheduleNextPrep(exoPlayer)
        }
        // And the same instant on the wall clock, which is the one
        // logcat stamps its lines with — see [TrackLog].
        mediaItem?.mediaId?.let(TrackLog::onTrackStarted)
        // A pass interrupted by a process death resumes on the next play. The
        // scheduler debounces and uses unique work, so this is cheap per track.
        com.music.bitchord.download.HqLibraryUpgrade.scheduleIfEnabled(this)
        // A missing reference belonged to the previous playback attempt, not
        // to this recording. The next play is free to measure it again.
        if (!sameTrackSwap) HqAudioVerify.onPlaybackStarted(setOfNotNull(mediaItem?.mediaId, mediaItem?.localConfiguration?.uri?.getQueryParameter("v"))) // [KO] UPG-7: keep heads proved ahead for this song
        if (!sameTrackSwap) upgradeWordsWait?.cancel() // [KO] quality proof
        // The outgoing track's low-quality cache entry can be dropped now that
        // its lossless replacement is complete — see [AudioCache.prefetchVerifiedRendition].
        AudioCache.onTrackBecameCurrent(mediaItem?.mediaId)
        scheduleDownloadHealthCheck(played, exoPlayer)
        // A play beginning is what ends the last one's upgrade verdict. Here
        // rather than in [QualityUpgrade.forget] because that runs on the
        // failure and rollback paths, where a previous "no" is exactly what
        // should be kept.
        mediaItem?.mediaId?.let {
            QualityUpgrade.onPlaybackStarted(
                it,
                mediaItem.localConfiguration?.uri?.let(QualityUpgrade::cacheTag),
            )
        }
        TrackLog.d(
            "BitChord",
            "TIMING track selected: ${mediaItem?.mediaId} (reason=$reason)",
            about = mediaItem?.mediaId,
        )

        val ended = previousEnded
        // The tracker closes the outgoing track out on the time it actually
        // heard, which it accumulates from the sampler, so nothing about the
        // new item's position can leak into the old play's watchtime.
        // [KO] F1: a song-version swap carries the listen to the new id instead.
        if (!sameTrackSwap && !koCarryListenAcrossVersionSwap(versionSwapFrom, mediaItem?.toSong(), exoPlayer.duration.takeIf { it > 0 })) {
            PlaybackTracker.onTrackChanged()
            lastPositionSeconds = 0

            // Scrobbling: stop old song, start new song
            scrobbleManager?.onSongStop()
            // And the local record, which needs the transition even when the
            // track id doesn't change: repeat-one plays the same song again,
            // and without this the second play through is a continuation of
            // the first and is never counted. On the sampler's own thread,
            // after the ticks it has already queued for the outgoing track.
            postProgressWork { ListeningRecorder.onStopped() }
            val newSong = mediaItem?.toSong()
            val durationMs = exoPlayer.duration.takeIf { it > 0 }
            if (exoPlayer.isPlaying) {
                scrobbleManager?.onSongStart(newSong, durationMs)
            }

            // ListenBrainz: submit finished for old song, playing_now for new
            // song. The finished listen only counts when the track actually
            // ended — an auto-advance, a repeat, or a crossfade at the very
            // end. A manual skip (SEEK) means the song wasn't listened to, so
            // it must not be scrobbled.
            val scrobblingAllowed =
                PrivateListening.allows(ListeningSink.SCROBBLING, AppSettings.privateListening.value)
            val prevSong = listenBrainzSong
            val prevStart = listenBrainzStartMs
            if (scrobblingAllowed && prevSong != null && ended && prevStart > 0L) {
                submitListenBrainzFinished(prevSong, prevStart, listenBrainzDurationMs)
                if (!resonanceAlreadyCounted(prevStart)) {
                    submitResonanceFinished(prevSong, prevStart, listenBrainzDurationMs)
                }
            }
            // AutoPlay's session seed: only a track that ran to its end counts.
            // Private listening keeps it out too — the session is
            // recommendation learning just as much as the stored counters are.
            if (scrobblingAllowed && prevSong != null && ended) lastCompletedSong = prevSong
            listenBrainzSong = if (scrobblingAllowed) newSong else null
            listenBrainzStartMs = if (scrobblingAllowed && exoPlayer.isPlaying) {
                System.currentTimeMillis()
            } else {
                0L
            }
            listenBrainzDurationMs = durationMs
            resonanceThresholdJob?.cancel()
            if (scrobblingAllowed && newSong != null && exoPlayer.isPlaying) {
                submitListenBrainzPlayingNow(newSong, 0L, durationMs)
                submitResonancePlayingNow(newSong, 0L, durationMs)
            }
        }

        // The renderer can still be configured for the track that just ended
        // at this point, and Discord's snapshot must not inherit its
        // Lossless/Atmos line. A same-row quality swap is the exception: its
        // new decoder may already have published the measurement this would
        // otherwise wipe, leaving the paused badge blank.
        if (NerdStats.current.value?.mediaId != mediaItem?.mediaId) {
            NerdStats.current.value = null
        }

        // Discord: the whole of "live updating" for a card whose bar Discord
        // draws itself. Only a track change needs a new presence; the countdown
        // in between is Discord's own arithmetic.
        if (exoPlayer.isPlaying) pushDiscordPresence(exoPlayer)

        // "Sleep after this song": the queue moving on by itself is the
        // moment the track the user meant has finished. REPEAT counts
        // too, or the timer would never fire with repeat-one on.
        if (ended && SleepTimer.afterTrack.value) {
            headphoneResumeVetoed = true // [KO] P1-1
            pauseActiveForSleep()
            SleepTimer.cancel()
        }
        if (exoPlayer.isPlaying && !sameTrackSwap) registerCurrentPlay()
        savePlaybackState(exoPlayer)
        convertVideosAround(exoPlayer)
        // Not before this row has made a sound: read-ahead and its alternate
        // pre-resolve would compete with the resolve that starts it. A cold
        // start reaches here with isPlaying still false and is picked up by
        // [playbackListener]'s first-sound callback; a gapless advance and a
        // crossfade are already sounding, so they prefetch here as before.
        val currentAudible = alreadySounding ||
            (exoPlayer.isPlaying && exoPlayer.currentMediaItem?.mediaId == audibleMediaId)
        if (currentAudible) {
            prefetchAround(exoPlayer)
        } else if (DirectSourceGate.isActive()) {
            // [KO] direct-gate: the gate admits only rows it is told are
            // playing. Waiting for first sound here deadlocked every cold
            // start (phone 11-03): the row's loader held for a sound that
            // could only come after it. Not playing, so nothing reads ahead.
            driveDirectWindow()
        }
        // The second look belongs to the track it was started for; the
        // queue moving on ends it — unless it is already proving what it
        // found, see [cancelStaleUpgradeJob] — and starts the new
        // track's own, which nothing else here would. The
        // track arriving has usually been resolved already, by
        // ExoPlayer preparing the next item while this one played, so
        // it is pending by now; the ones that aren't are picked up by
        // the sampler in [reportProgress].
        cancelStaleUpgradeJob()
        lookForBetterCopy(exoPlayer)
        // Same funnel as every other per-track piece of background work, so a
        // crossfade handoff or a version swap starts a buffer exactly once.
        maybeStartSmartBuffer()
        // Covers crossfades too: a blended advance never reaches
        // onMediaItemTransition, and [adoptPlayer] calls this handler by hand.
        publishWidgetState()
        loadLyricsForCurrentTrack()
        if (exoPlayer.isPlaying) startLyricsTicker()
        loadSkipSegmentsForCurrentTrack()
    }

    /** The background hunt for a better copy of whatever is playing. */
    private var upgradeJob: Job? = null
    private var upgradeWordsWait: Job? = null // [KO] quality proof

    /** Which track [upgradeJob] is hunting for — see [lookForBetterCopy]. */
    private var upgradeFor: String? = null

    /** Rate limit for listener-requested retries; automatic upgrades do not touch it. */
    private val manualUpgradeThrottle = ManualUpgradeThrottle(MANUAL_UPGRADE_COOLDOWN_MS)

    /**
     * The track whose lossless copy is being handed to the spare player right
     * now. [cancelStaleUpgradeJob] must not cancel the very coroutine making
     * that swap: the handoff reports the same media id as a track change, and
     * cancelling here would skip the `hq-swap: … done` line and the cleanup
     * that follows it.
     */
    internal var hqSwappingMediaId: String? = null

    /**
     * True from the moment a lossless swap starts preparing the spare player
     * until it either lands or gives up. [CrossfadeController] must not arm a
     * transition onto that same player while it is being prepared for the
     * swap.
     */
    internal var hqSwapOwnsStandby = false

    /**
     * The track whose quality the listener asked for by hand while that request
     * is still running. Only a hand-made request earns a toast; the automatic
     * second look stays silent. Cleared when the outcome has been reported.
     */
    private var manualUpgradeFor: String? = null

    /**
     * True when the manual request arrived while this track's automatic check
     * was already running. The running job is allowed to finish and report; if
     * it ends silently, the waiter starts the manual pass instead of leaving
     * the request unanswered.
     */
    private var manualJoinedRunningUpgrade = false

    /**
     * A high-quality copy that started a YouTube-blocked track before
     * `hq-verify` could run. The existing comparison still runs while the
     * listener hears it; a measured mismatch is the one outcome that must take
     * the wrong recording off the speaker.
     */
    internal data class BlockedStartCandidate(
        val target: TrackMatcher.Target,
        val stream: SourceStream,
    )

    internal val blockedStartCandidates = ConcurrentHashMap<String, BlockedStartCandidate>()

    /**
     * Ends [upgradeJob] because the queue has moved on — unless it has already
     * found a stream and is proving it.
     *
     * By the audition everything expensive is spent: the catalogue walk, the
     * stream lookup, and the replacement's first megabytes on disk. [swapIn]
     * knows what to do when the listener skips out from under it — see the
     * `now == null` branch there, which parks the proof with
     * [QualityUpgrade.shelve] so coming back costs nothing — and cancelling the
     * coroutine is what stopped it ever reaching that. Measured on a skip 66ms
     * into an audition: the FLAC was found, the fetch was cancelled mid-flight,
     * and the track played its 320kbps copy for the rest of the session with a
     * plain "High quality" badge over it, because [QualityUpgrade.lookAgain]
     * records a search as answered the moment it has a candidate and only
     * [QualityUpgrade.shelve] takes that back.
     *
     * A job still searching has nothing yet worth keeping, and is still cut
     * short — that is the whole of what this used to do unconditionally.
     */
    private fun cancelStaleUpgradeJob() {
        if (QualityUpgrade.isAuditioning(upgradeFor)) return
        // The handoff inside a lossless swap looks like a track change with the
        // same id; cancelling here would abort the swap's own job after the
        // player has already moved.
        if (hqSwappingMediaId != null && hqSwappingMediaId == upgradeFor) return
        upgradeJob?.cancel()
    }

    private class ManifestSourceRequired : java.io.IOException("Playback requires a manifest source")

    // ── Smart Track Buffering ───────────────────────────────────────────────

    /** The background copy of the playing track, if one is being filled. */
    private var smartBufferJob: Job? = null

    /** Which track [smartBufferJob] is copying. */
    private var smartBufferFor: String? = null

    /** Which playback URI [smartBufferJob] is copying; a rendition swap changes it under one track. */
    private var smartBufferUri: String? = null

    /**
     * Tracks whose buffer could not be built this session.
     *
     * A failure is not retried on every pause/resume — the next visit to the
     * track is a new decision, but the same play of the same track is not.
     */
    private val smartBufferFailed = mutableSetOf<String>()

    /**
     * Media ids whose resolved stream is a DASH or HLS manifest. Their audio
     * lives in individual segment files opened through separate
     * [DataSource.open] calls, not in the manifest URL itself. Segments for
     * these tracks are cached on first read by
     * [SmartTrackBuffer.downloadSegment] and served locally thereafter,
     * including after network loss.
     */
    private val manifestTracked = mutableSetOf<String>()

    /**
     * Starts copying the playing track, if Smart Track Buffering is on and the
     * track is not already local.
     *
     * Called from the two places a track can become current-and-playing:
     * [onTrackBecameCurrent], which covers transitions and the crossfade
     * handoff, and [onIsPlayingChanged], which covers a queue restored paused
     * and then started. The media id guard makes the second call a no-op.
     */
    private fun maybeStartSmartBuffer() {
        val currentId = player?.currentMediaItem?.mediaId
        val currentUri = player?.currentMediaItem?.localConfiguration?.uri?.toString()
        if (SmartTrackBuffer.bufferTargetChanged(smartBufferFor, smartBufferUri, currentId, currentUri)) {
            // The previous track or rendition is gone. Cancel its job and
            // retire its copy at once; a crossfade or a reader still on the
            // old file keeps its reader pin, so the file is deleted when that
            // reader closes rather than under it.
            val previous = smartBufferFor
            TrackLog.d(
                "BitChord",
                "smart buffer target changed ${smartBufferUri?.let(SmartBufferProtocol::describeUrl)}" +
                    " -> ${currentUri?.let(SmartBufferProtocol::describeUrl)}",
                about = previous,
            )
            smartBufferJob?.cancel()
            smartBufferJob = null
            SmartTrackBuffer.setHolding(false)
            SmartTrackBuffer.forget(previous)
            previous?.let { id ->
                SmartTrackBuffer.unmarkManifestTracked(id)
                manifestTracked.remove(id)
            }
            smartBufferFor = null
            smartBufferUri = null
            manifestTracked.clear()
            // A new track or rendition is a new decision; the last one's
            // failures say nothing about this one.
            smartBufferFailed.clear()
        }
        if (!AppSettings.smartTrackBuffering.value) return
        val p = player ?: return
        if (!p.playWhenReady) return
        val item = p.currentMediaItem ?: return
        val mediaId = item.mediaId.takeIf { it.isNotBlank() } ?: return
        val uri = item.localConfiguration?.uri ?: return
        val uriText = uri.toString()
        if (smartBufferFor == mediaId && smartBufferJob?.isActive == true) return
        if (smartBufferFor == mediaId && SmartTrackBuffer.hasCopy(mediaId)) return
        if (mediaId in smartBufferFailed) return
        // Local, downloaded and network-share tracks are already off the
        // internet or are faster than copying them would be.
        when (uri.scheme) {
            "file", "content", "smb" -> return
        }
        if (Downloads.verifiedSavedUri(mediaId) != null) return
        // A whole copy already in the playback cache is served from disk today;
        // there is nothing left for this to add.
        if (AudioCache.isFullyCached(uri)) return
        // [KO] A virtual URI is copied from the stream the player opened for it
        // and from nothing else. Not open yet is not a failure: the resolver
        // seam calls back here ([onSmartBufferSource]) the moment it is.
        val opened = if (uri.authority == "watch" || uri.authority == "source") {
            smartBufferSource(uri) ?: return
        } else {
            null
        }

        smartBufferFor = mediaId
        smartBufferUri = uriText
        TrackLog.d(
            "BitChord",
            "smart buffering $mediaId (${SmartBufferProtocol.describeUrl(uriText)})",
            about = mediaId,
        )
        smartBufferJob = scope.launch(TrackLog.about(mediaId)) {
            val stream = opened ?: smartBufferPlainStream(uri)
            if (stream == null) {
                TrackLog.d("BitChord", "no stream to buffer for $mediaId", about = mediaId)
                smartBufferFailed += mediaId
                return@launch
            }
            TrackLog.d(
                "BitChord",
                "smart buffer stream for $mediaId: ${SmartBufferProtocol.describeUrl(stream.url)}",
                about = mediaId,
            )
            // A DASH/HLS manifest is an index, not audio: its bytes must never
            // be downloaded as an audio file. Instead the track is marked as
            // manifest-based so that individual media segments — opened through
            // separate DataSource.open calls — are cached on first read and
            // served locally thereafter, including after network loss.
            if (StreamContainer.manifestMimeOf(stream.url) != null) {
                TrackLog.d(
                    "BitChord",
                    "manifest stream for $mediaId: segments will be cached on first read",
                    about = mediaId,
                )
                SmartTrackBuffer.markManifestTracked(mediaId, smartBufferUri, stream)
                manifestTracked += mediaId
                return@launch
            }
            val file = SmartTrackBuffer.download(mediaId, uriText, stream)
            if (file == null) smartBufferFailed += mediaId
            // Nothing else to do on success: the data source hands the reads
            // over by itself once the copy is ready, so there is no item to
            // replace and no gap to hear.
        }
    }

    /**
     * [KO] The stream the player has open for the virtual [uri], when it is one
     * a second request can copy: not the Telegram source's internal scheme
     * (TDLib keeps its own file), and not one whose choice has lapsed, which
     * the next open resolves again.
     */
    private fun smartBufferSource(uri: Uri): SmartTrackBuffer.Stream? {
        val recorded = SmartTrackBuffer.resolvedStreamOf(uri.toString()) ?: return null
        if (!recorded.url.startsWith("http")) return null
        val id = mediaIdIn(uri)
        if (id != null && StreamChoice.of(id) == null && StreamChoice.hasExpired(id)) return null
        return recorded
    }

    /** [KO] The resolver seam gave [playbackUri] a stream it did not have before. */
    private fun onSmartBufferSource(playbackUri: String) {
        if (player?.currentMediaItem?.localConfiguration?.uri?.toString() != playbackUri) return
        if (smartBufferUri == playbackUri) {
            // What there is was copied from the stream before this one.
            smartBufferJob?.cancel()
            smartBufferJob = null
            smartBufferFor?.let { smartBufferFailed -= it }
        }
        maybeStartSmartBuffer()
    }

    /**
     * The stream of a row that is its own URL; see [smartBufferSource] for the
     * virtual ones.
     */
    private fun smartBufferPlainStream(uri: Uri): SmartTrackBuffer.Stream? {
        SmartTrackBuffer.resolvedStreamOf(uri.toString())?.let { return it }
        return when (uri.scheme) {
            // WebDAV and other plain-URL rows; the player's own HTTP stack
            // already carries whatever auth they need.
            "http", "https" -> SmartTrackBuffer.Stream(
                url = uri.toString(),
                format = SmartBufferProtocol.formatFromUrl(uri.toString()),
            )
            else -> null
        }
    }

    /**
     * Tells the buffer whether playback is starving.
     *
     * While it is, the fetcher starts no new ranges: the copy is the optional
     * work and the song is not. Read at every transition too, so a stall that
     * ends without a state callback cannot leave it held forever.
     */
    private fun updateSmartBufferHold(exoPlayer: ExoPlayer) {
        val starving = exoPlayer.playWhenReady &&
            exoPlayer.playbackState == Player.STATE_BUFFERING &&
            exoPlayer.currentPosition > 0
        SmartTrackBuffer.setHolding(starving)
    }

    /**
     * Stops buffering without interrupting the track.
     *
     * A copy playback has already handed over to is left in place: deleting it
     * would cut the song off at the next read. It is removed when the queue
     * advances, like every other copy.
     */
    private fun stopSmartBuffer() {
        val current = smartBufferFor ?: player?.currentMediaItem?.mediaId
        // [KO] Outlives the copy: turned on again mid-track, the player is
        // still on this stream and will not open another to name it.
        val sourceUri = smartBufferUri
        val source = sourceUri?.let(SmartTrackBuffer::resolvedStreamOf)
        smartBufferJob?.cancel()
        smartBufferJob = null
        smartBufferFor = null
        smartBufferUri = null
        SmartTrackBuffer.setHolding(false)
        current?.let { id ->
            SmartTrackBuffer.unmarkManifestTracked(id)
            manifestTracked.remove(id)
        }
        // Retire the copy. If playback already handed over to it, the active
        // handover source holds a reader pin and the file is deleted when that
        // source closes; otherwise it is gone now. Playback is not cut off.
        SmartTrackBuffer.forget(current)
        if (sourceUri != null && source != null) {
            SmartTrackBuffer.recordResolvedStream(
                playbackUri = sourceUri,
                url = source.url,
                headers = source.headers,
                format = source.format,
                durationSec = source.durationSec,
            )
        }
    }

    /**
     * How many times each track has been picked up off the floor, so a stream
     * that fails the same way every time stops rather than loops. Reset when
     * the queue genuinely moves on, not when a track merely re-prepares.
     */
    internal val recoveries = mutableMapOf<String, Int>()

    /**
     * The track [recoverFrom] is about to seek-and-prepare, so that the
     * transition its own retry may fire can be told from the queue moving on or
     * the listener asking again — see [onTrackBecameCurrent]. Cleared by the
     * transition it describes, the same way [swappingMediaId] is.
     */
    internal var retryingMediaId: String? = null

    /**
     * Media3's retry budget, with one thing added: a load error that cannot
     * succeed on a second attempt does not get one.
     *
     * There was no policy here at all, which meant
     * [DefaultLoadErrorHandlingPolicy] — three tries at a 1s/2s/3s backoff,
     * against *any* IOException. Stacked on top of this service's own
     * [MAX_RECOVERIES] counter and read-ahead's independent resolves, that is
     * where the "infinite loading" came from: the app logged
     * "leaving it alone" after its third attempt, and then Media3 quietly
     * started a fourth on its own schedule — visible in the report as a full
     * resolve walk beginning with no track selection before it, forty seconds
     * after the app had given up. Nothing in the log named it, because nothing
     * in the app had asked for it.
     *
     * A permanent verdict (unplayable, bot challenge), a missing local file,
     * and an HTTP refusal (403/404/410) are refused: the resolver has already
     * established the answer cannot change, or the same URL cannot answer
     * differently, so another go is only a wasted request. Everything else
     * keeps the default behaviour, which is right: a shaped response or a
     * dropped connection is worth another go.
     *
     * Permanently unplayable streams and requests to rebuild as a manifest
     * go straight to service recovery. The policy still retries transient I/O.
     */
    internal class PermanentAwareLoadErrorPolicy : DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            if (loadErrorInfo.exception is ManifestSourceRequired) return C.TIME_UNSET
            rateLimited(loadErrorInfo.exception)?.let { refusal ->
                // [ChunkedDataSource] has already waited out Retry-After and
                // the 1s/2s/4s ladder before letting this through. Asking
                // Media3 to repeat that would turn three retries into twelve.
                HqHostTracker.noteRateLimited(
                    null,
                    HqRetryPolicy.retryAfterHeader(refusal.headerFields),
                    refusal.responseCode,
                )
                return C.TIME_UNSET
            }
            if (isNonRetriable(loadErrorInfo.exception)) return C.TIME_UNSET
            return super.getRetryDelayMsFor(loadErrorInfo)
        }

        /**
         * Whether retrying the same request cannot produce a different answer.
         *
         * A 403/404/410 refuses the URL itself, so the next open would be the
         * same refused request — the app's own recovery re-resolves or falls
         * back instead (see [recoverFrom]). Left to Media3's default these
         * spent up to three requests on a dead addon URL before the fallback
         * could run.
         */
        internal fun isNonRetriable(error: Throwable?): Boolean =
            httpFailure(error, StreamRefusalRecovery::isRefusal) != null || isPermanent(error)

        private fun rateLimited(error: Throwable?): HttpDataSource.InvalidResponseCodeException? =
            httpFailure(error) { code ->
                HqRetryPolicy.isRateLimited(code) || HqRetryPolicy.isSleepingGateway(code)
            }

        private fun httpFailure(
            error: Throwable?,
            matches: (Int) -> Boolean,
        ): HttpDataSource.InvalidResponseCodeException? {
            var cause = error
            var depth = 0
            while (cause != null && depth++ < CAUSE_DEPTH) {
                if (cause is HttpDataSource.InvalidResponseCodeException &&
                    matches(cause.responseCode)
                ) {
                    return cause
                }
                cause = cause.cause?.takeIf { it !== cause }
            }
            return null
        }

        private fun isPermanent(error: Throwable?): Boolean {
            var cause = error
            var depth = 0
            while (cause != null && depth++ < CAUSE_DEPTH) {
                if (cause is StreamResolver.PermanentlyUnplayableException) return true
                // A local file that is gone will not come back between two
                // Media3 retries. Without this the player spent three tries
                // (and a few seconds) on the same missing path before
                // [recoverFrom] could restream the track.
                if (cause is java.io.FileNotFoundException) return true
                // The bot challenge is network-wide, not a verdict about this
                // track, so Media3 must not spend its own retries on it; the
                // service stops instead of skipping.
                if (cause is StreamResolver.BotChallengeException) return true
                if (UnplayableReason.isBotChallenge(cause.message)) return true
                cause = cause.cause?.takeIf { it !== cause }
            }
            return false
        }

        private companion object {
            /** Media3 and the coroutine machinery both wrap; nothing nests deeper than this. */
            const val CAUSE_DEPTH = 8
        }
    }

    /** Counts every byte a player reads, cache or network, progressive or DASH. */
    private class CountingBandwidthMeter(private val delegate: BandwidthMeter) : BandwidthMeter by delegate {
        val bytes = AtomicLong()

        private val counter = object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
                delegate.transferListener?.onTransferInitializing(source, dataSpec, isNetwork)
            }

            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
                delegate.transferListener?.onTransferStart(source, dataSpec, isNetwork)
            }

            override fun onBytesTransferred(
                source: DataSource,
                dataSpec: DataSpec,
                isNetwork: Boolean,
                bytesTransferred: Int,
            ) {
                bytes.addAndGet(bytesTransferred.toLong())
                delegate.transferListener?.onBytesTransferred(source, dataSpec, isNetwork, bytesTransferred)
            }

            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
                delegate.transferListener?.onTransferEnd(source, dataSpec, isNetwork)
            }
        }

        override fun getTransferListener(): TransferListener = counter
    }

    /**
     * Whether [error] was the connection's fault rather than the bytes': the
     * network failed or timed out, a URL had expired, or there was no
     * connection to begin with. Such a failure says nothing against what is
     * cached, so recovery keeps every complete entry — see [AudioCache.discard].
     */
    private fun isNetworkFault(error: PlaybackException): Boolean =
        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
            isBotChallenge(error) ||
            AudioCache.isOffline()

    /**
     * Whether [error] is googlevideo refusing the bytes — the failure that is
     * worth a fresh resolve of the same videoId before anything is skipped.
     */
    private fun isHttpRefusal(error: PlaybackException): Boolean =
        error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS

    private class RateLimit(val code: Int, val header: String?)

    /**
     * The 429/503 buried in a playback error, when there is one. Media3 wraps
     * the data source exception several layers deep, and only the HTTP one
     * carries the response code and `Retry-After`.
     */
    private fun rateLimitOf(error: Throwable?): RateLimit? {
        var cause = error
        var depth = 0
        while (cause != null && depth++ < 8) {
            if (cause is HttpDataSource.InvalidResponseCodeException &&
                (HqRetryPolicy.isRateLimited(cause.responseCode) ||
                    HqRetryPolicy.isSleepingGateway(cause.responseCode))
            ) {
                return RateLimit(
                    cause.responseCode,
                    HqRetryPolicy.retryAfterHeader(cause.headerFields),
                )
            }
            cause = cause.cause?.takeIf { it !== cause }
        }
        return null
    }

    /**
     * Puts a track that died mid-read back on its feet.
     *
     * Two things get thrown away before trying again, because both have been
     * seen to be the actual fault and neither is visible from the exception:
     *
     *  - The cached bytes. An entry filled from two different files reads
     *    fine until playback reaches the seam and then throws forever, and no
     *    number of retries against the same entry will do anything else.
     *  - The choice of who serves the track. If the source that was picked is
     *    the one handing over something unreadable, resolving again from
     *    scratch is the only way to land anywhere else.
     *
     * The position is kept: this should look like a hiccup, not like the song
     * starting over.
     */
    private fun recoverFrom(error: PlaybackException, player: ExoPlayer) {
        val item = player.currentMediaItem ?: return
        val mediaId = item.mediaId
        val uri = item.localConfiguration?.uri
        val position = player.currentPosition.coerceAtLeast(0L)
        if (error.cause is ManifestSourceRequired &&
            replayAsManifest(player, item, uri, position, beforeRead = true)
        ) return
        val attempts = recoveries.getOrDefault(mediaId, 0) + 1
        recoveries[mediaId] = attempts
        TrackLog.w(
            "BitChord",
            "playback failed for $mediaId at ${position}ms (${error.errorCodeName}), attempt $attempts",
            error,
            about = mediaId,
        )
        // [KO] Bytes the player could not use are not handed back to it from the
        // copy: it is dropped, and not made again this visit. A network fault
        // says nothing against it, and is what the copy is for.
        if (smartBufferFor == mediaId && !isNetworkFault(error)) {
            stopSmartBuffer()
            smartBufferFailed += mediaId
        }
        // A local file that is not there is the one failure retrying cannot
        // touch, and the only one where the fix is to stop asking for the file.
        //
        // Everything below this point recovers a *stream*: it discards cached
        // bytes, releases the choice of who serves the track, and prepares the
        // same item again. Against `file:///…/Drake - Janice STFU.m4a` that is
        // all wasted — the uri is baked into the item already in the timeline,
        // so `prepare()` reopens the identical dead path and fails identically.
        // Observed as eight `ERROR_CODE_IO_FILE_NOT_FOUND`s in three seconds
        // against a download whose file had been deleted from a file manager,
        // ending in a track that simply refused to play.
        //
        // Rebuilding the item without its local uri is what turns that into a
        // stream, and dropping the record is what stops the next play walking
        // into the same hole. Deliberately ahead of the verdict and the attempt
        // budget below: this is not an attempt spent, it is a different source.
        if (error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND &&
            restreamMissingLocalFile(player, item, uri, position)
        ) {
            return
        }
        // A manifest read as audio is not a broken stream, and everything below
        // this line would treat it as one. Ahead of the verdict and the attempt
        // budget for the same reason as the local-file case above: this is not
        // an attempt spent on the same stream, it is the same stream opened
        // correctly for the first time.
        if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED &&
            replayAsManifest(player, item, uri, position)
        ) {
            return
        }
        // A 429/503 from the server holding the upgraded copy is not that copy
        // being wrong — it is the server asking for a pause. Retry-After and
        // the host rest have already been applied by the data source and the
        // load policy; what is left is to continue the same recording from a
        // different verified source, or fall back to YouTube when there is
        // none.
        rateLimitOf(error)?.let { rate ->
            if (resumeRateLimited(item, uri, position, rate)) return
        }
        // An addon/JioSaavn stream gets one chance. If it fails after selection,
        // retrying the ordinary item only lets the same deterministic lookup win
        // again. Rebuild it as an explicit YouTube request instead. This also
        // clears a DASH/HLS MIME left on an upgraded item, which otherwise makes
        // Media3 parse YouTube's WebM bytes as a manifest forever.
        if (fallbackFailedAlternativeToYouTube(item, uri, position, error)) return
        // Giving up on the *retry*, not on everything below it.
        //
        // A track that has exhausted its attempts is not finished with.
        // [recoveries] is cleared the moment any track becomes current, so the
        // listener who presses play again gets a fresh count — and used to get,
        // along with it, the exact URL that had just failed three times.
        // [StreamChoice] outlives this method by [StreamChoice.TTL_MS], and the
        // resolving factory reads it *before* it resolves anything, so the
        // replay failed instantly and in silence: no resolve logged, no lookup
        // attempted, and none of the refusals recorded below ever consulted,
        // because reaching them means getting as far as resolving. Fifteen
        // minutes of a track that cannot be played and does not even try, which
        // to the listener is a track that is permanently broken. Reported as
        // "sometimes songs don't play even if I've played it before", and the
        // 1.4 log of one shows it exactly — a selection, five seconds, a 404,
        // and not one resolver line in between.
        //
        // So everything from here to the discard runs either way, and only the
        // seek-and-prepare at the end is skipped.
        //
        // A verdict counts as exhausting the attempts immediately. The resolver
        // only throws [StreamResolver.PermanentlyUnplayableException] once it has
        // established that no client, no session and no extraction can serve the
        // track, so the two further attempts this would otherwise spend are two
        // more full walks for an answer already in hand — and in the report they
        // were exactly that, at roughly seventeen youtubei requests each.
        val verdict = permanentReason(error)
        // A bot challenge is about the network, not the track. It must not be
        // remembered as an unplayable verdict, and it must not walk the queue:
        // one stop with the reason on screen is the honest answer, and the
        // same track plays as soon as the challenge clears.
        val botChallenge = isBotChallenge(error)
        val givingUp = verdict != null || attempts > MAX_RECOVERIES || botChallenge
        // A track that has never made a sound has *failed to start*, whatever
        // the error was, and the queue should move past it once the attempts are
        // spent — see [skipReason]. Read here rather than after the delay below,
        // because the seek-and-prepare of an unrelated recovery could move the
        // player on in between.
        val neverStarted = audibleMediaId != mediaId
        if (verdict != null) {
            TrackLog.w("BitChord", "$mediaId cannot be played: $verdict", about = mediaId)
        } else if (givingUp) {
            TrackLog.w("BitChord", "$mediaId has failed $attempts times; leaving it alone", about = mediaId)
        }
        // The upgraded rendition goes with the cache entry it lived in, so the
        // marker on the URI would otherwise point at nothing.
        QualityUpgrade.forget(mediaId)
        // A track that died on an upgraded URI died on the *upgrade*, and it
        // must not be offered that same swap again the moment it recovers.
        // Left unrecorded, the second look starts over on the retry, finds the
        // same FLAC at the same dead URL, cuts the audio for it again, and
        // fails again — twice more before [MAX_RECOVERIES] stops it. Observed
        // on a Tidal URL answering ERROR_CODE_IO_BAD_HTTP_STATUS.
        //
        // This is also the other half of what [StreamChoice.isSubstitute]
        // cannot see below: a track that started on YouTube and swapped to a
        // module mid-song (see [QualityUpgrade]) was remembered by
        // [StreamChoice] as an *un*substituted YouTube choice — the swap
        // never went through [StreamChoice.remember] at all — so a die on
        // this URI is invisible to the `isSubstitute` check even though it is
        // exactly the same failure: a module handed over a URL it cannot
        // actually serve. Left as it was, [resolveWithModulePriority] — the
        // only place that reads [StreamChoice.substitutesRefused] — kept
        // racing the same broken module on every single retry, because
        // nothing had ever told it to stop. Observed on a Tidal DASH manifest
        // that came back malformed 23 times in two minutes, once for every
        // tap of the play button.
        val diedOnModuleStream = uri?.let(QualityUpgrade::cacheTag)
            ?.let { it == "hifi" || it.startsWith("hifi-") } == true
        if (diedOnModuleStream) {
            QualityUpgrade.refuseUpgrades(mediaId)
        }
        // Whatever failed took its claimed format with it. The stream that
        // recovers is a different one and has not promised anything yet, so
        // leaving the old claim behind is how a badge earned by a FLAC ends up
        // sitting over the Opus that replaced it.
        NerdStats.clearDeclared(mediaId)
        // A track that died on a substituted stream died on the *substitution*,
        // and the retry must not be free to make the same one again. The lookup
        // behind it is deterministic and, by the second attempt, cached — so it
        // wins the race against YouTube by the same margin it won it the first
        // time and hands back the identical dead URL, until [MAX_RECOVERIES]
        // stops trying. That is a track that never plays at all while a working
        // YouTube URL sits in [StreamResolver]'s cache, resolved and unused.
        // The same reasoning as [QualityUpgrade.refuseUpgrades] above, for the
        // substitution that happens *before* the first note rather than after.
        // Read before the forget below, which is what clears the evidence.
        uri?.getQueryParameter("v")
            ?.takeIf { diedOnModuleStream || StreamChoice.isSubstitute(it) }
            ?.let { videoId ->
                StreamChoice.refuseSubstitutes(videoId)
                TrackLog.w(
                    "BitChord",
                    "$videoId broke on a substituted stream; YouTube serves it for now",
                    about = mediaId,
                )
                // And no swapping back to it mid-song either: the second look asks
                // the same catalogues the same question and would cut the audio that
                // just recovered to land on the same refusal.
                QualityUpgrade.refuseUpgrades(videoId)
            }
        uri?.getQueryParameter("v")?.let(StreamChoice::forget)
        // Read now, not after the delay: it describes the failure, and the
        // connection may be back by then.
        val networkFault = isNetworkFault(error)
        // A definitive refusal is not a retry. The resolver has already ruled
        // the id out (and remembered it), so walking the same clients again
        // only repeats an answer that cannot change — the reported case spent
        // ~8s per attempt and three attempts before skipping a song whose other
        // uploads were playable all along. Look for another version of the same
        // recording instead; only skip when there is none.
        if (UnplayableRecovery.isDefinitive(verdict, StreamResolver.isUnplayable(mediaId))) {
            // [KO] C4c-1: a slow proxy's budget exit still switches or skips, but is not stored.
            verdict?.takeIf { StreamResolver.isFinalVerdict(error) }?.let { StreamResolver.markUnplayable(mediaId, it) }
            switchToAlternateOrSkip(
                mediaId = mediaId,
                song = item.toSong(),
                uri = uri,
                reason = verdict ?: "이 트랙은 재생할 수 없습니다",
                networkFault = networkFault,
                // A verdict is not a retry: even an HTTP-status failure must
                // not send the known-dead id back through reResolveTrack,
                // whose 10s budget used to run before the cached alternate or
                // the skip. Only a non-definitive id may be re-asked.
                trySameVideoFirst = verdict == null &&
                    !StreamResolver.isUnplayable(mediaId) &&
                    isHttpRefusal(error) &&
                    uri?.getQueryParameter("v") != null,
                // Another upload of the same song is a different recording. It
                // is a fair rescue for a track that never made a sound, and a
                // mid-song swap for one that did — which this must not do.
                allowAlternateRecording = neverStarted,
            )
            return
        }
        scope.launch(TrackLog.about(mediaId)) {
            // Long enough for the released source to let go of the cache keys
            // about to be removed, short enough to read as a stutter.
            delay(RECOVERY_DELAY_MS)
            uri?.let { withContext(Dispatchers.IO) { AudioCache.discard(it, keepComplete = networkFault) } }
            // The bytes go even when nothing is going to be prepared after
            // them. A half-filled entry whose owner has just been forgotten is
            // the seam this file's [StreamChoice] note is about: the next play
            // resolves freely, lands on a different source, and streams it into
            // the middle of the last one. Releasing the choice without dropping
            // the bytes would trade one stuck track for a corrupt one.
            if (givingUp) {
                // A track nobody can play must not leave the player parked in
                // IDLE on it. Nothing else in this service calls prepare() again,
                // so before this the queue simply stopped: the notification kept
                // showing the song, the play button kept doing nothing, and from
                // the outside that is indistinguishable from a hung app — which
                // is what the report describes and what "it was stuck on my
                // phone too" means. Moving on is the only honest answer.
                val reason = skipReason(verdict, error, neverStarted, attempts)
                if (reason != null) {
                    withContext(Dispatchers.Main) { skipPastUnplayable(mediaId, reason) }
                } else {
                    // Nothing is going to skip — a track that died mid-song, or
                    // a queue that has failed many in a row. The player stays
                    // where it is, so this is the only place the listener can
                    // learn that it is not just buffering.
                    reportPlaybackFailure(mediaId, R.string.playback_error)
                }
                return@launch
            }
            withContext(Dispatchers.Main) {
                val player = this@PlaybackService.player ?: return@withContext
                if (player.currentMediaItem?.mediaId != mediaId) return@withContext
                TrackLog.d("BitChord", "retrying $mediaId from ${position}ms")
                // Claimed before the seek, so the transition it may fire is
                // recognised as this retry rather than read as a fresh start and
                // handed a fresh attempt budget.
                retryingMediaId = mediaId
                player.seekTo(player.currentMediaItemIndex, position)
                player.prepare()
            }
        }
    }

    /**
     * Continues an upgraded track whose host answered 429/503 from another
     * verified source of the *same recording*, or from YouTube when there is
     * none.
     *
     * The replacement is checked twice: [SourceResolver.upgradeFor] applies the
     * usual length and original-recording bars, and [HqResumePolicy] compares
     * the H1 verification offsets when the store has them. A different cut of
     * the song is not an acceptable splice, however good its bitrate.
     *
     * @return true when this path has taken ownership of the recovery. The
     *   replacement happens on [scope] after the usual recovery delay so the
     *   released data source can let go of its socket.
     */
    private fun resumeRateLimited(
        item: MediaItem,
        uri: Uri?,
        position: Long,
        rate: RateLimit,
    ): Boolean {
        val playbackUri = uri ?: return false
        // This path needs a target and a rendition marker; ordinary module
        // streams keep their existing fallback.
        if (QualityUpgrade.cacheTag(playbackUri)?.startsWith("hifi") != true) return false
        val mediaId = item.mediaId
        val target = SourceResolver.targetIn(playbackUri)
        if (target.title.isBlank() || target.isVideo) return false
        val failed = QualityUpgrade.forcedStream(playbackUri)
        val failedSource = failed?.sourceConfigId ?: playbackUri.getQueryParameter("s")
        val failedHost = HqHostTracker.hostOf(failed?.url ?: playbackUri.toString())
        HqHostTracker.noteRateLimited(failedHost, rate.header, rate.code)
        val failedVerified = HqVerificationStore.get(this, mediaId, failedSource, failed?.trackId)
        val retryAfterSec =
            (HqRetryPolicy.retryAfterMs(rate.header, System.currentTimeMillis())
                ?: HqRetryPolicy.backoffMs(0)) / 1000L

        scope.launch(TrackLog.about(mediaId)) {
            delay(RECOVERY_DELAY_MS)
            val sources = mutableSetOf<String>()
            val hosts = mutableSetOf<String>()
            failedSource?.let(sources::add)
            failedHost?.let(hosts::add)
            var chosen: SourceStream? = null
            var chosenVerified: HqVerificationStore.Verified? = null // [KO] NR-1
            for (attempt in 0 until MAX_UPGRADE_CANDIDATES) {
                val candidate = withContext(Dispatchers.IO) {
                    SourceResolver.upgradeFor(
                        target = target,
                        playing = failed?.format,
                        servedBy = failedSource,
                        excludeSources = sources,
                        excludeHosts = hosts,
                        // Another source at the same rung is the point of this
                        // path: the track was already at the listener's chosen
                        // quality, and falling to YouTube is the last resort.
                        allowSameRendition = true,
                    )
                } ?: break
                val verified = withContext(Dispatchers.IO) {
                    withTimeoutOrNull(RESUME_VERIFY_TIMEOUT_MS) {
                        HqAudioVerify.verify(this@PlaybackService, mediaId, target, candidate)
                    }
                }
                if (verified != null &&
                    HqResumePolicy.sameRecording(
                        failedVerified?.offsetMs,
                        failedVerified?.rate,
                        verified.offsetMs,
                        verified.rate,
                    ) &&
                    HqResumePolicy.sameOrBetterRendition(failed?.format, candidate.format)
                ) {
                    chosen = candidate
                    chosenVerified = verified // [KO] NR-1
                    break
                }
                candidate.sourceConfigId?.let(sources::add)
                HqHostTracker.hostOf(candidate.url)?.let(hosts::add)
            }

            val alternate = chosen
            if (alternate != null) {
                // [KO] NR-1: from the failed copy's clock onto the new copy's.
                val resumeMs = HqSwapPolicy.resumeAtMs(
                    position,
                    failedVerified?.offsetMs,
                    failedVerified?.rate,
                    chosenVerified?.offsetMs,
                    chosenVerified?.rate,
                )
                withContext(Dispatchers.Main) {
                    val live = player ?: return@withContext
                    if (live.currentMediaItem?.mediaId != mediaId) return@withContext
                    val upgraded = QualityUpgrade.upgradedUri(playbackUri.toString())
                    QualityUpgrade.force(mediaId, alternate)
                    HqHostTracker.beginDownload(mediaId, HqHostTracker.hostOf(alternate.url))
                    swappingMediaId = mediaId
                    live.replaceMediaItem(
                        live.currentMediaItemIndex,
                        item.buildUpon()
                            .setUri(upgraded)
                            .withResolvedStreamType(alternate.url)
                            .build(),
                    )
                    live.seekTo(live.currentMediaItemIndex, resumeMs) // [KO] NR-1
                    live.prepare()
                    StreamChoice.remember(mediaId, alternate, substituted = true)
                    NerdStats.onSourceStream(
                        mediaId,
                        alternate.format,
                        alternate.sourceConfigId?.let { SourceRegistry.config(it)?.displayName }
                            ?: "Source",
                    )
                    scope.launch {
                        AudioCache.cacheWholeRendition(
                            Uri.parse(upgraded),
                            item.mediaMetadata.title?.toString(),
                        )
                    }
                }
                val name = alternate.sourceConfigId
                    ?.let { SourceRegistry.config(it)?.displayName }
                    ?: "source"
                TrackLog.w(
                    "BitChord",
                    "hq-stream: ${failedHost ?: "?"} ${rate.code} " +
                        "retry-after=${retryAfterSec}s; resumed via $name at ${resumeMs}ms (copy ${position}ms)",
                    about = mediaId,
                )
                return@launch
            }

            // Same recording nowhere: the existing last resort is YouTube.
            // Only this playback gives up on the upgrade — see
            // [QualityUpgrade.refuseUpgrades] and [QualityUpgrade.onPlaybackStarted].
            QualityUpgrade.refuseUpgrades(mediaId)
            QualityUpgrade.forget(mediaId)
            playbackUri.getQueryParameter("v")?.let(StreamChoice::forget)
            val youtubeSeekMs = HqSwapPolicy.resumeAtMs(position, failedVerified?.offsetMs, failedVerified?.rate, null, null) // [KO] C4c-3 / NR-1
            withContext(Dispatchers.Main) {
                val live = player ?: return@withContext
                if (live.currentMediaItem?.mediaId != mediaId) return@withContext
                val fallback = item.toYouTubeFallbackMediaItem() ?: return@withContext
                swappingMediaId = mediaId
                live.replaceMediaItem(live.currentMediaItemIndex, fallback)
                // [KO] C4c-3: back onto YouTube's clock through the failing copy's verdict.
                live.seekTo(live.currentMediaItemIndex, youtubeSeekMs)
                live.prepare()
            }
            TrackLog.w(
                "BitChord",
                "hq-stream: ${failedHost ?: "?"} ${rate.code} " +
                    "retry-after=${retryAfterSec}s; resumed via youtube at ${youtubeSeekMs}ms (copy ${position}ms)",
                about = mediaId,
            )
        }
        return true
    }

    /**
     * Replaces a failed addon/JioSaavn/quality-upgrade rendition with YouTube
     * audio and never offers the failed source again during this playback.
     */
    private fun fallbackFailedAlternativeToYouTube(
        item: MediaItem,
        uri: Uri?,
        position: Long,
        error: PlaybackException,
    ): Boolean {
        val playbackUri = uri ?: return false
        // A track the listener picked from an addon is that addon's or nothing:
        // a YouTube Opus copy under it is a different, lesser recording they
        // did not ask for. Let the ordinary retry/skip path deal with it.
        if (playbackUri.authority == "source") return false
        val videoId = playbackUri.getQueryParameter("v")
        val substituted = videoId?.let(StreamChoice::isSubstitute) == true
        if (!PlaybackFallback.isAlternative(playbackUri.toString(), substituted)) return false
        return replaceWithYouTube(
            item = item,
            playbackUri = playbackUri,
            position = position,
            keepComplete = isNetworkFault(error),
            why = "failed on a higher-quality source",
        )
    }

    /**
     * Puts [item] back on YouTube's own audio at [position], and never offers
     * the source it was on again during this playback. Shared by a stream that
     * failed and one that opened fine and turned out to be the wrong length —
     * see [checkSubstituteLength].
     *
     * @param keepComplete see [AudioCache.discard]: true only when the fault
     *   was the network's, so the bytes on disk are not to blame.
     */
    private fun replaceWithYouTube(
        item: MediaItem,
        playbackUri: Uri,
        position: Long,
        keepComplete: Boolean,
        why: String,
    ): Boolean {
        val videoId = playbackUri.getQueryParameter("v")
        val fallback = item.toYouTubeFallbackMediaItem() ?: return false
        val mediaId = item.mediaId
        // [KO] C4c-3: [position] is on the failing copy's clock. Read its verdict
        // before the forgets below clear what names that copy.
        val playing = if (position > 0L) currentPlayingVerification(mediaId) else null
        val youtubeSeekMs = HqSwapPolicy.fallbackSeekMs(position, playing?.offsetMs, playing?.rate)

        QualityUpgrade.forget(mediaId)
        QualityUpgrade.refuseUpgrades(mediaId)
        videoId?.let {
            StreamChoice.refuseSubstitutes(it)
            StreamChoice.forget(it)
        }
        NerdStats.clearDeclared(mediaId)
        recoveries.remove(mediaId)
        TrackLog.w(
            "BitChord",
            "$mediaId $why; falling back to YouTube audio",
            about = mediaId,
        )

        scope.launch(TrackLog.about(mediaId)) {
            delay(RECOVERY_DELAY_MS)
            withContext(Dispatchers.IO) { AudioCache.discard(playbackUri, keepComplete = keepComplete) }
            withContext(Dispatchers.Main) {
                val live = this@PlaybackService.player ?: return@withContext
                if (live.currentMediaItem?.mediaId != mediaId) return@withContext
                swappingMediaId = mediaId
                live.replaceMediaItem(live.currentMediaItemIndex, fallback)
                live.seekTo(live.currentMediaItemIndex, youtubeSeekMs) // [KO] C4c-3
                live.prepare()
            }
        }
        return true
    }

    /**
     * Swaps a track whose downloaded file has gone missing back onto a stream,
     * in place and at the same position.
     *
     * The file was downloaded and then deleted from under the app — a file
     * manager, a cleaner, a wiped SD card — leaving [Downloads]' record pointing
     * at nothing. [Song.toMediaItem] checks that record before it builds an
     * item, but only at build time: an item already sitting in the timeline was
     * built when the file was still there can retain that stale URI while it
     * waits in the live queue. This is the other end of that, and the only one
     * that can see the file is gone rather than guess.
     *
     * The record goes first, then the item is rebuilt from its own metadata with
     * the local uri stripped, which sends [Song.toMediaItem] down its streaming
     * branch. Position is kept, so this reads as the hiccup [recoverFrom] is
     * written around rather than the song starting over.
     *
     * @return false when this is not that situation and the caller should carry
     *   on with its ordinary stream recovery — including the case where stripping
     *   the local uri changes nothing, which is a device-library track whose
     *   mediaId *is* the missing file and for which there is no stream to fall
     *   back to. Returning true there would be a swap that fixes nothing, on a
     *   loop.
     */
    private fun restreamMissingLocalFile(
        player: ExoPlayer,
        item: MediaItem,
        uri: Uri?,
        position: Long,
    ): Boolean {
        val scheme = uri?.scheme
        if (scheme != "file" && scheme != "content") return false
        val mediaId = item.mediaId
        val restreamed = item.toSong().copy(localUri = null, localPath = null).toMediaItem()
        // An accepted upgrade may have been written over a file URI; its bytes
        // are now the stream. Rebuilding it from the song would drop the swap.
        if (QualityUpgrade.replacementDropsUpgrade(
                uri?.toString(),
                restreamed.localConfiguration?.uri?.toString(),
            )
        ) {
            TrackLog.w(
                "BitChord",
                "$mediaId is playing an accepted upgrade; not restreaming its missing file",
                about = mediaId,
            )
            return false
        }
        val forgot = Downloads.forgetMissing(mediaId, uri?.toString()) // [KO] u1121 LIBRARY-1
        if (restreamed.localConfiguration?.uri == uri) {
            TrackLog.w(
                "BitChord",
                "$mediaId is a local file that is gone and has no stream behind it",
                about = mediaId,
            )
            return false
        }

        TrackLog.w(
            "BitChord",
            if (forgot) "$mediaId was downloaded but $uri is gone; streaming it instead"
            else "$mediaId: $uri is gone; record kept, reopening ${restreamed.localConfiguration?.uri}", // [KO] u1121
            about = mediaId,
        )
        // Not claimed as [retryingMediaId], unlike the seek-and-prepare retry
        // below: that flag exists to stop a retry against the *same* stream
        // refilling its own attempt budget, and this is a different source
        // entirely. Letting the transition clear the count is the right answer
        // here — a stream that has never been tried deserves the full budget.
        recoveries.remove(mediaId)
        player.replaceMediaItem(player.currentMediaItemIndex, restreamed)
        player.seekTo(player.currentMediaItemIndex, position)
        player.prepare()
        return true
    }

    /**
     * Reopens a track whose stream turned out to be a manifest, with the type
     * declared this time.
     *
     * The net under everything else in this file that tries not to reach a
     * manifest through a progressive source — [StreamContainer] has the full
     * account of why one cannot be played that way and how it happens anyway.
     * The live path now declines to substitute one at all, but that is only the
     * `bitchord://watch?v=…` half: a track queued from a module's own search
     * results plays through `bitchord://source?…`, is resolved by that module
     * and by nothing else, and has no YouTube copy to start on. For those there
     * is no choice to make in advance, and this is the only place that can see
     * what actually came back.
     *
     * What makes it safe to act on is that the URL is not in doubt. The
     * resolving data source records what it served ([StreamContainer.served]),
     * so this is not an inference from an error code — the error only says
     * "nothing could read these bytes", and the record says the bytes were an
     * `.mpd`. Declaring the type is then most of the fix: same resolved URL,
     * same position, a `DashMediaSource` instead of a progressive one. The
     * virtual playback URI must also differ, because Media3 otherwise updates
     * the existing progressive source in place and never asks
     * [DefaultMediaSourceFactory] to build the DASH source.
     *
     * The cached bytes go first. They are the manifest, written under the
     * track's ordinary key by the read that failed, and leaving them there
     * invites the segments that follow to be appended to an index — the seam
     * this file's [StreamChoice] note is about, reached from a new direction.
     * [StreamChoice] itself is deliberately left alone: the whole point is to
     * come back to the *same* stream, and forgetting the pin would send the
     * reopen off to race for a different one.
     *
     * @return false when this is not that situation — no record, nothing
     *   manifest-shaped, or an item that already declares its type and so has
     *   failed for some other reason — and the caller should carry on with its
     *   ordinary stream recovery.
     */
    private fun replayAsManifest(
        player: ExoPlayer,
        item: MediaItem,
        uri: Uri?,
        position: Long,
        beforeRead: Boolean = false,
    ): Boolean {
        val mediaId = item.mediaId
        // Already declared, and still unreadable: this is a real failure and
        // re-preparing the identical item would only spend the budget on it.
        if (item.localConfiguration?.mimeType != null) return false
        val mime = StreamContainer.manifestServing(mediaId) ?: return false
        val playbackUri = uri ?: return false
        val reopenedUri = StreamContainer.markedForManifestReopen(playbackUri.toString(), mime)
        if (reopenedUri == playbackUri.toString()) return false

        if (beforeRead) {
            TrackLog.d("BitChord", "opening $mediaId as $mime before reading media", about = mediaId)
        } else {
            TrackLog.w(
                "BitChord",
                "$mediaId was served a manifest through a progressive source; reopening it as $mime",
                about = mediaId,
            )
        }
        // Not claimed as [retryingMediaId], on the same reasoning as
        // [restreamMissingLocalFile]: that flag stops a retry against the same
        // stream refilling its own budget, and this is the first attempt this
        // stream has had that could possibly work.
        recoveries.remove(mediaId)
        val declared = item.buildUpon()
            // MIME selects DashMediaSource/HlsMediaSource; the marker makes
            // Media3 actually rebuild rather than update ProgressiveMediaSource.
            .setUri(reopenedUri)
            .setMimeType(mime)
            .build()
        scope.launch(TrackLog.about(mediaId)) {
            withContext(Dispatchers.IO) { AudioCache.discard(playbackUri) }
            withContext(Dispatchers.Main) {
                val live = this@PlaybackService.player ?: return@withContext
                // The queue can move while the discard runs, and replacing the
                // current item then would rewrite whatever the listener skipped
                // to instead.
                if (live.currentMediaItem?.mediaId != mediaId) return@withContext
                live.replaceMediaItem(live.currentMediaItemIndex, declared)
                live.seekTo(live.currentMediaItemIndex, position)
                live.prepare()
            }
        }
        return true
    }

    /**
     * Why a track that has run out of attempts should be left behind, or null
     * to park on it as the queue used to.
     *
     * Two things get past here.
     *
     * A [verdict] always does, unconditionally and exactly as it did before this
     * function existed: the resolver has established the track cannot be served
     * by anyone, and a playlist with a run of age-gated or region-locked tracks
     * in it should walk straight through them.
     *
     * Everything else gets past only when the track never made a sound. The
     * error itself is not consulted — a 403, a dead socket, a codec that will
     * not initialise and a cache entry that will not open are all, from the
     * listener's side, the same event: they pressed play and nothing happened.
     * Waiting for a *classification* of that is what left the queue parked on
     * tracks whose only sin was an error nobody had taught the service to name.
     * What is consulted is [neverStarted], because the one failure that must not
     * move the queue is the one in the middle of a song someone is listening to:
     * the attempts are spent, the recovery has already put them back where they
     * were twice, and jumping to the next track at that point would take the
     * song away rather than rescue it.
     *
     * [MAX_CONSECUTIVE_SKIPS] is the floor under the rest. Nothing here can tell
     * a broken track from a broken network, and offline every track in the queue
     * fails identically — so without a limit a dropped connection would quietly
     * walk to the end of the queue, spending a full attempt budget per track,
     * and hand back a queue the listener no longer recognises. Stopping instead
     * leaves the error on the player, which is what puts a message on screen,
     * and leaves the queue where it was. The count only resets when something
     * actually plays, so a working track anywhere in a bad patch restores the
     * full allowance.
     *
     * A verdict is normally a statement about one track rather than a guess,
     * so the plain error allowance above does not apply to it and a run of
     * region-locked rows still walks through. It has its own, much larger
     * bound ([UnplayableRecovery.MAX_CONSECUTIVE_VERDICT_SKIPS]) only to stop
     * a duplicated row or repeat-one from handing the same id back after every
     * skip for ever — see [verdictSkipReason], which the definitive branch
     * calls too rather than skipping around it.
     */
    private fun skipReason(
        verdict: String?,
        error: PlaybackException,
        neverStarted: Boolean,
        attempts: Int,
    ): String? {
        if (verdict != null) return verdictSkipReason(verdict)
        if (isBotChallenge(error)) {
            TrackLog.w(
                "BitChord",
                "YouTube's bot check blocked playback; stopping here instead of skipping the queue",
            )
            return null
        }
        if (!neverStarted) return null
        if (consecutiveErrorSkips >= MAX_CONSECUTIVE_SKIPS) {
            TrackLog.w(
                "BitChord",
                "$MAX_CONSECUTIVE_SKIPS tracks in a row failed to start; " +
                    "this is the queue or the connection, not the track — stopping here",
            )
            return null
        }
        consecutiveErrorSkips++
        return "failed to start after $attempts attempts (${error.errorCodeName})"
    }

    /**
     * The single gate for a definitive refusal, used both by [skipReason] and
     * by the alternate/skip path so that path cannot bypass the verdict cap.
     *
     * @return the reason to skip with, or null when the same id has already
     *   been handed back [UnplayableRecovery.MAX_CONSECUTIVE_VERDICT_SKIPS]
     *   times in a row and the queue should stay where it is.
     */
    internal fun verdictSkipReason(reason: String): String? {
        if (!UnplayableRecovery.allowsVerdictSkip(consecutiveVerdictSkips)) {
            TrackLog.w(
                "BitChord",
                "${UnplayableRecovery.MAX_CONSECUTIVE_VERDICT_SKIPS} unplayable rows in a row; " +
                    "this id keeps coming back — stopping here",
            )
            return null
        }
        consecutiveVerdictSkips++
        return reason
    }

    /**
     * Leave a track the resolver has ruled out and carry on down the queue.
     *
     * The item is left in place rather than removed: the listener queued it, and
     * the reason it cannot be played is usually temporary in a way this service
     * cannot see the end of — signing in clears an age gate, travelling clears a
     * region block, and a stream that 403s now resolves again in an hour.
     * Removing it would quietly rewrite a queue on the strength of a ten-minute
     * verdict.
     *
     * Whether a failure has earned this at all is [skipReason]'s decision, not
     * this method's; by here the answer is yes.
     *
     * With nothing after it there is nowhere to go, and stopping is then the
     * correct end state rather than a failure to recover: the error stays on the
     * player, which is what the desktop and party screens read, and
     * [reportPlaybackFailure] tells the listener in a toast — the Android player
     * UI leaves [PlayerState.error] to those screens and says nothing itself.
     */
    internal fun skipPastUnplayable(mediaId: String, reason: String) {
        val exoPlayer = player ?: return
        // The forced high-quality stream is gone with this item; keeping its
        // Candidate would let a later play of the same id verify against bytes
        // that are no longer the ones playing.
        blockedStartCandidates.remove(mediaId)
        if (exoPlayer.currentMediaItem?.mediaId != mediaId) return
        if (!exoPlayer.hasNextMediaItem()) {
            // Nothing is queued after it, but AutoPlay may still be able to
            // supply a next track. Ask before giving up; the timeline
            // callback moves on when the refill lands, so this stays
            // event-driven rather than waiting on a timer.
            if (tryAutoplayRefillBeforeStopping(exoPlayer, mediaId)) {
                TrackLog.w(
                    "BitChord",
                    "$reason — nothing after it; AutoPlay refill requested",
                    about = mediaId,
                )
                reportPlaybackFailure(mediaId, R.string.playback_error)
                return
            }
            TrackLog.w("BitChord", "$reason — and nothing after it in the queue", about = mediaId)
            reportPlaybackFailure(mediaId, R.string.playback_error)
            return
        }
        TrackLog.w("BitChord", "$reason — skipping to the next track", about = mediaId)
        TrackLog.d("BitChord", "cmd: next from failure", about = mediaId)
        if (summarySong?.videoId == mediaId) summaryEndedOverride = "error"
        reportPlaybackFailure(mediaId, R.string.playback_unplayable_skipped)
        exoPlayer.seekToNextMediaItem()
        // No play() here: an error does not clear playWhenReady, so prepare()
        // resumes exactly as far as the listener had asked for. Calling play()
        // would un-pause a queue they had paused.
        exoPlayer.prepare()
    }

    private fun tryAutoplayRefillBeforeStopping(exoPlayer: ExoPlayer, mediaId: String): Boolean =
        koTryAutoplayRefillBeforeStopping(exoPlayer, mediaId) // [KO] autoplay-refill

    private fun switchToAlternateOrSkip(
        mediaId: String,
        song: Song,
        uri: Uri?,
        reason: String,
        networkFault: Boolean,
        trySameVideoFirst: Boolean = false,
        allowAlternateRecording: Boolean = true,
    ) {
        koSwitchToAlternateOrSkip(
            mediaId,
            song,
            uri,
            reason,
            networkFault,
            trySameVideoFirst,
            allowAlternateRecording,
        ) // [KO] unplayable-recovery
    }

    /** Ids with an alternate lookup already running, so one failure starts one search. */
    internal val alternateLookups = ConcurrentHashMap.newKeySet<String>() // [KO] unplayable-recovery

    private fun verifyBlockedStartCandidate(exoPlayer: ExoPlayer) =
        koVerifyBlockedStartCandidate(exoPlayer) // [KO] blocked-start-verify

    private fun Song.withAlternateRecording(alternate: Song): Song =
        koWithAlternateRecording(alternate) // [KO] alternate-recording

    private fun MediaItem.withAlternateRecording(alternate: Song): MediaItem =
        koWithAlternateRecording(alternate) // [KO] alternate-recording

    private fun reportPlaybackFailure(mediaId: String, message: Int) =
        koReportPlaybackFailure(mediaId, message) // [KO] playback-failure

    private fun isBotChallenge(error: Throwable?): Boolean =
        koIsBotChallenge(error) // [KO] bot-challenge

    private fun permanentReason(error: Throwable?): String? {
        var cause = error
        var depth = 0
        while (cause != null && depth++ < PERMANENT_CAUSE_DEPTH) {
            if (cause is StreamResolver.PermanentlyUnplayableException) {
                return cause.message ?: "이 트랙은 재생할 수 없습니다"
            }
            // A resolver that recorded the verdict but had to rethrow the
            // layer's own exception still leaves the answer in the message:
            // NewPipe files a copyright claim under ParsingException, and
            // InnerTubeX only puts it in StreamResolveException's text.
            UnplayableReason.fromMessage(cause.message)?.let { return it }
            cause = cause.cause?.takeIf { it !== cause }
        }
        return null
    }

    /**
     * The track whose item this service is about to replace under it, so that
     * [Player.Listener.onMediaItemTransition] can tell a quality swap from the
     * queue actually moving on. Cleared by the transition it describes.
     */
    internal var swappingMediaId: String? = null

    /**
     * When the audio was last cut for a quality swap, so the analytics listener
     * can say how long it stayed cut. Null except across a swap.
     */
    internal var swapCutAt: Long? = null

    /**
     * How long ago the audio was cut, while that is still the swap in hand. A
     * smooth swap adopts a player that has already started, so nothing clears the
     * mark, and the next unrelated decoder used to report it: `swap seam: 147204ms
     * of silence` on a track that never stopped (phone 11-06).
     */
    private fun swapCutAgeMs(): Long? {
        val age = SystemClock.elapsedRealtime() - (swapCutAt ?: return null)
        if (age <= SWAP_CUT_RELEVANT_MS) return age
        swapCutAt = null
        return null
    }

    /**
     * The track [ExoPlayer.getAudioFormat] is currently describing.
     *
     * `audioFormat` is a property of the *renderer*, not of the queue item, and
     * it keeps naming the outgoing track's codec until the renderer has read a
     * sample of the incoming one. Anything that asks "what is playing right
     * now" in the moments after a transition is therefore told about the track
     * before it, and [adoptCachedTrack] is asked exactly there — a queue
     * advance is one of the places [lookForBetterCopy] runs from.
     *
     * Observed: 'Harleys In Hawaii' came up fifteen milliseconds after the
     * queue moved onto it, twenty seconds after the previous track had been
     * upgraded to FLAC. The renderer still said `audio/flac`, so a WebM Opus
     * stream — verified by the `1A 45 DF A3` on its cache entry — was written
     * off as "already lossless from cache" and, because that verdict is
     * recorded once and for good, never offered an upgrade again for the rest
     * of the session.
     */
    private var audioFormatFor: String? = null

    private fun prefetchLosslessForNextPlay(
        mediaId: String,
        uri: Uri?,
        stream: SourceStream,
        title: String?,
    ) = koPrefetchLosslessForNextPlay(mediaId, uri, stream, title) // [KO] hq-lossless

    private suspend fun swapLosslessMidSong(
        mediaId: String,
        uri: Uri,
        stream: SourceStream,
        title: String?,
        verified: HqVerificationStore.Verified,
        parkedBefore: SourceStream? = null, // [KO] swap missed 1
    ): Boolean = koSwapLosslessMidSong(mediaId, uri, stream, title, verified, parkedBefore) // [KO] hq-lossless

    private fun hqSwapDecision(
        mediaId: String,
        verified: HqVerificationStore.Verified,
    ): HqSwapPolicy.Decision = koHqSwapDecision(mediaId, verified) // [KO] hq-lossless

    private fun currentPlayingVerification(mediaId: String): HqVerificationStore.Verified? =
        koCurrentPlayingVerification(mediaId) // [KO] hq-lossless

    private suspend fun awaitPlayerCondition(
        timeoutMs: Long,
        vararg players: Player,
        condition: () -> Boolean,
    ): Boolean = koAwaitPlayerCondition(timeoutMs, *players, condition = condition) // [KO] hq-lossless

    private fun losslessAheadItem(item: MediaItem): MediaItem? =
        item.koLosslessAheadItemAtArm(this) // [KO] hq-lossless; nextprep fix 3 takes a late Direct proof

    private fun logHqAhead(mediaId: String) =
        koLogHqAhead(mediaId) // [KO] hq-lossless

    private fun refreshArmedIncomingLossless() =
        koRefreshArmedIncomingLossless() // [KO] hq-lossless

    /**
     * Starts the second look for the playing track, if it settled for less
     * than was asked for — see [QualityUpgrade].
     *
     * Runs at most once per track: [QualityUpgrade.lookAgain] drops the track
     * from its pending set whatever the answer, so the repeated calls this
     * gets cost nothing after the first. It needs to be called from several
     * places for that reason — a track becomes eligible at a different moment
     * depending on how it was reached. Called only from
     * `onIsPlayingChanged`, it fired for the first track of a session and for
     * nothing after it: the queue advancing while already playing is not a
     * change in `isPlaying`, so every track but the first kept a lookup that
     * had already found its FLAC and was never asked for it.
     *
     * Eligibility has two sources, because being resolved and being played are
     * not the same event. A track the resolver saw is already marked; a track
     * served from the disk cache was never resolved at all and is judged here
     * instead — see [adoptCachedTrack] and [QualityUpgrade.adoptUnresolved].
     */
    internal fun koRetryBetterCopy(on: ExoPlayer, mediaId: String) { // [KO] hq-tier
        if (on === player && on.currentMediaItem?.mediaId == mediaId) lookForBetterCopy(on)
    }

    private fun lookForBetterCopy(
        player: ExoPlayer,
        deferredProofs: List<Pair<TrackMatcher.Target, SourceStream>> = emptyList(), // [KO] quality proof
    ): Boolean {
        val item = player.currentMediaItem ?: return false
        val mediaId = item.mediaId
        val uri = item.localConfiguration?.uri
        val manual = manualUpgradeFor == mediaId
        // Nothing may be fetched for this row before it has made a sound: the
        // search would compete with the resolve that is trying to start it
        // (report 60). A cold start reaches the first-sound callback below and
        // is picked up there; a gapless or crossfaded advance is already
        // sounding and may go ahead.
        if (!manual &&
            !SongVersionPolicy.hasMadeFirstSound(mediaId, audibleMediaId) &&
            !player.isPlaying
        ) {
            return false
        }
        // [KO] Before the gates below: they close for a row with nothing better to find, and that row's cached copy is the one owed.
        if (uri != null) HqAudioVerify.auditCachedCopy(this, mediaId, uri)
        if (!com.music.bitchord.download.automaticHqLookAllowed(manual, AppSettings.heavyWorkAllowed)) { TrackLog.d("BitChord", "hq-look: $mediaId skipped low-power", about = mediaId); return false } // [KO] low power
        val alreadyPending = QualityUpgrade.isPending(mediaId)
        val shelved = QualityUpgrade.shelvedFor(mediaId)
            ?.takeIf { com.music.bitchord.ko.KoMuzo.servesUri(it, uri) } // [KO] muzo C: a parked Muzo file only for its own audio row
            ?.takeIf { !com.music.bitchord.ko.KoQualityUpgrade.isVideoRow(uri) } // [KO] fix1208: never re-offered to a video row
        if (deferredProofs.isNotEmpty()) {
            if (manual || shelved != null || !QualityUpgrade.couldStillUpgrade(mediaId, uri, resumingProof = true)) return false
        } else if (shelved == null && !alreadyPending && !QualityUpgrade.couldStillUpgrade(mediaId, uri)) {
            com.music.bitchord.ko.KoQualityUpgrade.logNoLook(mediaId, uri) // [KO] hq-tier
            if (manualUpgradeFor == mediaId) {
                val refusal = QualityUpgrade.refusalFor(mediaId, uri)
                TrackLog.i(
                    "BitChord",
                    "manual upgrade refused: $mediaId reason=${refusal.name.lowercase()}",
                    about = mediaId,
                )
                reportManualUpgrade(
                    mediaId,
                    getString(
                        when (refusal) {
                            QualityUpgrade.Refusal.MUSIC_VIDEO -> R.string.quality_upgrade_music_video
                            QualityUpgrade.Refusal.NO_SOURCE -> R.string.quality_upgrade_no_source
                            QualityUpgrade.Refusal.NO_STREAM -> R.string.quality_upgrade_unavailable
                            QualityUpgrade.Refusal.ALREADY_CHECKED -> R.string.quality_upgrade_no_better
                        },
                    ),
                )
            }
            return false
        }
        if (upgradeJob?.isActive == true) {
            // Already hunting for this track. One left over from a track the
            // queue has moved past is a different matter: it can only come
            // back with an answer about a song nobody is listening to, and
            // until it does it holds the slot the current track needs.
            //
            // Unless it is proving a stream it already found, which
            // [cancelStaleUpgradeJob] leaves alone — the fields below are then
            // handed to this track while that one runs on unreferenced, which
            // is all it needs: it carries its own media id and ends itself by
            // shelving what it proved.
            if (upgradeFor == mediaId) {
                if (manualUpgradeFor == mediaId) {
                    // A manual request joins the check already running for this
                    // track rather than starting a second one. The job re-reads
                    // this flag at its decision points and reports the result.
                    manualJoinedRunningUpgrade = true
                    val running = upgradeJob
                    TrackLog.d(
                        "BitChord",
                        "manual upgrade joined the check already running for $mediaId",
                        about = mediaId,
                    )
                    scope.launch {
                        running?.join()
                        if (manualUpgradeFor == mediaId) {
                            // The automatic pass ended without answering the
                            // manual request; start the manual pass now. The
                            // pass may have written its own "nothing" verdict
                            // and memoised the empty catalogue answers while
                            // this waiter was parked, so both are reopened
                            // immediately before the manual search.
                            manualJoinedRunningUpgrade = false
                            val live = player
                            if (live?.currentMediaItem?.mediaId == mediaId) {
                                SourceRegistry.clearCompletedAddonTrackCalls()
                                QualityUpgrade.askByHand(mediaId)
                                lookForBetterCopy(live)
                            } else {
                                manualUpgradeFor = null
                            }
                        }
                    }
                }
                return false
            }
            cancelStaleUpgradeJob()
        }
        upgradeFor = mediaId
        if (alreadyPending) {
            TrackLog.d("BitChord", "looking again for a better copy of $mediaId", about = mediaId)
        }
        upgradeJob = scope.launch(TrackLog.about(mediaId)) {
            // A manual request that joined after this pass started is answered
            // only by the waiter's manual search below, never by this pass's
            // automatic one — its search skipped resting sources and read the
            // memo. See [QualityUpgrade.defersAutomaticAnswerToManual].
            fun deferManualAnswer(): Boolean =
                QualityUpgrade.defersAutomaticAnswerToManual(
                    startedManual = manual,
                    manualPending = manualUpgradeFor == mediaId,
                    manualJoined = manualJoinedRunningUpgrade,
                )
            try {
                // A previous visit to this track already did all the expensive
                // parts and lost the swap to a skip. Nothing about the answer has
                // gone stale — the stream is still parked and its bytes are still
                // on disk — so this goes straight to the swap and skips the ten
                // seconds of catalogue searching it would otherwise repeat.
                if (shelved != null) {
                    if (manualUpgradeFor != mediaId) {
                        // A stream found earlier is still valid. A verified
                        // lossless copy replaces the song that is already
                        // sounding, exactly as a fresh find does; a lossy one
                        // is kept for the next play instead.
                        var targetTitle: String? = null
                        var verified: HqVerificationStore.Verified? = null
                        uri?.let { SourceResolver.targetIn(it) }?.let { target ->
                            val currentTier = currentTierFor(mediaId)
                            if (com.music.bitchord.ko.KoQualityUpgrade.refusesDowngrade(mediaId, target.title, currentFormatForNotice(mediaId), shelved.format)) { QualityUpgrade.forget(mediaId = mediaId); return@launch } // [KO] HQ-DOWN
                            // Only a lossless answer is used here — see
                            // [HqQuality.worthProving]. A lossy one used to be
                            // proved for an answer nothing reads.
                            val answer = if (HqQuality.worthProving(shelved.format)) {
                                HqAudioVerify.verify(this@PlaybackService, mediaId, target, shelved)
                            } else {
                                TrackLog.d(
                                    "BitChord",
                                    "upgrade for $mediaId: ${shelved.format.summary} is not lossless; " +
                                        "nothing on this path takes it, so it is not proved",
                                    about = mediaId,
                                )
                                null
                            }
                            if (answer != null) {
                                logHqTier(mediaId, target.title, shelved, currentTier)
                                SourceResolver.rememberOriginal(target, shelved)
                                targetTitle = target.title
                                verified = answer
                            }
                        }
                        val parkedBefore = QualityUpgrade.forced[mediaId] // [KO] swap missed 1: who filled the slot, before the forget empties it
                        QualityUpgrade.forget(mediaId)
                        if (verified != null && targetTitle != null && uri != null &&
                            HqQuality.isLosslessTier(shelved.format)
                        ) {
                            if (swapLosslessMidSong(mediaId, uri, shelved, targetTitle, verified, parkedBefore)) {
                                return@launch
                            }
                            prefetchLosslessForNextPlay(mediaId, uri, shelved, targetTitle)
                            return@launch
                        }
                        if (targetTitle != null) {
                            prefetchLosslessForNextPlay(mediaId, uri, shelved, targetTitle)
                        }
                        TrackLog.d(
                            "BitChord",
                            "upgrade for $mediaId: nothing kept for the next play; no mid-song swap",
                            about = mediaId,
                        )
                        return@launch
                    }
                    TrackLog.d("BitChord", "re-offering the upgrade already proved for $mediaId")
                    NerdStats.onLosslessRaceStart(mediaId)
                    val outcome = try {
                        swapIn(mediaId, shelved)
                    } finally {
                        NerdStats.onLosslessRaceEnd(mediaId)
                    }
                    reportManualSwapOutcome(mediaId, outcome)
                    return@launch
                }
                if (deferredProofs.isNotEmpty()) { // [KO] quality proof
                    if (uri == null || OriginalVersion.isPinned(mediaId) || currentIsAtmos(mediaId)) return@launch
                    val requested = SourceResolver.targetIn(uri)
                    for ((target, stream) in deferredProofs) {
                        val current = this@PlaybackService.player?.currentMediaItem
                        if (current?.mediaId != mediaId || current.localConfiguration?.uri != uri || manualUpgradeFor == mediaId) break
                        if (SourceRegistry.activeForPlayback().none { it.configId == stream.sourceConfigId }) continue
                        if (!com.music.bitchord.ko.KoQualityUpgrade.allowsInFlight(mediaId, stream) || HqHostTracker.isResting(HqHostTracker.hostOf(stream.url))) continue
                        if (StreamRefusalRecovery.refusedStream(stream.url) != null) continue
                        if (!SourceResolver.worthSwapping(stream.format, currentFormatForNotice(mediaId))) continue
                        val currentTier = currentTierFor(mediaId)
                        val proof = HqAudioVerify.verify(this@PlaybackService, mediaId, target, stream) ?: continue
                        val live = this@PlaybackService.player?.currentMediaItem
                        if (live?.mediaId != mediaId || live.localConfiguration?.uri != uri || OriginalVersion.isPinned(mediaId) || manualUpgradeFor == mediaId) break
                        if (SourceRegistry.activeForPlayback().none { it.configId == stream.sourceConfigId }) continue
                        if (com.music.bitchord.ko.KoQualityUpgrade.refusesDowngrade(mediaId, target.title, currentFormatForNotice(mediaId), stream.format)) continue
                        applyAutomaticUpgrade(mediaId, uri, stream, requested, currentTier, proof)
                        break
                    }
                    return@launch
                }
                // The runtime the decoder reports is the only measured evidence
                // about what is playing, and everything downstream weighs
                // candidates against it — so it is worth a short wait rather than
                // a null. It is genuinely not known yet at some of the moments
                // this is called from: a queue advance runs its transition before
                // the item it moved onto has finished preparing.
                val playingSeconds = withTimeoutOrNull(DURATION_SETTLE_MS) {
                    while (true) {
                        val ms = withContext(Dispatchers.Main) {
                            this@PlaybackService.player
                                ?.takeIf { it.currentMediaItem?.mediaId == mediaId }
                                ?.duration
                                ?: 0L
                        }
                        // Rounded, not truncated: catalogue runtimes are whole
                        // seconds, and truncating a 225.9s stream to 225 spent up to
                        // a second of the length tolerance before any candidate was
                        // weighed.
                        if (ms > 0) return@withTimeoutOrNull ((ms + 500) / 1000).toInt()
                        delay(UPGRADE_PROVE_STEP_MS)
                    }
                    @Suppress("UNREACHABLE_CODE") null
                }
                // Re-asked rather than carried down from above, because the wait
                // is long enough for the answer to have changed: the resolver runs
                // on the loader thread and marks a track pending as it opens the
                // source, which for a track being fetched is precisely what has to
                // happen before the decoder can report the runtime waited for just
                // above. Reading the flag from before the wait meant a freshly
                // resolved track arrived here looking un-resolved, was handed to
                // the cached-track path, was refused by it for being pending, and
                // lost its upgrade until the next progress sample came round.
                if (!QualityUpgrade.isPending(mediaId) &&
                    (uri == null || !adoptCachedTrack(mediaId, uri, playingSeconds)) &&
                    (uri == null || manualUpgradeFor != mediaId || !adoptByHand(mediaId, uri, playingSeconds))
                ) {
                    // A downloaded file is replaced by the download's own
                    // "re-download in high quality", never swapped here.
                    val downloaded = uri?.getQueryParameter("v")?.let {
                        com.music.bitchord.download.Downloads.savedUri(this@PlaybackService, it) != null
                    } == true
                    reportManualUpgrade(
                        mediaId,
                        getString(
                            if (downloaded) {
                                R.string.quality_upgrade_downloaded
                            } else {
                                R.string.quality_upgrade_unavailable
                            },
                        ),
                    )
                    return@launch
                }
                val upgradeReport = SourceResolver.SearchReport()
                val upgradeStarted = SystemClock.elapsedRealtime()
                // [KO] OPT1: each race proof by stream identity, so the winner is not proved (and a doubted pair heard) twice.
                val koRaceProofs = java.util.Collections.synchronizedMap(
                    java.util.IdentityHashMap<SourceStream, HqVerificationStore.Verified>(),
                )
                val koWaitingForWords = mutableListOf<Pair<TrackMatcher.Target, SourceStream>>() // [KO] quality proof
                val better = withContext(Dispatchers.IO) {
                    QualityUpgrade.lookAgain(mediaId, playingSeconds, upgradeReport) { target, stream ->
                        val outcome = HqAudioVerify.verifyOutcome(this@PlaybackService, mediaId, target, stream)
                        upgradeReport.noteUpgradeProof(outcome)
                        if (outcome is HqAudioVerify.Outcome.Unavailable && outcome.waitingForYouTubeWords) {
                            koWaitingForWords += target to stream
                        }
                        (outcome as? HqAudioVerify.Outcome.Verified)?.let { koRaceProofs[stream] = it.value } != null
                    }
                }
                // Search and proof are measured apart by lookAgain; the outer
                // elapsed time also contains the decode, so using it as the
                // search cost misattributed e.g. a 14s Qobuz proof.
                var searchMs = upgradeReport.searchMs
                var searchVerifyMs = upgradeReport.verifyMs
                var attemptStarted = upgradeStarted
                if (better == null) {
                    if (koWaitingForWords.isNotEmpty() && this@PlaybackService.player?.currentMediaItem?.mediaId == mediaId) {
                        waitForUpgradeWords(mediaId, uri, koWaitingForWords) // [KO] quality proof
                        TrackLog.d("BitChord", "upgrade search for $mediaId: waiting for YouTube words", about = mediaId)
                    } else {
                        TrackLog.d("BitChord", "upgrade search for $mediaId: no better copy on any source", about = mediaId)
                    }
                    TrackLog.d(
                        "BitChord",
                        "upgrade timing: search=${searchMs}ms verify=${searchVerifyMs}ms " +
                            "total=${SystemClock.elapsedRealtime() - attemptStarted}ms source=-",
                        about = mediaId,
                    )
                    val message = noBetterUpgradeMessage(mediaId, upgradeReport)
                    if (!manual && !upgradeReport.allConclusive && !upgradeReport.retryOnlyMeetsRests(mediaId)) koArmInconclusiveRetry(mediaId) // [KO] hq-tier
                    if (deferManualAnswer()) {
                        TrackLog.d(
                            "BitChord",
                            "automatic upgrade for $mediaId came back empty; the joined manual request will search again",
                            about = mediaId,
                        )
                        return@launch
                    }
                    reportManualUpgrade(mediaId, message)
                    return@launch
                }
                // A request made by hand is still honoured below. The
                // automatic pass now swaps the lossless copy into the track
                // that is already sounding — the user's decision on 10-30 —
                // after the whole file is on disk and through the spare
                // player, so the current song no longer plays Opus to its end
                // because a FLAC was proved ten seconds in.
                if (manualUpgradeFor != mediaId) {
                    TrackLog.d(
                        "BitChord",
                        "upgrade timing: search=${searchMs}ms verify=${searchVerifyMs}ms " +
                            "total=${SystemClock.elapsedRealtime() - attemptStarted}ms " +
                            "source=${better.sourceConfigId ?: "?"}",
                        about = mediaId,
                    )
                    if (uri != null) {
                        val target = SourceResolver.targetIn(uri)
                        val currentTier = currentTierFor(mediaId)
                        if (com.music.bitchord.ko.KoQualityUpgrade.refusesDowngrade(mediaId, target.title, currentFormatForNotice(mediaId), better.format)) { QualityUpgrade.forget(mediaId = mediaId); return@launch } // [KO] HQ-DOWN
                        // Only a lossless answer is used here: [swapLosslessMidSong]
                        // and [prefetchLosslessForNextPlay] both refuse anything
                        // else, so proving a lossy candidate cost verify=34756ms
                        // on 11-03 with the upgrade badge up for all of it, and was
                        // then dropped. See [HqQuality.worthProving]. The look only
                        // returns a lossy copy once no lossless one came, for the swap
                        // below; see [KoQualityUpgrade.LossyReserve].
                        val answer = if (com.music.bitchord.ko.KoQualityUpgrade.automaticSwapTakes(better.format)) { // [KO] hq-tier
                            // The live lookup's winner was never proved, so it still is here.
                            koRaceProofs[better] ?: HqAudioVerify.verify(this@PlaybackService, mediaId, target, better)
                        } else {
                            TrackLog.d(
                                "BitChord",
                                "upgrade for $mediaId: ${better.format.summary} is not lossless; " +
                                    "nothing on this path takes it, so it is not proved",
                                about = mediaId,
                            )
                            null
                        }
                        if (answer != null) {
                            applyAutomaticUpgrade(mediaId, uri, better, target, currentTier, answer)
                            return@launch
                        }
                    }
                    QualityUpgrade.forget(mediaId)
                    TrackLog.d(
                        "BitChord",
                        "upgrade found for $mediaId: nothing kept for the next play; no mid-song swap",
                        about = mediaId,
                    )
                    return@launch
                }
                var candidate = better ?: return@launch
                var round = 0
                while (true) {
                    var verifyMs = 0L
                    val outcome = try {
                        swapIn(mediaId, candidate) { verifyMs = it }
                    } finally {
                        // The badge comes down when the upgrade is done, not when the
                        // search that found it was — including the deliberate wait in
                        // [swapIn] before the audio is allowed to be cut. See
                        // [QualityUpgrade.lookAgain]. In `finally` because a queue
                        // that moves on cancels this job, and a cancelled swap has to
                        // put the badge out as surely as a completed one.
                        NerdStats.onLosslessRaceEnd(mediaId)
                    }
                    val totalMs = SystemClock.elapsedRealtime() - attemptStarted
                    TrackLog.d(
                        "BitChord",
                        "upgrade timing: search=${searchMs}ms verify=${searchVerifyMs + verifyMs}ms total=${totalMs}ms " +
                            "source=${candidate.sourceConfigId ?: "?"}",
                        about = mediaId,
                    )
                    if (outcome != SwapOutcome.NOT_PROVEN || round >= MAX_UPGRADE_CANDIDATES) {
                        reportManualSwapOutcome(mediaId, outcome)
                        return@launch
                    }
                    // The candidate was found, chosen and then failed to prove
                    // itself — a 429, a timeout, a stream that was too slow to
                    // be worth the wait. Its source and host are now excluded;
                    // ask the same tier again immediately rather than leaving
                    // the listener on the copy they asked to improve.
                    round++
                    if (!QualityUpgrade.retryNext(mediaId)) {
                        reportManualSwapOutcome(mediaId, outcome)
                        return@launch
                    }
                    TrackLog.d(
                        "BitChord",
                        "upgrade candidate for $mediaId failed; trying the next source",
                        about = mediaId,
                    )
                    NerdStats.onLosslessRaceStart(mediaId)
                    val retryReport = SourceResolver.SearchReport()
                    val retryStarted = SystemClock.elapsedRealtime()
                    val next = withContext(Dispatchers.IO) {
                        QualityUpgrade.lookAgain(mediaId, playingSeconds, retryReport) { target, stream ->
                            HqAudioVerify.verify(this@PlaybackService, mediaId, target, stream) != null
                        }
                    }
                    // A queued candidate is a list pop; a real search here is
                    // only possible when the first one found nothing further.
                    searchMs = retryReport.searchMs
                    searchVerifyMs = retryReport.verifyMs
                    attemptStarted = retryStarted
                    if (next == null) {
                        if (deferManualAnswer()) {
                            TrackLog.d(
                                "BitChord",
                                "automatic upgrade for $mediaId ran out of candidates; the joined manual request will search again",
                                about = mediaId,
                            )
                            return@launch
                        }
                        koRelookAfterSlowAudition(mediaId) // [KO] audition-retry
                        reportManualUpgrade(
                            mediaId,
                            noBetterUpgradeMessage(mediaId, retryReport),
                        )
                        return@launch
                    }
                    candidate = next ?: return@launch
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Exception) {
                TrackLog.w(
                    "BitChord",
                    "manual upgrade for $mediaId failed: ${failed.javaClass.simpleName}: ${failed.message}",
                    about = mediaId,
                )
                if (deferManualAnswer()) {
                    TrackLog.d(
                        "BitChord",
                        "automatic upgrade for $mediaId failed; the joined manual request will search again",
                        about = mediaId,
                    )
                    return@launch
                }
                reportManualUpgrade(
                    mediaId,
                    upgradeMessage(
                        R.string.quality_upgrade_failed,
                        getString(R.string.quality_upgrade_reason_unavailable),
                    ),
                )
            } finally {
                // A manual request that joined this automatic check is left for
                // the waiter to answer if this job ended without reporting.
                if (manualUpgradeFor == mediaId && !manualJoinedRunningUpgrade) {
                    manualUpgradeFor = null
                }
                // Every way out of this job puts the badge down. A second search
                // that found nothing (lookAgain == null) used to return with the
                // race still marked, and the player menu greys "Upgrade quality"
                // out while a race is marked — for the rest of the song.
                NerdStats.onLosslessRaceEnd(mediaId)
                com.music.bitchord.ko.KoQualityUpgrade.releaseTelegramSession(mediaId) // [KO] quality-race
            }
        }
        return true
    }

    private fun waitForUpgradeWords(mediaId: String, uri: Uri?, proofs: List<Pair<TrackMatcher.Target, SourceStream>>) {
        upgradeWordsWait?.cancel()
        val check = upgradeJob
        upgradeWordsWait = scope.launch(TrackLog.about(mediaId)) {
            SongHearing.youtubeWordsReady.await(mediaId) { SongHearing.keptYouTubeWords(this@PlaybackService, mediaId) != null }
            check?.join()
            upgradeJob?.join()
            val live = player ?: return@launch
            val item = live.currentMediaItem ?: return@launch
            if (item.mediaId != mediaId || item.localConfiguration?.uri != uri || manualUpgradeFor == mediaId) return@launch
            lookForBetterCopy(live, proofs)
        }
    }

    private suspend fun applyAutomaticUpgrade(
        mediaId: String,
        uri: Uri,
        stream: SourceStream,
        target: TrackMatcher.Target,
        currentTier: HqTier,
        verified: HqVerificationStore.Verified,
    ) {
        logHqTier(mediaId, target.title, stream, currentTier)
        SourceResolver.rememberOriginal(target, stream)
        val parkedBefore = QualityUpgrade.forced[mediaId] // [KO] swap missed 1
        QualityUpgrade.forget(mediaId)
        if (com.music.bitchord.ko.KoQualityUpgrade.automaticSwapTakes(stream.format)) {
            if (swapLosslessMidSong(mediaId, uri, stream, target.title, verified, parkedBefore)) return
            koRelookAfterFailedSwap(mediaId) // [KO] hq-tier
        }
        prefetchLosslessForNextPlay(mediaId, uri, stream, target.title)
    }

    /**
     * Goes looking for a better copy of the playing track because the listener
     * asked for one — the player menu's "Upgrade quality".
     *
     * The way back from a revert, and the only thing that clears one: a track
     * pinned to YouTube's own upload is pinned against the automatic path
     * precisely so a search cannot quietly undo what the listener chose, so the
     * request to search again has to come from the same place the revert did.
     * See [OriginalVersion].
     *
     * Nothing is replaced here, and that is the whole of the design. The
     * obvious version of this rebuilt the reverted item as the ordinary,
     * substitutable entry it would have been queued as, and let the automatic
     * path take it from there. It worked, and it cost two breaks in the audio
     * where the feature only justifies one: the rebuild stopped the track and
     * started it again on the very same YouTube stream, seconds before the
     * upgrade landed and stopped it a second time. The first of those bought
     * nothing — nothing better had even been found yet.
     *
     * So the item is left exactly as it is and the search runs under it. The
     * two things standing in the way of that are handled where they live:
     * [QualityUpgrade.askByHand] exempts a reverted item's rendition marker
     * from the rule that would otherwise read it as "already upgraded", and
     * [QualityUpgrade.upgradedUri] drops `direct_youtube` from the URI it
     * builds, so the swap — when there is something worth swapping to — is
     * served the copy that was found rather than the one being replaced. The
     * listener hears one cut, for the change they asked for.
     */
    private fun upgradeQualityNow() {
        val player = player ?: return
        val mediaId = player.currentMediaItem?.mediaId ?: return
        // A request that arrives while this track's check is already running
        // joins that check instead of starting a second one. The running job
        // re-reads [manualUpgradeFor] at its decision points; if it ends
        // silently, this waiter starts the manual pass so the request is never
        // left unanswered.
        if (upgradeJob?.isActive == true && upgradeFor == mediaId) {
            manualUpgradeFor = mediaId
            manualJoinedRunningUpgrade = true
            // Joining the running check must not turn the manual request back
            // into the automatic one. Completed catalogue answers are dropped
            // (in-flight work is kept) and the track's "already asked" verdict
            // is reopened, so the pass that follows this join asks the sources
            // again instead of replaying the empty answer that started it. The
            // running job is left to finish; only completed entries go.
            SourceRegistry.clearCompletedAddonTrackCalls()
            QualityUpgrade.askByHand(mediaId)
            val running = upgradeJob
            TrackLog.d(
                "BitChord",
                "manual upgrade joined the check already running for $mediaId",
                about = mediaId,
            )
            scope.launch {
                running?.join()
                if (manualUpgradeFor == mediaId) {
                    manualJoinedRunningUpgrade = false
                    val live = player
                    if (live?.currentMediaItem?.mediaId == mediaId) {
                        // The automatic pass may have written its "nothing"
                        // verdict while this waiter was parked. Reopen both the
                        // verdict and the catalogue answers now, immediately
                        // before the manual pass, so it really asks again.
                        SourceRegistry.clearCompletedAddonTrackCalls()
                        QualityUpgrade.askByHand(mediaId)
                        lookForBetterCopy(live)
                    } else {
                        manualUpgradeFor = null
                    }
                }
            }
            return
        }
        val hasHigherSource = SourceResolver.canSubstituteForYouTube()
        if (!QualityUpgradeAdvice.shouldSearch(
                currentIsLossless = currentIsLossless(mediaId),
                currentIsAtmos = currentIsAtmos(mediaId),
                hasHigherSource = hasHigherSource,
            )
        ) {
            // There is no catalogue to ask: with only YouTube enabled (or the
            // track already lossless/Atmos) this install cannot beat what is
            // playing. Say so instead of starting a search that can only come
            // back empty — and, crucially, instead of returning in silence.
            TrackLog.d(
                "BitChord",
                "manual upgrade unnecessary for $mediaId: already at the best available quality",
                about = mediaId,
            )
            Toast.makeText(
                applicationContext,
                upgradeMessage(R.string.quality_upgrade_already_best, currentQualityLabel(mediaId)),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        val remaining = manualUpgradeThrottle.tryAcquire(SystemClock.elapsedRealtime())
        if (remaining > 0) {
            TrackLog.d(
                "BitChord",
                "manual upgrade ignored for $mediaId: ${remaining}ms cooldown remaining",
                about = mediaId,
            )
            return
        }
        OriginalVersion.unpin(mediaId)
        // A manual retry is a request for the addon's state *now*. In
        // particular, do not replay a successful empty search cached while one
        // of the addon's upstreams was unavailable or reuse an earlier stream
        // URL. Running calls are retained and joined; only completed track
        // answers are discarded. The manifest is intentionally unaffected.
        SourceRegistry.clearCompletedAddonTrackCalls()
        QualityUpgrade.askByHand(mediaId)
        TrackLog.d("BitChord", "upgrade asked for by hand for $mediaId", about = mediaId)
        manualUpgradeFor = mediaId
        manualJoinedRunningUpgrade = false
        if (!lookForBetterCopy(player) && manualUpgradeFor == mediaId) {
            reportManualUpgrade(
                mediaId,
                upgradeMessage(R.string.quality_upgrade_unavailable, null),
            )
        }
    }

    /**
     * What the decoder says is playing. No source claim and no stored verdict
     * is allowed to answer this: an Opus stream under a FLAC that was verified
     * in an earlier session must still read as Opus, or the manual upgrade is
     * refused as unnecessary over the copy that is actually playing.
     */
    private fun currentIsLossless(mediaId: String): Boolean =
        PlayingAudioFormat.showsLosslessBadge(mediaId, NerdStats.current.value)

    private fun currentIsAtmos(mediaId: String): Boolean =
        PlayingAudioFormat.isDolbyAtmos(mediaId, NerdStats.current.value)

    /**
     * The playing stream as a short label, read from the decoder's measurement
     * alone. Null fields are dropped by [QualityUpgradeAdvice.label]; an
     * unmeasured track gets no label rather than a stale one.
     */
    private fun currentFormatForNotice(mediaId: String): StreamFormat? =
        PlayingAudioFormat.streamFormat(mediaId, NerdStats.current.value)

    private fun currentQualityLabel(mediaId: String): String =
        QualityUpgradeAdvice.label(currentFormatForNotice(mediaId))

    /**
     * The rung serving [mediaId] now, or the best one already proved for it.
     *
     * The stored-verdict read parses the whole verification map, so it is a
     * prefs read and belongs off the main thread. This runs inside the upgrade
     * coroutine, which is on Main; keeping it here means neither call site has
     * to remember the dispatcher.
     */
    private suspend fun currentTierFor(mediaId: String): HqTier =
        currentFormatForNotice(mediaId)?.let { HqQuality.tierOf(it) }
            ?: withContext(Dispatchers.IO) {
                HqVerificationStore.bestTier(this@PlaybackService, mediaId)
            }
            ?: HqTier.NORMAL

    /**
     * One line when an upgrade kept for the next play is on a different rung
     * from what is playing now. The stream is not swapped mid-song; this is
     * only the memory of what the next play should open.
     */
    private fun logHqTier(
        mediaId: String,
        title: String,
        stream: SourceStream,
        current: HqTier,
    ) {
        val next = HqQuality.tierOf(stream.format)
        if (current == next) return
        val source = stream.sourceConfigId
            ?.let { SourceRegistry.config(it)?.displayName }
            ?: "source"
        TrackLog.i(
            "BitChord",
            "hq-tier: $title ${current.label} -> ${next.label} from $source",
            mediaId,
        )
    }

    /**
     * The answer to a manual request that found nothing. A refused addon
     * credential is not "no better copy": the source never searched, and the
     * listener has to reconnect it in Settings.
     */
    private fun noBetterUpgradeMessage(
        mediaId: String,
        report: SourceResolver.SearchReport,
    ): String {
        val authSources = report.authSourceNames
        if (authSources.isNotEmpty()) {
            return getString(R.string.quality_upgrade_addon_auth, authSources.joinToString(", "))
        }
        val outcome = QualityUpgradeAdvice.outcome(
            found = false,
            currentIsLossless = currentIsLossless(mediaId),
            currentIsAtmos = currentIsAtmos(mediaId),
            hasHigherSource = SourceResolver.canSubstituteForYouTube(),
        )
        return if (outcome == QualityUpgradeAdvice.Outcome.ALREADY_BEST) {
            upgradeMessage(
                R.string.quality_upgrade_already_best,
                currentQualityLabel(mediaId),
            )
        } else {
            upgradeMessage(
                R.string.quality_upgrade_no_better,
                currentQualityLabel(mediaId),
            )
        }
    }

    /** "고음질로 바꿨어요 · AAC 256kbps" — the detail is dropped when unknown. */
    private fun upgradeMessage(template: Int, detail: String?): String {
        val base = getString(template)
        return if (detail.isNullOrBlank()) base
        else getString(R.string.quality_hourly, base, detail)
    }

    private fun reportManualUpgrade(mediaId: String, message: String) {
        if (manualUpgradeFor != mediaId) return
        // Every answer the listener sees is in the log too; until 10-31 the
        // toasts were the only record and a refusal left no trace at all.
        TrackLog.i("BitChord", "manual upgrade answer for $mediaId: $message", about = mediaId)
        manualUpgradeFor = null
        manualJoinedRunningUpgrade = false
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    private fun reportManualSwapOutcome(
        mediaId: String,
        outcome: SwapOutcome,
    ) {
        if (manualUpgradeFor != mediaId) return
        val message = when (outcome) {
            SwapOutcome.SWAPPED -> getString(R.string.quality_upgrade_switching)
            SwapOutcome.MISMATCH -> getString(R.string.quality_upgrade_mismatch)
            SwapOutcome.NO_REFERENCE -> getString(R.string.quality_upgrade_reference_unavailable)
            SwapOutcome.NOT_PROVEN -> upgradeMessage(
                R.string.quality_upgrade_failed,
                getString(R.string.quality_upgrade_reason_not_proven),
            )
            SwapOutcome.TOO_LATE -> getString(R.string.quality_upgrade_too_late)
            SwapOutcome.UNAVAILABLE -> upgradeMessage(
                R.string.quality_upgrade_failed,
                getString(R.string.quality_upgrade_reason_unavailable),
            )
        }
        reportManualUpgrade(mediaId, message)
    }

    /**
     * Decides whether a track nothing resolved is worth a second look, now that
     * the decoder has settled enough to say what it is playing.
     *
     * Two questions that need the player rather than the queue entry:
     *
     *  - **What codec is actually coming out.** A cache entry can already hold
     *    the FLAC a previous session upgraded to, and hunting a lossless copy
     *    of a track that is already lossless buys a break in the audio for
     *    nothing. An unknown codec is not read as "lossy": it means the
     *    renderer has not been configured yet, so the track is left un-adopted
     *    and the progress sampler asks again a few seconds later. A codec the
     *    renderer is reporting for *some other track* gets the same treatment,
     *    and has to, because it is indistinguishable from an answer — see
     *    [audioFormatFor] for what it cost to read one on trust.
     *  - **Whether the listener owns the file.** A downloaded track resolves to
     *    its own copy on disk — see the resolving data source above, which
     *    answers it before the module race is ever reached, so a download has
     *    never been a candidate for substitution. Reproduced here because this
     *    path skips that resolver entirely; without it the second look would
     *    spend data replacing a file the user deliberately saved.
     *
     * @param durationSec the runtime the decoder reports, waited for by the
     *   caller — needed here to turn the size of the cache entry into a
     *   bitrate. See [cachedFloor].
     */
    /**
     * A manual request for a track nothing has left pending: its automatic
     * look already answered, or it was resolved rather than played from the
     * cache. See [QualityUpgrade.adoptByHand].
     */
    private suspend fun adoptByHand(mediaId: String, uri: Uri, durationSec: Int?): Boolean {
        val videoId = uri.getQueryParameter("v") ?: return false
        if (com.music.bitchord.download.Downloads.savedUri(this, videoId) != null) return false
        val format = withContext(Dispatchers.Main) {
            player?.takeIf { it.currentMediaItem?.mediaId == mediaId }?.audioFormat
        }
        val playing = format?.let { withContext(Dispatchers.IO) { cachedFloor(uri, it, durationSec) } }
            ?: StreamChoice.of(mediaId)?.format
        return QualityUpgrade.adoptByHand(mediaId, SourceResolver.targetIn(uri), playing)
    }

    private suspend fun adoptCachedTrack(mediaId: String, uri: Uri, durationSec: Int?): Boolean {
        val videoId = uri.getQueryParameter("v") ?: return false
        val downloaded = com.music.bitchord.download.Downloads.savedUri(this, videoId) != null
        if (downloaded) return false
        val target = SourceResolver.targetIn(uri)
        // The bar a fresh stream clears before the player starts on it, asked of
        // the bytes on disk — and asked *before* the decoder's format, which is
        // the whole point of moving it up here. `audioFormatFor` is only this
        // track's once the renderer has read a sample of it, and a queue advance
        // reaches this within milliseconds of the transition, so the guard below
        // used to answer "not this track's format yet" and return before the
        // bytes were weighed at all. That is how a cached rendition of a
        // different recording played to the end of the track while every
        // candidate for the same song was being refused for its own runtime.
        val refusal = withContext(Dispatchers.IO) {
            AudioCache.refusalForCachedRendition(uri, target.durationSec, durationSec)
        }
        var discarded = false
        if (refusal != null) {
            TrackLog.w(
                "BitChord",
                "cached rendition refused (${refusal.name.lowercase()}): playing ${durationSec}s vs " +
                    "catalogue ${target.durationSec}s for $videoId; discarding it and resolving the track again",
                about = mediaId,
            )
            discarded = withContext(Dispatchers.IO) { AudioCache.discardRendition(uri) }
            if (discarded) {
                // Handed to the search rather than adopted. The bytes are gone,
                // and the mime the decoder reported describes a file that is no
                // longer there — reading it as "already lossless" is what would
                // leave the wrong audio playing for the rest of the session. A
                // null floor is the same statement: there is nothing on disk
                // left to beat.
                return QualityUpgrade.adoptUnresolved(
                    mediaId = mediaId,
                    uri = uri,
                    target = target,
                    playingMime = null,
                    playing = null,
                )
            }
        }
        val format = withContext(Dispatchers.Main) {
            player
                ?.takeIf { it.currentMediaItem?.mediaId == mediaId && audioFormatFor == mediaId }
                ?.audioFormat
        } ?: return false
        val mime = format.sampleMimeType ?: return false
        if (refusal != null) {
            // The reader still holds the entry, so the bytes are still what the
            // listener hears. Keep their measured floor below, or the 320kbps
            // replacement looks like no improvement and is never offered.
            // Logged after the format check: a decoder not ready yet returns
            // above, and this line would claim a floor kept for a search that
            // never ran.
            TrackLog.w(
                "BitChord",
                "cached rendition refused but still in use; keeping its floor for the replacement",
                about = mediaId,
            )
        }
        val floor = withContext(Dispatchers.IO) { cachedFloor(uri, format, durationSec) }
        val adoption = CachedRenditionBar.adoptionAfterRefusal(discarded, mime, floor)
        return QualityUpgrade.adoptUnresolved(
            mediaId = mediaId,
            uri = uri,
            target = target,
            playingMime = adoption.playingMime,
            playing = adoption.playing,
        )
    }

    /**
     * How good the bytes already on disk are, in the only terms a track nothing
     * resolved can be measured in.
     *
     * Two measurements, in order of directness:
     *
     *  - **What the decoder says.** `Format.bitrate` is populated for the
     *    containers that carry the field, which for what BitChord plays means
     *    MP4/AAC — the 320kbps copy a module served last session reports itself
     *    exactly.
     *  - **What the cache entry weighs.** Opus in WebM, which is what YouTube
     *    serves and so what most base entries hold, states no bitrate at all;
     *    but the rendition's full length is recorded in the cache index, and
     *    bytes over seconds *is* a bitrate. Slightly high, because container
     *    overhead counts toward the byte total and not toward the audio — which
     *    errs toward leaving the track alone, the right direction for a figure
     *    that decides whether to cut into playing audio.
     *
     * Null only when neither is available: an entry whose content length was
     * never recorded, or a runtime the decoder never reported. That is the old
     * behaviour of this path, and it is now the exception rather than the rule.
     *
     * The codec is deliberately not filled in. [StreamFormat.isLossless] reads
     * it, and a name carried over from the decoder's mime type would have to be
     * translated to be recognised — where being wrong means claiming a cached
     * stream is already lossless and abandoning the upgrade. Only the bitrate
     * is wanted here; [QualityUpgrade.adoptUnresolved] settles the lossless
     * question separately, from the mime type itself.
     */
    private fun cachedFloor(uri: Uri, format: Format, durationSec: Int?): StreamFormat? {
        format.bitrate.takeIf { it != Format.NO_VALUE && it > 0 }?.let {
            return StreamFormat(kbps = it / 1000)
        }
        val seconds = durationSec?.takeIf { it > 0 } ?: return null
        val bytes = AudioCache.contentLengthOf(uri).takeIf { it > 0 } ?: return null
        return StreamFormat(kbps = (bytes * 8 / seconds / 1000).toInt())
    }

    /** Where the playing track stands, read off the player in one hop. */
    private class SwapPoint(
        val item: MediaItem,
        val uri: String,
        val position: Long,
        val duration: Long,
    )

    /** What became of a proved upgrade at the moment it would have been swapped in. */
    private enum class SwapOutcome {
        SWAPPED,

        /** The candidate was measured and is not the same recording. */
        MISMATCH,

        /** The YouTube reference itself could not be measured this time. */
        NO_REFERENCE,

        /** The candidate could not be proved for another reason. */
        NOT_PROVEN,

        TOO_LATE,
        UNAVAILABLE,
    }

    /**
     * Replaces the playing track's audio with [stream], keeping the position.
     *
     * The break this causes is the whole cost of the feature, so the guards
     * are worth more than the swap is:
     *
     *  - The track must still be the one the search was started for. A skip
     *    during the lookup makes the answer worthless, not merely late.
     *  - There has to be enough of it left to be worth interrupting. Cutting
     *    the last few seconds of a song to improve the last few seconds of a
     *    song is a straight loss.
     *  - **The replacement has to be ready before anything is taken away.**
     *    See [auditionUpgrade]; this is what the break costs, so it is what
     *    the cut is bought against.
     *
     * The mechanism is [MediaItem.buildUpon] with a marked URI rather than a
     * new item: Media3 only rebuilds a media source when the replacement's
     * playback URI differs, so an item rebuilt identically would be accepted
     * and quietly keep playing the old stream.
     */
    private suspend fun swapIn(
        mediaId: String,
        stream: SourceStream,
        onVerified: ((Long) -> Unit)? = null,
    ): SwapOutcome {
        // A quality upgrade is an audible interruption bought with an audition
        // and a ninety-second verification decode. With the screen off nobody
        // asked for it and nobody is watching; shelve the stream so it can be
        // offered again rather than spending that on a pocket.
        if (!PowerState.screenOn) {
            QualityUpgrade.shelve(mediaId, stream)
            TrackLog.d("BitChord", "upgrade for $mediaId deferred: screen off", about = mediaId)
            return SwapOutcome.UNAVAILABLE
        }
        val at = withContext(Dispatchers.Main) { swapPointFor(mediaId) } ?: return SwapOutcome.UNAVAILABLE
        if (at.duration > 0 && at.duration - at.position < UPGRADE_MIN_REMAINING_MS) {
            TrackLog.d("BitChord", "upgrade abandoned: only ${at.duration - at.position}ms of the track left")
            return SwapOutcome.TOO_LATE
        }
        // Nothing is cut in until the sound comparison says this is the same
        // recording as the YouTube song version. A manual request is no
        // exception: the listener asked for a better copy, not a different
        // song. The answer is cached per pair, so a stream verified during
        // next-song preparation costs only a map lookup here.
        val target = runCatching { SourceResolver.targetIn(Uri.parse(at.uri)) }.getOrNull()
        val verifyStarted = SystemClock.elapsedRealtime()
        val verification = target?.let {
            // A manual request ignores the automatic retry cooldown and any
            // missing reference remembered earlier in this play, and waits
            // longer for the YouTube opening.
            HqAudioVerify.verifyOutcome(this, mediaId, it, stream, manual = true)
        }
        onVerified?.invoke(SystemClock.elapsedRealtime() - verifyStarted)
        when (verification) {
            is HqAudioVerify.Outcome.Mismatch -> {
                TrackLog.d(
                    "BitChord",
                    "upgrade refused for $mediaId: '${target?.title}' did not match the YouTube version",
                    about = mediaId,
                )
                QualityUpgrade.failedCandidate(
                    mediaId,
                    stream.sourceConfigId,
                    HqHostTracker.hostOf(stream.url),
                )
                return SwapOutcome.MISMATCH
            }
            is HqAudioVerify.Outcome.NoReference -> {
                TrackLog.d(
                    "BitChord",
                    "upgrade deferred for $mediaId: no reference reason=${verification.reason.wire}",
                    about = mediaId,
                )
                return SwapOutcome.NO_REFERENCE
            }
            is HqAudioVerify.Outcome.Deferred -> {
                // Not attempted because the host is resting. That is not a
                // verdict on the candidate, so it is not counted against it.
                TrackLog.d(
                    "BitChord",
                    "upgrade deferred for $mediaId: the host is still resting",
                    about = mediaId,
                )
                return SwapOutcome.NOT_PROVEN
            }
            is HqAudioVerify.Outcome.Unavailable,
            is HqAudioVerify.Outcome.Abandoned -> {
                TrackLog.d(
                    "BitChord",
                    "upgrade refused for $mediaId: the candidate could not be measured",
                    about = mediaId,
                )
                QualityUpgrade.failedCandidate(
                    mediaId,
                    stream.sourceConfigId,
                    HqHostTracker.hostOf(stream.url),
                )
                return SwapOutcome.NOT_PROVEN
            }
            else -> Unit
        }

        val upgradedUri = QualityUpgrade.upgradedUri(at.uri)
        // Whether the rendition entry already holds *this* stream's bytes,
        // asked before [force] overwrites the record of what filled it. True
        // only for a shelved upgrade being re-offered, where throwing the entry
        // away would mean paying for the same megabytes twice — and where
        // keeping it is safe for the one reason the discard exists: the file
        // under that key came from this very URL.
        val alreadyFilled = QualityUpgrade.forcedStream(Uri.parse(upgradedUri))?.url == stream.url
        // Parked before the audition rather than at the swap: the silent player
        // reaches its bytes through the same resolving data source the real one
        // does, and that is where a marked URI is turned back into a stream.
        QualityUpgrade.force(mediaId, stream)
        // From here until the whole rendition is on disk, this host is busy
        // with the track being listened to. The next track's read-ahead waits
        // rather than opening a second request to it.
        HqHostTracker.beginDownload(mediaId, HqHostTracker.hostOf(stream.url))
        val warmedThrough = auditionUpgrade(mediaId, at, upgradedUri, stream, alreadyFilled)
        if (warmedThrough == null) {
            // Nothing was cut, so there is nothing to put back: the listener
            // keeps the stream they already had and never learns this
            // happened. Which is the point — this is the failure that used to
            // arrive as a break in the audio followed by the same lossy stream
            // returning a few seconds later. Dropping the parked stream stops
            // [QualityUpgrade.forcedStream] serving a URL that has just failed
            // to prove itself.
            com.music.bitchord.ko.KoQualityUpgrade.failedAudition( // [KO] audition-retry: out for this walk, not for the play's retry
                mediaId,
                stream.sourceConfigId,
                HqHostTracker.hostOf(stream.url),
            )
            withContext(Dispatchers.IO) { AudioCache.discardRendition(Uri.parse(upgradedUri)) }
            return SwapOutcome.NOT_PROVEN
        }

        // There used to be an unconditional five-second hold here, keyed off the
        // track's own position, so that an upgrade arriving with the first note
        // could not cut the song a millisecond in. Its own reasoning said it was
        // "almost always already past by now", and that turned out to be the
        // whole story: by the time this line is reached the search, the stream
        // lookup and the audition have all run, and the audition alone spends
        // seconds on the network. So the guard was not usually deciding to wait
        // — it was adding its five seconds to whatever the swap had already
        // cost, on exactly the tracks that had been quickest to find a better
        // copy. Removed rather than shortened: it is the crossfade grace below
        // that protects the case an upgrade can genuinely spoil, and it does so
        // by asking whether a transition actually happened rather than assuming
        // one might have.
        //
        // Never cut into a crossfade in flight. `replaceMediaItem` tears the
        // session player's source down and rebuilds it — CrossfadeController
        // is either syncing its tail player's position against that same
        // source (arming), riding a ~90ms handoff between the two (lapping),
        // or ramping volume off the incoming track's own position (fading),
        // and all three read a session-player discontinuity as either an
        // unrecognised seek (bail, with an audible ramp-out) or a progress
        // calculation reset to whatever position the new source opens at.
        // Either way the blend breaks rather than merely waits.
        //
        // Bounded so a stuck flag can never leave the upgrade waiting forever;
        // past the timeout this falls through to the same check made again,
        // authoritatively, below — so an unusually long-running crossfade
        // still gets one more look rather than being forced through.
        //
        // This loop is only the coarse wait. [crossfade] is read again inside
        // the `withContext` below with no suspension between that read and
        // `replaceMediaItem` — both run on the same single-threaded Main
        // dispatcher [scope] does — so that second check is the one this
        // logic actually depends on for correctness, not this one.
        var waitedForCrossfade = 0L
        while (withContext(Dispatchers.Main) { crossfade?.isTransitioning() } == true &&
            waitedForCrossfade < UPGRADE_CROSSFADE_WAIT_TIMEOUT_MS
        ) {
            delay(UPGRADE_CROSSFADE_POLL_MS)
            waitedForCrossfade += UPGRADE_CROSSFADE_POLL_MS
        }

        // Nor the instant one ends. The loop above releases on the tick the
        // blend completes, and a swap made there lands its cut a few hundred
        // milliseconds after the incoming track finally stood alone: the
        // listener hears the mix land and the music stop, in that order, which
        // reads as the transition having broken rather than as a track quietly
        // getting better. This is the one delay on this path, and it is why the
        // blanket one above it could go: a hold measured from the track's own
        // start never covered this case anyway, since an Automix hands over at a
        // cue point that can be well past it.
        //
        // Keyed off when a transition last ended rather than off whether the
        // loop above actually waited, so the same grace covers an upgrade
        // shelved by the check below and re-offered moments later — the same
        // swap, the same few seconds after the same blend, arriving by a
        // different route. And nothing is held back on a track nowhere near a
        // transition: the reading is then already long past the grace.
        withContext(Dispatchers.Main) { crossfade?.msSinceTransition() }?.let { since ->
            if (since < UPGRADE_AFTER_CROSSFADE_MS) {
                val settle = UPGRADE_AFTER_CROSSFADE_MS - since
                TrackLog.d("BitChord", "upgrade for $mediaId holding ${settle}ms; a transition just ended")
                delay(settle)
            }
        }

        val outcome = withContext(Dispatchers.Main) {
            val now = swapPointFor(mediaId)
            if (crossfade?.isTransitioning() == true) {
                // Caught right before the swap that would have broken it —
                // everything spent proving this stream is still worth keeping
                // for next time rather than throwing away, exactly like the
                // "queue moved on" case just below.
                QualityUpgrade.shelve(mediaId, stream)
                TrackLog.d("BitChord", "upgrade for $mediaId shelved: a crossfade was still running")
                return@withContext SwapOutcome.UNAVAILABLE
            }
            if (now == null) {
                // The queue moved on between the upgrade being proved and the
                // swap being made — a skip, or a track that ran out. Everything
                // this cost is still in hand, so it goes on the shelf rather
                // than in the bin; see [QualityUpgrade.shelve]. Logged because
                // this used to be the one exit here that left no trace at all,
                // and from the logs "found a FLAC, cached it, swapped nothing"
                // was indistinguishable from never having looked.
                QualityUpgrade.shelve(mediaId, stream)
                TrackLog.d("BitChord", "upgrade for $mediaId proved but the queue moved on; shelved")
                return@withContext SwapOutcome.UNAVAILABLE
            }
            val player = player ?: return@withContext SwapOutcome.UNAVAILABLE
            if (now.duration > 0 && now.duration - now.position < UPGRADE_MIN_REMAINING_MS) {
                TrackLog.d("BitChord", "upgrade abandoned: only ${now.duration - now.position}ms of the track left")
                QualityUpgrade.forget(mediaId)
                return@withContext SwapOutcome.TOO_LATE
            }
            // The parked stream can be taken away underneath a swap in flight:
            // a playback failure on the *old* stream runs [recoverFrom], which
            // forgets the pending upgrade along with everything else it clears.
            // Swapping onto a marked URI with nothing parked behind it would
            // send the resolver off to find a stream of its own and write it
            // into the rendition entry the audition just filled — two files,
            // one key, which is the corruption the audition exists to avoid.
            if (QualityUpgrade.forcedStream(Uri.parse(upgradedUri)) == null) {
                TrackLog.d("BitChord", "upgrade abandoned: its stream was dropped while it was being proved")
                return@withContext SwapOutcome.UNAVAILABLE
            }
            // Not fatal, just slower than intended, and worth being able to see
            // in a log: the audition buffers ahead of a moving target and can
            // only lose that race on a connection that is barely keeping up.
            if (now.position > warmedThrough) {
                TrackLog.d(
                    "BitChord",
                    "upgrade landing at ${now.position}ms, past the ${warmedThrough}ms warmed for it",
                )
            }

            // Read before the swap overwrites it — see [watchUpgrade]'s
            // NerdStats cleanup for why the pre-upgrade claim has to be
            // captured here rather than looked up again on revert.
            val previousFormat = NerdStats.declaredFormat(mediaId)
            val previousSource = NerdStats.sourceFor(mediaId)
            val expectedLength = koExpectedSwapLengthMs(mediaId, stream, now.duration) // [KO] NR2b-2: before StreamChoice names the new copy
            swappingMediaId = mediaId
            swapCutAt = SystemClock.elapsedRealtime()
            TrackLog.d(
                "BitChord",
                "queue: replace n=1 at=${player.currentMediaItemIndex} " +
                    "size=${player.mediaItemCount} by=upgrade",
                about = mediaId,
            )
            val upgradedMetadata = now.item.mediaMetadata.buildUpon()
                .setExtras(Bundle(now.item.mediaMetadata.extras ?: Bundle()).apply {
                    putBoolean(EXTRA_QUALITY_UPGRADED, true)
                })
                .build()
            player.replaceMediaItem(
                player.currentMediaItemIndex,
                now.item.buildUpon()
                    .setUri(upgradedUri)
                    .setMediaMetadata(upgradedMetadata)
                    .withResolvedStreamType(stream.url)
                    .build(),
            )
            val upgradedSourceName = stream.sourceConfigId?.let { SourceRegistry.config(it)?.displayName }
                ?: "Upgrade"
            NerdStats.onSourceStream(mediaId, stream.format, upgradedSourceName)
            NerdStats.recordSource(mediaId, upgradedSourceName)
            val startAt = swapStartMs(mediaId, stream, now.position)
            player.seekTo(player.currentMediaItemIndex, startAt)
            player.prepare()
            // The continuation reads for this item must keep resolving to the
            // upgraded copy, and the lyric clock reads the same record to find
            // the verified offset. See [StreamChoice] and [LyricsTiming].
            StreamChoice.remember(mediaId, stream, substituted = stream.sourceConfigId != null)
            QualityUpgrade.unshelve(mediaId)
            TrackLog.d("BitChord", "upgraded to ${stream.format.summary} at ${startAt}ms ($upgradedSourceName)")
            watchUpgrade(mediaId, now.uri, upgradedUri, now.position, now.duration, previousFormat, previousSource, expectedDuration = expectedLength) // [KO] NR2b-2
            if (QualityUpgrade.continueAfterLossySwap(mediaId)) {
                // The immediate JioSaavn improvement stays audible while a
                // slower lossless source is checked against its higher-quality
                // floor. Wait for this pass to release `upgradeJob`; otherwise
                // the second pass would see the first one as still active and
                // return without starting its lookup.
                val firstPass = upgradeJob
                scope.launch {
                    firstPass?.join()
                    lookForBetterCopy(player)
                }
            }
            // The opening again, this time sized for Automix rather than for
            // a container header.
            //
            // An upgraded rendition is only ever fetched from the swap point
            // onward, so its first seconds are the one region nothing downloads
            // on its own — [UPGRADE_HEADER_BYTES] covers the header and stops
            // well short of enough *audio* to measure. A megabyte of lossless is
            // four seconds, against the twelve the analyzer needs, so a track
            // that upgrades early could never be analysed from any rendition:
            // the lossless copy had no audio at its head and the copy it
            // replaced was discarded.
            //
            // After the swap and off the main thread, because nothing waits on
            // it — the upgrade is already audible and this only decides whether
            // the *next* transition can be a real mix.
            //
            // Which in a party it cannot be: the transition there is the plain
            // one everybody moves through together, and nothing is analysed for
            // it — see [CrossfadeController] and
            // [com.music.bitchord.playback.smart.TrackAnalyzer]. This is the one
            // fetch Automix makes that neither of those two gates, and a
            // megabyte pulled for an analysis that will not run is a megabyte
            // taken off the connection the party is syncing over.
            if (!ListenTogether.state.value.inParty && !StreamContainer.isManifest(stream.url)) {
                launch(Dispatchers.IO) {
                    AudioCache.warmRange(Uri.parse(upgradedUri), 0, ANALYSIS_HEAD_BYTES)
                }
            }
            // With the better copy now audible, pull the rest of it onto disk
            // in one sequential pass. Playback is never held back by this: it
            // reads whatever has already arrived, and a host that starts
            // refusing midway cannot take back the bytes already cached.
            scope.launch(TrackLog.about(mediaId)) {
                AudioCache.cacheWholeRendition(
                    Uri.parse(upgradedUri),
                    now.item.mediaMetadata.title?.toString(),
                )
            }
            SwapOutcome.SWAPPED
        }
        if (outcome != SwapOutcome.SWAPPED) {
            HqHostTracker.endDownload(mediaId, HqHostTracker.hostOf(stream.url))
        }
        return outcome
    }

    /** Main thread. Null unless [mediaId] is still current and has another upgrade slot. */
    private fun swapPointFor(mediaId: String): SwapPoint? {
        val player = player ?: return null
        val item = player.currentMediaItem ?: return null
        if (item.mediaId != mediaId) return null
        val uri = item.localConfiguration?.uri?.toString() ?: return null
        // One mid-track lossy improvement (typically Opus → JioSaavn) must not
        // prevent the requested lossless copy from replacing it. Two marked
        // URIs get distinct cache entries through [QualityUpgrade.upgradedUri].
        if (uri.contains("${QualityUpgrade.MARKER}=hifi-")) return null
        // A track the listener is holding on YouTube's own upload is not a
        // candidate for anything, whatever was already in flight for it. The
        // revert can land in the middle of a hunt — that is when the "Upgrading
        // quality" badge makes it most tempting to press — and the search
        // behind it neither knows nor can be told.
        //
        // The pin is the test rather than the item's `direct_youtube`, because
        // those two come apart in exactly the case this must not block: an
        // upgrade asked for by hand leaves the reverted item in place and
        // unpins the track, and swapping against that item is the whole point.
        // See [OriginalVersion] and [QualityUpgrade.askByHand].
        if (OriginalVersion.isPinned(mediaId)) {
            TrackLog.d("BitChord", "no swap for $mediaId: it is held on the original", about = mediaId)
            return null
        }
        return SwapPoint(item, uri, player.currentPosition, player.duration)
    }

    /**
     * Where [stream]'s copy has to open so the song carries on from
     * [positionMs], the position on the copy playing now.
     *
     * The verdict that allowed the swap is a clock — `candidate = offset + rate
     * × youtube` — and until now only the lyrics read it: the replacement was
     * seeked to the raw position, so every mid-song swap moved the song by its
     * offset. The match tolerates ninety seconds of that. Same arithmetic as
     * the lyric clock and the smooth swap; a copy with no verdict keeps the raw
     * position.
     *
     * shortcut: the audition still warms the raw position, so a copy with a
     * large offset lands ahead of the bytes already on disk; map
     * [auditionUpgrade]'s seek too if the swap break comes back on such tracks.
     */
    private fun swapStartMs(mediaId: String, stream: SourceStream, positionMs: Long): Long {
        val incoming = HqVerificationStore.get(this, mediaId, stream.sourceConfigId, stream.trackId)
            ?: return positionMs
        val playing = currentPlayingVerification(mediaId)
        return HqSwapPolicy.swapStartMs(
            positionMs = positionMs,
            currentOffsetMs = playing?.offsetMs ?: 0L,
            currentRate = playing?.rate ?: 1.0,
            offsetMs = incoming.offsetMs,
            rate = incoming.rate,
        )
    }

    /**
     * Proves the upgraded stream on a second, silent player before a note of
     * the one playing is touched.
     *
     * This is the difference between a swap that is heard and one that is not.
     * `replaceMediaItem` + `prepare` tears the old source down first and builds
     * the new one from nothing: a connection to the CDN, a container header, a
     * range request for wherever the seek lands, a decoder configured, and only
     * then audio. Measured on this device that ran to about a second of silence
     * every time, and the whole of it was spent doing work that had no reason to
     * wait for the music to stop.
     *
     * So it doesn't. A throwaway player opens the same upgraded URI, seeked to
     * where the listener is, and fills the *same on-disk cache entry* the real
     * player will read from — [QualityUpgrade.MARKER] keys that entry apart from
     * the rendition being replaced, which is what makes this safe. When the swap
     * finally happens the bytes are already local, the container is already
     * known to parse, and what is left is a decoder init. The old stream plays
     * through all of it.
     *
     * The second thing it buys is that a failed upgrade stops costing anything.
     * Every way this can go wrong — a dead URL, a 403, a truncated body, a
     * catalogue that matched the wrong cut of the song, a source that promised
     * FLAC and serves Opus — now happens to a player nobody is listening to, and
     * the answer is simply that no swap occurs. Before, all of them were
     * discovered *after* the audio had been cut, and cost a break, several
     * seconds of silence in `STATE_BUFFERING`, and a second break putting the
     * old stream back. See [watchUpgrade], which is now the backstop for this
     * rather than the first line of defence.
     *
     * Silent by construction rather than by volume: with `playWhenReady` false
     * the renderers are enabled and decode — which is all the proof needed —
     * but nothing is started and no second `AudioTrack` is ever opened. It takes
     * no audio focus and backs no session, so nothing else in the app can see it.
     *
     * @return how far into the track the upgrade is buffered and ready, or null
     *   if it never got there.
     */
    private suspend fun auditionUpgrade(
        mediaId: String,
        at: SwapPoint,
        upgradedUri: String,
        stream: SourceStream,
        renditionAlreadyFilled: Boolean,
    ): Long? {
        var startedAt = SystemClock.elapsedRealtime()
        // Bytes actually read, since bufferedPosition can run far ahead of them on DASH.
        val meter = CountingBandwidthMeter(DefaultBandwidthMeter.getSingletonInstance(this))
        val manifestMime = StreamContainer.manifestMimeOf(stream.url)
        var audition: ExoPlayer? = null
        var rejected = false
        var waitingFor = "first_poll"
        var whereItStopped = ""
        QualityUpgrade.beginAudition(mediaId)
        val warmedThrough = try {
            withContext(Dispatchers.IO) {
                // A clean entry first, because `#hifi` names a *slot* and not a
                // file. Every audition is a fresh candidate — a different catalogue,
                // a different master, a different length — and anything left under
                // that key by an earlier attempt at the same track belongs to a
                // different one of those. Media3 will happily read the two as one
                // stream, which is how a whole contiguous 32MB entry ended up
                // decoding to this:
                //
                // ```
                //   Target buffer size reached with less than 500ms of buffered media
                //   IllegalStateException: Playback stuck buffering and not loading
                // ```
                //
                // — a spliced file that cost the swap, the recovery, and seven
                // seconds of silence. The cost of being wrong the other way is one
                // re-download of a track being upgraded twice in a session, which
                // is why a re-offered upgrade is exempt: there the bytes under the
                // key are known to have come from the URL about to be used again.
                if (!renditionAlreadyFilled) AudioCache.discardRendition(Uri.parse(upgradedUri))
                // Then the opening, on its own, because the audition will not cache
                // it: a progressive source parses the container from byte zero and
                // then *seeks away*, leaving behind only the handful of bytes it
                // read before jumping. The real player has to parse the same header
                // from scratch after the swap, and it was reaching the network to do
                // it — the one read nothing can start without. Ahead of the audition
                // rather than beside it, since Media3 locks a cache entry to a
                // single writer. No lock probe: the entry was just discarded above
                // (or holds this very URL's bytes), and no player reads the marked
                // rendition yet, so the probe would only add a range request and a
                // round trip before the header the audition needs. What remains is
                // the opening here and the seek point the audition player reads
                // next.
                // Only progressive extractors need a cached byte-zero header.
                // Let the manifest source fetch its own index and segments.
                if (com.music.bitchord.ko.koPrefillTelegramAudition(Uri.parse(upgradedUri), at.item.mediaMetadata.title?.toString(), stream)) { // [KO] quality-race
                    startedAt = SystemClock.elapsedRealtime() // [KO] quality-race: the clock below is for the audition
                } else if (manifestMime == null) {
                    AudioCache.warmRange(Uri.parse(upgradedUri), 0, UPGRADE_HEADER_BYTES, probeLock = false)
                }
            }
            val koAuditionClock = SystemClock.elapsedRealtime() // [KO] audition-clock: [meter] counts no warm-up byte, so neither may the too-slow clock (11-18: 1 MB warmed in 2.6 s, then 642 kB in 0.4 s judged "in 3023ms")
            val expectedLength = withContext(Dispatchers.Main) { koExpectedSwapLengthMs(mediaId, stream, at.duration) } // [KO] NR2b-2
            val candidate = withContext(Dispatchers.Main) {
                buildAuditionPlayer(meter).also { audition = it }.apply {
                    setMediaItem(
                        at.item.buildUpon()
                            .setUri(upgradedUri)
                            // Same manifest MIME upstream sets from [manifestMime].
                            .withResolvedStreamType(stream.url)
                            .build(),
                    )
                    seekTo(at.position)
                    prepare()
                }
            }
            val result = withTimeoutOrNull(UPGRADE_AUDITION_MS) {
                while (true) {
                    val verdict = withContext(Dispatchers.Main) {
                        auditionVerdict(candidate, expectedLength, stream, meter.bytes.get(), at.position) // [KO] NR2b-2
                    }
                    when (verdict) {
                        is Audition.Ready -> return@withTimeoutOrNull verdict.bufferedTo
                        is Audition.Rejected -> {
                            rejected = true
                            TrackLog.w("BitChord", "upgrade dropped before it was heard: ${verdict.why}")
                            com.music.bitchord.ko.KoQualityUpgrade.noteAuditionRejected(mediaId) // [KO] audition-retry: a fault in the bytes, not their speed
                            return@withTimeoutOrNull null
                        }
                        is Audition.Waiting -> {
                            waitingFor = verdict.reason
                            // A stream that cannot deliver its first megabyte in
                            // a few seconds will not become the upgrade the
                            // listener asked for; hand the slot to the next
                            // candidate now instead of spending the whole
                            // timeout on it.
                            val waited = SystemClock.elapsedRealtime() - koAuditionClock // [KO] audition-clock
                            val buffered = withContext(Dispatchers.Main) { candidate.bufferedPosition }
                            if (meter.bytes.get() < MIN_PROVEN_LOAD_BYTES &&
                                buffered - at.position < 1_000L &&
                                waited > UPGRADE_FIRST_MB_MS
                            ) {
                                TrackLog.d(
                                    "BitChord",
                                    "upgrade for $mediaId too slow: ${meter.bytes.get()}B " +
                                        "in ${waited}ms; trying the next candidate",
                                    about = mediaId,
                                )
                                HqHostTracker.noteFailure(HqHostTracker.hostOf(stream.url))
                                rejected = true // [KO] up111: logged as too slow above, not as a timeout below
                                return@withTimeoutOrNull null
                            }
                            delay(UPGRADE_PROVE_STEP_MS)
                        }
                    }
                }
                @Suppress("UNREACHABLE_CODE") null
            }
            if (result == null && !rejected) withContext(Dispatchers.Main) {
                TrackLog.w(
                    "BitChord",
                    "upgrade timeout for $mediaId: source=${manifestMime ?: "progressive"} " +
                        "waitingFor=$waitingFor state=${candidate.playbackState} loading=${candidate.isLoading} " +
                        "durationMs=${candidate.duration} bufferedToMs=${candidate.bufferedPosition} " +
                        "wantedThroughMs=${(player?.currentPosition ?: 0L) + UPGRADE_PREBUFFER_MS} " +
                        "sampleMime=${candidate.audioFormat?.sampleMimeType} " +
                        "bytes=${meter.bytes.get()} minBytes=$MIN_PROVEN_LOAD_BYTES " +
                        "error=${candidate.playerError?.errorCodeName ?: "none"}",
                    about = mediaId,
                )
            }
            result
        } catch (cancelled: CancellationException) {
            TrackLog.d("BitChord", "upgrade cancelled for $mediaId", about = mediaId)
            throw cancelled
        } finally {
            // Not optional and not cancellable: a queue that moves on cancels
            // this job, and a player left behind holds an audio decoder and a
            // write lock on a cache entry for the rest of the session.
            try {
                withContext(NonCancellable + Dispatchers.Main) {
                    audition?.let { built ->
                        whereItStopped = "state=${built.playbackState} at=${built.currentPosition}ms " +
                            "buffered=${built.bufferedPosition}ms length=${built.duration}ms " +
                            "seekable=${built.isCurrentMediaItemSeekable} read=${meter.bytes.get()}B"
                        built.release()
                    }
                }
            } finally {
                QualityUpgrade.endAudition(mediaId)
            }
        }
        val took = SystemClock.elapsedRealtime() - startedAt
        if (warmedThrough == null) {
            // The figures are what 11-07's 25 s silent wait had nothing of.
            TrackLog.d("BitChord", "upgrade for $mediaId never proved itself in ${took}ms ($whereItStopped)")
            return null
        }
        TrackLog.d(
            "BitChord",
            "upgrade to ${stream.format.summary} proved in ${took}ms, buffered through ${warmedThrough}ms",
        )
        // Media3 locks a cache entry to one writer, and the audition lets go of
        // its hold as the sources are released rather than as `release()`
        // returns. Swapping onto a key still held would have the real player
        // stream bytes it has already paid to cache, or block behind the lock —
        // the stall [AudioCache]'s key factory documents. Free to wait for: the
        // old stream is still playing.
        delay(AUDITION_RELEASE_MS)
        // getCachedSpans waits on the cache's monitor, which a loader holds across its
        // disk writes: off the main thread, or a log line can freeze a skip (11-20 ANR).
        TrackLog.d("BitChord", withContext(Dispatchers.IO) { AudioCache.cachedSummary(Uri.parse(upgradedUri)) })
        return warmedThrough
    }

    /**
     * Tells Media3 the type of a stream found behind one of our virtual
     * `bitchord://` playback URIs.
     *
     * The resolver replaces that URI with the real URL only after
     * [DefaultMediaSourceFactory] has selected a source implementation. A
     * Tidal upgrade is a manifest, but its virtual URI has no manifest suffix,
     * so the factory otherwise locks it into a progressive source and fails to
     * parse the manifest as audio bytes.
     *
     * Which manifest kind arrives is the backend's choice and it has already
     * changed once — see [StreamContainer], which holds that reasoning and the
     * test itself now that three paths need it rather than this one.
     */
    internal fun MediaItem.Builder.withResolvedStreamType(streamUrl: String): MediaItem.Builder =
        StreamContainer.manifestMimeOf(streamUrl)?.let(::setMimeType) ?: this

    /** How an audition in progress is coming along — see [auditionUpgrade]. */
    private sealed interface Audition {
        class Waiting(val reason: String) : Audition

        /** Good, and buffered through this position in the track. */
        class Ready(val bufferedTo: Long) : Audition

        class Rejected(val why: String) : Audition
    }

    /** User-selected duration tolerance, exposed in seconds and applied here in milliseconds. */
    private val upgradeLengthSlackMs: Long
        get() = AppSettings.upgradeLengthSlackSeconds.value * 1_000L

    /**
     * Main thread. Everything that has to be true before the audio is cut,
     * asked of the audition player rather than of the catalogue that made the
     * claims.
     */
    private fun auditionVerdict(
        audition: ExoPlayer,
        previousDuration: Long,
        stream: SourceStream,
        bytesLoaded: Long,
        seekedTo: Long,
    ): Audition {
        audition.playerError?.let {
            rateLimitOf(it)?.let { rate ->
                HqHostTracker.noteRateLimited(
                    HqHostTracker.hostOf(stream.url),
                    rate.header,
                    rate.code,
                )
                return Audition.Rejected("HTTP ${rate.code} from ${HqHostTracker.hostOf(stream.url) ?: "source"}")
            }
            return Audition.Rejected("${it.errorCodeName} opening ${stream.format.summary}")
        }
        // The failure a mid-track swap cannot survive, and the one that never
        // raises an error: a replacement that came up short does not fail, it
        // reaches the end of what it has and reports the track as over. Caught
        // here it costs nothing at all; caught after the swap it costs the
        // listener their song. See [watchUpgrade].
        if (audition.playbackState == Player.STATE_ENDED) {
            return Audition.Rejected("replacement ended immediately")
        }
        if (audition.playbackState != Player.STATE_READY) return Audition.Waiting("player_ready")
        val length = audition.duration
        if (length <= 0) return Audition.Waiting("known_duration")
        if (previousDuration > 0 && abs(length - previousDuration) > upgradeLengthSlackMs) {
            return Audition.Rejected("replacement is ${length}ms against ${previousDuration}ms")
        }
        if (com.music.bitchord.ko.KoQualityUpgrade.auditionCannotReach(audition.isCurrentMediaItemSeekable, seekedTo)) { // [KO] quality-race
            return Audition.Rejected("replacement cannot seek to ${seekedTo}ms")
        }
        // What the decoder was actually configured with, against what the
        // source said it was sending. The one failure mode a claim cannot
        // catch, because the claim is the thing that is wrong: a catalogue
        // advertising FLAC and serving a transcode buys a break in the audio
        // for no gain whatsoever.
        val mime = audition.audioFormat?.sampleMimeType
        if (mime != null && stream.format.isLossless == true && !NerdStats.isLosslessMime(mime)) {
            return Audition.Rejected("promised ${stream.format.summary}, decoder was handed $mime")
        }
        val buffered = audition.bufferedPosition
        // Aimed at where the listener will be, not where they were when this
        // started: the audition buffers ahead of a track that is still playing,
        // so the window it has to cover keeps moving. On any connection worth
        // upgrading over, buffering outruns playback and this converges in a
        // couple of seconds; on one where it doesn't, the swap would have
        // stalled anyway and the timeout is the right answer.
        val wantedThrough = (player?.currentPosition ?: 0L) + UPGRADE_PREBUFFER_MS
        // The only reason to settle for less: there is no more track to buffer.
        //
        // `isLoading` was tried here as a second escape — "the loader has
        // stopped of its own accord, so this is as good as it gets" — and it
        // was wrong every single time. [ChunkedDataSource] closes and reopens
        // the upstream every two megabytes, and `isLoading` goes false in the
        // gap between one range finishing and the next being asked for. A poll
        // landing in that gap read it as a full buffer, so every upgrade was
        // declared ready with roughly one chunk in hand and the swap then
        // landed seconds past the end of it, back on the network:
        //
        // ```
        //   upgrade to FLAC proved in 8701ms, buffered through 32496ms
        //   upgrade landing at 39889ms, past the 32496ms warmed for it
        // ```
        if (buffered >= wantedThrough || audition.bufferedPercentage >= 100) {
            // Measured: "buffered through 23466ms" with 2.7kB actually cached, and the swap then looped.
            // A short track (or the short tail left of one) can be wholly
            // buffered in under a megabyte, and holding it to the full floor
            // meant it could never finish upgrading. Fully buffered, the floor
            // shrinks with what is left to play, at a bitrate no real stream
            // falls below, so a few kilobytes claiming a whole song still wait.
            val minBytes = if (audition.bufferedPercentage >= 100) {
                val remainingMs = (length - (player?.currentPosition ?: 0L)).coerceAtLeast(0L)
                (remainingMs * MIN_SHORT_TRACK_BYTES_PER_SECOND / 1000)
                    .coerceIn(MIN_SHORT_TRACK_BYTES, MIN_PROVEN_LOAD_BYTES)
            } else {
                MIN_PROVEN_LOAD_BYTES
            }
            if (bytesLoaded < minBytes) return Audition.Waiting("transferred_bytes")
            return Audition.Ready(buffered)
        }
        return Audition.Waiting("buffer_coverage")
    }

    /**
     * The throwaway player an upgrade is proved on.
     *
     * Shares the media source factory, and therefore the disk cache, with the
     * real one — which is the entire point: what this fetches is what the real
     * player reads a moment later. Deliberately plainer than the two players
     * [buildPlayer] builds, because nothing here is ever heard: stock
     * renderers, no spatial processor, no audio session, no focus, no session.
     *
     * The one thing it does not share is the load control. [farBufferingLoadControl]
     * stops at [FAR_BUFFER_BYTES], which is sized for a player that only has to
     * stay ahead of itself; this one has to buffer past a *moving* target —
     * [UPGRADE_PREBUFFER_MS] beyond wherever the listener has got to by the time
     * it finishes — and eight megabytes is under fifteen seconds of hi-res FLAC,
     * which the drift alone can eat. Held for seconds and then released with the
     * player.
     */
    private fun buildAuditionPlayer(meter: BandwidthMeter): ExoPlayer = ExoPlayer.Builder(this)
        // The fallback is not optional: without it a rendition only FFmpeg is
        // given (ALAC) can never leave STATE_BUFFERING, and every upgrade to
        // one times out unproven.
        .setRenderersFactory(FfmpegFallbackRenderersFactory(this))
        .setMediaSourceFactory(requireNotNull(mediaSourceFactory))
        .setBandwidthMeter(meter)
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    /* minBufferMs = */ AUDITION_BUFFER_MS,
                    /* maxBufferMs = */ AUDITION_BUFFER_MS,
                    /* bufferForPlaybackMs = */ START_PLAYBACK_MS,
                    /* bufferForPlaybackAfterRebufferMs = */ START_PLAYBACK_MS,
                )
                .setTargetBufferBytes(com.music.bitchord.ko.KoHeapBuffer.auditionBytes(AUDITION_BUFFER_BYTES)) // [KO] oom3: by free heap
                .build(),
        )
        .build()
        .also { it.addAnalyticsListener(DecoderTrackingListener("audition")) }
        .apply {
            playWhenReady = false
            volume = 0f
        }

    /**
     * Puts the old stream back if the upgraded one turns out to be broken.
     *
     * Learned the hard way: a swapped-in source that comes up short — a
     * truncated body, a CDN that answers a range request with something other
     * than the file — does not raise an error. It reports no duration, plays
     * for a few seconds and hits end-of-stream, and ExoPlayer does the correct
     * thing with a track that has ended, which is to advance to the next one.
     * The listener's song simply vanishes eight seconds in. That is a far worse
     * outcome than the lossy stream this was trying to improve on, so the new
     * source has to prove itself against the length the old one already knew
     * before it is allowed to keep the track.
     */
    internal fun watchUpgrade(
        mediaId: String,
        previousUri: String,
        upgradedUri: String,
        position: Long,
        previousDuration: Long,
        previousFormat: StreamFormat?,
        previousSource: String?,
        expectedDuration: Long = previousDuration,
        onProven: (() -> Unit)? = null,
    ) {
        if (previousDuration <= 0) {
            onProven?.invoke()
            return
        }
        scope.launch(TrackLog.about(mediaId)) {
            val activePlayer = player ?: return@launch
            // Readiness is an event, not a clock. The old loop asked the player
            // every 200ms for up to ten seconds, which is battery spent on an
            // answer the player already broadcasts. The condition also stops on
            // a pin or an item that is no longer the upgraded one, so a revert
            // during the proof window ends the proof instead of being undone by
            // it.
            val proven = awaitPlayerCondition(UPGRADE_PROVE_MS, activePlayer) {
                val current = player ?: return@awaitPlayerCondition true
                val item = current.currentMediaItem
                current !== activePlayer ||
                    !HqSwapPolicy.stillOwnsItem(
                        pinned = OriginalVersion.isPinned(mediaId),
                        currentUri = item?.localConfiguration?.uri?.toString(),
                        expectedUri = upgradedUri,
                    ) ||
                    current.duration > 0 ||
                    current.playbackState == Player.STATE_ENDED
            }
            val player = player ?: return@launch
            val item = player.currentMediaItem ?: return@launch
            if (player !== activePlayer ||
                item.mediaId != mediaId ||
                !HqSwapPolicy.stillOwnsItem(
                    pinned = OriginalVersion.isPinned(mediaId),
                    currentUri = item.localConfiguration?.uri?.toString(),
                    expectedUri = upgradedUri,
                )
            ) {
                return@launch
            }
            val now = player.duration
            // The failure this whole check exists for, caught when it happens
            // rather than at the ceiling: a replacement that came up short does
            // not raise an error, it reaches the end of what it has and reports
            // the track as over. That is a decisive no.
            //
            // A proof that never reached its condition is also a no: the old
            // loop reverted when its window expired, and reading a duration
            // that happened to land afterwards would let the timeout pass as a
            // proof. The pin/URI bail-outs above are still checked first, so a
            // revert the listener asked for is not mistaken for a bad stream.
            if (HqSwapPolicy.provesDuration(
                    proven = proven,
                    durationMs = now,
                    expectedDurationMs = expectedDuration,
                    slackMs = upgradeLengthSlackMs,
                )
            ) {
                onProven?.invoke()
                return@launch
            }
            // State and buffered position alongside the length: a replacement
            // that loaded and disagreed about the track looks identical here
            // to one that never loaded at all, and only the second is a fault
            // in the stream rather than a wrong match.
            TrackLog.w(
                "BitChord",
                "upgrade reverted: replacement reports ${player.duration}ms against " +
                    "${expectedDuration}ms (old=${previousDuration}ms, state=${player.playbackState}, " +
                    "buffered=${player.bufferedPosition}ms, proven=$proven)",
                about = mediaId,
            )
            // The FLAC/whatever claim recorded when the swap went out is no
            // longer what's playing — restore what was declared before it
            // (or clear it, if nothing was), so "stats for nerds" doesn't
            // keep calling the fallback lossless after the upgrade it
            // borrowed that claim from got reverted. The source comes from the
            // swap's own capture: both swap paths remember the replacement in
            // [StreamChoice] before this runs, so the choice would name the copy
            // being thrown away.
            NerdStats.clearDeclared(mediaId)
            if (previousFormat != null) {
                NerdStats.onSourceStream(mediaId, previousFormat, previousSource)
            } else {
                NerdStats.recordSource(mediaId, previousSource)
            }
            // The choice still names the replacement, and the old URI is about
            // to be reopened. Releasing it first makes that reopen resolve the
            // previous rendition afresh instead of handing back the replacement
            // URL under the old cache key.
            item.localConfiguration?.uri?.let(AudioCache::cancelWholeRenditionOf) // [KO] swap missed 3: the refused copy's fill
            QualityUpgrade.forgetReverted(mediaId)
            swappingMediaId = mediaId
            val abandoned = item.localConfiguration?.uri
            player.replaceMediaItem(
                player.currentMediaItemIndex,
                item.buildUpon()
                    .setUri(previousUri)
                    // The item being reverted may have declared DASH/HLS for
                    // its upgrade. The previous stream must be sniffed afresh.
                    .setMimeType(null)
                    .build(),
            )
            player.seekTo(player.currentMediaItemIndex, position)
            player.prepare()
            // Whatever the replacement wrote is a prefix of a file nothing will
            // ever finish, under a key the *next* upgrade of this track would
            // key to as well — see [AudioCache.discardRendition]. Off the main
            // thread and behind the same pause a recovery takes, because the
            // source just released still holds the entry for a moment.
            abandoned?.let {
                launch(Dispatchers.IO) {
                    delay(RECOVERY_DELAY_MS)
                    AudioCache.discardRendition(it)
                }
            }
        }
    }

    /** What [resolveWithModulePriority] settled on. */
    private sealed interface Resolved {
        data class Module(val stream: SourceStream) : Resolved
        data class YouTube(val url: String) : Resolved
    }

    /**
     * Resolves a YouTube-queued track by racing the higher-ranked modules
     * against YouTube itself, and handing whatever the modules are still doing
     * to [QualityUpgrade] if YouTube gets there first.
     *
     * Nobody gets a head start. An earlier version gave the modules six
     * seconds of silence to answer in before the fallback was even *asked*
     * for, on the reasoning that a module answering inside that window plays
     * with no seam in it. What that actually bought, on every track the
     * modules were slow on, was six seconds of nothing followed by a YouTube
     * client walk starting from cold — the wait and the seam, rather than one
     * or the other. Starting both at once removes the first of those: the
     * track begins as soon as *anything* can serve it.
     *
     * The speculative resolve this reinstates was dropped once before, for a
     * real reason — it is several round trips to `youtubei.googleapis.com`
     * competing for the same radio and connection pool as the lookup beside
     * it, and on a track the modules do have, that work is thrown away. What
     * changed is that it is no longer speculative: YouTube is now the expected
     * outcome for anything the modules don't answer quickly, so its walk is on
     * the critical path rather than hedging one. It is also coalesced and
     * cached — see [StreamResolver.resolve] — so even a discarded walk warms
     * the URL this track will want if the upgrade later falls through.
     *
     * A module that wins the race outright still wins the track, which is the
     * one thing worth keeping from the old head start: the lossless copy plays
     * from the first note and there is no swap at all. That is a narrower
     * window than it sounds, and deliberately so — read-ahead warms the
     * YouTube URL for the queue (see [AudioCache.prefetchQueue]), so on a
     * track that was read ahead the fallback answers in milliseconds and
     * almost always wins. The swap is the ordinary path now; playing from the
     * first note is the prize for a module quick enough to beat a cached URL.
     *
     * A lookup that loses is not cancelled. It is handed over still running,
     * because it is not wrong, only late, and the thing it is about to return
     * is exactly the stream that would have played seamlessly had it been
     * quicker. It finishes on its own time and the track swaps up to it
     * mid-song, which is the trade this whole path exists to make: a short
     * break in the audio, in exchange for the listener hearing something now
     * rather than waiting in silence for the good copy.
     */
    private suspend fun resolveWithModulePriority(
        videoId: String,
        target: TrackMatcher.Target,
    ): Resolved {
        // A substitute already broke this track once — see
        // [StreamChoice.refuseSubstitutes]. Racing the modules again would find
        // the same catalogue holding the same unplayable URL, so there is
        // nothing to race: YouTube is the one answer here that hasn't failed.
        // Skipped entirely rather than merely deprioritised, because a lookup
        // that loses is handed to [QualityUpgrade] rather than dropped, and
        // handing over the search that just cost three attempts would only
        // schedule a fourth.
        if (StreamChoice.substitutesRefused(videoId)) {
            return Resolved.YouTube(StreamResolver.resolve(videoId))
        }
        if (DirectSourceGate.isActive()) return resolveDirect(videoId, target)
        com.music.bitchord.ko.KoQualityUpgrade.startRace(videoId, target) // [KO] fix1208: no "upgrading" mark for a video row
        // Both legs are parented to the service's scope rather than to the
        // caller, so neither inherits whose track this is — see
        // [TrackLog.about]. Without it the module walk and the client walk both
        // log from a scope that knows nothing, which is most of what a resolve
        // has to say about itself.
        val lookup = scope.async(Dispatchers.IO + TrackLog.about(videoId)) {
            withTimeoutOrNull(SUBSTITUTE_TIMEOUT_MS) { SourceResolver.substituteForYouTube(target) }
        }
        // Started now rather than after the modules have had their say, and
        // wrapped rather than thrown from: it is awaited only on the paths
        // that need it, and an async that fails without ever being awaited is
        // an unhandled exception in this service's scope.
        val fallback = scope.async(Dispatchers.IO + TrackLog.about(videoId)) {
            runCatching { StreamResolver.resolve(videoId) }
        }

        try {
            // First past the post. A null because [lookup] won is a module miss; a
            // null because [fallback] won means YouTube has a URL and the modules
            // are still looking — [lookup.isActive] below is what tells those
            // apart, which is the question the old head start answered by timing
            // out rather than by asking.
            val quick: SourceStream? = select {
                lookup.onAwait { it }
                // A fallback that finished without a URL has not won anything.
                //
                // This clause used to yield null unconditionally, which treats "the
                // YouTube walk is over" as "YouTube has a URL" — true only while
                // failing was the slow outcome. It no longer is: [StreamResolver]
                // now answers a known-unplayable track immediately, so the losing
                // leg crosses the line first and, before this, took the track down
                // with it while a module lookup that was about to succeed was still
                // running. Exactly the case in the report — an age-gated track that
                // YouTube would never serve and a catalogue that had it all along.
                fallback.onAwait { resolved -> if (resolved.isSuccess) null else lookup.await() }
            }

            // A manifest cannot be substituted here, however good it is. This
            // function runs on the loader thread, *inside* the open of a media
            // source that was built minutes ago from an extensionless
            // `bitchord://` URI — so the source is already progressive and cannot
            // be told otherwise, and handing it a manifest is a track that fails
            // at 0ms rather than a track that plays lossless. See [StreamContainer]
            // for the log of exactly that.
            //
            // Nothing is thrown away for it. What the modules found is passed to
            // the second look already answered, which is the same handover a lookup
            // that merely lost the race gets — and [QualityUpgrade]'s swap does
            // declare the type, so the manifest plays there. The cost is a seam a
            // few seconds in instead of a clean start, which is the trade this
            // whole path is built to make.
            if (quick != null && StreamContainer.isManifest(quick.url)) {
                val url = runCatching { fallback.await().getOrThrow() }.getOrNull()
                if (url != null) {
                    TrackLog.d(
                        "BitChord",
                        "'${target.title}' was offered ${quick.format.summary} as a manifest; " +
                            "starting on YouTube and swapping to it under the music",
                        about = videoId,
                    )
                    val handed = QualityUpgrade.settledForLess(
                        mediaId = videoId,
                        target = target,
                        inFlight = CompletableDeferred(quick),
                        playing = NerdStats.pickedBitrateKbps(videoId)?.let { StreamFormat(kbps = it) },
                    )
                    if (!handed) NerdStats.onLosslessRaceEnd(videoId)
                    return Resolved.YouTube(url)
                }
                // YouTube cannot serve it either, so there is nothing to start on
                // and nothing to swap from. The manifest goes out as it is: it will
                // fail its first read, and [replayAsManifest] rebuilds the item
                // with the type declared and prepares it again. A cut before the
                // first note beats a track that does not play at all.
                TrackLog.w(
                    "BitChord",
                    "'${target.title}' has only a manifest and YouTube cannot serve it; " +
                        "letting it fail once to declare its type",
                    about = videoId,
                )
                NerdStats.onLosslessRaceEnd(videoId)
                return Resolved.Module(quick)
            }

            if (quick != null) {
                // The modules got there first, so the YouTube walk is genuinely
                // spare work now. Cancelling drops only this service's wait on it;
                // [StreamResolver] parents the walk itself elsewhere and lets it
                // finish into its own cache.
                fallback.cancel()
                // Everything that was asked for, ahead of the fallback: the
                // ordinary good case, and the one with no seam in it.
                if (!quick.belowRequest) {
                    NerdStats.onLosslessRaceEnd(videoId)
                    return Resolved.Module(quick)
                }
                // Less than was asked for — but a lossy copy from a module still
                // beats going back to YouTube for one. Worth a second look, and
                // with this lookup already finished that look starts from scratch.
                val settled = QualityUpgrade.settledForLess(
                    mediaId = videoId,
                    target = target,
                    playing = quick.format,
                    servedBy = quick.sourceConfigId,
                )
                if (!settled) NerdStats.onLosslessRaceEnd(videoId)
                return Resolved.Module(quick)
            }

            val url = fallback.await().getOrThrow()
            // Marked pending only here, with the fallback's own bitrate in hand:
            // that figure is the answer to "better than what?" the second look
            // measures candidates against, and it isn't known until the client
            // walk has picked a format. A lookup still running is handed over to
            // be waited on rather than repeated; one that already finished with
            // nothing leaves the second look to find its own candidates.
            val pending = QualityUpgrade.settledForLess(
                mediaId = videoId,
                target = target,
                inFlight = lookup.takeIf { lookup.isActive },
                playing = NerdStats.pickedBitrateKbps(videoId)?.let { StreamFormat(kbps = it) },
            )
            if (!pending) NerdStats.onLosslessRaceEnd(videoId)
            return Resolved.YouTube(url)
        } catch (e: CancellationException) {
            // The caller's 120s cap (or the player moving on) cancelled this
            // wait. Both legs were parented to the service scope so a loser
            // could outlive a winner and be handed to [QualityUpgrade]; a
            // cancelled wait has no winner to hand them to, so cancel them
            // here rather than leave two walks running for a track nobody is
            // waiting on any more.
            lookup.cancel()
            fallback.cancel()
            throw e
        }
    }

    /**
     * Direct Source Stream's resolve: the addons first and alone, YouTube only
     * when none of them answers in time — see [DirectSourceGate].
     *
     * Nothing races. An addon's answer plays to the end, which is the point:
     * one search and one stream per track, not a YouTube start followed by a
     * swap. A YouTube start is the one case handed to [QualityUpgrade], because
     * that is the swap the addons' slowness has already made necessary.
     *
     * The playback data source requests a typed reopen for a manifest before
     * making the first media request.
     */
    private fun awaitingFirstSound(videoId: String): Boolean =
        DirectSourceGate.isPlaying(videoId) && audibleStreamId != videoId

    private suspend fun resolveDirect(videoId: String, target: TrackMatcher.Target): Resolved {
        // [KO] first-audio: the YouTube walk runs beside the addon lookup, not
        // after it. The addon still wins if it answers within its window; if it
        // does not, the URL is already in hand instead of costing another
        // client walk of silence.
        val currentTrack = DirectSourceGate.isPlaying(videoId)
        val startingSilent = awaitingFirstSound(videoId)
        fun silentStart() = startingSilent && awaitingFirstSound(videoId)
        val fallback = scope.async(Dispatchers.IO + TrackLog.about(videoId)) {
            runCatching { StreamResolver.resolve(videoId, canRetryFailure = ::silentStart) }
        }
        // [KO] first-audio: a track that is already playing does not sit out
        // the addon window. Its YouTube walk is running beside the lookup, so
        // whichever can serve a note first wins; a losing addon is handed to
        // the second look below.
        var direct: SourceStream? = null
        if (currentTrack) {
            try {
                val first = runCatching {
                    DirectSourceGate.startLookup(videoId, target)
                        ?.let { DirectSourceGate.firstAnswer(it, fallback, videoId, waitForAddonOnFailure = { !silentStart() }) }
                }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
                if (first is DirectSourceGate.FirstAnswer.Addon) direct = first.stream
            } catch (e: CancellationException) {
                fallback.cancel()
                throw e
            }
        } else {
            try {
                direct = runCatching { DirectSourceGate.lookup(videoId, target) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
            } catch (e: CancellationException) {
                fallback.cancel()
                throw e
            }
        }
        if (direct != null) {
            fallback.cancel()
            return Resolved.Module(direct)
        }
        val running = DirectSourceGate.stillLooking(videoId)
        TrackLog.d(
            "BitChord",
            if (running != null) {
                if (currentTrack) {
                    "YouTube answered first for '${target.title}'; starting it there and still looking"
                } else {
                    "no addon answered for '${target.title}' within " +
                        "${DirectSourceGate.LOOKUP_TIMEOUT_MS / 1000}s; starting it on YouTube and still looking"
                }
            } else {
                "no addon served '${target.title}' directly; playing it from YouTube"
            },
            about = videoId,
        )
        val url = try {
            fallback.await().getOrThrow()
        } catch (e: Exception) {
            if (e is CancellationException) {
                fallback.cancel()
                throw e
            }
            // YouTube cannot serve it, so a lookup still running is all that
            // is left, and there is nothing playing for it to swap into.
            return Resolved.Module(running?.let { DirectSourceGate.lastResort(videoId, it, wait = !silentStart()) } ?: throw e) // [KO] direct-deadline
        }
        DirectSourceGate.startedOnYouTube(videoId, target)
        return Resolved.YouTube(url)
    }

    /**
     * Depth, rate and channel count for one stream, taken from the stream.
     *
     * Kept as a value rather than read field-by-field off [Format] because
     * for some containers the fields are not all in the same place — see
     * [measure].
     */
    private class Measured(
        val sampleRateHz: Int?,
        val channels: Int?,
        val bitDepth: Int?,
    ) {
        /**
         * What the samples cost per second once decoded, in kbps.
         *
         * `16-bit · 44.1 kHz · stereo` is 1411, `24-bit · 96 kHz · stereo` is
         * 4608 — the figures Tidal, Qobuz and Apple Music all put next to a
         * lossless track, and the only bitrate that means anything for one.
         * A FLAC's *compressed* rate is a property of how compressible that
         * particular recording was, so two copies of the same master at the
         * same quality report different numbers and the comparison the reader
         * is trying to make doesn't survive it.
         *
         * Null unless all three are known: two thirds of this product is not
         * a bitrate.
         */
        val pcmBitrateKbps: Int?
            get() {
                val depth = bitDepth ?: return null
                val rate = sampleRateHz ?: return null
                val ch = channels ?: return null
                return (depth.toLong() * rate * ch / 1000).toInt().takeIf { it > 0 }
            }
    }

    /**
     * What the renderer was handed, with the gaps its container left filled in
     * from the stream's own header.
     *
     * A container is free not to state any of this, and one in use here
     * doesn't: Tidal's FLAC arrives inside MP4, whose audio sample entry
     * carries the sample rate as a 16.16 fixed-point field and is written
     * zero, the escape the FLAC-in-ISOBMFF spec allows precisely because the
     * real figure lives in the `dfLa` box below it. Media3 passes that box
     * through as initialization data without folding it back into the
     * `Format`, so `sampleRate` reached the stats line as 0 and `pcmEncoding`
     * as unset — `audio/flac 0.0kHz ?-bit`, on a track that is plain
     * 16-bit/44.1kHz and displayed as such everywhere else.
     *
     * Every figure here still comes from the bytes being decoded. This is not
     * a fallback to what a source claimed; it is the same stream read at the
     * one layer that always states it, because a FLAC frame cannot be decoded
     * without it.
     */
    private fun Format.measure(): Measured {
        val streamInfo = flacStreamInfo()
        // The renderer's PCM encoding first: it is the one that would show a
        // 24-bit master being truncated on the way to the sink, which is the
        // whole reason the figure is on screen. STREAMINFO describes the file,
        // so it can only answer what the file holds.
        //
        // Float is the exception, and has to be, because it is a carrier
        // rather than a measurement. `MediaCodecAudioRenderer.getMediaFormat`
        // asks the decoder for float output whenever the sink reports it can
        // take one, so a plain 16-bit/44.1kHz file comes back through this
        // path reading 32-bit exactly as readily as a master does — and then
        // gets called Hi-Res Lossless, and wears the shine under the
        // transport, on the strength of the container it happened to travel
        // in. Nothing about a float buffer says how many bits were in the
        // samples poured into it, so it is not asked.
        val rendererDepth = if (pcmEncoding == C.ENCODING_PCM_FLOAT) null else bitDepthOf(pcmEncoding)
        return Measured(
            sampleRateHz = sampleRate.takeIf { it > 0 } ?: streamInfo?.sampleRateHz,
            channels = channelCount.takeIf { it > 0 } ?: streamInfo?.channels,
            bitDepth = rendererDepth ?: streamInfo?.bitDepth,
        )
    }

    /** Sample rate, channel count and bit depth as a FLAC STREAMINFO block states them. */
    private class FlacStreamInfo(val sampleRateHz: Int, val channels: Int, val bitDepth: Int)

    /**
     * The STREAMINFO block carried in this format's initialization data, for a
     * FLAC stream that has one.
     *
     * The offset is found rather than assumed. Media3 hands the block over
     * with a `fLaC` marker in front of it from both the MP4 and the raw path,
     * but that is its business and not something worth depending on, so all
     * three shapes — marker, bare block header, bare body — are recognised by
     * looking for the header itself: a metadata block type of 0 (STREAMINFO)
     * followed by a 24-bit length of 34.
     */
    private fun Format.flacStreamInfo(): FlacStreamInfo? {
        if (sampleMimeType != MimeTypes.AUDIO_FLAC) return null
        val data = initializationData.firstOrNull() ?: return null
        fun byteAt(i: Int) = data[i].toInt() and 0xFF
        fun headerAt(i: Int) = data.size > i + 3 &&
            (byteAt(i) and 0x7F) == 0 &&
            byteAt(i + 1) == 0 && byteAt(i + 2) == 0 && byteAt(i + 3) == STREAM_INFO_BYTES
        val body = when {
            data.size >= 4 && String(data, 0, 4, Charsets.US_ASCII) == "fLaC" ->
                if (headerAt(4)) 8 else 4
            headerAt(0) -> 4
            else -> 0
        }
        if (data.size < body + STREAM_INFO_BYTES) return null
        fun at(i: Int) = byteAt(body + i)
        // STREAMINFO opens with two 16-bit block sizes and two 24-bit frame
        // sizes — ten bytes — and then packs, without alignment, a 20-bit
        // sample rate, a 3-bit channel count and a 5-bit sample depth, the
        // last two both stored one less than they mean.
        val sampleRate = (at(10) shl 12) or (at(11) shl 4) or (at(12) shr 4)
        val channels = ((at(12) shr 1) and 0x07) + 1
        val bitDepth = (((at(12) and 0x01) shl 4) or (at(13) shr 4)) + 1
        return FlacStreamInfo(sampleRate, channels, bitDepth).takeIf { sampleRate > 0 }
    }

    /**
     * Publishes what the decoder is really being fed, for "stats for nerds"
     * and for the quality badge above it.
     *
     * Everything the badge is decided on is measured off the stream in hand —
     * see [Measured] and [NerdStats.Snapshot.isLossless]. What a source said
     * it was about to send is carried alongside as [NerdStats.Snapshot.claimed]
     * and used for nothing but the mismatch note, because a claim is the one
     * thing that stays true after the stream it described has stopped playing.
     *
     * Bitrate is the awkward one. A lossless stream gets the rate its samples
     * decode to, which is a product of three figures already measured and is
     * the number a listener can compare between tracks. A lossy one gets the
     * container's, when the container states it — YouTube's WebM and MP4 do
     * not, so [Format.bitrate] arrives as `NO_VALUE` and the honest figure is
     * whatever named this stream instead. The source's own figure comes ahead
     * of YouTube's because a track can have both: one resolved through YouTube
     * and then upgraded to a module stream mid-song has a stale 160 sitting in
     * [NerdStats.pickedBitrateKbps] describing audio that stopped playing
     * several seconds ago. Anything still unknown is left null for the UI to
     * omit — better a shorter line than a made-up number.
     */
    private fun isLocalPlayback(mediaId: String, mediaItem: MediaItem?): Boolean {
        if (mediaId.startsWith("content://") || mediaId.startsWith("file://") || mediaId.startsWith("/")) {
            return true
        }
        val uri = mediaItem?.localConfiguration?.uri
        if (uri != null && (uri.scheme == "file" || uri.scheme == "content")) {
            return true
        }
        val requestUri = mediaItem?.requestMetadata?.mediaUri
        if (requestUri != null && (requestUri.scheme == "file" || requestUri.scheme == "content")) {
            return true
        }
        val extras = mediaItem?.mediaMetadata?.extras
        val localUri = extras?.getString(EXTRA_LOCAL_URI)
        if (!localUri.isNullOrBlank() && (localUri.startsWith("content://") || localUri.startsWith("file://"))) {
            return true
        }
        val localPath = extras?.getString(EXTRA_LOCAL_PATH)
        if (!localPath.isNullOrBlank()) {
            return true
        }
        // A saved copy for this id does not make a *streamed* item local: the
        // URI in hand is what the player is reading. Only use the download as
        // the answer when the item carries no URI to read instead.
        if (uri == null && Downloads.verifiedSavedUri(mediaId) != null) {
            return true
        }
        return false
    }

    private fun currentSourceName(mediaId: String?, mediaItem: MediaItem?): String? {
        val id = mediaId ?: return null
        if (isLocalPlayback(id, mediaItem)) {
            return "로컬 저장소"
        }

        // 1. Forced upgrade stream on active playback URI
        val uri = mediaItem?.localConfiguration?.uri
        if (uri != null) {
            QualityUpgrade.forcedStream(uri)?.let { upgraded ->
                val name = upgraded.sourceConfigId?.let { SourceRegistry.config(it)?.displayName }
                if (!name.isNullOrBlank()) return name
            }
        }

        // 2. Exact recorded source for this media item
        val exactRecorded = NerdStats.exactSourceFor(id)
        if (!exactRecorded.isNullOrBlank()) return exactRecorded

        // 3. Source-backed track key (e.g. src:<configId>::<trackId>)
        val sourceTrack = SourceRegistry.parseTrackKey(id)
        if (sourceTrack != null) {
            val config = SourceRegistry.config(sourceTrack.first)
            if (config != null) return config.displayName
            return "Unknown"
        }

        // 4. Stream substitution (e.g. YouTube substituted by addon)
        StreamChoice.of(id)?.let { serving ->
            val name = serving.sourceConfigId?.let { SourceRegistry.config(it)?.displayName }
                ?: if (StreamChoice.isSubstitute(id)) "Module" else null
            if (!name.isNullOrBlank()) return name
        }

        // 5. Virtual bitchord://source?s=... playback URI
        if (uri?.authority == "source") {
            val configId = uri.getQueryParameter("s")
            val name = configId?.let { SourceRegistry.config(it)?.displayName }
            if (!name.isNullOrBlank()) return name
            return "Unknown"
        }

        // 6. Non-prefixed mediaId fallback to recorded source if any
        val recorded = NerdStats.sourceFor(id)
        if (!recorded.isNullOrBlank()) return recorded

        // 7. YouTube video ID
        if (id.length == 11 || uri?.getQueryParameter("v") != null) {
            return "YouTube"
        }

        return "Unknown"
    }

    /**
     * The source and track ids behind the stream playing [mediaId], for the
     * verification verdict the pipeline readout looks up.
     *
     * Kept apart from [currentSourceName] because the display name is not a
     * key: two catalogues can both be called "Tidal", and one catalogue can
     * hold the record and a cover under the same title. The forced upgrade
     * wins over the resolver's remembered choice for the same reason the
     * playback path prefers it — it is the stream actually being read.
     */
    private fun currentSourceIdentity(
        mediaId: String?,
        mediaItem: MediaItem?,
    ): Pair<String?, String?> {
        val id = mediaId ?: return null to null
        val uri = mediaItem?.localConfiguration?.uri
        val forced = uri?.let { QualityUpgrade.forcedStream(it) }
        val sourceTrack = SourceTrackKeys.parse(id)
        val serving = StreamChoice.of(id)
        val sourceId = forced?.sourceConfigId
            ?: uri?.getQueryParameter("s")
            ?: serving?.sourceConfigId
            ?: sourceTrack?.first
        val trackId = forced?.trackId
            ?: serving?.trackId
            ?: sourceTrack?.second
        return sourceId to trackId
    }

    private fun resolveLocalUri(mediaId: String, mediaItem: MediaItem?): Uri? {
        val directUriStr = when {
            mediaId.startsWith("content://") || mediaId.startsWith("file://") -> mediaId
            mediaId.startsWith("/") -> "file://$mediaId"
            else -> null
        }
        if (directUriStr != null) return Uri.parse(directUriStr)

        val localConfigUri = mediaItem?.localConfiguration?.uri
        if (localConfigUri != null && (localConfigUri.scheme == "file" || localConfigUri.scheme == "content")) {
            return localConfigUri
        }

        val requestUri = mediaItem?.requestMetadata?.mediaUri
        if (requestUri != null && (requestUri.scheme == "file" || requestUri.scheme == "content")) {
            return requestUri
        }

        val extras = mediaItem?.mediaMetadata?.extras
        val localUriStr = extras?.getString(EXTRA_LOCAL_URI)
        if (!localUriStr.isNullOrBlank()) {
            return Uri.parse(localUriStr)
        }

        val localPath = extras?.getString(EXTRA_LOCAL_PATH)
        if (!localPath.isNullOrBlank()) {
            return Uri.fromFile(java.io.File(localPath))
        }

        val downloadedUri = Downloads.verifiedSavedUri(mediaId)
        if (downloadedUri != null) {
            return Uri.parse(downloadedUri)
        }

        return null
    }

    internal fun resolveLocalBitrate(mediaId: String, mediaItem: MediaItem?) { // [KO] hq-tier: called from koUseVerifiedDownload
        if (!isLocalPlayback(mediaId, mediaItem)) return
        if (localBitrateCache.get(mediaId) != null) return

        val uri = resolveLocalUri(mediaId, mediaItem) ?: return
        scope.launch(Dispatchers.IO) {
            val kbps = runCatching {
                val retriever = MediaMetadataRetriever()
                var bps: Long? = null
                var durMs: Long? = null
                try {
                    retriever.setDataSource(this@PlaybackService, uri)
                    bps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
                    durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                } finally {
                    retriever.release()
                }

                if (bps != null && bps > 0) {
                    ((bps + 500L) / 1000L).toInt()
                } else if (durMs != null && durMs > 0) {
                    val sizeBytes = when (uri.scheme) {
                        "file" -> uri.path?.let { java.io.File(it).length() }
                        "content" -> contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
                        else -> null
                    }
                    if (sizeBytes != null && sizeBytes > 0) {
                        ((sizeBytes * 8000L) / durMs / 1000L).toInt().takeIf { it > 0 }
                    } else null
                } else null
            }.getOrNull()

            if (kbps != null && kbps > 0) {
                localBitrateCache.put(mediaId, kbps)
                withContext(Dispatchers.Main) {
                    if (player?.currentMediaItem?.mediaId == mediaId) {
                        publishNerdStats()
                    }
                }
            }
        }
    }

    internal fun publishNerdStats() {
        val player = player ?: return
        val format = statsFormat(currentAudioInputFormat, player.audioFormat)
        val mediaId = player.currentMediaItem?.mediaId
        // The sampler calls this every five seconds because the renderer can
        // settle on its format after the track change. Only a changed format
        // (or a bitrate measured for this item) can change the card, so the
        // snapshot is built then, not on every tick. The generation is part of
        // the key: a track change resets the published snapshot without
        // necessarily changing the renderer format.
        val generation = NerdStats.currentGeneration
        val formatKey = listOf(
            generation,
            mediaId,
            format?.sampleMimeType,
            format?.containerMimeType,
            format?.codecs,
            format?.bitrate,
            format?.averageBitrate,
            format?.sampleRate,
            format?.channelCount,
            format?.pcmEncoding,
            mediaId?.let { localBitrateCache.get(it) },
            // [KO] SW7ps-2: measuredStreamKbps fills its cache off the main
            // thread (and starts only once the duration is known); without
            // these the card froze on its first, unmeasured build.
            player.currentMediaItem?.localConfiguration?.uri?.toString()?.let { measuredBitrateCache.get(it) },
            player.duration.let { it != C.TIME_UNSET && it > 0 },
        )
        if (formatKey == lastNerdStatsKey) return
        lastNerdStatsKey = formatKey
        val measured = format?.measure()
        // DSD reaches the renderer already decimated to PCM (DsdExtractor), so
        // its sample mime is `audio/raw`; the extractor leaves `dsd64` and the
        // like in `codecs`, and that is the name worth showing — with the DSD
        // stream's own bitrate and rate (2.8224 MHz for DSD64) rather than the
        // 176.4 kHz PCM it became.
        val dsd = format?.codecs?.takeIf { it.startsWith("dsd") }
        val dsdRateHz = dsd?.removePrefix("dsd")?.toIntOrNull()?.times(44_100)
        val isLossless = dsd != null || NerdStats.isLosslessMime(format?.sampleMimeType)
        val isRawPcm = NerdStats.isRawPcm(format?.sampleMimeType)
        val pcmDataRate = measured?.pcmBitrateKbps
        val sourceIdentity = currentSourceIdentity(mediaId, player.currentMediaItem)

        val (bitrate, provenance) = when {
            format?.averageBitrate != null && format.averageBitrate > 0 ->
                Pair((format.averageBitrate + 500) / 1000, TelemetryProvenance.AUTHORITATIVE)
            format?.bitrate != null && format.bitrate > 0 ->
                Pair((format.bitrate + 500) / 1000, TelemetryProvenance.AUTHORITATIVE)
            // Only over the file it was read from: a condemned file handed back
            // to the stream keeps this entry, and an Opus "at 1000 kbps" reads High.
            mediaId != null && localBitrateCache.get(mediaId) != null &&
                isLocalPlayback(mediaId, player.currentMediaItem) ->
                Pair(localBitrateCache.get(mediaId), TelemetryProvenance.AUTHORITATIVE)
            dsd == null && isRawPcm && pcmDataRate != null ->
                Pair(pcmDataRate, TelemetryProvenance.DERIVED)
            else ->
                NerdStats.sourceBitrate(mediaId, decodedLossless = isLossless) { measuredStreamKbps(player) }
                    ?: Pair(null, TelemetryProvenance.UNKNOWN)
        }

        val snapshot = NerdStats.Snapshot(
            mimeType = dsd?.let { "audio/$it" } ?: format?.sampleMimeType,
            bitrateKbps = bitrate,
            bitrateProvenance = provenance,
            pcmDataRateKbps = if (isLossless) pcmDataRate else null,
            sampleRateHz = dsdRateHz ?: measured?.sampleRateHz,
            channels = measured?.channels,
            bitDepth = if (dsd != null) 1 else if (isLossless) measured?.bitDepth else null,
            claimed = NerdStats.declaredFormat(mediaId),
            sourceName = currentSourceName(mediaId, player.currentMediaItem),
            sourceConfigId = sourceIdentity.first,
            sourceTrackId = sourceIdentity.second,
            container = when (format?.containerMimeType) {
                "audio/x-dsf" -> "DSF"
                "audio/x-dff" -> "DFF"
                else -> null
            },
            mediaId = mediaId,
        )
        if (NerdStats.publish(snapshot, expectedGeneration = generation)) koLogQualityLabel(snapshot) // [KO] hq-tier
    }

    /**
     * The playing stream's real bitrate: its full size over its length, or
     * null until both are known.
     *
     * For an addon that didn't state a bitrate and got one guessed from the
     * tier it was asked for — see [NerdStats.sourceBitrate]. The size is what
     * the server's response said, recorded in the cache index the first time
     * the rendition was opened, so this works on a stream still downloading.
     * Slightly high, because container overhead counts toward the bytes and
     * not toward the audio. Read off the main thread, once per rendition: the
     * cache index lookup takes the cache's lock, which a loader may be holding.
     */
    private fun measuredStreamKbps(player: Player): Int? {
        val uri = player.currentMediaItem?.localConfiguration?.uri ?: return null
        val key = uri.toString()
        measuredBitrateCache.get(key)?.let { return it }
        val durationMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return null
        if (measuringBitrate.add(key)) {
            scope.launch(Dispatchers.IO) {
                try {
                    val bytes = AudioCache.contentLengthOf(uri)
                    if (bytes > 0) {
                        val kbps = (bytes * 8 / durationMs).toInt()
                        if (kbps > 0) measuredBitrateCache.put(key, kbps)
                    }
                } finally {
                    measuringBitrate.remove(key)
                }
            }
        }
        return null
    }

    /**
     * Serialize only the bounded window needed for a future cold-start resume.
     *
     * The window is copied here, on the player thread; turning it into songs
     * and writing it is queued on the sampler thread and coalesced, so a run
     * of timeline callbacks writes the newest state once rather than once per
     * callback. A process that dies before the queued write runs still has
     * the state [onDestroy] writes.
     */
    private fun saveQueueSnapshot(player: ExoPlayer) {
        if (ListenTogether.state.value.inParty) return
        if (player.mediaItemCount == 0) {
            persistedQueueStart = 0
            LastPlayed.clear()
            BoundedContextPersistence.clear()
            return
        }
        val range = LastPlayed.window(player.mediaItemCount, player.currentMediaItemIndex)
        if (range.isEmpty()) return
        persistedQueueStart = range.first
        requestQueueSnapshot(
            QueueSnapshot(
                items = range.map { player.getMediaItemAt(it) },
                index = player.currentMediaItemIndex - range.first,
                positionMs = player.currentPosition,
                immediate = false,
            ),
        )
        saveBoundedContextSnapshot(player)
        savePlaybackState(player)
    }

    /** Make the newly installed radio queue the durable cold-start boundary. */
    private fun saveQueueSnapshotImmediately(player: ExoPlayer) {
        if (ListenTogether.state.value.inParty) return
        if (player.mediaItemCount == 0) {
            persistedQueueStart = 0
            LastPlayed.clearImmediately()
            BoundedContextPersistence.clearImmediately()
            return
        }
        val range = LastPlayed.window(player.mediaItemCount, player.currentMediaItemIndex)
        persistedQueueStart = range.first
        requestQueueSnapshot(
            QueueSnapshot(
                items = range.map { player.getMediaItemAt(it) },
                index = player.currentMediaItemIndex - range.first,
                positionMs = player.currentPosition,
                immediate = true,
            ),
        )
        saveBoundedContextSnapshot(player, immediately = true)
    }

    /**
     * The last state, written straight to disk.
     *
     * Called on the way out, after the sampler thread has drained, so nothing
     * queued before this point can land on top of it. This is the one
     * synchronous flush in the file, and it exists so closing the app never
     * costs the restore point.
     */
    private fun saveQueueSnapshotNow(player: ExoPlayer) {
        if (ListenTogether.state.value.inParty) return
        if (player.mediaItemCount == 0) return
        val currentIndex = player.currentMediaItemIndex
        val range = LastPlayed.window(player.mediaItemCount, currentIndex)
        if (range.isEmpty()) return
        persistedQueueStart = range.first
        val index = currentIndex - range.first
        val positionMs = player.currentPosition
        LastPlayed.saveQueueImmediately(
            songs = range.map { player.getMediaItemAt(it).toSong() },
            index = index,
            positionMs = positionMs,
        )
        saveBoundedContextSnapshot(player, immediately = true)
        LastPlayed.savePlaybackState(index = index, positionMs = positionMs)
    }

    /** Capture logical state and only the materialized bounded projection. */
    private fun saveBoundedContextSnapshot(player: ExoPlayer, immediately: Boolean = false) {
        if (ListenTogether.state.value.inParty) return
        val window = boundedContextWindow ?: return
        val context = boundedContextRegistry.snapshot() ?: return
        val source = boundedContextSource ?: return
        if (context.contextToken != boundedContextToken || context.songs.isEmpty()) return
        // Pruning the last blocked row can leave the player empty; the
        // coerceIn below would then use (0, -1) and throw. Nothing to persist.
        if (player.mediaItemCount == 0) return
        val currentIndex = safeCurrentIndex(player.currentMediaItemIndex, player.mediaItemCount)
        val range = LastPlayed.window(player.mediaItemCount, currentIndex)
        if (range.isEmpty()) return
        val entries = range.map { index ->
            val item = player.getMediaItemAt(index)
            val canonicalIndex = if (item.queueTier == QueueTier.CONTEXT) item.canonicalIndex else null
            val song = item.toSong()
            BoundedContextPersistence.Entry(
                song = song,
                canonicalIndex = canonicalIndex,
                cycleId = if (item.queueTier == QueueTier.CONTEXT) item.contextCycleId else null,
                // [KO] shuf500: a row the song version controller swapped keeps
                // its anchor; say which canonical row it stands for.
                versionOf = canonicalIndex?.let { context.songs.getOrNull(it) }?.contextEntryKey()
                    ?.takeIf { it != song.contextEntryKey() },
            )
        }
        val state = BoundedContextPersistence.State(
            context = context,
            source = source,
            window = window.snapshot(),
            entries = entries,
            currentIndex = currentIndex - range.first,
            positionMs = player.currentPosition,
        )
        if (immediately) BoundedContextPersistence.saveImmediately(state) else BoundedContextPersistence.save(state)
    }

    /**
     * Removes rows from the logical bounded window when the listener deletes
     * upcoming context entries.
     *
     * Without this the physical queue lost the row but the window kept it, so
     * the next top-up compared a physical prefix against a logical one that
     * still contained it and refused to refill — playback stopped after the
     * materialised window even though the playlist had hundreds of tracks
     * left. Excluding them also keeps a restart or a shuffle toggle from
     * bringing the deleted rows back.
     */
    private fun noteBoundedContextRowsRemoved(items: List<MediaItem>) {
        if (items.isEmpty()) return
        if (ListenTogether.state.value.inParty) return
        val window = boundedContextWindow ?: return
        var changed = false
        for (item in items) {
            if (item.queueTier != QueueTier.CONTEXT) continue
            val canonicalIndex = QueueShuffle.getCanonicalIndex(item) ?: continue
            if (window.exclude(canonicalIndex)) changed = true
        }
        val exoPlayer = player
        val pruned = if (exoPlayer == null) 0 else pruneExcludedBoundedRows(exoPlayer, window)
        if (!changed && pruned == 0) return
        TrackLog.d(
            "BitChord",
            "queue: bounded exclude n=${items.size} size=${window.canonicalSize}" +
                if (pruned > 0) " dropped=$pruned" else "",
        )
        exoPlayer?.let(::saveBoundedContextSnapshot)
    }

    /**
     * Remove already materialised CONTEXT rows whose canonical track is now
     * blocked. Deleting the playing row at a repeat-all boundary is why this
     * exists: its identical row in the next cycle is already in the player, so
     * blocking only future top-ups would let the deleted track play again and
     * leave the logical window unable to commit the physical current.
     *
     * Scans from the end so indexes ahead stay valid, and re-scans when the
     * current row itself has to go (the player then advances to its successor).
     * Event-driven: only called while handling a queue removal.
     */
    private fun pruneExcludedBoundedRows(exoPlayer: ExoPlayer, window: QueueWindow): Int {
        var removed = 0
        var passes = exoPlayer.mediaItemCount + 1
        while (passes-- > 0 && exoPlayer.currentMediaItemIndex in 0 until exoPlayer.mediaItemCount) {
            val current = exoPlayer.currentMediaItemIndex
            val upcoming = (current + 1 until exoPlayer.mediaItemCount).mapNotNull { index ->
                val item = exoPlayer.getMediaItemAt(index)
                if (item.queueTier != QueueTier.CONTEXT) return@mapNotNull null
                val canonical = QueueShuffle.getCanonicalIndex(item) ?: return@mapNotNull null
                index to QueueWindowEntry(canonical, item.contextCycleId ?: window.cycleId)
            }
            val blocked = BoundedQueuePlanner
                .excludedUpcomingEntries(upcoming.map { it.second }, window)
                .toSet()
            if (blocked.isNotEmpty()) {
                for ((index, entry) in upcoming.asReversed()) {
                    if (entry !in blocked) continue
                    exoPlayer.removeMediaItem(index)
                    removed += 1
                }
                continue
            }
            val currentCanonical = exoPlayer.currentMediaItem
                ?.takeIf { it.queueTier == QueueTier.CONTEXT }
                ?.let(QueueShuffle::getCanonicalIndex)
            if (currentCanonical != null && window.isBlocked(currentCanonical)) {
                exoPlayer.removeMediaItem(current)
                removed += 1
                continue
            }
            break
        }
        return removed
    }

    /**
     * Teaches the logical window the order the listener dragged the materialised
     * context rows into.
     *
     * A bounded top-up only appends when the physical prefix still matches the
     * logical window; a drag used to leave those two orders different, so the
     * window never refilled again. The window follows the player here rather
     * than the other way around, because the drag is the listener's decision.
     */
    private fun noteBoundedContextRowsMoved() {
        if (ListenTogether.state.value.inParty) return
        val window = boundedContextWindow ?: return
        val exoPlayer = player ?: return
        val current = exoPlayer.currentMediaItemIndex
        if (current !in 0 until exoPlayer.mediaItemCount) return
        val rows = (current + 1 until exoPlayer.mediaItemCount)
            .asSequence()
            .map { exoPlayer.getMediaItemAt(it) }
            .filter { it.queueTier == QueueTier.CONTEXT }
            .mapNotNull { item ->
                val canonical = QueueShuffle.getCanonicalIndex(item) ?: return@mapNotNull null
                QueueWindowEntry(canonical, item.contextCycleId ?: window.cycleId)
            }
            .toList()
        if (rows.isEmpty()) return
        var changed = false
        // Active-cycle rows move inside the live permutation. At a repeat-all
        // boundary the materialised rows already belong to the planned next
        // cycle, so teaching only the active order silently dropped the drag
        // and the next top-up stalled on a mismatched physical prefix.
        val activeOrder = rows.filter { it.cycleId == window.cycleId }.map { it.canonicalIndex }
        if (activeOrder.isNotEmpty() && window.reorderUpcoming(activeOrder)) changed = true
        rows.filter { it.cycleId != window.cycleId }
            .groupBy { it.cycleId }
            .forEach { (cycle, entries) ->
                val order = entries.map { it.canonicalIndex }
                if (window.reorderPlannedCycle(cycle, order)) changed = true
            }
        if (!changed) {
            TrackLog.d(
                "BitChord",
                "queue: bounded reorder ignored n=${rows.size} cycles=${rows.map { it.cycleId }.toSet()} " +
                    "active=${window.cycleId}",
            )
            return
        }
        TrackLog.d(
            "BitChord",
            "queue: bounded reorder n=${rows.size} size=${window.canonicalSize}",
        )
        saveBoundedContextSnapshot(exoPlayer)
    }

    /** Drop every service-side reference that could resurrect the former queue. */
    private fun beginRadioQueue() {
        crossfade?.onSkipRequested()
        clearBoundedContext()
        autoplayLoadJob?.cancel()
        autoplayLoadJob = null
        autoplaySeed = null
        sessionSongHistory.clear()
        autoplaySessionIds.clear()
        persistedQueueStart = 0
        LastPlayed.clearImmediately()
    }

    /** Persist index and position without touching or serializing queue contents. */
    private fun savePlaybackState(player: ExoPlayer) {
        if (player.mediaItemCount == 0) return
        if (boundedContextWindow != null && !ListenTogether.state.value.inParty) {
            BoundedContextPersistence.savePlaybackState(
                currentEntryId = player.currentMediaItem?.queueEntryId,
                positionMs = player.currentPosition,
            )
        }
        // The player is read here, on its own thread; the prefs write itself is
        // queued on the sampler thread like the rest of the periodic work. The
        // queue generation is captured now so a write queued for the queue
        // before an edit cannot land on top of the edit's snapshot.
        val index = player.currentMediaItemIndex - persistedQueueStart
        val positionMs = player.currentPosition
        val generation = LastPlayed.currentQueueGeneration()
        postProgressWork {
            LastPlayed.savePlaybackState(index = index, positionMs = positionMs, generation = generation)
        }
    }

    /**
     * Reads the saved queue off the main thread, then installs it on the
     * player's own thread. A queue the listener already chose while the read
     * was in flight wins: restoring over it would replace what they pressed.
     */
    private suspend fun restoreQueue(player: ExoPlayer): QueueRestore {
        val (hadStash, stashed) = withContext(Dispatchers.IO) {
            if (!PartyPersonalQueueStash.hasStash()) {
                false to null
            } else {
                true to PartyPersonalQueueStash.load()
            }
        }
        if (!queueRestoreApplies(player.mediaItemCount)) return QueueRestore.SUPERSEDED
        val outcome = if (hadStash) {
            if (stashed != null && stashed.songs.isNotEmpty()) {
                persistedQueueStart = 0
                player.setMediaItems(stashed.songs.map { it.toMediaItem() }, stashed.index, stashed.positionMs)
                TrackLog.i(
                    "BitChord",
                    "queue: restore n=${stashed.songs.size} at=${stashed.index} " +
                        "emptyMeta=${stashed.songs.count { it.title.isBlank() || it.artist.isBlank() }} by=restore",
                )
                QueueRestore.RESTORED
            } else {
                restoreLastQueue(player)
            }
        } else {
            restoreBoundedQueueOrLast(player)
        }
        // A stash is a one-shot handoff: drop it only once a queue was really
        // installed. A queue chosen while this read was in flight leaves it
        // for the next cold start.
        if (queueStashMayClear(outcome = outcome, hadStash = hadStash)) {
            withContext(Dispatchers.IO) { PartyPersonalQueueStash.clear() }
        }
        return outcome
    }

    /** Restore the bounded queue without preparing or resolving a stream. */
    private suspend fun restoreLastQueue(player: ExoPlayer): QueueRestore {
        val last = withContext(Dispatchers.IO) { LastPlayed.load() } ?: return QueueRestore.NOTHING
        if (!queueRestoreApplies(player.mediaItemCount)) return QueueRestore.SUPERSEDED
        persistedQueueStart = 0
        player.setMediaItems(last.songs.map { it.toMediaItem() }, last.index, last.positionMs)
        TrackLog.i(
            "BitChord",
            "queue: restore n=${last.songs.size} at=${last.index} " +
                "emptyMeta=${last.songs.count { it.title.isBlank() || it.artist.isBlank() }} by=restore",
        )
        // The snapshot can have been taken while the queue was shuffled, and it
        // is stored in that shuffled order. Handing the pre-shuffle order back
        // to [QueueShuffle] is what lets the toggle undo it after a restart
        // instead of only moving the icon.
        QueueShuffle.restorePersisted(
            enabled = AppSettings.shuffleEnabled.value,
            order = last.shuffleOrder,
        )
        return QueueRestore.RESTORED
    }

    /**
     * Restore the logical bounded context first, falling back to the unchanged
     * LastPlayed physical snapshot when the new record is absent or unsafe.
     */
    private suspend fun restoreBoundedQueueOrLast(player: ExoPlayer): QueueRestore {
        val persisted = withContext(Dispatchers.IO) { BoundedContextPersistence.load() }
        if (!queueRestoreApplies(player.mediaItemCount)) return QueueRestore.SUPERSEDED
        if (persisted != null) {
            when (restoreBoundedQueue(player, persisted)) {
                QueueRestore.RESTORED -> return QueueRestore.RESTORED
                QueueRestore.SUPERSEDED -> return QueueRestore.SUPERSEDED
                // A malformed record is treated as absent; the fallback below
                // gets the next chance at the queue. The clear commits to
                // prefs synchronously, so it must not run on the main thread.
                QueueRestore.NOTHING -> discardMalformedBoundedContext()
            }
        }
        return restoreLastQueue(player)
    }

    private fun restoreBoundedQueue(
        exoPlayer: ExoPlayer,
        persisted: BoundedContextPersistence.State,
    ): QueueRestore {
        if (!queueRestoreApplies(exoPlayer.mediaItemCount)) return QueueRestore.SUPERSEDED
        val projected = BoundedContextPersistence.restoreProjection(
            persisted,
            repeatAll = exoPlayer.repeatMode == Player.REPEAT_MODE_ALL,
        ) ?: return QueueRestore.NOTHING
        val restoredWindow = runCatching { QueueWindow.restore(projected.window) }.getOrNull()
            ?: return QueueRestore.NOTHING
        if (restoredWindow.canonicalSize != projected.context.songs.size) return QueueRestore.NOTHING
        val restoredCurrent = restoredWindow.currentCanonicalIndex ?: return QueueRestore.NOTHING
        if (projected.currentIndex !in projected.entries.indices) return QueueRestore.NOTHING

        val restoredContext = runCatching {
            boundedContextRegistry.restore(projected.context)
        }.getOrNull() ?: return QueueRestore.NOTHING
        if (restoredContext.songs.isEmpty()) return QueueRestore.NOTHING

        val contextToken = restoredContext.contextToken
        val canonicalMediaItems = restoredContext.songs.mapIndexed { index, song ->
            val canonical = song.copy(queueEntryId = "context:$contextToken:$index")
            QueueShuffle.withQueueMetadata(
                canonical.toMediaItem(),
                newEntryId = canonical.queueEntryId,
                newCanonicalIndex = index,
                newTier = QueueTier.CONTEXT,
            )
        }
        QueueShuffle.setCanonicalContext(canonicalMediaItems)

        val items = projected.entries.map { entry ->
            val canonicalIndex = entry.canonicalIndex
            if (canonicalIndex == null) {
                entry.song.toMediaItem()
            } else {
                boundedMediaItem(
                    entry.song.copy(queueTier = QueueTier.CONTEXT),
                    canonicalIndex,
                    entry.cycleId ?: restoredWindow.cycleId,
                )
            }
        }
        if (items.size != projected.entries.size) return QueueRestore.NOTHING

        boundedContextWindow = restoredWindow
        boundedContextToken = contextToken
        boundedContextSource = persisted.source
        boundedContextRequest = BoundedContextRequests.restore(
            BoundedContextRequests.Request(
                songs = restoredContext.songs,
                startIndex = restoredCurrent,
                source = persisted.source,
                continuationToken = restoredContext.continuationToken,
                shuffle = restoredWindow.isShuffleEnabled,
            ),
        )
        boundedEditState = BoundedQueueEdits.invalidateContext(boundedEditState)
        persistedQueueStart = 0
        exoPlayer.setMediaItems(items, projected.currentIndex, projected.positionMs)
        // [KO] shuf500: the bounded restore left no trail, so a frozen
        // snapshot looked like a shuffle that kept starting the same way.
        TrackLog.i(
            "BitChord",
            "queue: bounded restore n=${items.size} at=${projected.currentIndex} " +
                "canonical=${restoredContext.songs.size} current=$restoredCurrent " +
                "shuffled=${restoredWindow.isShuffleEnabled} " +
                "versions=${projected.entries.count { it.versionOf != null }}",
        )
        startBoundedContinuationLoading(contextToken)
        return QueueRestore.RESTORED
    }

    /**
     * PCM sample depth the renderer settled on, in bits.
     *
     * This is the figure that decides whether a hi-res file is being played as
     * one. A 24-bit FLAC whose renderer reports 16-bit PCM has been truncated
     * somewhere between the decoder and the sink, and no other number on the
     * stats line would show it — the sample rate and the codec both survive
     * that unharmed.
     *
     * `ENCODING_INVALID` and `NO_VALUE` mean the renderer hasn't said, which is
     * common for pass-through and for formats decoded straight to float, and
     * is reported as unknown rather than as a failure.
     */
    private fun bitDepthOf(pcmEncoding: Int): Int? = when (pcmEncoding) {
        C.ENCODING_PCM_8BIT -> 8
        C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 16
        C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 24
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> 32
        C.ENCODING_PCM_FLOAT -> 32
        else -> null
    }

    /**
     * Tell the home-screen widgets what is playing.
     *
     * Kept out of [saveQueue] even though every caller does both: that one also
     * runs from the per-second sampler in [reportProgress], and pushing a bitmap
     * to the launcher once a second would be a lot of work to redraw the same
     * picture.
     *
     * [playing] overrides what the player reports, for the one caller that knows
     * better than it does — teardown, where the player is still nominally set to
     * play right up to the moment it is released.
     */
    private fun publishWidgetState(playing: Boolean? = null) {
        // [KO] up1101: upstream PBK-12 (empty widget when the queue clears) is
        // already done below: a null song goes on to fromPlayback, which
        // answers EMPTY, and is refreshed on the launcher and the watch too.
        val exoPlayer = player ?: return
        val song = exoPlayer.currentMediaItem?.toSong()
        // [KO] widget-lag: the live deck, not the session facade. The facade is
        // a SimpleBasePlayer whose state is a copy refreshed in onEvents, after
        // every other callback; read from onIsPlayingChanged it still held the
        // old playWhenReady and overwrote the right one, so the widget showed
        // pause while paused and play while playing (vc237 log, 12-01 13:23).
        val reported: Player = sessionFacade?.current ?: mediaSession?.player ?: exoPlayer
        val snapshot = MediaWidgetSnapshot.fromPlayback(
            // Null is an answer, not a reason to return: a queue that has been
            // cleared has to clear the widget too (see fromPlayback).
            song = song,
            // LikeState only knows ratings this process has seen: a fresh
            // service started from the widget or a restart has none until
            // something seeds it. sessionFavoriteStatus keeps the persisted
            // rating for this same track rather than emptying a heart that was
            // right. A device song (upstream 1.11: [usesDeviceLikes], so a
            // downloaded YouTube track keeps its account rating while signed
            // in) is liked into [OfflinePlaylists] instead.
            isLiked = song != null && if (song.usesDeviceLikes(SignedIn.state(this).value)) {
                OfflinePlaylists.isLiked(song)
            } else {
                sessionFavoriteStatus(song.videoId) == LikeStatus.LIKE
            },
            // playWhenReady, not isPlaying — see MediaWidgetSnapshot.isPlaying.
            // Through the session player, which answers for Cast or the watch
            // while one of them is the speaker.
            isPlaying = playing ?: reported.playWhenReady,
            hasPrevious = song != null && exoPlayer.hasPreviousMediaItem(),
            hasNext = song != null && exoPlayer.hasNextMediaItem(),
            canLike = canLike(exoPlayer.currentMediaItem),
            shuffleEnabled = QueueShuffle.enabled.value,
        )
        MediaWidgetSnapshot.save(this, snapshot)
        MediaWidget.refresh(this)
        // The watch app follows the widget — same moments, same snapshot.
        WearBridge.publish(this, snapshot, reported, playing)
    }

    private var foreignCachePurgeJob: Job? = null

    /**
     * Lets go of whatever an addon or module served, and whatever Automix
     * downloaded only to analyse, for tracks the queue has moved past — see
     * [AudioCache.dropForeignEntries].
     *
     * Delayed so a crossfade has finished with the outgoing track, and a
     * run of skips collapses into one pass. The tracks around the playhead
     * are kept: they may still be read, seeked through or analysed.
     */
    private fun scheduleForeignCachePurge() {
        foreignCachePurgeJob?.cancel()
        foreignCachePurgeJob = scope.launch {
            delay(FOREIGN_CACHE_PURGE_DELAY_MS)
            val exoPlayer = player ?: return@launch
            val keep = buildSet {
                exoPlayer.currentMediaItem?.mediaId?.let(::add)
                val current = exoPlayer.currentMediaItemIndex
                if (current != C.INDEX_UNSET) {
                    val window = (current - 1)..(current + FOREIGN_CACHE_KEEP_AHEAD)
                    for (index in window) {
                        if (index in 0 until exoPlayer.mediaItemCount) add(exoPlayer.getMediaItemAt(index).mediaId)
                    }
                }
                spare?.currentMediaItem?.mediaId?.let(::add)
            }
            AudioCache.dropForeignEntries(keep)
        }
    }

    /**
     * The read-ahead and alternate pre-resolve work lives in [PrefetchController].
     * These delegates keep this service's call sites unchanged.
     */
    private val prefetchController by lazy {
        PrefetchController(
            scope = scope,
            currentPlayer = { player },
            alternateLookupTimeoutMs = ALTERNATE_LOOKUP_TIMEOUT_MS,
            definitiveAlternateTimeoutMs = DEFINITIVE_ALTERNATE_TIMEOUT_MS,
            permanentReason = { permanentReason(it) },
            swapToAlternate = { item, alternate -> item.withAlternateRecording(alternate) },
        )
    }

    /**
     * The quality ceiling just stopped paying for [lost] — the setting was
     * lowered, the phone moved onto mobile data, or the watch took the music.
     *
     * [SourceRegistry.activeForPlayback] already keeps those sources out of
     * every resolve from here on, but a lot of playback is never resolved
     * again: read-ahead pins the next track's source ahead of time
     * ([StreamChoice]), an upgrade search started under the old ceiling can
     * still land ([QualityUpgrade]), and a partial addon file sits in the
     * cache waiting to be finished over the connection the new ceiling is
     * guarding. Each of those would keep an addon streaming after the listener
     * asked for it not to, so each is let go here. A whole addon file is not:
     * playing it off disk costs the connection nothing, which is all the
     * ceiling is about.
     *
     * Except for what is playing. Its cache entry is half filled and only its
     * own stream may finish it, so it plays out where it is and the new
     * ceiling starts with the next track. The next track is spared too once
     * the player has started loading it, for the same reason.
     */
    private fun onCeilingLowered(ceiling: AudioQuality, lost: List<SourceKind>) {
        val exoPlayer = player ?: return
        val keep = buildSet {
            exoPlayer.currentMediaItem?.mediaId?.let(::add)
            spare?.currentMediaItem?.mediaId?.let(::add)
            val duration = exoPlayer.duration
            val next = exoPlayer.nextMediaItemIndex
            if (duration != C.TIME_UNSET && next != C.INDEX_UNSET &&
                exoPlayer.totalBufferedDuration >= duration - exoPlayer.currentPosition
            ) {
                add(exoPlayer.getMediaItemAt(next).mediaId)
            }
        }
        TrackLog.d(
            "BitChord",
            "quality ceiling now ${ceiling.name}; letting go of ${lost.joinToString { it.label }} " +
                "except for ${keep.joinToString()}",
        )
        val permitted = { stream: SourceStream -> SourceRegistry.permitsForPlayback(stream.sourceConfigId) }
        cancelStaleUpgradeJob()
        cancelPrefetch()
        StreamChoice.forgetWhere(keep) { !permitted(it) }
        QualityUpgrade.onCeilingLowered(keep, permitted)
        AudioCache.dropForeignEntries(keep, keepAnalysis = true)
        prefetchAround(exoPlayer)
        lookForBetterCopy(exoPlayer)
    }

    private fun prefetchAround(player: ExoPlayer) {
        // Direct Source Stream reads ahead from its own window instead — see
        // [driveDirectWindow]. Anything the ordinary read-ahead had running
        // for the old queue is dropped with it.
        if (DirectSourceGate.isActive()) {
            prefetchController.cancelPrefetch()
            driveDirectWindow()
            return
        }
        prefetchController.prefetchAround(player)
    }

    /** Audio-version lookups running for "Replace music videos with tracks", by video id. */
    private val musicOnlyLookups = HashMap<String, Job>()

    /**
     * Turns the playing row and the next one into their audio versions, for
     * "Replace music videos with tracks" — see [MusicOnlyPlayback]. Run whenever
     * either could have changed; a row already answered costs a map lookup.
     *
     * Not mid-blend or mid-swap, which both copy this queue onto the standby
     * player. Both end in [onTrackBecameCurrent], which comes back here.
     */
    private fun convertVideosAround(exoPlayer: ExoPlayer) {
        if (!MusicOnlyPlayback.isActive()) return
        if (crossfade?.isTransitioning() == true || versionSwapJob?.isActive == true) return
        val rows = listOf(exoPlayer.currentMediaItemIndex, exoPlayer.nextMediaItemIndex)
            .filter { it in 0 until exoPlayer.mediaItemCount }
            .distinct()
        MusicOnlyPlayback.forgetExcept(rows.map { exoPlayer.getMediaItemAt(it).mediaId }.toSet())
        for (index in rows) {
            val item = exoPlayer.getMediaItemAt(index)
            if (!MusicOnlyPlayback.wants(item)) continue
            val video = item.toSong()
            val audio = YtMusicRepository.cachedAudioVersion(video.videoId)
            when {
                audio == null -> {
                    lookUpMusicOnly(video)
                    if (index == exoPlayer.currentMediaItemIndex) com.music.bitchord.ko.KoFirstSound.warmHeldVideo(video.videoId) // [KO] first-sound
                }
                audio.videoId == video.videoId || audio.isVideo -> MusicOnlyPlayback.settle(video.videoId)
                else -> {
                    applyMusicOnly(exoPlayer, index, item, video, audio)
                    // Replacing a row can run the whole transition, which trims
                    // history, so the indexes above may no longer hold.
                    convertVideosAround(exoPlayer)
                    return
                }
            }
        }
    }

    private fun lookUpMusicOnly(video: Song) {
        if (musicOnlyLookups[video.videoId]?.isActive == true) return
        musicOnlyLookups[video.videoId] = scope.launch {
            // [KO] late-swap: the lookup is no longer cancelled at the hold's
            // cap. Only the hold gives up there; the answer still comes, and a
            // version found after the cap goes to the late handover instead of
            // being thrown away (firstsound lane: 166/302 emulator starts hit
            // the cap).
            // Upstream 1.11: [resolveMusicOnly] asks an installed addon alongside
            // YouTube Music's own lookup.
            val lookup = async { runCatching { resolveMusicOnly(video) }.getOrNull() }
            val audio = withTimeoutOrNull(MusicOnlyPlayback.ANSWER_TIMEOUT_MS) { lookup.await() }
            val late = audio == null && lookup.isActive
            if (!late) musicOnlyLookups.remove(video.videoId)
            if (audio == null || audio.videoId == video.videoId || audio.isVideo) {
                TrackLog.d("BitChord", "music-only: no audio version, playing the video's own audio", about = video.videoId)
                MusicOnlyPlayback.settle(video.videoId)
            } else if (audio != YtMusicRepository.cachedAudioVersion(video.videoId)) {
                // An addon match, not the repository's own answer: keep it so
                // the next queue conversion and a manual switch reuse the row.
                YtMusicRepository.rememberAudioVersion(video.videoId, audio)
            }
            val live = player ?: return@launch
            convertVideosAround(live)
            if (live.isPlaying) prefetchAround(live)
            if (late) awaitLateMusicOnlyAnswer(video, lookup)
        }
    }

    /**
     * Music-only's lookup outlived its cap and the video is playing as itself.
     * Waits for the answer — bounded: past [LateVersionSwapPolicy.MAX_VIDEO_POSITION_MS]
     * the handover is refused anyway — and routes it like any late song version.
     */
    private suspend fun awaitLateMusicOnlyAnswer(video: Song, lookup: Deferred<Song?>) {
        val videoId = video.videoId
        val answer = try {
            withTimeoutOrNull(LateVersionSwapPolicy.MAX_VIDEO_POSITION_MS - MusicOnlyPlayback.ANSWER_TIMEOUT_MS) {
                lookup.await()
            }
        } finally {
            if (lookup.isActive) lookup.cancel()
            musicOnlyLookups.remove(videoId)
        }
        val live = player ?: return
        val current = live.currentMediaItem
        val rowIsCurrent = current?.mediaId == videoId
        val rowIsUpcoming = !rowIsCurrent &&
            live.nextMediaItemIndex in 0 until live.mediaItemCount &&
            live.getMediaItemAt(live.nextMediaItemIndex).mediaId == videoId
        val route = LateVersionSwapPolicy.lateAudioAnswer(
            isSongVersion = answer != null && SongVersionPolicy.isSongVersionOf(video, answer),
            rowIsCurrent = rowIsCurrent,
            rowIsUpcoming = rowIsUpcoming,
        )
        // [KO] up111: a video row is never the audio version (upstream 1.11 refuses it on time too).
        if (answer == null || answer.isVideo || route == LateVersionSwapPolicy.LateAudioAnswer.DROP) return
        TrackLog.i(
            "BitChord",
            "music-only: late audio version ${answer.videoId} for $videoId -> ${route.name.lowercase()}",
            about = videoId,
        )
        when (route) {
            LateVersionSwapPolicy.LateAudioAnswer.HAND_OVER ->
                songVersionController.onLateMusicOnlyVersion(live, videoId, current?.toSong() ?: video, answer)
            LateVersionSwapPolicy.LateAudioAnswer.CONVERT_UPCOMING -> {
                MusicOnlyPlayback.unsettle(videoId)
                convertVideosAround(live)
            }
            LateVersionSwapPolicy.LateAudioAnswer.DROP -> Unit
        }
    }

    /**
     * The audio row for [video] under "Replace music videos with tracks".
     *
     * An installed addon is asked first: its search runs alongside YouTube
     * Music's own version lookup, so a slow addon never delays YouTube's answer.
     * An addon that matches before [MusicOnlyPlayback.ANSWER_TIMEOUT_MS], or
     * within [MusicOnlyPlayback.ADDON_PREFERENCE_WINDOW_MS] of YouTube's, wins;
     * after that the YouTube row does. When YouTube has no audio version at all,
     * the addon gets the rest of the wait — it is the only replacement left.
     */
    private suspend fun resolveMusicOnly(video: Song): Song? {
        val hasAddons = SourceRegistry.activeForPlayback().any { it.kind == SourceKind.ADDON }
        if (!hasAddons) {
            return runCatching { YtMusicRepository.resolveAudio(video) }.getOrNull()
        }
        return coroutineScope {
            // [KO] up111: the Song overload refuses a cover before any search
            // (a cover video row may not take another recording's sound).
            val addon = async(Dispatchers.IO + TrackLog.about(video.videoId)) {
                runCatching { SourceResolver.addonAudioFor(video) }.getOrNull()
            }
            val youtube = async(Dispatchers.IO + TrackLog.about(video.videoId)) {
                runCatching { YtMusicRepository.resolveAudio(video) }.getOrNull()
            }
            val addonFirst = select<Boolean> {
                addon.onAwait { true }
                youtube.onAwait { false }
            }
            if (addonFirst) {
                val found = addon.await()
                if (found != null) {
                    youtube.cancel()
                    TrackLog.d(
                        "BitChord",
                        "music-only: addon track '${found.title}' (${found.videoId})",
                        about = video.videoId,
                    )
                    return@coroutineScope found
                }
                return@coroutineScope youtube.await()
            }
            val fromYouTube = youtube.await()
            if (fromYouTube == null || fromYouTube.videoId == video.videoId || fromYouTube.isVideo) {
                // YouTube has nothing to offer, so wait for the only other
                // answer rather than settling on the video immediately.
                return@coroutineScope addon.await()
            }
            // YouTube has an audio row, but an addon that was already close
            // still wins. The wait is short by design: no catalogue gets to
            // hold the track open just because it was installed.
            // The timeout only stops waiting; the search itself has to be
            // cancelled too, or this scope sits on it until it finishes and
            // the outer answer timeout can turn YouTube's row into no row.
            val nearby = withTimeoutOrNull(MusicOnlyPlayback.ADDON_PREFERENCE_WINDOW_MS) { addon.await() }
            addon.cancel()
            nearby
                ?.also {
                    TrackLog.d(
                        "BitChord",
                        "music-only: addon track '${it.title}' (${it.videoId})",
                        about = video.videoId,
                    )
                }
                ?: fromYouTube
        }
    }

    private fun applyMusicOnly(exoPlayer: ExoPlayer, index: Int, item: MediaItem, video: Song, audio: Song) {
        TrackLog.d("BitChord", "music-only: playing '${audio.title}' (${audio.videoId})", about = video.videoId)
        YtMusicRepository.rememberVideoVersion(audio.videoId, video)
        val replacement = QueueShuffle.withQueueMetadata(
            audio.asMusicOnlyOf(video).toMediaItem(),
            newCanonicalIndex = item.canonicalIndex,
            newContextCycleId = item.contextCycleId,
        )
        val isCurrent = index == exoPlayer.currentMediaItemIndex
        // Only already audible when the setting was turned on with a video
        // playing: that one is switched over like the player menu's switch.
        if (isCurrent && exoPlayer.isPlaying) {
            smoothSwapCurrentTrackVersion(replacement)
            return
        }
        val position = if (isCurrent) exoPlayer.currentPosition else 0L
        exoPlayer.replaceMediaItem(index, replacement)
        // A queue restored paused part-way through a video resumes where it was.
        if (position > 0L) {
            // The map first, else the shift measured for this pair (cached both
            // ways), and the raw playhead only when neither is known.
            val mapped = VersionSwapMap.knownPositionMs(
                VersionSwapMap.usable( // [KO] version-map: a broken map is not trusted
                    YtMusicRepository.versionTimeMap(video.videoId, audio.videoId),
                    video.durationMillis(),
                    audio.durationMillis(),
                ),
                VersionAudioAligner.getCachedOffsetMs(video.videoId, audio.videoId),
                position,
                audio.durationMillis(),
            ) ?: position.also {
                TrackLog.w(
                    "BitChord",
                    "music-only: no map or measured shift for ${video.videoId} -> ${audio.videoId}; resuming at the raw ${it}ms",
                    about = video.videoId,
                )
            }
            exoPlayer.seekTo(exoPlayer.currentMediaItemIndex, mapped.coerceAtLeast(0L))
        }
    }

    /** The playback URI [checkSubstituteLength] last measured, so each opened item is measured once. */
    private var lengthCheckedUri: String? = null

    /**
     * Puts a YouTube-queued track back on YouTube when the addon copy it
     * started on decodes to the wrong length — the check the upgrade path's
     * audition makes before any swap, made here for a copy that played from
     * the first note with no audition behind it.
     *
     * What it catches is what the catalogue cannot see: an addon's 30-second
     * preview, or a different cut, behind a row that claimed the right
     * runtime. [SourceResolver.directStream] already refuses what it can
     * measure up front — rows of the wrong length, files too small to hold the
     * track — and this is the guarantee behind it, since a server that will
     * not say how big its file is gets past that.
     *
     * The bar is the listener's "Track length tolerance", the same one the
     * audition and [SourceResolver.upgradeFor] use, measured against the
     * runtime the queue row carried (or the one [DirectSourceGate] looked up
     * for a row that carried none). A second is added for rounding, because
     * that runtime is whole seconds and the decoder's is not.
     *
     * Only a copy known to be an addon's is held to the tolerance. Bytes
     * already on disk from an earlier session have no record of who served
     * them, and may be YouTube's own, whose length can sit a few seconds off
     * its listing; those are refused only when they hold under half the
     * track, which is a preview played back from the cache and nothing else.
     *
     * Ticked from [driveDirectWindow], so it runs whether or not Direct Source
     * Stream is on: an addon that wins the ordinary race plays without an
     * audition too.
     */
    private fun checkSubstituteLength(exoPlayer: ExoPlayer) {
        val item = exoPlayer.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri ?: return
        // A track picked from an addon is that addon's or nothing, an upgrade
        // was auditioned before it was swapped in, and a revert is YouTube's
        // own audio — none of them is a substitute to measure.
        if (uri.scheme != "bitchord" || uri.authority == "source") return
        if (QualityUpgrade.cacheTag(uri) != null) return
        val key = uri.toString()
        if (key == lengthCheckedUri) return
        if (exoPlayer.playbackState != Player.STATE_READY) return
        val decodedMs = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return
        lengthCheckedUri = key
        val videoId = uri.getQueryParameter("v") ?: return
        val expectedSec = SourceResolver.targetIn(uri).durationSec
            ?: DirectSourceGate.knownLength(videoId)
            ?: return
        val expectedMs = expectedSec * 1_000L
        val substituted = StreamChoice.isSubstitute(videoId)
        val unattributed = StreamChoice.of(videoId) == null && SourceResolver.canSubstituteForYouTube()
        val wrong = when {
            substituted -> abs(decodedMs - expectedMs) > upgradeLengthSlackMs + 1_000L
            unattributed -> decodedMs < expectedMs / 2
            else -> false
        }
        if (!wrong) return
        TrackLog.w(
            "BitChord",
            "'${item.mediaMetadata.title}' decodes to ${decodedMs}ms against ${expectedSec}s listed " +
                "(tolerance ±${AppSettings.upgradeLengthSlackSeconds.value}s) on " +
                if (substituted) "an addon copy" else "a cached copy of unknown origin",
            about = item.mediaId,
        )
        // From the top: what played was not this recording, so where it had
        // got to says nothing about where this one should start.
        replaceWithYouTube(
            item = item,
            playbackUri = uri,
            position = 0L,
            keepComplete = false,
            why = "is the wrong length on the copy it started on",
        )
    }

    /** When the listener last seeked, so [driveDirectWindow] can tell a scrub from playback. */
    private var lastSeekAt = 0L

    /**
     * Direct Source Stream's read-ahead, and the only one it has.
     *
     * Tells [DirectSourceGate] what is audible, then opens the next track once
     * the playing one is within [DirectSourceGate.WINDOW_MS] of its transition.
     * That is the crossfade or Automix start when one is planned, otherwise the
     * end of the file. Opening it releases ExoPlayer's own preparation of the
     * next item and starts [AudioCache.prefetchDirect].
     *
     * Only while playing, and only once the playhead has run on its own for
     * [SEEK_SETTLE_MS] since the last seek, so scrubbing toward the end of a
     * track or skipping through a queue never fetches anything ahead. Driven by
     * the existing playing sampler rather than a timer of its own.
     */
    private fun driveDirectWindow() {
        val exoPlayer = player ?: return
        checkSubstituteLength(exoPlayer)
        // [KO] direct-gate: a song version keeps the row's mediaId but streams
        // another video (uri v=…), and the cache holds that id at the gate.
        // Phone 11-03: 'released <MV>' then 'holding <song version>' forever.
        fun MutableSet<String>.addItem(item: MediaItem?) {
            item ?: return
            add(item.mediaId)
            item.localConfiguration?.uri?.getQueryParameter("v")?.takeIf { it.isNotBlank() }?.let(::add)
        }
        val audible = buildSet {
            addItem(exoPlayer.currentMediaItem)
            if (crossfade?.isTransitioning() == true) addItem(spare?.currentMediaItem)
        }
        val upcoming = exoPlayer.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET }?.let { exoPlayer.getMediaItemAt(it).mediaId } // [KO] gatecancel: a dropped blend keeps its next row
        if (DirectSourceGate.onPlaying(audible, upcoming)) AudioCache.cancelDirect()
        koCheckNextDownloadAhead(exoPlayer, lastSeekAt) // [KO] dl-check-ahead: an unchecked saved next track is heard before it plays
        if (!DirectSourceGate.isActive() || !exoPlayer.isPlaying) return
        if (SystemClock.elapsedRealtime() - lastSeekAt < SEEK_SETTLE_MS) return
        val current = exoPlayer.currentMediaItem ?: return
        val nextIndex = exoPlayer.nextMediaItemIndex
        if (nextIndex == C.INDEX_UNSET) return
        val next = exoPlayer.getMediaItemAt(nextIndex)
        if (MusicOnlyPlayback.wants(next)) return
        com.music.bitchord.ko.KoNextUrlAhead.onTick(scope, current.mediaId, exoPlayer.currentPosition, lastSeekAt, next.mediaId, next.localConfiguration?.uri?.getQueryParameter("v")) // [KO] UPG-speed 2
        val duration = exoPlayer.duration
        if (duration == C.TIME_UNSET || duration <= 0L) return
        val boundary = crossfade?.plannedTransitionFor(current.mediaId) ?: duration
        val speed = exoPlayer.playbackParameters.speed.coerceAtLeast(MIN_WINDOW_SPEED)
        val remaining = ((boundary - exoPlayer.currentPosition) / speed).toLong()
        if (remaining > DirectSourceGate.WINDOW_MS) return com.music.bitchord.ko.KoDirectLead.onTick(scope, current.mediaId, next.mediaId, next.localConfiguration?.uri?.getQueryParameter("v"), remaining) { TrackMatcher.targetOf(next.toSong()) } // [KO] direct-lead
        if (!DirectSourceGate.openNext(next.mediaId)) return
        TrackLog.d(
            "BitChord",
            "direct window open: ${next.mediaId} with ${remaining}ms to the transition",
            about = next.mediaId,
        )
        val song = next.toSong()
        AudioCache.noteSongs(listOf(song))
        com.music.bitchord.ko.KoDirectHqAhead.noteNextStream(next.mediaId, next.localConfiguration?.uri?.getQueryParameter("v")) // [KO] hq-ahead
        AudioCache.prefetchDirect(AudioCache.Upcoming(song.videoId, TrackMatcher.targetOf(song)))
    }

    private fun cancelPrefetch() = prefetchController.cancelPrefetch()

    /**
     * The one-row bundle that prepares the next track's version, lyrics, high
     * quality, sync check and mix analysis while this one plays. It is started
     * only by the first-sound event or a queue change — never a timer.
     */
    private val nextTrackPreparation by lazy {
        NextTrackPreparation(
            context = this,
            scope = scope,
            currentPlayer = { player },
            prepareMix = { exoPlayer -> crossfade?.prepareNextTransition(exoPlayer) },
            mixReady = { id -> trackAnalyzer.analysisFor(id).isUsable },
            awaitMix = { id ->
                trackAnalyzer.awaitWindow(
                    id,
                    com.music.bitchord.playback.smart.AnalysisWindow.HEAD,
                    NEXT_PREP_MIX_WAIT_MS,
                ) && trackAnalyzer.analysisFor(id).isUsable
            },
            cancelMix = { id -> trackAnalyzer.cancelAnalysis(id) },
            dropCoverNext = { koDropCoverNext() }, // [KO] autoplay-cover
        )
    }

    private fun scheduleNextPrep(player: ExoPlayer) = nextTrackPreparation.schedule(player)

    private fun cancelNextPrep() = nextTrackPreparation.cancel()

    /**
     * Feeds played-seconds to [PlaybackTracker]. The tracker can't read the
     * player itself — ExoPlayer is confined to this thread — and a history
     * entry with no watchtime behind it barely registers as a listen, so the
     * sampling has to come from here.
     */
    private fun reportProgress() {
        scope.launch {
            // Parked on this flow rather than on a delay: while paused there is
            // nothing to sample, so nothing wakes at all. A play event starts
            // the ticks again.
            samplerPlaying.collect { playing ->
                if (!playing) return@collect
                while (samplerPlaying.value) {
                    sampleWhilePlaying()
                    // The next tick, or the pause that ends the wait.
                    withTimeoutOrNull(PROGRESS_SAMPLE_MS) { samplerPlaying.first { !it } }
                }
            }
        }
        // On a speaker (Cast, the watch) the phone's player is held paused on
        // purpose and the receiver owns the clock, so the loop above never runs and
        // none of that listening reached the listening record. The receiver's own
        // isPlaying is the tick here. [KO] Parked the same way as the loop above.
        scope.launch {
            var remoteSampling = false
            remoteSamplerPlaying.collect { playing ->
                if (!playing) {
                    // Paused on the speaker, or handed back: close the gap like a local pause does.
                    if (remoteSampling) postProgressWork { ListeningRecorder.onPaused() }
                    remoteSampling = false
                    return@collect
                }
                remoteSampling = true
                while (remoteSamplerPlaying.value) {
                    sampleRemoteSpeaker()
                    withTimeoutOrNull(PROGRESS_SAMPLE_MS) { remoteSamplerPlaying.first { !it } }
                }
            }
        }
    }

    /** One tick of the sampler for a remote speaker, taken only while it is playing. */
    private fun sampleRemoteSpeaker() {
        if (!speakers.active || !speakers.isPlaying) return
        // The phone's current item is the receiver's track (it follows the
        // receiver), and the receiver knows the real length.
        val player = this@PlaybackService.player ?: return
        val song = player.currentMediaItem?.toSong() ?: return
        val durationMs = speakers.durationMs.takeIf { d -> d != C.TIME_UNSET && d > 0 } ?: player.duration
        postProgressWork { ListeningRecorder.onSample(song, durationMs) }
    }

    /** One tick of the sampler, taken only while audio is coming out. */
    private fun sampleWhilePlaying() {
        // Re-read every tick rather than captured once: the session
        // moves between two players, and a sampler pinned to the one
        // that happened to be first would go on reporting a player that
        // has been silent since the last crossfade.
        val player = this@PlaybackService.player
        if (player != null && player.isPlaying) {
            lastPositionSeconds = player.currentPosition / 1000
            player.currentMediaItem?.mediaId?.let {
                PlaybackTracker.onProgress(it, lastPositionSeconds)
            }
            // The device's own listening record — see [ListeningRecorder],
            // which counts wall-clock time between ticks rather than
            // reading the position. This loop is the only place in the app
            // that ticks exactly while audio is coming out, which is what
            // makes it the right place to count from. The record and the
            // month file it feeds are disk/JSON work, so they run on the
            // sampler's own thread, in tick order.
            player.currentMediaItem?.toSong()?.let { song ->
                val durationMs = player.duration
                postProgressWork { ListeningRecorder.onSample(song, durationMs) }
            }
            // Only two primitive preference values, and no queue JSON from
            // this loop; that is written from onTimelineChanged. The playhead
            // moving is not news at the sampler rate, so the
            // primitive state on disk is rewritten every half minute rather
            // than every tick. Pause, track change and stop still write now.
            val now = SystemClock.elapsedRealtime()
            if (playbackStateThrottle.shouldWrite(now)) {
                savePlaybackState(player)
                playbackStateThrottle.wrote(now)
            }
            // The renderer can settle on its format a moment after the
            // track change, which no callback of ours follows up on.
            // Cheap to call: it returns before building a snapshot if
            // the renderer's format has not changed since the last one.
            publishNerdStats()
            // The same tick is the only output-health poll: no new timer.
            checkOutputHealth(player)
            // Direct Source Stream's window rides the same tick: no second
            // timer, and nothing wakes while audio is paused.
            driveDirectWindow()
            // The second look happens on the track change and on
            // play/resume. It used to be repeated here as a backstop,
            // which meant walking the upgrade maps for every five
            // seconds of every track.
        }
    }

    /**
     * Notices a sink that has stopped producing frames, or one that is
     * producing nothing but zeros, and puts the audible path back together.
     *
     * A paused/buffering player and a crossfade in flight are left alone: the
     * first has no audio to judge, and the second legitimately has one side
     * silent. Only after a full transition has settled does a zero gain mean
     * a bug rather than a fader.
     */
    private fun checkOutputHealth(player: ExoPlayer) {
        val id = player.currentMediaItem?.mediaId
        if (silenceRecoveryFor != id) {
            silenceRecoveryFor = id
            silenceRecoveries = 0
            silenceStepAtMs = 0L
            silenceStepInFlight = null
            silenceHealthySamples = 0
            silenceCheckFrames = -1L
            AudioOutputHealth.reset()
        }
        if (!player.isPlaying ||
            player.playbackState != Player.STATE_READY ||
            HqSwapPolicy.transitionOwnsPlayer(
                crossfadeActive = crossfade?.isTransitioning() == true,
                versionSwapActive = versionSwapJob?.isActive == true,
                losslessSwapActive = hqSwapOwnsStandby || hqSwappingMediaId != null,
            )
        ) {
            silenceCheckFrames = -1L
            return
        }

        val now = SystemClock.elapsedRealtime()
        val outputSilentFor = AudioOutputHealth.outputSilentForMs(now)
        val decoderSilentFor = AudioOutputHealth.decoderSilentForMs(now)
        val soundNow = outputSilentFor == 0L && AudioOutputHealth.lastNonSilentAtMs > 0L

        // Between transitions the session player is never meant to be muted.
        // [KO] The sleep timer's fade ends near zero on purpose.
        if (player.volume <= 0.01f && !sleepFading) {
            TrackLog.w(
                "AUDIO_OUT",
                "silence detected: player volume=${player.volume}; restoring gains",
                about = id,
            )
            silenceCheckFrames = -1L
            recoverAudibleGains()
            // A gain-only restore is not a ladder rung: leaving it unspent
            // means a path that stays silent still gets the real AudioTrack
            // rebuild instead of escalating straight to re-prepare.
            return
        }

        val frames = AudioOutputHealth.processedFrames()
        if (silenceCheckFrames < 0L) {
            silenceCheckFrames = frames
            return
        }
        val stalled = frames == silenceCheckFrames &&
            AudioOutputHealth.lastBufferAtMs > 0L &&
            now - AudioOutputHealth.lastBufferAtMs > AudioSilenceRecovery.OUTPUT_STALL_MS
        if (!stalled && outputSilentFor == 0L) {
            silenceCheckFrames = frames
            // A rung is cleared only after a run of healthy progress samples,
            // never on the first one. A stream that stalls the sink, is
            // rebuilt, makes a moment of sound and stalls again used to clear
            // the ladder on that one moment, so every cycle started over at a
            // full rebuild (11-04). The run also reopens a spent ladder — a
            // seek or a later resolve that really fixed it — which is why it is
            // a count rather than no reset at all. The step's outcome is only
            // known once the run has held, so it is reported here.
            silenceHealthySamples = AudioSilenceRecovery.healthyRun(soundNow, silenceHealthySamples)
            if (silenceHealthySamples >= AudioSilenceRecovery.HEALTHY_SAMPLES_TO_RESET) {
                silenceStepInFlight?.let { step ->
                    TrackLog.i(
                        "AUDIO_OUT",
                        "silence recover: $id step=${step.wire} result=sound",
                        about = id,
                    )
                }
                silenceStepInFlight = null
                silenceRecoveries = 0
                silenceStepAtMs = 0L
                silenceHealthySamples = 0
            }
            return
        }
        // Not a healthy sample: the run is broken, so the next sound after this
        // fault has to prove itself from the start rather than count on the
        // samples that came before it.
        silenceHealthySamples = 0
        val msSinceStep = if (silenceStepAtMs > 0L) {
            now - silenceStepAtMs
        } else {
            Long.MAX_VALUE
        }
        val decision = AudioSilenceRecovery.decide(
            stalled = stalled,
            outputSilentForMs = outputSilentFor,
            decoderSilentThroughoutOutput = AudioOutputHealth.decoderSilentThroughoutOutput(),
            recoveries = silenceRecoveries,
            msSinceLastRecovery = msSinceStep,
        )
        if (decision.action != AudioSilenceRecovery.Action.RECOVER) {
            // The ladder gave up only after the last step's recheck window
            // expired; that is the point at which its outcome is known.
            if (decision.reason == "steps-exhausted") {
                silenceStepInFlight?.let { step ->
                    logSilentStepOutcome(id, step)
                    silenceStepInFlight = null
                }
            }
            silenceCheckFrames = frames
            return
        }
        val step = decision.step ?: return
        // A decision to climb again after the recheck window is the outcome of
        // the step that was in flight; log it before starting the next one.
        silenceStepInFlight?.let { previous ->
            logSilentStepOutcome(id, previous)
        }
        TrackLog.w(
            "AUDIO_OUT",
            "silence detected id=$id stalled=$stalled silent=${outputSilentFor > 0L} " +
                "frames=$frames sinceBuffer=${now - AudioOutputHealth.lastBufferAtMs}ms " +
                "decoderSilent=${decoderSilentFor}ms " +
                // [KO] 11-06 08:27: nine silent seconds at a track's end that this
                // line could not explain. Where the player stood says whether it
                // was waiting on the next item or stalled mid-file.
                "pos=${player.currentPosition} dur=${player.duration} " +
                "buffered=${player.bufferedPosition} loading=${player.isLoading} " +
                "pauseAtEnd=${player.pauseAtEndOfMediaItems} " +
                "index=${player.currentMediaItemIndex}/${player.mediaItemCount} " +
                "next=${player.nextMediaItemIndex}; step=${step.wire}",
            about = id,
        )
        silenceRecoveries++
        silenceStepAtMs = now
        silenceStepInFlight = step
        performSilenceRecoveryStep(step)
        silenceCheckFrames = -1L
    }

    /**
     * Reports a finished rung that did not bring sound back. Called only after
     * its recheck window (or when the ladder is out of steps), so the logged
     * result describes the step rather than the moment it started.
     */
    private fun logSilentStepOutcome(id: String?, step: AudioSilenceRecovery.Step) {
        TrackLog.w(
            "AUDIO_OUT",
            "silence recover: $id step=${step.wire} result=still-silent",
            about = id,
        )
    }

    /** Climbs one rung of the output-recovery ladder selected by [AudioSilenceRecovery]. */
    private fun performSilenceRecoveryStep(step: AudioSilenceRecovery.Step) {
        when (step) {
            AudioSilenceRecovery.Step.REBUILD -> {
                recoverAudibleGains()
                // A frozen sink needs a new AudioTrack, not just a new gain.
                rebuildPlayersForOutput(shouldEnableFloatOutput())
            }
            AudioSilenceRecovery.Step.REPREPARE -> {
                recoverAudibleGains()
                val live = player ?: return
                val index = live.currentMediaItemIndex
                if (index == C.INDEX_UNSET) return
                val position = live.currentPosition.coerceAtLeast(0L)
                // Same position, new sink setup: a seek flushes the output path
                // and prepare() lets Media3 stand it up again.
                live.seekTo(index, position)
                live.prepare()
            }
            AudioSilenceRecovery.Step.RERESOLVE -> {
                recoverAudibleGains()
                reresolveCurrentStreamForSilence()
            }
        }
    }

    /**
     * Last rung: leave the chosen stream and let the resolver pick another.
     * Event-driven — it runs once when the ladder reaches it, not on a timer.
     */
    private fun reresolveCurrentStreamForSilence() {
        val live = player ?: return
        val item = live.currentMediaItem ?: return
        val mediaId = item.mediaId
        val index = live.currentMediaItemIndex
        if (index == C.INDEX_UNSET) return
        val uri = item.localConfiguration?.uri
        // A local file has no alternate stream to resolve; re-preparing it is
        // the only thing this rung can do.
        if (item.toSong()?.localUri != null || uri?.scheme == "file") {
            live.seekTo(index, live.currentPosition.coerceAtLeast(0L))
            live.prepare()
            return
        }
        // [KO] c3-service-paths-2: a track picked from an addon, module,
        // JioSaavn or Telegram source has a source track key, not a YouTube
        // id, so a YouTube re-resolve only fails and delays the re-prepare.
        if (KoSilenceReresolve.pickedFromSource(uri?.authority)) {
            TrackLog.w("AUDIO_OUT", "silence recover: $mediaId step=reresolve kept source", about = mediaId)
            retryingMediaId = mediaId
            live.seekTo(index, live.currentPosition.coerceAtLeast(0L))
            live.prepare()
            return
        }
        // [KO] SW7ps-1: a substitute or an upgraded copy is the sound; a
        // YouTube URL pinned over it moves the lyric clock and corrupts the
        // cache entry. Re-preparing is all this rung may do for it.
        val upgraded = QualityUpgrade.isUpgradedRendition(uri?.toString())
        if (!KoSilenceReresolve.asks(StreamChoice.soundsSubstitute(mediaId), upgraded)) {
            TrackLog.w("AUDIO_OUT", "silence recover: $mediaId step=reresolve kept substitute", about = mediaId)
            retryingMediaId = mediaId
            live.seekTo(index, live.currentPosition.coerceAtLeast(0L))
            live.prepare()
            return
        }
        val previous = StreamChoice.of(mediaId)?.url ?: StreamContainer.servedUrl(mediaId)
        scope.launch(TrackLog.about(mediaId)) {
            val recovered = withContext(Dispatchers.IO) {
                withTimeoutOrNull(MID_PLAY_RESOLVE_TIMEOUT_MS) {
                    StreamResolver.reResolveTrack(
                        mediaId,
                        forceProxy = false,
                        refusedUrl = previous,
                    ) ?: StreamResolver.reResolveTrack(
                        mediaId,
                        forceProxy = true,
                        refusedUrl = previous,
                    )
                }
            }
            withContext(Dispatchers.Main) {
                val current = this@PlaybackService.player ?: return@withContext
                if (current.currentMediaItem?.mediaId != mediaId) return@withContext
                // The queue may have been edited while the lookup was in
                // flight; the index captured before it is then stale.
                if (current.currentMediaItemIndex != index) return@withContext
                // Read the position after the lookup, not before it: normal
                // playback (or a seek) moved on during those seconds, and
                // re-seeking to the captured value would undo it.
                val at = current.currentPosition.coerceAtLeast(0L)
                if (recovered != null &&
                    KoSilenceReresolve.mayPin(
                        previous,
                        recovered.url,
                        StreamChoice.soundsSubstitute(mediaId),
                        upgraded,
                    )
                ) {
                    StreamChoice.remember(
                        mediaId,
                        SourceStream(recovered.url, headers = recovered.headers),
                        substituted = false,
                    )
                    StreamContainer.served(mediaId, recovered.url)
                    TrackLog.w(
                        "AUDIO_OUT",
                        "silence recover: $mediaId step=reresolve stream=${
                            if (recovered.viaProxy) "proxy" else recovered.client
                        }",
                        about = mediaId,
                    )
                }
                retryingMediaId = mediaId
                current.seekTo(index, at)
                current.prepare()
            }
        }
    }

    /** Puts the gains and filters a finished transition may have left down back to normal. */
    private fun recoverAudibleGains() {
        val live = player
        live?.volume = AudioSilenceRecovery.settledGain(
            transitionActive = crossfade?.isTransitioning() == true,
            current = live.volume,
        )
        transitionFilterA.open()
        transitionFilterB.open()
        transitionFilterA.parkEcho()
        transitionFilterB.parkEcho()
        loudnessA.setBlendTrim(1f)
        loudnessB.setBlendTrim(1f)
        // Deliberately not AudioOutputHealth.reset(): the silence clock has to
        // keep running so a step that did not work can be judged and escalate.
    }

    /** [KO] The sleep timer is turning the playing player down. */
    private var sleepFading = false

    /**
     * Pause when the sleep timer runs out.
     *
     * `collectLatest` is what makes re-setting the timer work: the pending wait
     * is cancelled and restarted on the new deadline instead of both firing.
     */
    /**
     * Pauses through the session wrapper, so a sleep timer stops whichever
     * destination is actually sounding: the phone, Cast, or the watch.
     */
    private fun pauseActiveForSleep() {
        sleepPauseTarget(mediaSession?.player, player)?.pause()
    }

    private fun watchSleepTimer() {
        scope.launch {
            SleepTimer.deadline.collectLatest { deadline ->
                if (deadline == null) return@collectLatest
                // The player this timer turned down, if it did. Only that one
                // is turned back up: the crossfade owns both players' volume
                // the rest of the time, and resetting it whenever a timer is
                // cancelled or reset would cut into a fade it is running.
                var faded: ExoPlayer? = null
                try {
                    val fadeDurationMs = if (AppSettings.sleepTimerFadeOut.value) SleepTimer.FADE_OUT_DURATION_MS else 0L
                    val totalRemaining = deadline - SystemClock.elapsedRealtime()
                    val waitBeforeFade = (totalRemaining - fadeDurationMs).coerceAtLeast(0L)
                    if (waitBeforeFade > 0) delay(waitBeforeFade)

                    val remainingBeforeFade = deadline - SystemClock.elapsedRealtime()
                    if (fadeDurationMs > 0 && remainingBeforeFade > 0) {
                        sleepFading = true // [KO] not a silence to recover from
                        val fadeStart = SystemClock.elapsedRealtime()
                        val actualDuration = remainingBeforeFade.coerceAtMost(fadeDurationMs)
                        while (true) {
                            val elapsed = SystemClock.elapsedRealtime() - fadeStart
                            val remaining = (actualDuration - elapsed).coerceAtLeast(0L)
                            player?.takeIf { crossfade?.isTransitioning() != true }?.let { // [KO] the blend's own volume
                                it.volume = SleepTimer.calculateFadeVolume(remaining, actualDuration, true)
                                faded = it
                            }
                            if (elapsed >= actualDuration) break
                            delay(100L)
                        }
                    }

                    headphoneResumeVetoed = true // [KO] P1-1
                    pauseActiveForSleep()
                    SleepTimer.cancel()
                } finally {
                    if (crossfade?.isTransitioning() != true) faded?.volume = 1f
                    sleepFading = false
                }
            }
        }
    }

    /**
     * Buffers as far ahead as a whole track rather than a rolling window.
     *
     * Media3's audio default stops loading at 13 buffer segments — around 830kB,
     * or 40 seconds of a 160kbps stream — and everything past that is fetched
     * only as playback consumes it. Since the data source writes through to
     * [AudioCache], how far ahead the player loads is also how much of the
     * track ends up on disk, and a seek past the buffered part is the one that
     * has to wait on the network.
     *
     * This matters for the track playback *starts* on. Everything after it is
     * on disk in full before it is reached, read ahead while it was still the
     * queued track — a first track has had no such chance.
     *
     * The byte ceiling is what governs; the duration is set past any song so
     * that it never becomes the binding constraint.
     *
     * Two further departures from the defaults, both about how long the
     * listener waits for sound:
     *
     *  - **Back buffer.** Media3 keeps nothing behind the playhead, so a seek
     *    *backwards* drops the buffer and reloads, while a seek forwards lands
     *    in samples already held. Half a minute of history closes that gap for
     *    the seek people actually make — nudging back a few seconds to catch a
     *    lyric — and it is deliberately no longer than that. The byte ceiling
     *    above counts *everything* the player holds, history included, so a
     *    back buffer wide enough to keep a whole track would spend the entire
     *    read-ahead budget on audio already heard: past the ceiling, loading
     *    stops, and since every second played moves a second from the front of
     *    the buffer to the back, the total never falls again and it never
     *    restarts. Read-ahead collapses and the track stalls every couple of
     *    seconds for the rest of its length. Seeking further back than this
     *    window is a disk read anyway, not a network one — [AudioCache] has
     *    written every byte already played.
     *  - **Thresholds to (re)start playback.** The defaults — 2.5s of audio
     *    before starting, 5s before resuming after a rebuffer — are sized for
     *    streaming video over a network that might stall again. Here the bytes
     *    are usually already on disk, so those seconds are spent waiting on a
     *    buffer that fills instantly and are simply dead air after a seek.
     *    Resuming is given more room than starting: a stall means the network
     *    is genuinely struggling, and coming back with a second of audio in
     *    hand only buys the next stall.
     */
    private fun farBufferingLoadControl() = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
            /* maxBufferMs = */ FAR_BUFFER_MS,
            /* bufferForPlaybackMs = */ START_PLAYBACK_MS,
            /* bufferForPlaybackAfterRebufferMs = */ RESUME_PLAYBACK_MS,
        )
        .setTargetBufferBytes(bufferCeilingBytes(AppSettings.meteredConnection.value))
        .setBackBuffer(/* backBufferDurationMs = */ BACK_BUFFER_MS, /* retainBackBufferFromKeyframe = */ true)
        .build()

    /**
     * Renderers whose audio sink only skips silence worth skipping.
     *
     * Media3's stock threshold is 100ms, which eats the breaths, rests and
     * pre-chorus beats *inside* a song — the setting reads as "make the music
     * sound rushed" rather than "trim dead air". A second-long floor leaves
     * musical pauses alone and still collapses the run-in and run-out of a
     * track. Everything else about the chain stays default, so
     * `skipSilenceEnabled` keeps driving it as before.
     */
    private fun silenceSkippingRenderers(
        spatial: SpatialAudioProcessor,
        equalizer: EqualizerProcessor,
        transition: TransitionFilterProcessor,
        loudness: LoudnessProcessor,
        karaoke: KaraokeProcessor,
    ) = object : FfmpegFallbackRenderersFactory(this) {
        init {
            // Do not force PCM_FLOAT onto an OEM speaker mixer merely because
            // the preference asks for it. The selected route must advertise
            // the format; otherwise Media3 uses its stable PCM16 path.
            //
            // Which way this cuts is worth stating, because it reads backwards:
            // float is what *preserves* a hi-res source rather than what
            // embellishes it, since it is the only AudioTrack encoding Media3
            // will open that carries a 24-bit sample intact.
            setEnableAudioFloatOutput(configuredFloatOutput)
            // c2.sec.flac.decoder produces one extra 232.2ms timestamp
            // advance per decoded buffer when Media3 requests float PCM.
            // Decode FLAC through the platform software codec on affected Samsung devices.
            setMediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                val selector = if (mimeType == MimeTypes.AUDIO_FLAC) {
                    MediaCodecSelector.PREFER_SOFTWARE
                } else {
                    MediaCodecSelector.DEFAULT
                }
                val candidates = selector.getDecoderInfos(
                    mimeType,
                    requiresSecureDecoder,
                    requiresTunnelingDecoder,
                )
                if (mimeType == MimeTypes.AUDIO_FLAC) {
                    candidates.filterNot { AudioOutputPolicy.isUnsafeFloatFlacDecoder(it.name) }
                } else {
                    candidates
                }
            }
        }

        // FFmpeg after the MediaCodec renderer, so it only gets a track no
        // platform decoder takes: ALAC everywhere, and AC-4 and Dolby Digital
        // (Plus, Atmos) on phones without Dolby's own decoder. Atmos then plays
        // as its 5.1 bed, folded down to stereo — the object layer needs
        // Dolby's decoder, which is the only thing that can read it.
        // Same sink as the MediaCodec renderer, so the DSP chain and the
        // precision path see no difference between the two.
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean,
        ): AudioSink {
            val defaultSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                // Speed handled by the AudioTrack itself on a float-capable
                // route, rather than by Sonic. `DefaultAudioSink.configure`
                // appends `audioProcessorChain.getAudioProcessors()` — which is
                // where Sonic lives — only on its 16-bit branch; the float
                // branch gets the format converter and nothing else. With the
                // stock flag, changing speed on a float route therefore left
                // the audio playing at 1x while `getMediaDuration` went on
                // scaling, so the position clock drifted away from the sound.
                // AudioTrack's own playback params work on either branch.
                //
                // Silence skipping is in that same dropped chain and has no
                // such escape hatch; the equaliser screen says so, and the
                // equaliser itself is unaffected because it runs upstream in
                // [PrecisionAudioSink], not here.
                .setEnableAudioTrackPlaybackParams(
                    enableAudioTrackPlaybackParams || enableFloatOutput,
                )
                .setAudioProcessorChain(
                    DefaultAudioSink.DefaultAudioProcessorChain(
                        arrayOf<AudioProcessor>(
                            ResamplingAudioProcessor { inputRate ->
                                resampleTargetRate(inputRate)
                            },
                        ),
                        SilenceSkippingAudioProcessor(
                            MIN_SILENCE_US,
                            SilenceSkippingAudioProcessor.DEFAULT_SILENCE_RETENTION_RATIO,
                            SilenceSkippingAudioProcessor.DEFAULT_MAX_SILENCE_TO_KEEP_DURATION_US,
                            SilenceSkippingAudioProcessor.DEFAULT_MIN_VOLUME_TO_KEEP_PERCENTAGE,
                            SilenceSkippingAudioProcessor.DEFAULT_SILENCE_THRESHOLD_LEVEL,
                        ),
                        SonicAudioProcessor(),
                    ),
                )
                .build()

            // Transition filtering last of the three: widening is a
            // property of the track, and a bass swap that ran before it
            // would have its own low end fed back in by the crossfeed —
            // or, once the equaliser is in the chain, by whatever the
            // listener's low band was set to. The equaliser sits between
            // them for the same reason: it belongs to the listener and
            // the whole session, while the transition filter belongs to
            // one handoff and has to have the last word on it.
            val dspChain = DspChain(spatial, equalizer, transition, loudness, karaoke)
            // In front of everything above: a track the bit-perfect output can
            // carry skips the DSP chain and Media3's sink altogether.
            return BitPerfectRoutingSink(
                PrecisionAudioSink(
                    delegate = defaultSink,
                    dspChain = dspChain,
                    enableFloatOutput = enableFloatOutput,
                    preferredOutputEncodingProvider = { format -> resolvePreferredOutputEncoding(format) },
                    resampleRateProvider = { rate -> resampleTargetRate(rate) },
                    // A Bluetooth route takes two channels, and a 6-channel
                    // AudioTrack is never consumed over A2DP: the sink folds a
                    // multichannel bed down to stereo there instead of opening
                    // a track that would stall (phone 11-04).
                    downmixProvider = { activeRouteKind == AudioRouting.Kind.BLUETOOTH },
                    // Which of the two sinks the listener can hear, told by the
                    // role its transition filter currently holds — [activeFilter]
                    // and [spareFilter] trade places at every handoff. Only the
                    // audible one writes telemetry, so the idle player's reset
                    // cannot publish "not exact" over the playing track's verdict.
                    isAudible = { transition === activeFilter },
                ),
                BitPerfectAudioSink(BitPerfectOutput.forContext(context), idleScheduler = AndroidIdleReleaseScheduler()),
            )
        }
    }

    /**
     * Push current settings onto a player. Called for both: whichever one is
     * idle right now is the one the next transition will start a song on, so it
     * cannot be left on stale settings.
     */
    private fun applySettings(player: ExoPlayer) {
        player.skipSilenceEnabled = AppSettings.skipSilence.value
        player.applyPlaybackSpeed(AppSettings.playbackSpeed.value)
        // Restore persisted shuffle and repeat states on startup. Assign both
        // values: Android can destroy and recreate the service while retaining
        // this process, so QueueShuffle's process-wide object may still hold
        // the previous service instance's value. Only assigning `true` made a
        // stale enabled state consume the first tap meant to enable Shuffle.
        QueueShuffle.setEnabled(AppSettings.shuffleEnabled.value)
        // ExoPlayer's own shuffle stays off: the app shuffles by reordering the
        // queue, and this mode would play that queue in a hidden random order.
        player.shuffleModeEnabled = false
        // The session reports the app's shuffle to controllers (see
        // SessionPlayer.getShuffleModeEnabled), and a controller predicting
        // Next walks the timeline's shuffle order. Unshuffled, that order is
        // the queue itself, which is what the app's shuffle plays.
        player.setShuffleOrder(ShuffleOrder.UnshuffledShuffleOrder(player.mediaItemCount))
        player.repeatMode = AppSettings.repeatMode.value
    }

    /**
     * What the pipeline last reported, for when the live [Format] carries no
     * usable rate or channel count of its own. Guessing 48 kHz here is what made
     * a 176.4 kHz stream negotiate itself down, so the real last-known value is
     * worth reaching for before giving up.
     */
    private fun lastReportedSampleRateHz(): Int? {
        val status = AudioOutputStatus.current.value
        return NerdStats.current.value?.sampleRateHz?.takeIf { it > 0 }
            ?: status.actualSampleRateHz?.takeIf { it > 0 }
            ?: status.negotiationResult?.output?.sampleRateHz?.takeIf { it > 0 }
    }

    private fun lastReportedChannelCount(): Int? {
        val status = AudioOutputStatus.current.value
        return NerdStats.current.value?.channels?.takeIf { it > 0 }
            ?: status.negotiationResult?.output?.channelCount?.takeIf { it > 0 }
    }

    /** Records why the next AudioTrack initialization is expected. */
    internal fun markAudioTrackReason(reason: String) {
        audioTrackReason = reason
        audioTrackReasonAtMs = SystemClock.elapsedRealtime()
    }

    /**
     * The route the last [applyOutputRoute] resolved.
     *
     * Read from the audio thread while a sink configures — [PrecisionAudioSink]
     * asks whether a bed has to be folded down — so it stays a plain volatile
     * field rather than a device query on that thread.
     */
    @Volatile
    private var activeRouteKind: AudioRouting.Kind = AudioRouting.Kind.PHONE

    /** [KO] C5b-1: the sample rates the route of the last [applyOutputRoute] listed. */
    @Volatile
    private var activeRouteRates: List<Int> = emptyList()

    /**
     * Applies the user's USB-DAC preference through the public Android routing
     * API. This does not bypass the system USB driver: it intentionally lets
     * Android negotiate only formats the connected DAC actually advertises.
     */
    private fun applyOutputRoute(reason: String = "route") {
        markAudioTrackReason(reason)
        val manager = audioManager ?: return
        val usb = preferredUsbDevice()
        val chosen = AudioRouting.infoFor(manager, AudioRouting.selectedId.value)
        val preferred = chosen ?: usb.takeIf { AppSettings.preferUsbDac.value }
        eachPlayer { it.setPreferredAudioDevice(preferred) }

        val activeDevice = resolveActiveOutputDevice()
        val routeKind = resolveActiveRouteKind(activeDevice)
        // A Bluetooth sink is stereo, so a 6-channel bed is folded down to it
        // rather than being refused — see
        // com.music.bitchord.playback.audio.Downmix and the sink's provider.
        val wasBluetooth = activeRouteKind == AudioRouting.Kind.BLUETOOTH
        val oldRouteKind = activeRouteKind // [KO] C5b-1
        val oldRouteRates = activeRouteRates // [KO] C5b-1
        activeRouteKind = routeKind
        activeRouteRates = activeDevice?.sampleRates?.toList().orEmpty() // [KO] C5b-1
        if (com.music.bitchord.playback.audio.Downmix.routeChangeRebuilds(
                channelCount = currentAudioInputFormat?.channelCount,
                wasBluetooth = wasBluetooth,
                isBluetooth = routeKind == AudioRouting.Kind.BLUETOOTH,
            ) ||
            AudioOutputPolicy.routeChangeNeedsRateRebuild( // [KO] C5b-1 44.1k hi-res fold
                sourceRateHz = currentAudioInputFormat?.sampleRate,
                oldKind = oldRouteKind,
                oldRates = oldRouteRates,
                newKind = routeKind,
                newRates = activeRouteRates,
            )
        ) {
            TrackLog.i("AUDIO_OUT", "route changed under a 5.1 bed or a 44.1k hi-res rate; rebuilding the output", player?.currentMediaItem?.mediaId)
            requestOutputReconfiguration(rebuild = true)
        }
        val directUsbProbe = if (routeKind == AudioRouting.Kind.USB) UsbDirectManager.probe(this) else null

        val format = currentAudioInputFormat
        val measured by lazy(LazyThreadSafetyMode.NONE) { format?.measure() }
        val sampleRate = format?.sampleRate?.takeIf { it > 0 }
            ?: measured?.sampleRateHz?.takeIf { it > 0 }
            ?: lastReportedSampleRateHz()
        val channels = format?.channelCount?.takeIf { it > 0 }
            ?: measured?.channels?.takeIf { it > 0 }
            ?: lastReportedChannelCount()
            ?: 2
        val directSupport = if (sampleRate != null) {
            DirectAudioProbe.probeDirectSupport(
                audioManager = manager,
                sampleRateHz = sampleRate,
                channelCount = channels,
                activeDevice = activeDevice,
            )
        } else {
            DirectAudioProbe.DirectSupport.NONE
        }
        val btTelemetry = if (routeKind == AudioRouting.Kind.BLUETOOTH) bluetoothTracker.telemetry.value else null

        AudioOutputStatus.publish(
            manager = manager,
            requestedPcmMode = AppSettings.outputPcmMode.value,
            preferred = activeDevice,
            floatEnabled = shouldEnableFloatOutput(),
            routeKind = routeKind,
            directUsbProbe = directUsbProbe,
            directSupport = directSupport,
            bluetoothTelemetry = btTelemetry,
            systemMixerRateHz = if (routeKind == AudioRouting.Kind.USB) 48000 else null,
        )
        com.music.bitchord.ko.KoLyricsRouteOffset.onRoute(activeDevice, routeKind) // [KO] per-output lyric offset

        if (format != null) {
            resolvePreferredOutputEncoding(format)
        }
    }

    /**
     * The format facts the crossfade policy can decide on before arming.
     *
     * The outgoing side is the decoder's own Format for the track that is
     * playing. The incoming side usually has no decoder yet, so its declared
     * source format is the best available answer; null means "not known", and
     * the policy lets arming discover it rather than refusing on a guess.
     */
    private fun crossfadeFormatFor(item: MediaItem, outgoing: Boolean): CrossfadeTrackFormat? {
        if (outgoing) {
            currentAudioInputFormat?.let { format ->
                return CrossfadeTrackFormat(
                    sampleRateHz = format.sampleRate.takeIf { it > 0 },
                    channelCount = format.channelCount.takeIf { it > 0 },
                    // A direct track owns the hardware route; two of them
                    // cannot be summed at different rates.
                    direct = AudioOutputStatus.current.value.directPlaybackActual,
                )
            }
        }
        val declared = NerdStats.declaredFormat(item.mediaId) ?: return null
        return CrossfadeTrackFormat(
            sampleRateHz = declared.sampleRateHz?.takeIf { it > 0 },
        )
    }

    private fun resolvePreferredOutputEncoding(format: Format): PcmEncoding? {
        val manager = audioManager ?: return null
        val activeDevice = resolveActiveOutputDevice()
        val routeKind = resolveActiveRouteKind(activeDevice)

        val inputFormat = currentAudioInputFormat ?: format
        val measuredFormat = format.measure()
        val measuredInput by lazy(LazyThreadSafetyMode.NONE) {
            if (inputFormat === format) measuredFormat else inputFormat.measure()
        }

        // No rate from the stream and none ever reported means nothing is known
        // yet: negotiating against a guessed rate would publish that guess as
        // fact. Leave the encoding to the sink's own fallback instead.
        val sampleRate = format.sampleRate.takeIf { it > 0 }
            ?: inputFormat.sampleRate.takeIf { it > 0 }
            ?: measuredFormat.sampleRateHz?.takeIf { it > 0 }
            ?: measuredInput.sampleRateHz?.takeIf { it > 0 }
            ?: lastReportedSampleRateHz()
            ?: return null

        val channels = format.channelCount.takeIf { it > 0 }
            ?: inputFormat.channelCount.takeIf { it > 0 }
            ?: measuredFormat.channels?.takeIf { it > 0 }
            ?: measuredInput.channels?.takeIf { it > 0 }
            ?: lastReportedChannelCount()
            ?: 2
        val bitDepth = measuredFormat.bitDepth
            ?: measuredInput.bitDepth
            ?: NerdStats.current.value?.bitDepth ?: when (inputFormat.pcmEncoding) {
            C.ENCODING_PCM_32BIT -> 32
            C.ENCODING_PCM_24BIT -> 24
            C.ENCODING_PCM_FLOAT -> 32
            else -> when (format.pcmEncoding) {
                C.ENCODING_PCM_32BIT -> 32
                C.ENCODING_PCM_24BIT -> 24
                C.ENCODING_PCM_FLOAT -> 32
                else -> 16
            }
        }

        val sourceEncoding = if (inputFormat.sampleMimeType != null && inputFormat.sampleMimeType != "audio/raw") {
            inputFormat.sampleMimeType!!
        } else {
            format.sampleMimeType ?: "audio/raw"
        }

        val source = SourceDescriptor(
            encoding = sourceEncoding,
            sampleRateHz = sampleRate,
            channelCount = channels,
            bitDepth = bitDepth,
        )

        val directSupport = DirectAudioProbe.probeDirectSupport(
            audioManager = manager,
            sampleRateHz = sampleRate,
            channelCount = channels,
            activeDevice = activeDevice,
        )
        val directUsbProbe = if (routeKind == AudioRouting.Kind.USB) UsbDirectManager.probe(this) else null
        val btTelemetry = if (routeKind == AudioRouting.Kind.BLUETOOTH) bluetoothTracker.telemetry.value else null

        val advertisedEncodings = activeDevice?.encodings?.toList() ?: emptyList()
        val advertisedSampleRates = activeDevice?.sampleRates?.toList() ?: emptyList()

        val negotiation = OutputNegotiator.negotiate(
            source = source,
            decoderName = AudioOutputStatus.current.value.decoderName,
            sampleRateHz = sampleRate,
            channelCount = channels,
            routeKind = routeKind,
            deviceName = activeDevice?.productName?.toString()?.ifBlank { null } ?: "시스템 기본값",
            advertisedEncodings = advertisedEncodings,
            advertisedSampleRates = advertisedSampleRates,
            requestedMode = AppSettings.outputPcmMode.value,
            directUsbProbe = directUsbProbe,
            directSupport = directSupport,
            bluetoothTelemetry = btTelemetry,
            delegateSupportsFloat = shouldEnableFloatOutput(),
            // Never, on any route. `DefaultAudioSink.configure` inserts either
            // `ToFloatPcmAudioProcessor` or `ToInt16PcmAudioProcessor` for every
            // linear-PCM input encoding, so there is no packed-24-bit AudioTrack
            // to be had through it however loudly the device advertises one.
            // Claiming otherwise here selected a 24-bit path that Media3 then
            // silently re-converted, costing an extra quantization and leaving
            // this readout naming a bit depth that was never written.
            delegateSupportsPcm24 = false,
            knownSystemMixerRateHz = if (routeKind == AudioRouting.Kind.USB) 48000 else null,
        )

        AudioOutputStatus.publishNegotiation(negotiation)

        return negotiation.output.encoding
    }

    private fun requestOutputReconfiguration(rebuild: Boolean = false) {
        outputReconfigureJob?.cancel()
        outputReconfigureJob = null
        // Replacing two renderers during a blend would cut one half of it. Park
        // the request until [CrossfadeController] reports the transition has
        // settled; that callback is the only thing that has to wake for it.
        if (!outputReconfigureGate.request(crossfade?.isTransitioning() == true, rebuild)) return // [KO] C5a-1
        outputReconfigureJob = scope.launch {
            if (crossfade?.isTransitioning() == true) {
                outputReconfigureGate.request(transitioning = true, rebuild = rebuild) // [KO] C5a-1
                return@launch
            }
            applyOutputReconfiguration(rebuild)
        }
    }

    private fun applyOutputReconfiguration() {
        val requestedFloat = shouldEnableFloatOutput()
        if (requestedFloat == configuredFloatOutput) {
            applyOutputRoute(reason = "route")
        } else {
            markAudioTrackReason("output-rebuild")
            rebuildPlayersForOutput(requestedFloat)
        }
    }

    private fun applyOutputReconfiguration(rebuild: Boolean) {
        if (!rebuild) {
            applyOutputReconfiguration()
            return
        }
        markAudioTrackReason("output-rebuild")
        rebuildPlayersForOutput(shouldEnableFloatOutput())
    }

    /**
     * Rebuilds Media3's immutable AudioSink configuration without restarting
     * the app or service. Queue, item, position and play state are transferred
     * to the replacement player; the old AudioTrack is released only after the
     * MediaSession points at the new one.
     */
    private fun rebuildPlayersForOutput(enableFloat: Boolean) {
        val oldActive = player ?: return
        val oldSpare = spare ?: return
        outputRebuildInProgress = true // [KO] up111: no haptic for the deck swap's own pause/resume
        markAudioTrackReason("output-rebuild")
        val items = List(oldActive.mediaItemCount) { oldActive.getMediaItemAt(it) }
        val index = oldActive.currentMediaItemIndex.takeIf { it != C.INDEX_UNSET } ?: 0
        val position = oldActive.currentPosition.coerceAtLeast(0L)
        val playWhenReady = oldActive.playWhenReady
        val repeatMode = oldActive.repeatMode

        oldActive.playWhenReady = false
        crossfade?.release()
        oldActive.removeListener(playbackListener)
        oldActive.removeAnalyticsListener(formatListener)

        configuredFloatOutput = enableFloat
        activeFilter = transitionFilterA
        spareFilter = transitionFilterB
        val newActive = buildPlayer(
            spatialAudioProcessorA,
            equalizerProcessorA,
            transitionFilterA,
            loudnessA,
            karaokeA,
            ownsSession = true,
        )
        val newSpare = buildPlayer(
            spatialAudioProcessorB,
            equalizerProcessorB,
            transitionFilterB,
            loudnessB,
            karaokeB,
            ownsSession = false,
        )
        player = newActive
        spare = newSpare
        newSpare.audioSessionId = newActive.audioSessionId
        AppSettings.audioSessionId.value = newActive.audioSessionId
        // A rebuild must not inherit a fader left down by the player it
        // replaces: outside a transition both sides are at unity until the
        // crossfade arms the spare again.
        newActive.volume = AudioSilenceRecovery.SETTLED_GAIN
        newSpare.volume = AudioSilenceRecovery.SETTLED_GAIN
        applySettings(newActive)
        applySettings(newSpare)
        newActive.repeatMode = repeatMode
        applyEqualizer()
        applySpatialAudioEnabled()
        if (items.isNotEmpty()) {
            newActive.setMediaItems(items, index.coerceIn(items.indices), position)
            // By hand, because the listener is attached below this: the
            // transition `setMediaItems` fires lands before anything is
            // listening, so the ordinary setup path in [onTrackBecameCurrent]
            // never runs for the track the rebuild resumes on.
            setupLoudness(items.getOrNull(index.coerceIn(items.indices))?.mediaId)
        }
        newActive.addListener(playbackListener)
        newActive.addAnalyticsListener(formatListener)

        val newCrossfade = createCrossfadeController()
        crossfade = newCrossfade
        newCrossfade.start()
        switchSessionPlayer(newActive, newCrossfade)
        applyOutputRoute(reason = "output-rebuild")
        if (items.isNotEmpty()) newActive.prepare()
        // Retire both old focus owners before the new one starts playing.
        retireThenStart(oldActive, oldSpare, newActive, playWhenReady)
        outputRebuildInProgress = false
        // No AudioOutputHealth.reset() here: a rebuild is itself a recovery
        // step, and the silence clock has to survive it so a path that stays
        // silent can escalate instead of looking healthy forever.
        TrackLog.i(
            "AUDIO_OUT",
            "live output switch: ${if (enableFloat) "PCM_FLOAT" else "PCM_16BIT"}",
            about = newActive.currentMediaItem?.mediaId,
        )
    }

    private fun preferredUsbDevice(): AudioDeviceInfo? = audioManager
        ?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        ?.firstOrNull { device ->
            device.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                device.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        }

    private fun resolveActiveOutputDevice(): AudioDeviceInfo? {
        val manager = audioManager ?: return null
        val infos = runCatching { manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull() ?: return null
        val chosen = AudioRouting.infoFor(manager, AudioRouting.selectedId.value)
        val preferred = chosen ?: preferredUsbDevice().takeIf { AppSettings.preferUsbDac.value }
        return preferred ?: AudioRouting.activeOf(infos, null)
    }

    private fun resolveActiveRouteKind(device: AudioDeviceInfo?): AudioRouting.Kind {
        if (device == null) return AudioRouting.Kind.PHONE
        return AudioRouting.kindOf(device.type) ?: AudioRouting.Kind.PHONE
    }

    private fun shouldEnableFloatOutput(): Boolean {
        val activeDevice = resolveActiveOutputDevice()
        val routeKind = resolveActiveRouteKind(activeDevice)
        val advertisesFloat = activeDevice?.encodings?.contains(AudioFormat.ENCODING_PCM_FLOAT) == true
        val directFloatSupported = audioManager?.let { mgr ->
            DirectAudioProbe.probeDirectSupport(mgr, 48000, 2, activeDevice).supportsFloat
        } ?: false
        // Worth knowing which way this cuts for a hi-res stream: with float
        // off, Media3 downconverts *every* input encoding to 16-bit, because
        // float and 16-bit are the only two linear-PCM tracks its sink can
        // open. Float is what carries a 24-bit sample to the hardware intact,
        // so "32-bit float" in Output precision is the setting that preserves
        // a hi-res source, not the one that embellishes it.
        //
        // The route's advertised encodings are not a gate: an ordinary
        // AudioTrack goes through AudioFlinger's mixer, which accepts float
        // even when the Bluetooth codec profile underneath it names PCM16.
        // A device that truly refuses the track is caught by the sink and
        // reconfigured as PCM16.
        return AudioOutputPolicy.shouldUseFloatOutput(
            requestedMode = AppSettings.outputPcmMode.value,
            routeKind = routeKind,
            advertisesPcmFloat = advertisesFloat || directFloatSupported,
            bluetoothCodecBitDepth = bluetoothCodecBitDepth(routeKind),
        )
    }

    /** The negotiated A2DP bit depth, only when Android actually reported it. */
    private fun bluetoothCodecBitDepth(routeKind: AudioRouting.Kind): Int? {
        if (routeKind != AudioRouting.Kind.BLUETOOTH) return null
        val telemetry = bluetoothTracker.telemetry.value
        return telemetry.bitDepth.takeIf { telemetry.isConnected && telemetry.isAuthoritative }
    }

    /**
     * The rate the resampler should open AudioTrack at, or null to keep the
     * decoder's rate. See [AudioOutputPolicy.outputSampleRateFor].
     */
    private fun resampleTargetRate(inputRateHz: Int): Int? {
        val activeDevice = resolveActiveOutputDevice()
        val routeKind = resolveActiveRouteKind(activeDevice)
        return AudioOutputPolicy.outputSampleRateFor(
            sourceRateHz = inputRateHz,
            routeKind = routeKind,
            advertisedSampleRates = activeDevice?.sampleRates?.toList().orEmpty(),
        )
    }

    /** Runs [body] against both players, in whichever roles they currently hold. */
    private inline fun eachPlayer(body: (ExoPlayer) -> Unit) {
        player?.let(body)
        spare?.let(body)
    }

    private fun observeSettings() {
        scope.launch {
            AppSettings.autoMixArtwork.collect {
                if (autoMixArtworkGeneration?.let { !allowsAnyAutoMixArtwork(it) } == true) {
                    autoMixArtworkJob?.cancel()
                    autoMixArtworkGeneration = null
                }
                discardBlockedAutoMixAmbient { allowsAutoMixArtwork(it) }
            }
        }
        scope.launch {
            AppSettings.smartFadeEnabled.collect { enabled ->
                if (!enabled) crossfade?.cancelAutoMixVisual()
            }
        }
        scope.launch {
            // The watch keeps its own copy of the switch from the now-playing
            // item, so push a fresh one when it changes rather than waiting
            // for the next track or pause.
            AppSettings.hapticFeedbackEnabled.drop(1).collect { publishWidgetState() }
        }
        scope.launch {
            AppSettings.skipSilence.collect { on -> eachPlayer { it.skipSilenceEnabled = on } }
        }
        scope.launch {
            // SponsorBlock settings change what this track still has to skip.
            // The switch used to wait for the next play/pause or the next
            // scheduled message, so turning extras on mid-song did nothing
            // until the following track. Re-read the current track on the
            // toggle itself; no timer is involved.
            AppSettings.skipNonMusicParts.drop(1).collect {
                refreshSkipSegmentsForSettings()
            }
        }
        scope.launch {
            AppSettings.skipSponsorParts.drop(1).collect {
                refreshSkipSegmentsForSettings()
            }
        }
        scope.launch {
            // Event-driven: the toggle itself is the only thing that wakes this.
            // On the way in, drop whatever is already pending so nothing from
            // before the switch can be written afterwards; on the way out,
            // suppress the interrupted playthrough and resume only from the
            // next real track.
            AppSettings.privateListening.drop(1).collect { enabled ->
                PlaybackTracker.suppressCurrent(player?.currentMediaItem?.mediaId)
                if (enabled) {
                    ListeningRecorder.onPrivateModeEnabled()
                    scrobbleManager?.onPrivateModeEnabled()
                    listenBrainzSong = null
                    listenBrainzStartMs = 0L
                    listenBrainzDurationMs = null
                    clearDiscordPresence()
                } else {
                    player?.takeIf { it.isPlaying }?.let(::pushDiscordPresence)
                }
            }
        }
        scope.launch {
            // Re-evaluate the already queued next track immediately when this
            // preference changes, instead of waiting for another timeline event.
            AppSettings.preferMusicOnly.drop(1).collect {
                // Which songs music-only refused was that setting's answer;
                // turning it over asks the question again for every row.
                songVersionController.resetSkippedOfficialMv()
                MusicOnlyPlayback.reset()
                cancelPrefetch()
                player?.let { live ->
                    convertVideosAround(live)
                    if (live.isPlaying) prefetchAround(live)
                }
            }
        }
        scope.launch {
            AppSettings.preferUsbDac.drop(1).collect { requestOutputReconfiguration() }
        }
        scope.launch {
            AudioRouting.selectedId.drop(1).collect { requestOutputReconfiguration() }
        }
        scope.launch {
            AppSettings.outputPcmMode.drop(1).collect { requestOutputReconfiguration() }
        }
        // Direct USB needs Android's permission to the DAC, asked for when the
        // mode is chosen and again whenever a DAC is attached; an answer, an
        // attach or a detach all send the playing track back to be re-routed.
        UsbDirectDevices.init(this)
        BitPerfectOutput.watch(this)
        scope.launch {
            var available = false
            DacVolume.level.collect { level ->
                val now = level != null
                liveSessionPlayer()?.onDacVolumeChanged(routeChanged = now != available)
                available = now
            }
        }
        UsbDirectDevices.onChanged = {
            BitPerfectOutput.refreshReady(this)
            scope.launch {
                if (AppSettings.bitPerfectMode.value == BitPerfectMode.USB_DIRECT) {
                    UsbDirectDevices.requestPermission(this@PlaybackService)
                    requestOutputReconfiguration(rebuild = true)
                }
            }
        }
        scope.launch {
            // The sinks decide per format, so the playing track only moves on
            // or off the exclusive output when its sink is configured again.
            AppSettings.bitPerfectMode.collect { mode ->
                BitPerfectOutput.refreshReady(this@PlaybackService)
                if (mode == BitPerfectMode.USB_DIRECT) UsbDirectDevices.requestPermission(this@PlaybackService)
            }
        }
        scope.launch {
            AppSettings.bitPerfectMode.drop(1).collect { requestOutputReconfiguration(rebuild = true) }
        }
        scope.launch {
            AppSettings.usbAllowFixedVolume.drop(1).collect {
                if (AppSettings.bitPerfectMode.value == BitPerfectMode.USB_DIRECT) {
                    requestOutputReconfiguration(rebuild = true)
                }
            }
        }
        scope.launch {
            AppSettings.convertForLimitedDac.drop(1).collect {
                if (AppSettings.bitPerfectMode.value != BitPerfectMode.OFF) {
                    requestOutputReconfiguration(rebuild = true)
                }
            }
        }
        scope.launch {
            // Not applied to a player mid-transition: [CrossfadeController]
            // stacks a beatmatch stretch on top of this setting, and writing the
            // raw value over it would drop the incoming track back to its own
            // tempo halfway through a blend. The controller re-reads the setting
            // when it restores the rate, so the change still lands.
            combine(AppSettings.playbackSpeed, AppSettings.pitchSemitones) { speed, semitones ->
                speed to semitones
            }.collect { (speed, semitones) ->
                if (crossfade?.isTransitioning() == true) return@collect
                crossfade?.applyPlaybackSpeed(speed, semitones)
                    ?: eachPlayer { it.applyPlaybackSpeed(speed, semitones) }
            }
        }
        scope.launch {
            lyricsSettingChanges(
                AppSettings.syncedLyrics,
                AppSettings.lyricsSources,
                AppSettings.lyricsSourceOrder,
                AppSettings.prioritizeSyllableSync,
            ).collect {
                loadLyricsForCurrentTrack()
                // A completed next-row bundle was keyed by the old settings, so
                // it is not the answer for the new choice. Re-schedule it under
                // the new settings; with no change the sound identity is the
                // same and this is a no-op.
                player?.let { active -> if (active.isPlaying) scheduleNextPrep(active) }
            }
        }
        scope.launch {
            AppSettings.spatialAudio.collect { applySpatialAudioEnabled() }
        }
        scope.launch {
            // Turning the setting on starts a copy of what is playing now;
            // turning it off cancels one being filled, and leaves a copy the
            // player has already moved onto alone until the track ends.
            AppSettings.smartTrackBuffering.collect { on ->
                if (on) maybeStartSmartBuffer() else stopSmartBuffer()
            }
        }
        scope.launch {
            AppSettings.loudnessNormalization.collect {
                setupLoudness(player?.currentMediaItem?.mediaId)
            }
        }
        scope.launch {
            // Same route the player's output caption reads, so "on speaker"
            // means the same thing here as there.
            combine(
                AppSettings.loudnessOffOnSpeaker,
                AudioOutputStatus.current.map { it.routeKind == AudioRouting.Kind.PHONE }.distinctUntilChanged(),
            ) { off, onSpeaker -> off && onSpeaker }
                .distinctUntilChanged()
                .drop(1)
                .collect { setupLoudness(player?.currentMediaItem?.mediaId) }
        }
        scope.launch {
            // Explicit <Any, _>: these flows have mixed element types, and
            // letting the reified vararg combine() infer T lands on an
            // intersection type. Nothing is read out of the array — the
            // equaliser reads the settings it wants directly — because seven
            // sources of one curve is seven chances to destructure them in the
            // wrong order.
            combine<Any, Unit>(
                AppSettings.equalizerEnabled,
                AppSettings.equalizerMode,
                AppSettings.equalizerToneX,
                AppSettings.equalizerToneY,
                AppSettings.equalizerFocused,
                AppSettings.equalizerBalance,
                AppSettings.equalizerBands,
            ) { }.collect { applyEqualizer() }
        }
    }

    /**
     * Renders the equaliser settings into a curve and hands it to both
     * processors.
     *
     * Both, and not just the audible one, for the reason [applySettings] gives:
     * the idle player is the one the next transition starts a song on, and a
     * blend whose two halves were equalised differently would sweep the curve in
     * over the crossfade.
     *
     * The curve is built here rather than in the processor because working out
     * the make-up attenuation walks the whole response ([EqCurve]), and the
     * audio thread is the one place that must not do that.
     */
    private fun applyEqualizer() {
        val enabled = AppSettings.equalizerEnabled.value
        val curve = when (AppSettings.equalizerMode.value) {
            EqualizerMode.DYNAMIC -> toneCurve(
                x = AppSettings.equalizerToneX.value,
                y = AppSettings.equalizerToneY.value,
                focused = AppSettings.equalizerFocused.value,
            )
            EqualizerMode.MANUAL -> manualCurve(AppSettings.equalizerBands.value)
        }
        val balance = AppSettings.equalizerBalance.value
        equalizerProcessorA.setTuning(enabled, curve, balance)
        equalizerProcessorB.setTuning(enabled, curve, balance)
    }

    /**
     * The effective spatial-audio state: the user's toggle, unless the
     * active player's decoder is currently on a Dolby Atmos (E-AC-3 JOC)
     * stream, in which case it's forced off. [activeTrackIsDolbyAtmos] only
     * ever describes the active player — see [formatListener] — so both
     * processors are kept in lockstep rather than tracking a role swap.
     */
    private fun applySpatialAudioEnabled() {
        val enabled = AppSettings.spatialAudio.value && !activeTrackIsDolbyAtmos
        spatialAudioProcessorA.enabled = enabled
        spatialAudioProcessorB.enabled = enabled
    }

    /**
     * The linear gain [LoudnessProcessor] applies to [mediaId]: YouTube's own
     * normalization figure — see
     * [com.music.bitchord.data.innertube.StreamResolver.loudnessDbFor] —
     * bounded the way the platform effect this replaced was, or exactly 1 when
     * nothing is known yet or the setting is off.
     *
     * Called on the audio thread, so it only reads things that are safe there:
     * a StateFlow value and a ConcurrentHashMap.
     *
     * A track substituted to JioSaavn or an addon still carries a figure here
     * as long as it was queued from YouTube, because [StreamResolver] resolves
     * the YouTube stream alongside the substitute lookup rather than only when
     * one fails — see [StreamResolver.loudnessDbFor]'s own doc.
     */
    private fun loudnessGainFor(mediaId: String): Float = loudnessGainMb(mediaId)
        ?.let { 10.0.pow(it / 2000.0).toFloat() }
        ?: 1f

    private fun loudnessGainMb(mediaId: String?): Int? {
        if (!AppSettings.loudnessNormalization.value) return null
        if (AppSettings.loudnessOffOnSpeaker.value &&
            AudioOutputStatus.current.value.routeKind == AudioRouting.Kind.PHONE
        ) return null
        val id = mediaId?.takeIf { it.isNotBlank() } ?: return null
        val loudnessDb = StreamResolver.loudnessDbFor(id) ?: return null
        return (-loudnessDb * 100.0).roundToInt().coerceIn(MIN_LOUDNESS_GAIN_MB, MAX_LOUDNESS_GAIN_MB)
    }

    /**
     * Points the session player's loudness stage at [mediaId] and the track
     * queued after it, and publishes the figure for the pipeline readout.
     *
     * Only the session player's: the spare is pointed at its own track when a
     * transition arms it — see [CrossfadeController]'s `onArmIncoming` — which
     * is the whole point of the stage being per player.
     */
    private fun setupLoudness(mediaId: String?) {
        val exoPlayer = player ?: return
        activeLoudness().track(mediaId, nextMediaIdOf(exoPlayer))
        publishLoudnessFor(mediaId)
    }

    /** The track [exoPlayer] will move onto gaplessly, if any. */
    internal fun nextMediaIdOf(exoPlayer: ExoPlayer): String? {
        val next = exoPlayer.nextMediaItemIndex
        if (next == C.INDEX_UNSET || next !in 0 until exoPlayer.mediaItemCount) return null
        return exoPlayer.getMediaItemAt(next).mediaId
    }

    private fun publishLoudnessFor(mediaId: String?) {
        val gainMb = loudnessGainMb(mediaId)
        val lufs = mediaId?.takeIf { it.isNotBlank() }?.let(StreamResolver::loudnessDbFor)
        if (gainMb == null || lufs == null) {
            AudioOutputStatus.publishLoudness(gainDb = null, lufs = null)
        } else {
            AudioOutputStatus.publishLoudness(gainDb = gainMb / 100f, lufs = lufs.toFloat())
        }
    }

    /**
     * One re-read of the readout, a few seconds after a transition, for the
     * track whose YouTube figure had not resolved yet when [setupLoudness]
     * first ran — the substitute lookup that wins the race for a JioSaavn or
     * addon track is often quicker than the YouTube walk running alongside it.
     *
     * Only the readout: the gain itself is read lazily by [LoudnessProcessor]
     * and glides in on its own the moment the figure lands.
     */
    private fun scheduleLoudnessRetry(mediaId: String?) {
        loudnessRetryJob?.cancel()
        val id = mediaId?.takeIf { it.isNotBlank() } ?: return
        if (StreamResolver.loudnessDbFor(id) != null) return
        loudnessRetryJob = scope.launch {
            delay(LOUDNESS_RETRY_MS)
            if (player?.currentMediaItem?.mediaId == id) publishLoudnessFor(id)
        }
    }

    private fun observeScrobbling() {
        // Keep the manager alive while its timing settings change, so updating
        // a preference does not cancel the current track's scrobble timer.
        scope.launch {
            // Explicit <Any, _>: these flows have mixed element types, and letting
            // the reified vararg combine() infer T lands on an intersection type.
            combine<Any, ScrobblingSnapshot>(
                AppSettings.lastfmEnabled,
                AppSettings.lastfmScrobbleEnabled,
                AppSettings.lastfmNowPlaying,
                AppSettings.lastfmPrimaryArtistOnly,
                AppSettings.lastfmSessionKey,
                AppSettings.lastfmApiKey,
                AppSettings.lastfmSecret,
                AppSettings.lastfmEndpoint,
                AppSettings.scrobbleMinDuration,
                AppSettings.scrobbleDelayPercent,
                AppSettings.scrobbleDelaySeconds,
            ) { values ->
                ScrobblingSnapshot(
                    lastfmEnabled = values[0] as Boolean,
                    scrobbleEnabled = values[1] as Boolean,
                    nowPlaying = values[2] as Boolean,
                    primaryArtistOnly = values[3] as Boolean,
                    sessionKey = values[4] as String,
                    apiKey = values[5] as String,
                    secret = values[6] as String,
                    endpoint = values[7] as String,
                    minDuration = values[8] as Int,
                    delayPercent = values[9] as Float,
                    delaySeconds = values[10] as Int,
                )
            }.collectLatest { snapshot ->
                val shouldEnable = AppSettings.scrobblingAvailable &&
                    snapshot.lastfmEnabled &&
                    snapshot.scrobbleEnabled &&
                    snapshot.sessionKey.isNotBlank() &&
                    snapshot.apiKey.isNotBlank() &&
                    snapshot.secret.isNotBlank()

                if (!shouldEnable) {
                    scrobbleManager?.destroy()
                    scrobbleManager = null
                    return@collectLatest
                }

                LastFM.configure(
                    endpoint = snapshot.endpoint.ifBlank { LastFM.DEFAULT_API_ENDPOINT },
                    apiKey = snapshot.apiKey,
                    secret = snapshot.secret,
                    sessionKey = snapshot.sessionKey,
                )
                val manager = scrobbleManager ?: ScrobbleManager(scope).also {
                    scrobbleManager = it
                }
                manager.minSongDuration = snapshot.minDuration
                manager.scrobbleDelayPercent = snapshot.delayPercent
                manager.scrobbleDelaySeconds = snapshot.delaySeconds
                manager.useNowPlaying = snapshot.nowPlaying
                manager.usePrimaryArtistOnly = snapshot.primaryArtistOnly

                player?.let { exoPlayer ->
                    if (exoPlayer.isPlaying) {
                        manager.onPlayerStateChanged(
                            isPlaying = true,
                            song = exoPlayer.currentMediaItem?.toSong(),
                            durationMs = exoPlayer.duration.takeIf { it > 0 },
                        )
                    }
                }
            }
        }
    }

    private data class ScrobblingSnapshot(
        val lastfmEnabled: Boolean,
        val scrobbleEnabled: Boolean,
        val nowPlaying: Boolean,
        val primaryArtistOnly: Boolean,
        val sessionKey: String,
        val apiKey: String,
        val secret: String,
        val endpoint: String,
        val minDuration: Int,
        val delayPercent: Float,
        val delaySeconds: Int,
    )

    // ---- Discord Rich Presence -------------------------------------------------

    /**
     * Keeps the gateway connection in step with the settings that decide whether
     * there should be one, and re-pushes the presence when the settings that
     * decide what it *says* change.
     *
     * Two collectors rather than one because the two do different work. The
     * account and the master switch can only be honoured by building or tearing
     * down a connection; everything else is a field in a payload that can be
     * re-sent over the connection already open. Combining them would reconnect
     * the socket every time the user typed a character into a button label.
     */
    private fun observeDiscord() {
        scope.launch {
            combine(
                AppSettings.discordToken,
                AppSettings.discordRpcEnabled,
            ) { token, enabled -> token.takeIf { enabled && it.isNotBlank() } }
                .distinctUntilChanged()
                .collectLatest { token ->
                    // Torn down before anything is built, so switching accounts
                    // can't leave the old one's socket up publishing under a
                    // profile the user has just disconnected.
                    discordUpdateJob?.cancel()
                    discordRpc?.let { rpc ->
                        val wasUp = discordPresenceUp
                        discordPresenceUp = false
                        // On IO, not on this collector's main thread: the
                        // teardown closes a socket, and closing one gracefully
                        // — which is what flushes the presence-clear queued on
                        // the line above — blocks until the frame is away.
                        //
                        // Bounded, and that is the point rather than a
                        // precaution. This runs on the way to *replacing*
                        // [discordRpc], so for as long as it takes the field is
                        // null and the feature is off: a teardown that hung —
                        // which one waiting on an unreachable socket did — read
                        // to the user as a switch that had stopped working
                        // altogether until the app was restarted.
                        withContext(Dispatchers.IO + NonCancellable) {
                            withTimeoutOrNull(DISCORD_TEARDOWN_TIMEOUT_MS) {
                                if (wasUp) runCatching { rpc.close() }
                            }
                            runCatching { rpc.closeRPC() }
                        }
                    }
                    discordRpc = null

                    if (token == null) return@collectLatest
                    // The user agent asks the WebView provider the first time.
                    withContext(Dispatchers.IO) { com.music.bitchord.data.discord.SuperProperties.userAgent }
                    discordRpc = DiscordRPC(this@PlaybackService, token)
                    // A presence that only appeared at the next track change
                    // would make turning the switch on look like it had done
                    // nothing for the length of a song.
                    player?.takeIf { it.isPlaying }?.let(::pushDiscordPresence)
                }
        }

        // The card's own contents, plus the playback rate — which is not
        // cosmetic here: the timestamps are wall-clock instants with the rate
        // divided out, so a change to it invalidates a presence already up.
        scope.launch {
            // Explicit <Any, _> for the same reason as [observeScrobbling]:
            // mixed element types, and the reified vararg combine() otherwise
            // infers an intersection type. Compared as a list rather than a
            // joined string so two different settings can't stringify alike.
            combine<Any, List<Any>>(
                AppSettings.discordUseDetails,
                AppSettings.discordStatus,
                AppSettings.discordActivityType,
                AppSettings.discordActivityName,
                AppSettings.discordButton1Text,
                AppSettings.discordButton1Visible,
                AppSettings.discordButton2Text,
                AppSettings.discordButton2Visible,
                AppSettings.playbackSpeed,
            ) { it.toList() }
                .distinctUntilChanged()
                // Dropped so the collector's first emission — which arrives at
                // startup, before anything is playing — isn't treated as a
                // change the user made.
                .drop(1)
                .collect {
                    player?.takeIf { p -> p.isPlaying }?.let(::pushDiscordPresence)
                }
        }

        // The first track push usually happens before Media3 has configured
        // its decoder, so measured quality arrives just afterwards. Re-send
        // only when the rendered premium line changes; the periodic stats
        // sampler creates fresh snapshots, but must not generate a Discord
        // network update every time when their visible values are identical.
        scope.launch {
            combine(
                NerdStats.current,
                AppSettings.discordShowAudioQuality,
            ) { stats, enabled ->
                discordAudioQualityLine(stats).takeIf { enabled }
            }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    player?.takeIf { p -> p.isPlaying }?.let(::pushDiscordPresence)
                }
        }

        // A network coming back, which is the other half of surviving a spell in
        // the background: the gateway heals itself, but its retry backoff climbs
        // to a minute, and a listener who walked back into Wi-Fi shouldn't watch
        // a blank profile for that long. Nudging it here collapses the wait.
        //
        // [AppSettings.meteredConnection] is null only while there is no active
        // network, so null -> non-null is exactly "we are online again". A
        // metered/unmetered flip is worth acting on too: the socket does not
        // survive a transport handover, and the old one may not have noticed yet.
        scope.launch {
            AppSettings.meteredConnection
                .drop(1)
                .collect { metered ->
                    if (metered == null) return@collect
                    val rpc = discordRpc ?: return@collect
                    withContext(Dispatchers.IO) { runCatching { rpc.wakeUp() } }
                    // Re-pushed rather than left to the gateway's own replay,
                    // because a handover can strand the socket in a state where
                    // it believes it is still connected: the push is what makes
                    // it prove otherwise.
                    if (discordPresenceUp) {
                        player?.takeIf { p -> p.isPlaying }?.let(::pushDiscordPresence)
                    }
                }
        }
    }

    /**
     * Publishes the track [exoPlayer] is on as the user's Discord presence.
     *
     * A no-op with no connection, which is the ordinary case — most people will
     * never connect an account, and this is called from the middle of every
     * track change.
     */
    private fun pushDiscordPresence(exoPlayer: ExoPlayer) {
        if (!PrivateListening.allows(ListeningSink.DISCORD_PRESENCE, AppSettings.privateListening.value)) return
        val rpc = discordRpc ?: return
        val song = exoPlayer.currentMediaItem?.toSong() ?: return
        // Read on the main thread, before the push is handed to IO: by the time
        // a coroutine gets to run, the queue may have moved on, and ExoPlayer's
        // state is only legal to read from the thread it was built on.
        val positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
        val durationMs = exoPlayer.duration.takeIf { it > 0 } ?: 0L
        // The listener's own rate, not the player's instantaneous one.
        //
        // This is called from the middle of a track change, which is exactly
        // when [CrossfadeController] has a beatmatch stretch stacked on the
        // incoming player — so the player reads back 1.06x for the couple of
        // seconds the blend lasts. Discord only hears about a track when it
        // changes, so that transient rate got stamped into the title as
        // "Song [1.06x]" and stayed there for the rest of the song, over a
        // track that had already been put back on the listener's own tempo.
        // The setting is what the track plays at for all but the handoff, so
        // it is both the honest tag and the right divisor for the countdown.
        val speed = AppSettings.playbackSpeed.value
        val audioQuality = discordAudioQualityLine(NerdStats.current.value)
            .takeIf { AppSettings.discordShowAudioQuality.value }

        discordUpdateJob?.cancel()
        discordPresenceUp = true
        discordUpdateJob = scope.launch(Dispatchers.IO) {
            rpc.updateSong(
                song = song,
                currentPlaybackTimeMillis = positionMs,
                durationMillis = durationMs,
                playbackSpeed = speed,
                useDetails = AppSettings.discordUseDetails.value,
                status = AppSettings.discordStatus.value,
                button1Text = AppSettings.discordButton1Text.value,
                button1Visible = AppSettings.discordButton1Visible.value,
                button2Text = AppSettings.discordButton2Text.value,
                button2Visible = AppSettings.discordButton2Visible.value,
                activityType = AppSettings.discordActivityType.value,
                activityName = AppSettings.discordActivityName.value,
                audioQuality = audioQuality,
            ).onFailure {
                TrackLog.d("BitChord", "Discord presence failed: ${it.message}", about = song.videoId)
            }
        }
    }

    /**
     * Takes the presence down but leaves the socket up, so resuming doesn't pay
     * for a reconnect. Discord clears the card on an activity-less presence.
     */
    private fun clearDiscordPresence() {
        val rpc = discordRpc ?: return
        if (!discordPresenceUp) return
        discordPresenceUp = false
        discordUpdateJob?.cancel()
        discordUpdateJob = scope.launch(Dispatchers.IO) {
            runCatching { rpc.close() }
        }
    }

    /**
     * Submits a finished ListenBrainz listen, but only if the service is
     * actually scrobbling — the settings are read at call time so the helper
     * stays a no-op whenever ListenBrainz is switched off.
     */
    private fun submitListenBrainzFinished(song: Song, startMs: Long, durationMs: Long?) {
        if (!PrivateListening.allows(ListeningSink.SCROBBLING, AppSettings.privateListening.value)) return
        val lbEnabled = AppSettings.scrobblingAvailable && AppSettings.listenBrainzEnabled.value
        val lbToken = AppSettings.listenBrainzToken.value
        if (!lbEnabled || lbToken.isBlank()) return
        val endMs = System.currentTimeMillis()
        scope.launch {
            // Queued first, sent second: the listen survives the process now.
            ScrobbleRetry.submitListenBrainz(
                song = song,
                startMs = startMs,
                endMs = endMs,
                durationMs = durationMs,
                primaryArtistOnly = AppSettings.listenBrainzPrimaryArtistOnly.value,
            )
        }
    }

    /** Sends a ListenBrainz "now playing" update for the current track. */
    private fun submitListenBrainzPlayingNow(song: Song, positionMs: Long, durationMs: Long?) {
        if (!PrivateListening.allows(ListeningSink.SCROBBLING, AppSettings.privateListening.value)) return
        val lbEnabled = AppSettings.scrobblingAvailable && AppSettings.listenBrainzEnabled.value
        val lbToken = AppSettings.listenBrainzToken.value
        if (!lbEnabled || lbToken.isBlank()) return
        scope.launch {
            ListenBrainzManager.submitPlayingNow(lbToken, song, positionMs, durationMs, AppSettings.listenBrainzPrimaryArtistOnly.value)
        }
    }

    /**
     * Queues a finished Resonance listen, but only if the service is actually
     * scrobbling to a fully configured server — the settings are read at call
     * time so the helper stays a no-op whenever Resonance is switched off or
     * its server, username or API key is missing.
     */
    private fun submitResonanceFinished(song: Song, startMs: Long, durationMs: Long?) {
        if (!isResonanceScrobbling()) return
        val endMs = System.currentTimeMillis()
        scope.launch {
            // Queued first, sent second: the listen survives the process now.
            ScrobbleRetry.submitResonance(
                song = song,
                startMs = startMs,
                endMs = endMs,
                durationMs = durationMs,
                primaryArtistOnly = AppSettings.resonancePrimaryArtistOnly.value,
            )
        }
    }

    /** Sends a Resonance "now playing" update for the current track. */
    private fun submitResonancePlayingNow(song: Song, positionMs: Long, durationMs: Long?) {
        if (!isResonanceScrobbling()) return
        val server = AppSettings.resonanceServer.value
        val username = AppSettings.resonanceUsername.value
        val apiKey = AppSettings.resonanceApiKey.value
        scope.launch {
            ResonanceManager.submitPlayingNow(
                server,
                username,
                apiKey,
                song,
                positionMs,
                durationMs,
                AppSettings.resonancePrimaryArtistOnly.value,
            )
        }
        scheduleResonanceThreshold(song, positionMs, durationMs)
    }

    /**
     * Arms the percentage-threshold scrobble: once [AppSettings.resonanceThresholdPercent]
     * of the track has actually sounded, the play counts even if the track is
     * skipped before its end. The natural-end submit stays as the backstop —
     * the queue dedupes the two, since both carry the play's start time.
     */
    private fun scheduleResonanceThreshold(song: Song, positionMs: Long, durationMs: Long?) {
        if (!isResonanceScrobbling()) return
        if (resonanceAlreadyCounted(listenBrainzStartMs)) return
        resonanceThresholdJob?.cancel()
        val thresholdMs =
            ResonanceManager.thresholdMs(
                durationMs ?: 0L,
                AppSettings.resonanceThresholdPercent.value,
            )
        if (thresholdMs < 0) {
            // Duration not known yet (the stream is still resolving): look
            // again shortly rather than giving up on the threshold for this
            // track. Any track change cancels this retry outright.
            resonanceThresholdJob =
                scope.launch {
                    delay(RESONANCE_THRESHOLD_RETRY_MS)
                    val current = player?.currentMediaItem?.toSong() ?: return@launch
                    if (current.videoId != song.videoId) return@launch
                    scheduleResonanceThreshold(
                        current,
                        player?.currentPosition ?: 0L,
                        player?.duration?.takeIf { it > 0 },
                    )
                }
            return
        }
        val remaining = thresholdMs - positionMs.coerceAtLeast(0L)
        if (remaining <= 0) {
            fireResonanceThreshold(song)
            return
        }
        resonanceThresholdJob =
            scope.launch {
                delay(remaining)
                // A pause means the position never advanced, so re-check
                // rather than firing on wall-clock time.
                val current = player?.currentMediaItem?.toSong()
                val pos = player?.currentPosition ?: 0L
                if (current?.videoId == song.videoId && pos >= thresholdMs) {
                    fireResonanceThreshold(song)
                } else if (current?.videoId == song.videoId) {
                    scheduleResonanceThreshold(song, pos, player?.duration?.takeIf { it > 0 })
                }
            }
    }

    private fun fireResonanceThreshold(song: Song) {
        val startMs = listenBrainzStartMs
        if (startMs <= 0L || resonanceAlreadyCounted(startMs)) return
        resonanceCountedStartMs = startMs
        submitResonanceFinished(song, startMs, listenBrainzDurationMs)
    }

    private fun isResonanceScrobbling(): Boolean =
        AppSettings.scrobblingAvailable &&
            AppSettings.resonanceEnabled.value &&
            ResonanceManager.isConfigured(
                AppSettings.resonanceServer.value,
                AppSettings.resonanceUsername.value,
                AppSettings.resonanceApiKey.value,
            )

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaSession

    /**
     * Called by Android when the user swipes this app's task away from the
     * recent apps screen.
     *
     * When [AppSettings.stopOnTaskRemoved] is on we stop the player and let the
     * service die naturally; otherwise we leave it running in the background so
     * music continues past the swipe, which is the default Android behaviour for
     * a foreground-service-backed media session.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (AppSettings.stopOnTaskRemoved.value) {
            crossfade?.cancelAutoMixVisual()
            // A receiver left playing with nothing on the phone to drive it
            // would run out its few queued tracks and stop on its own anyway;
            // better to say so now than leave the TV on a casting screen.
            if (castPlayback.active) CastController.disconnect(resumeHere = false)
            // Both, or a swipe-away mid-crossfade leaves the outgoing track
            // playing on its own out of a service that is on its way out.
            eachPlayer { it.stop() }
            stopSelf()
        }
    }


    override fun onDestroy() {
        PlaybackActivity.stopped()
        com.music.bitchord.lockscreen.LockScreenLyrics.detach(this)
        headphoneResume.detach()
        runCatching { unregisterReceiver(screenStateReceiver) }
        runCatching { unregisterReceiver(carConnectionReceiver) }
        crossfade?.cancelAutoMixVisual()
        invalidateQueueUndo()
        queueUndoRestoreBatch = null
        queueUndoMutationSettled = null
        WearBridge.attachStreams(null)
        WearBridge.releaseSpeaker()
        com.music.bitchord.connect.LanConnect.releaseSpeaker()
        // Let go of the receiver's player but leave its session alone: a
        // service that idles out while casting is not the listener choosing to
        // stop, and the next one picks the session up where it was.
        CastController.detach(castPlayback)
        castPlayback.release()
        closeAudioEffectSession()
        bluetoothTracker.stop()
        audioManager?.unregisterAudioDeviceCallback(outputDeviceCallback)
        partySync?.stop()
        partySync = null
        player?.let {
            saveQueueSnapshot(it)
            savePlaybackState(it)
        }
        // And to leave the widgets showing a play button. Nothing else reports a
        // swipe-away, so a widget left on the home screen would sit there with a
        // pause glyph on a service that no longer exists.
        publishWidgetState(playing = false)
        lyricsTickerJob?.cancel()
        lyricsTickerJob = null
        serviceLyricsJob?.cancel()
        serviceLyricsJob = null
        translationAheadJob?.cancel()
        translationAheadJob = null
        currentTranslationAheadJob?.cancel()
        currentTranslationAheadJob = null
        cancelNextPrep()
        // The deadline lives on a process-wide object. Left behind, a service
        // that is restarted in the same process inherits it and pauses the new
        // playback as soon as the old deadline passes.
        SleepTimer.cancel()
        serviceLyrics = null
        skipSegmentsJob?.cancel()
        skipSegmentsJob = null
        cancelSkipSegmentMessages()
        cancelPrefetch()
        smartBufferJob?.cancel()
        smartBufferJob = null
        smartBufferFor = null
        smartBufferUri = null
        trackAnalyzer.release()
        loudnessRetryJob?.cancel()
        // The YouTube Music history entry for whatever was playing, closed out
        // on the same terms as the ListenBrainz submit below: a swipe-away never
        // fires STATE_ENDED, and the tracker's own scope outlives this service,
        // so the ping still goes out after the service scope is cancelled.
        PlaybackTracker.onPlaybackFinished()
        // Also the last chance to close out the track that was playing — a
        // swipe-away or stop never fires STATE_ENDED, so the session would
        // otherwise end with an un-scrobbled song. This must not ride on the
        // service scope: it is cancelled a few lines down, and the request
        // should still reach ListenBrainz.
        val lastSong = listenBrainzSong
        if (lastSong != null && listenBrainzStartMs > 0L &&
            PrivateListening.allowsLastChanceScrobble(AppSettings.privateListening.value)
        ) {
            val lbEnabled =
                AppSettings.scrobblingAvailable && AppSettings.listenBrainzEnabled.value
            val lbToken = AppSettings.listenBrainzToken.value
            if (lbEnabled && lbToken.isNotBlank()) {
                val lastStart = listenBrainzStartMs
                val lastDuration = player?.duration?.takeIf { it > 0 }
                CoroutineScope(Dispatchers.IO).launch {
                    ScrobbleRetry.submitListenBrainz(
                        song = lastSong,
                        startMs = lastStart,
                        endMs = System.currentTimeMillis(),
                        durationMs = lastDuration,
                        primaryArtistOnly = AppSettings.listenBrainzPrimaryArtistOnly.value,
                    )
                }
            }
            if (AppSettings.scrobblingAvailable && AppSettings.resonanceEnabled.value &&
                ResonanceManager.isConfigured(
                    AppSettings.resonanceServer.value,
                    AppSettings.resonanceUsername.value,
                    AppSettings.resonanceApiKey.value,
                ) &&
                !resonanceAlreadyCounted(listenBrainzStartMs) &&
                (player?.currentPosition ?: 0L) >= ResonanceManager.thresholdMs(
                    player?.duration?.takeIf { it > 0 } ?: 0L,
                    AppSettings.resonanceThresholdPercent.value,
                )
            ) {
                // Only a play that reached its threshold counts, as everywhere
                // else; one already counted there is not sent a second time.
                val lastStart = listenBrainzStartMs
                val lastDuration = player?.duration?.takeIf { it > 0 }
                CoroutineScope(Dispatchers.IO).launch {
                    ScrobbleRetry.submitResonance(
                        song = lastSong,
                        startMs = lastStart,
                        endMs = System.currentTimeMillis(),
                        durationMs = lastDuration,
                        primaryArtistOnly = AppSettings.resonancePrimaryArtistOnly.value,
                    )
                }
            }
        }
        scrobbleManager?.destroy()
        scrobbleManager = null
        resonanceThresholdJob?.cancel()
        resonanceThresholdJob = null
        // Last chance to get the current track's minutes onto disk: the scope is
        // cancelled a few lines down and the sampler goes with it. The sampler
        // thread is drained first so the final tick and this stop arrive in
        // order, then it is closed.
        progressWork.shutdown()
        runCatching { progressWork.awaitTermination(2, TimeUnit.SECONDS) }
        // The restore point, last and synchronous: what was queued above has
        // drained, so nothing older can land on top of this. Only the queue
        // and its position — the rest of the teardown does not depend on it.
        player?.let(::saveQueueSnapshotNow)
        ListeningRecorder.onStopped()
        // And the taste file: a backgrounded app writes on ProcessLifecycle
        // ON_STOP, but a service stopped while still in the foreground has no
        // such callback.
        TasteSignals.flush()
        // Discord, on the same terms as the ListenBrainz submit above: the
        // service scope is cancelled a few lines down, and a presence left up
        // would advertise a track that stopped when the process did — until
        // Discord noticed the socket had gone, which can take minutes.
        discordRpc?.let { rpc ->
            discordRpc = null
            val wasUp = discordPresenceUp
            discordPresenceUp = false
            CoroutineScope(Dispatchers.IO).launch {
                withTimeoutOrNull(DISCORD_TEARDOWN_TIMEOUT_MS) {
                    if (wasUp) runCatching { rpc.close() }
                }
                runCatching { rpc.closeRPC() }
            }
        }
        cancelLateHandover("service stopped") // [KO] late-swap: the line; scope.cancel stops it anyway
        scope.cancel()
        QueueShuffle.isCrossfadeTransitioning = null
        crossfade?.release()
        crossfade = null
        mediaSession?.release()
        mediaSession = null
        if (StableSessionPlayer.running === sessionFacade) StableSessionPlayer.running = null
        player?.removeListener(playbackListener)
        player?.removeAnalyticsListener(formatListener)
        player?.release()
        player = null
        // Released too, and not conditionally: mid-crossfade it is holding a
        // decoder and an open audio track of its own, and the service going away
        // is not a reason to leave either behind.
        spare?.release()
        spare = null
        DecoderMonitor.clear()
        // Every player has now closed its data sources (and released any
        // handover reader pins), so retiring the copy directory cannot unlink
        // a file anything is reading.
        manifestTracked.clear()
        SmartTrackBuffer.release()
        AudioOutputStatus.reset()
        NerdStats.forgetLastSession()
        localBitrateCache.clear()
        measuredBitrateCache.clear()
        super.onDestroy()
    }

    private fun scheduleTranslationAhead() =
        koScheduleTranslationAhead() // [KO] translation-ahead

    private fun scheduleCurrentTranslationAhead(song: Song) =
        koScheduleCurrentTranslationAhead(song) // [KO] translation-ahead

    private fun scheduleDownloadHealthCheck(song: Song?, player: ExoPlayer) =
        koScheduleDownloadHealthCheck(song, player) // [KO] download-health

    internal fun loadLyricsForCurrentTrack() {
        scheduleTranslationAhead()
        val currentSong = player?.currentMediaItem?.toSong() ?: run {
            serviceLyricsJob?.cancel() // [KO] U3: the last track's job follows its sheet until cancelled
            serviceLyrics = null
            com.music.bitchord.lockscreen.NowPlayingLyrics.publish(null, null)
            stopLyricsTicker()
            return
        }
        scheduleCurrentTranslationAhead(currentSong)


        if (!AppSettings.syncedLyrics.value) {
            serviceLyricsJob?.cancel() // [KO] U3
            serviceLyrics = null
            com.music.bitchord.lockscreen.NowPlayingLyrics.publish(null, null)
            stopLyricsTicker()
            return
        }

        // The old track's lines must not be read against the new playhead while
        // the lookup is in flight; the ticker would advance into the wrong
        // song's lyrics until publish() replaces them. The next-song bundle
        // already has this track's lines and correction, so they go up on the
        // first frame instead of after the lookup — only while its lyrics
        // switch is on; off, this frame waits for the ordinary lookup.
        val coverQuery = com.music.bitchord.data.cover.CoverTitles.lyricsQuery(currentSong)
        val preparedAudioSource = if (coverQuery.isVideo) {
            null
        } else {
            com.music.bitchord.playback.smart.LyricsTiming
                .audioSourceKey(currentSong.videoId, currentSong.localUri != null)
        }
        val prepared = if (SyncSafetyPolicy.firstFrameCacheAllowed(AppSettings.syncSafetySwitches)) {
            NextPrepCache.get(
                currentSong.videoId,
                localFile = currentSong.localUri != null,
                isVideo = coverQuery.isVideo,
                lyricsSettings = NextPrepCache.settingsKey(
                    sources = AppSettings.lyricsSources.value,
                    order = AppSettings.lyricsSourceOrder.value,
                    prioritizeSyllableSync = AppSettings.prioritizeSyllableSync.value,
                    syncedLyrics = AppSettings.syncedLyrics.value,
                    nextPrepEnabled = AppSettings.syncSafetyNextPrep.value,
                ),
                audioSource = preparedAudioSource,
                substituted = !coverQuery.isVideo && StreamChoice.isSubstitute(currentSong.videoId),
            )
        } else {
            null
        }
        TrackLog.d("BitChord", "next-prep used: ${currentSong.videoId} where=service hit=${prepared != null}", about = currentSong.videoId)
        if (prepared != null) {
            serviceLyrics = prepared.shown
            serviceLyricsFor = currentSong.videoId
            com.music.bitchord.lockscreen.NowPlayingLyrics.publish(
                currentSong.videoId,
                prepared.shown,
            )
            if (player?.isPlaying == true) startLyricsTicker()
        } else {
            serviceLyrics = null
        }
        lastPublishedSubtitle = null

        // The catalogue's length stands in until the player has its own, as it
        // does for the lyrics screen: the same length finds the same lines, and
        // the lyrics memo can then answer both.
        val trackDurationMs = (player?.duration ?: 0L).takeIf { it > 0 }
            ?: currentSong.durationMillis().coerceAtLeast(0L)

        serviceLyricsJob?.cancel()
        // [KO] U3: here, on the track change itself, not in the job: a late job must not drop the next track's choice.
        com.music.bitchord.ko.KoLockSheet.forgetOtherThan(currentSong.videoId)
        serviceLyricsJob = scope.launch(Dispatchers.IO) {
            val localUri = currentSong.localUri
            var lines: List<LyricLine>? = null
            var foundSource: com.music.bitchord.data.lyrics.LyricsSource? = null
            var fromFile = false
            var recheckOverride = false
            // A per-song override outranks both the file's own tags/sidecar and
            // every provider, and is what a re-check writes instead of touching
            // the audio file. See LyricsOverrideFile.
            val override = LyricsOverrideStore.read(this@PlaybackService, currentSong.videoId)
                ?.takeUnless { com.music.bitchord.ko.KoSavedLyrics.rejectedCopy(currentSong.videoId, it) } // [KO] LYR7-A
            suspend fun readSaved() {
                if (override != null) {
                    lines = override.lines
                    foundSource = override.source
                    fromFile = localUri != null
                    recheckOverride = override.kind ==
                        com.music.bitchord.data.lyrics.LyricsOverrideFile.Kind.RECHECK
                } else if (localUri != null) {
                    EmbeddedLyrics.withSource(this@PlaybackService, localUri)?.let { file ->
                        // The file's plain words don't end the lookup: a source may have
                        // them synced, which is all a lock-screen line can follow.
                        if (!EmbeddedLyrics.isSynced(file.lines)) return@let
                        lines = file.lines
                        foundSource = file.source
                        fromFile = true
                        // The lyrics screen re-checks a file's own sheet whatever its header says.
                        recheckOverride = true
                    }
                }
            }
            // [KO] LYR6: online a downloaded song asks the providers first, as the lyrics screen does; the listener's own pick stays first.
            val savedLast = com.music.bitchord.ko.KoSavedLyrics.savedLast(
                override?.kind, localUri != null, com.music.bitchord.ko.KoNetworkPolicy.isOffline(this@PlaybackService))
            if (!savedLast) readSaved()
            if (lines == null) {
                val found = LyricsRepository.lyrics(
                    videoId = currentSong.videoId,
                    title = coverQuery.title,
                    artist = coverQuery.artist,
                    durationMs = trackDurationMs,
                    album = currentSong.albumName,
                    sources = AppSettings.lyricsSources.value,
                    order = AppSettings.lyricsSourceOrder.value,
                    prioritizeSyllableSync = AppSettings.prioritizeSyllableSync.value,
                    isVideo = coverQuery.isVideo,
                    alternatives = coverQuery.alternatives,
                    artistKnown = coverQuery.artistKnown,
                    artistAliases = coverQuery.artistAliases,
                    transcribe = localUri == null,
                )
                lines = found?.lines
                foundSource = found?.source
            }
            if (lines == null && savedLast) readSaved() // [KO] LYR6: every provider missed
            // The same timing the lyrics screen applies — see LyricsTiming —
            // and again whenever it changes for this video (a measurement
            // landing, the AI button), for as long as this track is current.
            // [KO] U3: the timing rules (timed / timeable / recordTimed) moved to KoLockSheet.Sheet
            // unchanged, so a sheet the lyrics screen chooses later gets the same ones.
            val first = com.music.bitchord.ko.KoLockSheet.Sheet(lines, foundSource, fromFile, recheckOverride, coverQuery.isVideo)
            suspend fun publish(sheet: com.music.bitchord.ko.KoLockSheet.Sheet) {
                val raw = sheet.raw // [KO] U3
                val timed = sheet.timed
                val timeable = sheet.timeable
                val recordTimed = sheet.recordTimed
                val timing = if (timed && raw != null) { // [KO] N4: kept for the track summary below
                    com.music.bitchord.playback.smart.LyricsTiming
                        .timing(
                            this@PlaybackService,
                            currentSong.videoId,
                            raw,
                            baseAllowed = timeable,
                            measuredAllowed = recordTimed,
                            deniedBy = "file-own-timing@player",
                            // [KO] As the lyrics screen and next-prep pass it: a heard sheet is not re-placed on its own words.
                            ownTranscript = sheet.source == com.music.bitchord.data.lyrics.LyricsSource.GEMINI_TRANSCRIPT,
                            isVideo = coverQuery.isVideo,
                            audioSource = if (coverQuery.isVideo) {
                                null
                            } else {
                                com.music.bitchord.playback.smart.LyricsTiming
                                    .audioSourceKey(currentSong.videoId, currentSong.localUri != null)
                            },
                        )
                } else {
                    null
                }
                val shown = if (timing != null && raw != null) com.music.bitchord.playback.smart.LyricsTiming.apply(raw, timing) else raw
                // [KO] N4: a background play has no lyrics screen; say what this load found and applied.
                NextPrepLog.summaryFacts(sheet.source, raw?.any { it.text.isNotBlank() } == true, timing)?.let { TrackDiagnostics.notePreparedLyrics(currentSong.videoId, it) }
                withContext(Dispatchers.Main) {
                    serviceLyrics = shown
                    serviceLyricsFor = currentSong.videoId
                    com.music.bitchord.lockscreen.NowPlayingLyrics.publish(currentSong.videoId, shown)
                    if (player?.isPlaying == true) {
                        // The ticker may have started before the lines existed,
                        // and a re-timing changes where the next boundary is.
                        startLyricsTicker()
                    } else {
                        // Paused too: a track chosen while paused shows its own first line now, not on Play.
                        updateLyricSubtitle()
                    }
                }
            }
            publish(first)
            // [KO] U3: a timing change re-times the sheet showing (timed only, as before); the
            // lyrics screen's sheet for this video replaces it. Events only, until the next track.
            com.music.bitchord.ko.KoLockSheet.follow(currentSong.videoId, coverQuery.isVideo, first) { publish(it) }
        }
    }

    /**
     * Keeps the MediaSession subtitle on the current lyric line — the one the
     * lock screen, a car and a Bluetooth display read.
     *
     * One wake-up per line, not a poll. The delay is computed from the playhead,
     * the line list and the playback rate (see [LyricSubtitleScheduler]); a
     * seek, a pause, a speed change or a track change cancels and re-arms it,
     * so nothing wakes between two boundaries.
     *
     * With the screen off there is no lyric consumer in the foreground, and the
     * lock-screen lyrics activity draws from [com.music.bitchord.lockscreen.NowPlayingLyrics]
     * rather than from this subtitle. In that case the ticker is left off
     * unless the lock-screen feature is on or another controller (car, cast
     * display) is attached; [screenStateReceiver] re-arms it when the screen
     * comes back.
     */
    private fun startLyricsTicker() {
        lyricsTickerJob?.cancel()
        lyricsTickerJob = null
        val exoPlayer = player ?: return
        if (!exoPlayer.isPlaying) return
        if (!lyricMetadataWanted()) return
        lyricsTickerJob = scope.launch(Dispatchers.Main) {
            updateLyricSubtitle()
            while (isActive) {
                val activePlayer = player ?: break
                if (!activePlayer.isPlaying || !lyricMetadataWanted()) break
                val lines = serviceLyrics ?: break
                val nextDelay = LyricSubtitleScheduler.delayUntilNextLine(
                    lineStartsMs = lines.map { it.timeMs },
                    positionMs = activePlayer.currentPosition,
                    speed = activePlayer.playbackParameters.speed,
                ) ?: break
                delay(nextDelay)
                if (!isActive) break
                updateLyricSubtitle()
            }
        }
    }

    /**
     * Whether a subtitle update has anywhere to go.
     *
     * Synced lyrics off means no line subtitle by definition. Otherwise the app
     * being interactive, the lock-screen lyrics feature, or a controller other
     * than this app is what would show it. The last check is what keeps a car
     * connected with the screen off working; without any of the three the
     * ticker stays off and the per-line wake-ups stop.
     */
    private fun lyricMetadataWanted(): Boolean {
        if (!AppSettings.syncedLyrics.value) return false
        if (AppSettings.lockScreenLyrics.value) return true
        val interactive = getSystemService(PowerManager::class.java)?.isInteractive != false
        if (interactive) return true
        return mediaSession?.connectedControllers
            ?.any { it.packageName != packageName && it.showsMediaMetadata() } == true
    }

    private fun stopLyricsTicker() {
        lyricsTickerJob?.cancel()
        lyricsTickerJob = null
        updateLyricSubtitle()
    }

    private fun loadSkipSegmentsForCurrentTrack() =
        koLoadSkipSegmentsForCurrentTrack() // [KO] skip-segments

    private fun scheduleSkipSegmentMessages() =
        koScheduleSkipSegmentMessages() // [KO] skip-segments

    private fun cancelSkipSegmentMessages() =
        koCancelSkipSegmentMessages() // [KO] skip-segments

    private fun refreshSkipSegmentsForSettings() =
        koRefreshSkipSegmentsForSettings() // [KO] skip-segments

    private fun checkSkipSegments() =
        koCheckSkipSegments() // [KO] skip-segments

    private fun updateLyricSubtitle() {
        val exoPlayer = player ?: return
        val currentSong = exoPlayer.currentMediaItem?.toSong() ?: return
        val lines = serviceLyrics?.takeIf { serviceLyricsFor == currentSong.videoId }
        // [KO] There is no loop mix any more, so the playhead is the player's own.
        val pos = exoPlayer.currentPosition
        // Not while a car is connected. Each line is a fresh now-playing update, every
        // couple of seconds, and Android Auto redraws Now Playing and its queue on each
        // one: a driver scrolling the queue was thrown back to the top. Lyrics streaming
        // on a car screen is the distraction its guidelines ask apps to avoid anyway.
        // The lock screen and notification read the same session, so they show the artist
        // too while a car is connected, and the lyric line again once it's gone.
        val subtitleText = if (!inCar && lines != null && lines.isNotEmpty() && AppSettings.syncedLyrics.value) {
            val idx = lines.indexOfLast { it.timeMs <= pos }
            val currentLine = lines.getOrNull(idx)
            if (currentLine != null && !currentLine.isGap && currentLine.text.isNotBlank()) {
                "♪ ${currentLine.text}"
            } else {
                currentSong.artist
            }
        } else {
            currentSong.artist
        }

        val wanted = MediaMetadata.Builder()
            .setTitle(currentSong.playbackSource)
            .setSubtitle(subtitleText)
            .build()
        // Also when the deck holds something else: each ExoPlayer deck keeps its own playlist
        // metadata, so a crossfade, a Revert or an output rebuild hands the session a stale
        // queue title even when the subtitle (in a car, the artist) hasn't moved.
        if (subtitleText != lastPublishedSubtitle || exoPlayer.playlistMetadata != wanted) {
            lastPublishedSubtitle = subtitleText
            // The playlist metadata is only the trigger here: changing it makes the
            // session re-read SessionPlayer.getMediaMetadata, which carries the line.
            // It is also the queue's title in Android Auto, so it holds the queue's
            // source (Quick picks, the playlist's name), not the track: copying the
            // track's metadata in made the car's queue header read the song title.
            // No artwork at all: re-stating one on every tick once made media3 treat
            // the cover as changed that often and crash ("cannot use a recycled
            // source in createBitmap"); a field that is never set never changes.
            exoPlayer.playlistMetadata = wanted
        }
    }

    /**
     * What the MediaSession, and so every control surface, actually talks to.
     *
     * Two behaviours are grafted onto the player here rather than left to
     * ExoPlayer's defaults:
     *
     * **Back restarts the track.** ExoPlayer already implements
     * restart-then-skip in [Player.seekToPrevious], gated on
     * `maxSeekToPreviousPosition`. External surfaces don't use it:
     * [DefaultMediaNotificationProvider] binds its previous button to
     * `COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM`, which skips unconditionally. So
     * that command is redirected rather than left to behave differently
     * depending on which back button was pressed.
     *
     * **A skip cancels the crossfade.** Blending is for a track running out,
     * not for one being changed: told to move on, the listener wants the song
     * they were on to stop, not to keep playing over the one they asked for.
     * So every skip tells [CrossfadeController] to drop whatever is in flight
     * and then moves the queue plainly.
     *
     * Transport command availability follows the underlying player. The one
     * consequence is the first track of a queue, where ExoPlayer withholds
     * `COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM` for want of a previous item: back
     * stays inert on those surfaces, exactly as it already was. In the app it
     * restarts, since that path asks for `COMMAND_SEEK_TO_PREVIOUS`.
     */
    private class SessionPlayer(
        player: Player,
        private val crossfade: CrossfadeController,
        private val context: Context,
        /**
         * Reports that what just came through here was the *user's* doing.
         *
         * This wrapper is the door every external surface knocks on — the
         * app, the notification, a headset button, Android Auto — while the
         * service's own programmatic moves go straight to the ExoPlayer
         * underneath it. That asymmetry is the whole reason a party can tell
         * a listener's action from its own corrections. See [PartySync].
         */
        private val onUserIntent: () -> Unit,
        /** The listener moved to another row through this surface — see [ListenerMoves]. */
        private val onListenerMove: () -> Unit,
        /**
         * The listener replaced the queue through this surface. Music-only's
         * memory of which songs it already refused belongs to the old queue —
         * see [com.music.bitchord.playback.SongVersionController.resetSkippedOfficialMv].
         */
        private val onQueueReplaced: () -> Unit,
        /** Reports whether playback was just started (true) or paused (false) by the user. */
        private val onManualPlaybackState: (Boolean) -> Unit = {},
        /** @see PartySync.shouldDeferPlay */
        private val deferPlayToParty: () -> Boolean,
        /** @see PartySync.onLockedTransport */
        private val lockedTransport: (Boolean) -> Boolean,
        /** Cast or the watch, whichever is the speaker — its clock is what this reports. */
        private val cast: RemoteSpeaker,
        private val onQueueUndoRouteChanged: () -> Unit,
        /** Flips the app's own shuffle — the queue edit in [QueueShuffle]. */
        private val onShuffleRequest: () -> Unit,
        /** [KO] The receiver started, stopped or changed: the remote listening sampler follows it. */
        private val onRemotePlayback: () -> Unit,
        /** A locked listener's action was refused here; tell them why. */
        private val onLockedRefusal: () -> Unit,
        private val getSubtitle: () -> String?,
        /** The listener moved off the current track through this surface — see [noteTasteSkip]. */
        private val onUserAdvance: (Player) -> Unit,
        /** Upcoming rows the listener removed, so a bounded context forgets them too. */
        private val onBoundedRowsRemoved: (List<MediaItem>) -> Unit,
        /** The listener changed the upcoming order, so a bounded context follows it. */
        private val onBoundedRowsMoved: () -> Unit,
    ) : ForwardingPlayer(player), CastSink {

        // The listeners registered through this wrapper, kept so the receiver's
        // changes can be announced to them. The phone's own player never
        // announces them — it is paused, and as far as it knows nothing is
        // happening.
        private val listeners = CopyOnWriteArraySet<Player.Listener>()
        private var reportedPlayWhenReady = false
        private var reportedPlaybackState = Player.STATE_IDLE
        private var reportedIsPlaying = false

        init {
            cast.sink = this
        }

        private companion object {
            val CAST_DEVICE: DeviceInfo = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
                .setMinVolume(0)
                .setMaxVolume(100)
                .build()

            /** A hardware key press, as a share of the receiver's range. */
            const val VOLUME_STEP = 0.05f

            /**
             * A DAC on direct USB output, whose volume is its own hardware
             * attenuator: remote, as far as Android's volume keys are
             * concerned, since the music stream no longer reaches it.
             */
            val DAC_DEVICE: DeviceInfo = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
                .setMinVolume(0)
                .setMaxVolume(100)
                .build()

            val DEVICE_VOLUME_COMMANDS = intArrayOf(
                Player.COMMAND_GET_DEVICE_VOLUME,
                Player.COMMAND_SET_DEVICE_VOLUME,
                Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
                Player.COMMAND_ADJUST_DEVICE_VOLUME,
                Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS,
            )
        }

        /** The DAC's own volume stands in for the device's, unless a receiver is the speaker. */
        private val dac: Boolean get() = !cast.active && DacVolume.level.value != null

        private fun dacVolume(): Int = ((DacVolume.level.value ?: 0f) * 100).roundToInt()

        // Media3 creates a fixed-volume provider for remote routes without
        // adjustment commands, even when the player implements the setters.
        private val hasRemoteVolume: Boolean get() = cast.active || dac

        override fun getAvailableCommands(): Player.Commands =
            if (hasRemoteVolume) super.getAvailableCommands().buildUpon().addAll(*DEVICE_VOLUME_COMMANDS).build()
            else super.getAvailableCommands()

        override fun isCommandAvailable(command: Int): Boolean =
            (hasRemoteVolume && command in DEVICE_VOLUME_COMMANDS) || super.isCommandAvailable(command)

        /**
         * The DAC volume came or went ([routeChanged]), or moved. Told by the
         * service, since this wrapper is replaced at every handoff.
         */
        fun onDacVolumeChanged(routeChanged: Boolean) {
            if (cast.active) return
            if (routeChanged) {
                onRemoteRouteChanged()
            } else {
                onRemoteVolumeChanged()
            }
        }

        override fun addListener(listener: Player.Listener) {
            listeners += listener
            super.addListener(listener)
        }

        override fun removeListener(listener: Player.Listener) {
            listeners -= listener
            super.removeListener(listener)
        }

        // While a receiver is the speaker the phone's player is paused and its
        // clock is stale, so everything that describes playback is the
        // receiver's. The queue, the metadata and the commands stay the
        // phone's.
        override fun getPlayWhenReady() = if (cast.active) cast.playWhenReady else super.getPlayWhenReady()

        override fun isPlaying() = if (cast.active) cast.isPlaying else super.isPlaying()

        override fun getPlaybackState() = if (cast.active) cast.playbackState else super.getPlaybackState()

        override fun getCurrentPosition() =
            if (cast.active) cast.positionMs else super.getCurrentPosition()

        override fun getContentPosition() =
            if (cast.active) cast.positionMs else super.getContentPosition()

        override fun getBufferedPosition() = if (cast.active) cast.positionMs else super.getBufferedPosition()

        override fun getContentBufferedPosition() =
            if (cast.active) cast.positionMs else super.getContentBufferedPosition()

        override fun getDuration(): Long =
            if (cast.active && cast.durationMs != C.TIME_UNSET) cast.durationMs else super.getDuration()

        override fun getContentDuration(): Long =
            if (cast.active && cast.durationMs != C.TIME_UNSET) cast.durationMs else super.getContentDuration()

        // The receiver is a remote output with a volume of its own, which is
        // what makes the hardware keys move it instead of the phone's.
        override fun getDeviceInfo(): DeviceInfo = when {
            cast.active -> CAST_DEVICE
            dac -> DAC_DEVICE
            else -> super.getDeviceInfo()
        }

        override fun getDeviceVolume(): Int = when {
            cast.active -> cast.deviceVolume
            dac -> dacVolume()
            else -> super.getDeviceVolume()
        }

        override fun isDeviceMuted(): Boolean = if (cast.active || dac) false else super.isDeviceMuted()

        override fun setDeviceVolume(volume: Int, flags: Int) {
            when {
                cast.active -> cast.setVolume(volume / 100f)
                dac -> DacVolume.set(volume / 100f)
                else -> super.setDeviceVolume(volume, flags)
            }
        }

        @Suppress("DEPRECATION")
        override fun setDeviceVolume(volume: Int) {
            when {
                cast.active -> cast.setVolume(volume / 100f)
                dac -> DacVolume.set(volume / 100f)
                else -> super.setDeviceVolume(volume)
            }
        }

        override fun increaseDeviceVolume(flags: Int) {
            when {
                cast.active -> nudgeReceiverVolume(+VOLUME_STEP)
                dac -> DacVolume.step(+1)
                else -> super.increaseDeviceVolume(flags)
            }
        }

        @Suppress("DEPRECATION")
        override fun increaseDeviceVolume() {
            when {
                cast.active -> nudgeReceiverVolume(+VOLUME_STEP)
                dac -> DacVolume.step(+1)
                else -> super.increaseDeviceVolume()
            }
        }

        override fun decreaseDeviceVolume(flags: Int) {
            when {
                cast.active -> nudgeReceiverVolume(-VOLUME_STEP)
                dac -> DacVolume.step(-1)
                else -> super.decreaseDeviceVolume(flags)
            }
        }

        @Suppress("DEPRECATION")
        override fun decreaseDeviceVolume() {
            when {
                cast.active -> nudgeReceiverVolume(-VOLUME_STEP)
                dac -> DacVolume.step(-1)
                else -> super.decreaseDeviceVolume()
            }
        }

        override fun setDeviceMuted(muted: Boolean, flags: Int) {
            if (!cast.active && !dac) super.setDeviceMuted(muted, flags)
        }

        @Suppress("DEPRECATION")
        override fun setDeviceMuted(muted: Boolean) {
            if (!cast.active && !dac) super.setDeviceMuted(muted)
        }

        private fun nudgeReceiverVolume(delta: Float) =
            cast.setVolume(cast.deviceVolume / 100f + delta)

        override fun onRemotePlaybackChanged() {
            onRemotePlayback()
            val flags = FlagSet.Builder()
            val playWhenReady = getPlayWhenReady()
            val state = getPlaybackState()
            val playing = isPlaying()
            if (playWhenReady != reportedPlayWhenReady) {
                reportedPlayWhenReady = playWhenReady
                flags.add(Player.EVENT_PLAY_WHEN_READY_CHANGED)
                listeners.forEach {
                    it.onPlayWhenReadyChanged(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
                }
            }
            if (state != reportedPlaybackState) {
                reportedPlaybackState = state
                flags.add(Player.EVENT_PLAYBACK_STATE_CHANGED)
                listeners.forEach { it.onPlaybackStateChanged(state) }
            }
            if (playing != reportedIsPlaying) {
                reportedIsPlaying = playing
                flags.add(Player.EVENT_IS_PLAYING_CHANGED)
                listeners.forEach { it.onIsPlayingChanged(playing) }
            }
            // Always: a controller extrapolates the position from the last one
            // it was given, and has to be re-anchored whenever the receiver
            // has been seeked, stalled or resumed.
            flags.add(Player.EVENT_POSITION_DISCONTINUITY)
            val position = Player.PositionInfo(
                null,
                currentMediaItemIndex,
                currentMediaItem,
                null,
                currentPeriodIndex,
                currentPosition,
                contentPosition,
                C.INDEX_UNSET,
                C.INDEX_UNSET,
            )
            listeners.forEach {
                it.onPositionDiscontinuity(position, position, Player.DISCONTINUITY_REASON_INTERNAL)
            }
            val events = Player.Events(flags.build())
            listeners.forEach { it.onEvents(this, events) }
        }

        override fun onRemoteRouteChanged() {
            onRemotePlayback() // [KO] a watch hand-back says only this
            onQueueUndoRouteChanged()
            // Publish capabilities before Media3 rebuilds the volume provider.
            val commands = availableCommands
            listeners.forEach { it.onAvailableCommandsChanged(commands) }
            val info = getDeviceInfo()
            listeners.forEach { it.onDeviceInfoChanged(info) }
            val events = Player.Events(
                FlagSet.Builder()
                    .add(Player.EVENT_AVAILABLE_COMMANDS_CHANGED)
                    .add(Player.EVENT_DEVICE_INFO_CHANGED)
                    .build()
            )
            listeners.forEach { it.onEvents(this, events) }
            onRemoteVolumeChanged()
        }

        override fun onRemoteVolumeChanged() {
            val volume = getDeviceVolume()
            val muted = isDeviceMuted()
            listeners.forEach { it.onDeviceVolumeChanged(volume, muted) }
            val events = Player.Events(FlagSet.Builder().add(Player.EVENT_DEVICE_VOLUME_CHANGED).build())
            listeners.forEach { it.onEvents(this, events) }
        }

        /** Back, on a receiver: restart past the first seconds, else the previous track. */
        private fun castPrevious() {
            if (cast.positionMs > wrappedPlayer.maxSeekToPreviousPosition || !wrappedPlayer.hasPreviousMediaItem()) {
                cast.seekTo(0L)
            } else {
                wrappedPlayer.seekToPreviousMediaItem()
            }
        }

        /**
         * Whether this device is a listener in a party its host has taken
         * control of — see [ListenTogether.State.controlsLocked].
         *
         * Checked here, at the door, rather than only in the app: the
         * notification, a headset button and Android Auto all arrive through
         * this wrapper too, and a listener who can skip the party's track from
         * their lock screen is not restricted at all.
         *
         * What this is not is the enforcement. The server refuses these actions
         * from a listener independently; this is what stops a surface from
         * appearing to work and then being silently overruled.
         */
        private fun locked(): Boolean = ListenTogether.state.value.controlsLocked

        /** [locked], for an action being refused: the surface that asked hears why. */
        private fun refused(): Boolean = locked().also { if (it) onLockedRefusal() }

        /** A locked play while the host has paused does nothing here; say so, as the phone does. */
        private fun explainLockedPlay() {
            if (locked() && !ListenTogether.state.value.playback.isPlaying) onLockedRefusal()
        }

        override fun play() {
            // Locked, this plays only here — the party carries on untouched and
            // this device rejoins it wherever it has got to. See
            // [PartySync.onLockedTransport], which owns that catch-up.
            if (lockedTransport(true)) {
                explainLockedPlay()
                return
            }
            TrackLog.d("BitChord", "cmd: play from ui", about = wrappedPlayer.currentMediaItem?.mediaId)
            onUserIntent()
            onManualPlaybackState(true)
            // Held back only when a party will schedule the start for everyone
            // at once — see [PartySync.shouldDeferPlay], which starts the player
            // itself on the party's instant, and starts it anyway if the party
            // never answers. Outside a party this is an ordinary play().
            if (deferPlayToParty()) return
            if (cast.active) {
                cast.play()
                return
            }
            super.play()
        }

        override fun pause() {
            if (lockedTransport(false)) return
            TrackLog.d("BitChord", "cmd: pause from ui", about = wrappedPlayer.currentMediaItem?.mediaId)
            onAutoMixInterruptingIntent()
            onManualPlaybackState(false)
            if (cast.active) {
                cast.pause()
                return
            }
            super.pause()
        }

        // Not blocked when locked: stopping is this device going quiet, which
        // is the listener's own business, and the lifecycle paths that call it
        // are not asking to move the party.
        override fun stop() {
            crossfade.cancelAutoMixVisual()
            if (locked()) { super.stop(); return }
            TrackLog.d("BitChord", "cmd: stop from ui")
            onUserIntent()
            onManualPlaybackState(false)
            super.stop()
        }

        /**
         * A shuffle button outside the app — a car, a Bluetooth headset,
         * Android Auto, another app's controller — asks for ExoPlayer's own
         * shuffle mode. That mode plays the queue in a hidden random order while
         * the queue and the app's button still show it in order, so it is never
         * passed down: the request becomes the app's shuffle instead, which
         * rearranges the queue itself (see [QueueShuffle]).
         */
        override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
            if (shuffleModeEnabled != QueueShuffle.enabled.value) onShuffleRequest()
        }

        /**
         * The app's shuffle, not ExoPlayer's (always off): what an outside
         * controller draws its button from. Reporting ExoPlayer's left a car
         * showing shuffle off, so its next tap asked for "on" again and shuffle
         * could be turned on from the car but never off.
         */
        override fun getShuffleModeEnabled(): Boolean = QueueShuffle.enabled.value

        /** [QueueShuffle] changed; tell the controllers, which never hear it from ExoPlayer. */
        fun onShuffleChanged(enabled: Boolean) {
            listeners.forEach { it.onShuffleModeEnabledChanged(enabled) }
            val events = Player.Events(FlagSet.Builder().add(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED).build())
            listeners.forEach { it.onEvents(this, events) }
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (lockedTransport(playWhenReady)) {
                if (playWhenReady) explainLockedPlay()
                return
            }
            TrackLog.d(
                "BitChord",
                "cmd: ${if (playWhenReady) "resume" else "pause"} from ui",
                about = wrappedPlayer.currentMediaItem?.mediaId,
            )
            if (playWhenReady) onUserIntent() else onAutoMixInterruptingIntent()
            onManualPlaybackState(playWhenReady)
            if (playWhenReady && deferPlayToParty()) return
            if (cast.active) {
                if (playWhenReady) cast.play() else cast.pause()
                return
            }
            super.setPlayWhenReady(playWhenReady)
        }

        private fun onAutoMixInterruptingIntent() {
            crossfade.cancelAutoMixVisual()
            onUserIntent()
        }

        // The playhead belongs to the party while locked: it goes where the
        // host puts it, and a local seek would only be dragged back by the next
        // reconcile anyway.
        override fun seekTo(positionMs: Long) {
            if (refused()) return
            TrackLog.d(
                "BitChord",
                "cmd: seek ${positionMs}ms from ui",
                about = wrappedPlayer.currentMediaItem?.mediaId,
            )
            onAutoMixInterruptingIntent()
            if (cast.active) {
                cast.seekTo(positionMs)
                return
            }
            super.seekTo(positionMs)
        }

        override fun seekBack() {
            if (refused()) return
            onAutoMixInterruptingIntent()
            if (cast.active) {
                cast.seekTo(cast.positionMs - seekBackIncrement)
                return
            }
            super.seekBack()
        }

        override fun seekForward() {
            if (refused()) return
            onAutoMixInterruptingIntent()
            if (cast.active) {
                cast.seekTo(cast.positionMs + seekForwardIncrement)
                return
            }
            super.seekForward()
        }

        override fun seekToPrevious() {
            if (refused()) return
            val restart = wrappedPlayer.currentPosition > maxSeekToPreviousPosition ||
                !wrappedPlayer.hasPreviousMediaItem()
            TrackLog.d(
                "BitChord",
                "cmd: ${if (restart) "previous-restart" else "previous"} from ui",
                about = wrappedPlayer.currentMediaItem?.mediaId,
            )
            onAutoMixInterruptingIntent()
            if (!restart) onListenerMove()
            if (cast.active) {
                castPrevious()
                return
            }
            super.seekToPrevious()
        }

        override fun seekToDefaultPosition() {
            if (refused()) return
            onAutoMixInterruptingIntent()
            if (cast.active) {
                cast.seekTo(0L)
                return
            }
            super.seekToDefaultPosition()
        }

        override fun seekToDefaultPosition(mediaItemIndex: Int) {
            if (refused()) return
            TrackLog.d(
                "BitChord",
                "cmd: seek-to-item idx=$mediaItemIndex from ui " +
                    "(from ${wrappedPlayer.currentMediaItemIndex}/${wrappedPlayer.mediaItemCount})",
                about = wrappedPlayer.currentMediaItem?.mediaId,
            )
            onAutoMixInterruptingIntent()
            if (mediaItemIndex != wrappedPlayer.currentMediaItemIndex) onListenerMove()
            super.seekToDefaultPosition(mediaItemIndex)
        }

        override fun setMediaItems(mediaItems: List<MediaItem>, resetPosition: Boolean) {
            if (refused()) return
            TrackLog.d(
                "BitChord",
                "queue: set n=${mediaItems.size} at=0 size=${mediaItems.size} " +
                    "videos=${mediaItems.count { it.isVideoRow }} " +
                    "musicOnly=${if (AppSettings.preferMusicOnly.value) "on" else "off"} by=ui",
            )
            onAutoMixInterruptingIntent()
            onListenerMove()
            onQueueReplaced()
            super.setMediaItems(mediaItems, resetPosition)
        }

        override fun setMediaItems(
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ) {
            if (refused()) return
            TrackLog.d(
                "BitChord",
                "queue: set n=${mediaItems.size} at=$startIndex size=${mediaItems.size} " +
                    "videos=${mediaItems.count { it.isVideoRow }} " +
                    "musicOnly=${if (AppSettings.preferMusicOnly.value) "on" else "off"} by=ui",
            )
            onAutoMixInterruptingIntent()
            onListenerMove()
            onQueueReplaced()
            super.setMediaItems(mediaItems, startIndex, startPositionMs)
        }

        // Every other way the running order can change from outside: Play next,
        // Add to queue, removing a row, dragging one. None of these move the
        // playhead, so before they were reported the party's copy of the queue
        // silently went stale and only caught up at the next track change.
        //
        // All refused while locked: the queue is what plays next, so a listener
        // who can reorder it is still choosing the music.
        override fun addMediaItems(index: Int, mediaItems: List<MediaItem>) {
            if (refused()) return
            TrackLog.d(
                "BitChord",
                "queue: add n=${mediaItems.size} at=$index size=${wrappedPlayer.mediaItemCount + mediaItems.size} by=ui",
            )
            onAutoMixInterruptingIntent()
            super.addMediaItems(index, mediaItems)
        }

        override fun addMediaItems(mediaItems: List<MediaItem>) {
            if (refused()) return
            TrackLog.d(
                "BitChord",
                "queue: add n=${mediaItems.size} at=${wrappedPlayer.mediaItemCount} " +
                    "size=${wrappedPlayer.mediaItemCount + mediaItems.size} by=ui",
            )
            onAutoMixInterruptingIntent()
            super.addMediaItems(mediaItems)
        }

        override fun removeMediaItem(index: Int) {
            if (refused()) return
            TrackLog.d(
                "BitChord",
                "queue: remove n=1 at=$index size=${(wrappedPlayer.mediaItemCount - 1).coerceAtLeast(0)} by=ui",
            )
            val valid = index in 0 until wrappedPlayer.mediaItemCount
            val currentIndex = wrappedPlayer.currentMediaItemIndex
            val removed = if (valid && index > currentIndex) {
                listOf(wrappedPlayer.getMediaItemAt(index))
            } else {
                emptyList()
            }
            // Deleting the playing row is different: the row cannot leave the
            // logical window until the player has moved off it, and the same
            // canonical track may already be materialised in the next repeat
            // cycle. Report it after the removal so the bounded handler can
            // park the exclusion and drop that already-built duplicate too.
            val removesCurrent = valid && index == currentIndex
            val removedCurrent = if (removesCurrent) {
                listOf(wrappedPlayer.getMediaItemAt(index))
            } else {
                emptyList()
            }
            onAutoMixInterruptingIntent()
            super.removeMediaItem(index)
            onBoundedRowsRemoved(removedCurrent + removed)
        }

        override fun removeMediaItems(fromIndex: Int, toIndex: Int) {
            if (refused()) return
            val n = (toIndex - fromIndex).coerceAtLeast(0)
            TrackLog.d(
                "BitChord",
                "queue: remove n=$n at=$fromIndex " +
                    "size=${(wrappedPlayer.mediaItemCount - n).coerceAtLeast(0)} by=ui",
            )
            val from = fromIndex.coerceIn(0, wrappedPlayer.mediaItemCount)
            val to = toIndex.coerceIn(0, wrappedPlayer.mediaItemCount)
            val currentIndex = wrappedPlayer.currentMediaItemIndex
            // Include the playing row when the range covers it: its exclusion
            // is deferred inside QueueWindow until the successor is current.
            val removesCurrent = currentIndex in from until to
            val removedCurrent = if (removesCurrent) {
                listOf(wrappedPlayer.getMediaItemAt(currentIndex))
            } else {
                emptyList()
            }
            val firstUpcoming = maxOf(from, currentIndex + 1)
            val removedUpcoming = if (to > firstUpcoming) {
                (firstUpcoming until to).map { wrappedPlayer.getMediaItemAt(it) }
            } else {
                emptyList()
            }
            onAutoMixInterruptingIntent()
            super.removeMediaItems(fromIndex, toIndex)
            onBoundedRowsRemoved(removedCurrent + removedUpcoming)
        }

        override fun moveMediaItem(currentIndex: Int, newIndex: Int) {
            if (refused()) return
            TrackLog.d(
                "BitChord",
                "queue: move n=1 at=$currentIndex to=$newIndex size=${wrappedPlayer.mediaItemCount} by=ui",
            )
            onAutoMixInterruptingIntent()
            super.moveMediaItem(currentIndex, newIndex)
            onBoundedRowsMoved()
        }

        override fun moveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) {
            if (refused()) return
            TrackLog.d(
                "BitChord",
                "queue: move n=${(toIndex - fromIndex).coerceAtLeast(0)} at=$fromIndex to=$newIndex " +
                    "size=${wrappedPlayer.mediaItemCount} by=ui",
            )
            onAutoMixInterruptingIntent()
            super.moveMediaItems(fromIndex, toIndex, newIndex)
            onBoundedRowsMoved()
        }

        override fun replaceMediaItems(
            fromIndex: Int,
            toIndex: Int,
            mediaItems: List<MediaItem>,
        ) {
            if (refused()) return
            TrackLog.d(
                "BitChord",
                "queue: replace n=${mediaItems.size} at=$fromIndex size=${wrappedPlayer.mediaItemCount} by=ui",
            )
            onAutoMixInterruptingIntent()
            super.replaceMediaItems(fromIndex, toIndex, mediaItems)
        }

        override fun clearMediaItems() {
            if (refused()) return
            TrackLog.d("BitChord", "queue: clear n=${wrappedPlayer.mediaItemCount} at=0 size=0 by=ui")
            onAutoMixInterruptingIntent()
            super.clearMediaItems()
        }

        override fun getMediaMetadata(): MediaMetadata {
            val base = wrappedPlayer.mediaMetadata
            // Nothing queued, nothing to caption: the last track's line stays with it.
            val subtitle = getSubtitle()?.takeIf { wrappedPlayer.currentMediaItem != null }
            val withSubtitle = if (!subtitle.isNullOrBlank()) {
                base.buildUpon().setSubtitle(subtitle).build()
            } else {
                base
            }
            // The session is the one place a private sidecar path must not
            // escape: System UI opens this metadata in another process. See
            // [MediaSessionArtwork].
            return MediaSessionArtwork.apply(
                context,
                withSubtitle,
                wrappedPlayer.currentMediaItem?.mediaId,
            )
        }

        override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
            if (refused()) return
            TrackLog.d(
                "BitChord",
                "cmd: jump to idx=$mediaItemIndex at ${positionMs}ms from ui " +
                    "(from ${wrappedPlayer.currentMediaItemIndex}/${wrappedPlayer.mediaItemCount})",
                about = wrappedPlayer.currentMediaItem?.mediaId,
            )
            onUserIntent()
            crossfade.onSkipRequested()
            if (mediaItemIndex !in 0 until wrappedPlayer.mediaItemCount) return
            // The track already on the receiver: a position in it is the
            // receiver's to seek, not the paused phone's.
            if (cast.active && mediaItemIndex == wrappedPlayer.currentMediaItemIndex) {
                cast.seekTo(positionMs)
                return
            }
            if (mediaItemIndex != currentMediaItemIndex) onUserAdvance(this)
            if (mediaItemIndex != wrappedPlayer.currentMediaItemIndex) onListenerMove()
            if (mediaItemIndex <= wrappedPlayer.currentMediaItemIndex) {
                wrappedPlayer.seekTo(mediaItemIndex, positionMs)
                return
            }
            // A direct choice of a later queue row bypasses items between
            // current and target (and an AutoPlay row, even the next one,
            // becomes the new context). The in-app queue tap lands here too (as a
            // controller seek), so the notification, Auto, Wear and the app
            // all follow the one plan in [QueueTimeline.computeJumpOrder] —
            // in particular, bypassed USER_QUEUE rows are re-pinned after the
            // target rather than left behind the playhead, where
            // [QueueCoordinator.consumePlayedUserQueue] would delete them.
            QueueCoordinator.jumpToQueueItem(
                wrappedPlayer,
                mediaItemIndex,
                positionMs = positionMs,
                play = false,
            )
        }

        /**
         * The queue screen's history tap: [QueueCoordinator.replayFromHistory]
         * on the native player, so the moved row keeps its source and metadata.
         * Not a [seekTo] override, which every surface shares and which keeps
         * an earlier index a plain backward seek.
         */
        fun replayFromHistory(index: Int): Boolean {
            if (refused()) return false
            if (index !in 0 until wrappedPlayer.currentMediaItemIndex) return false
            TrackLog.d(
                "BitChord",
                "cmd: replay idx=$index from ui " +
                    "(from ${wrappedPlayer.currentMediaItemIndex}/${wrappedPlayer.mediaItemCount})",
                about = wrappedPlayer.currentMediaItem?.mediaId,
            )
            onUserIntent()
            onUserAdvance(this) // [KO]
            onListenerMove() // [KO]
            crossfade.onSkipRequested()
            return QueueCoordinator.replayFromHistory(wrappedPlayer, index)
        }

        override fun seekToPreviousMediaItem() {
            if (refused()) return
            val restart = !hasPreviousMediaItem() ||
                currentPosition <= maxSeekToPreviousPosition
            TrackLog.d(
                "BitChord",
                "cmd: ${if (restart) "previous-restart" else "previous"} from ui",
                about = wrappedPlayer.currentMediaItem?.mediaId,
            )
            onUserIntent()
            crossfade.onSkipRequested()
            if (cast.active) {
                castPrevious()
                return
            }
            // Back on the first item, or far enough in for Media3 to restart,
            // does not leave the track — so it is not a skip.
            if (hasPreviousMediaItem() && currentPosition <= maxSeekToPreviousPosition) {
                onUserAdvance(this)
                onListenerMove()
            }
            wrappedPlayer.seekToPrevious()
        }

        override fun seekToNextMediaItem() {
            if (refused()) return
            TrackLog.d("BitChord", "cmd: next from ui", about = wrappedPlayer.currentMediaItem?.mediaId)
            onUserIntent()
            crossfade.onSkipRequested()
            onUserAdvance(this)
            onListenerMove()
            wrappedPlayer.seekToNextMediaItem()
        }

        override fun seekToNext() {
            if (refused()) return
            TrackLog.d("BitChord", "cmd: next from ui", about = wrappedPlayer.currentMediaItem?.mediaId)
            onUserIntent()
            crossfade.onSkipRequested()
            onUserAdvance(this)
            onListenerMove()
            wrappedPlayer.seekToNext()
        }
    }

    /**
     * Handles browsing and content resolution for Android Auto and other MediaBrowser clients.
     */
    private inner class MediaLibraryCallback : MediaLibrarySession.Callback {

        /**
         * A song tapped in the car's queue plays, as it does in every other car music app.
         * Android Auto only asks to move to the row (skip to queue item), so while paused
         * the driver saw the new song and still had to find Play.
         */
        override fun onPlayerInteractionFinished(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            playerCommands: Player.Commands,
        ) {
            if (playerCommands.contains(Player.COMMAND_SEEK_TO_MEDIA_ITEM) &&
                (session.isAutoCompanionController(controllerInfo) || session.isAutomotiveController(controllerInfo)) &&
                !session.player.playWhenReady
            ) {
                session.player.play()
            }
        }

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            if (!isControllerAllowed(
                    packageName = controller.packageName,
                    ownPackage = packageName,
                    trusted = controller.isTrusted,
                    automotive = session.isAutomotiveController(controller),
                    autoCompanion = session.isAutoCompanionController(controller),
                    mediaControlGranted = holdsMediaControlGrant(controller),
                )
            ) {
                return MediaSession.ConnectionResult.reject()
            }
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                .buildUpon()
                .add(favoriteCommand)
                .add(boundedContextCommand)
                .add(clearBoundedContextCommand)
                .add(autoplayCommand)
                .add(shuffleCommand)
                .add(startStationCommand)
                .add(partyStartCommand)
                .add(partyLeaveCommand)
                .add(revertToOriginalCommand)
                .add(swapToVersionCommand)
                .add(beginRadioQueueCommand)
                .add(commitRadioQueueCommand)
                .add(upgradeQualityCommand)
                .add(swapVersionCommand)
                .add(queueDragCommand)
                .add(queueMoveToUserCommand)
                .add(queueReplayHistoryCommand)
                .add(queueRemoveUndoCommand)
                .add(queueRemoveEntriesUndoCommand)
                .add(queueClearUndoCommand)
                .add(queueUndoCommand)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                .setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
                .setAvailableSessionCommands(sessionCommands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                ACTION_QUEUE_REMOVE_WITH_UNDO, ACTION_QUEUE_REMOVE_ENTRIES_WITH_UNDO,
                ACTION_QUEUE_CLEAR_WITH_UNDO, ACTION_QUEUE_UNDO -> {
                    val editArgs = Bundle(args)
                    return scope.future {
                        queueMoveMutex.withLock {
                            val success = when (customCommand.customAction) {
                                ACTION_QUEUE_UNDO -> undoQueueEdit(editArgs)
                                ACTION_QUEUE_REMOVE_ENTRIES_WITH_UNDO ->
                                    removeQueueEntriesWithUndo(editArgs)
                                else -> removeQueueWithUndo(
                                    editArgs,
                                    customCommand.customAction == ACTION_QUEUE_CLEAR_WITH_UNDO,
                                )
                            }
                            SessionResult(if (success) SessionResult.RESULT_SUCCESS else SessionError.ERROR_INVALID_STATE)
                        }
                    }
                }
                ACTION_QUEUE_MOVE_TO_USER -> {
                    val moveArgs = Bundle(args)
                    return scope.future {
                        queueMoveMutex.withLock {
                            SessionResult(
                                if (moveQueueEntryToUser(moveArgs)) SessionResult.RESULT_SUCCESS
                                else SessionError.ERROR_INVALID_STATE,
                            )
                        }
                    }
                }
                ACTION_QUEUE_REPLAY_HISTORY -> {
                    val replayArgs = Bundle(args)
                    return scope.future {
                        queueMoveMutex.withLock {
                            SessionResult(
                                if (replayFromHistory(replayArgs)) SessionResult.RESULT_SUCCESS
                                else SessionError.ERROR_INVALID_STATE,
                            )
                        }
                    }
                }
                ACTION_START_BOUNDED_CONTEXT -> startBoundedContext(args)
                ACTION_CLEAR_BOUNDED_CONTEXT -> clearBoundedContext()
                ACTION_TOGGLE_AUTOPLAY -> toggleAutoplayFromNotification()
                ACTION_TOGGLE_SHUFFLE -> toggleShuffleFromSession()
                ACTION_START_STATION -> startStationFromSession()
                ACTION_PARTY_START -> startPartyFromCar()
                ACTION_PARTY_LEAVE -> leavePartyFromCar()
                ACTION_REVERT_TO_ORIGINAL -> revertCurrentToOriginal()
                ACTION_SWAP_TO_VERSION -> swapCurrentToVersion(args)
                ACTION_BEGIN_RADIO_QUEUE -> beginRadioQueue()
                ACTION_COMMIT_RADIO_QUEUE -> player?.let(::saveQueueSnapshotImmediately)
                ACTION_UPGRADE_QUALITY -> upgradeQualityNow()
                ACTION_SWAP_VERSION -> {
                    val bundle = args.getBundle(EXTRA_SWAP_MEDIA_ITEM)
                    // [KO] review V-4: a skip or track end can land between the
                    // sender's "still current" check and this command; swapping
                    // then would replace the next row with the previous song.
                    val swapFromId = args.getString(EXTRA_SWAP_FROM_ID)
                    val nowId = this@PlaybackService.player?.currentMediaItem?.mediaId
                    if (bundle != null && !koSwapFromStillCurrent(swapFromId, nowId)) {
                        TrackLog.d(
                            "BitChord",
                            "version swap dropped: row moved from $swapFromId to $nowId before the command arrived",
                            about = swapFromId,
                        ) // [KO] review V-4
                    } else if (bundle != null) {
                        val targetSong = songFromBundle(bundle)
                        // The listener's own choice outranks the video-to-track setting.
                        if (targetSong.isVideo) {
                            MusicOnlyPlayback.keep(targetSong.videoId)
                        } else {
                            session.player.currentMediaItem?.mediaId?.let(MusicOnlyPlayback::letGo)
                        }
                        smoothSwapCurrentTrackVersion(
                            targetSong.toMediaItem(),
                            skipAlignment = args.getBoolean(EXTRA_SWAP_SKIP_ALIGNMENT, false),
                        )
                    }
                }
                ACTION_QUEUE_DRAG -> {
                    if (args.getBoolean(EXTRA_QUEUE_DRAG_ACTIVE, false)) {
                        partySync?.beginQueueDrag()
                    } else {
                        partySync?.endQueueDrag()
                    }
                }
                // A widget or watch drawn before the track changed can still
                // send this for one the player offers no Like on.
                ACTION_TOGGLE_FAVORITE -> session.player.currentMediaItem
                    ?.takeIf(::canLike)
                    ?.let { item ->
                        val song = item.toSong()
                        // Device likes do not send a YouTube rating.
                        if (song.usesDeviceLikes(SignedIn.state(this@PlaybackService).value)) {
                            OfflinePlaylists.toggleLike(song)
                        } else {
                            toggleFavoriteFromNotification(item.mediaId)
                        }
                    }
                else -> return Futures.immediateFuture(
                    SessionResult(SessionError.ERROR_NOT_SUPPORTED),
                )
            }
            // The actual YouTube rating is asynchronous. The command itself has been accepted;
            // the notification is refreshed when the network write completes.
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val isRecent = params?.isRecent == true ||
                params?.extras?.getBoolean("android.service.media.extra.RECENT") == true ||
                params?.extras?.getBoolean("androidx.media.MediaBrowserCompat.EXTRA_RECENT") == true

            val rootId = if (isRecent) MEDIA_RESUME_ID else MEDIA_ROOT_ID
            // The car's size hint only ever raises the cover size. Android Auto sends its own
            // key (BrowserIconSize, 196 on a head unit), which undershoots the tiles it draws
            // on a dense screen, so covers never go below the player's own size.
            (params?.extras?.getInt(MEDIA_ART_SIZE_HINT, 0)?.takeIf { it > 0 }
                ?: params?.extras?.getInt(AUTO_BROWSER_ICON_SIZE, 0)?.takeIf { it > 0 })?.let {
                CarArtwork.sizePx = it.coerceIn(NOTIFICATION_ART_PX, CarArtwork.MAX_SIZE_PX)
            }
            val rootExtras = buildContentStyleBundle(
                CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                CONTENT_STYLE_LIST_ITEM_HINT_VALUE,
            )
            val rootItem = MediaItem.Builder()
                .setMediaId(rootId)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(getString(R.string.app_name))
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                        .setExtras(rootExtras)
                        .build(),
                )
                .build()
            val rootParams = LibraryParams.Builder()
                .setExtras(rootExtras)
                .setRecent(isRecent)
                .build()
            // System UI asks for the recent root at boot; it needs nothing from the network.
            if (!isRecent) scope.launch(Dispatchers.IO) {
                try {
                    cachedHomeFeed()
                    // Quick picks is the tab the car opens first, and it has its own fetch.
                    cachedQuickPicksSongs()
                } catch (_: Exception) {}
            }

            return Futures.immediateFuture(LibraryResult.ofItem(rootItem, rootParams))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future(Dispatchers.IO) {
            val isGridFolder = parentId == MEDIA_ROOT_ID || parentId == MEDIA_PLAYLISTS_ID || parentId == MEDIA_PARTY_ID ||
                parseMoodMediaId(parentId) != null
            val items: List<MediaItem> = when (parentId) {
                // Four, because Android Auto draws the root as tabs and drops
                // every child past KEY_ROOT_CHILDREN_LIMIT (4): a fifth tab took
                // Downloads, the one folder that plays with no signal, with it.
                MEDIA_ROOT_ID -> listOf(
                    createFolderItem(MEDIA_QUICK_PICKS_ID, getString(R.string.shelf_quick_picks), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                    createFolderItem(MEDIA_RECENTS_ID, getString(R.string.shelf_recents), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                    createFolderItem(MEDIA_LIKED_ID, getString(R.string.auto_liked), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                    createFolderItem(MEDIA_MORE_ID, getString(R.string.library), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                )
                MEDIA_MORE_ID -> listOfNotNull(
                    // Only while a party is on, and first: its QR to scan and who's listening.
                    partyFolderItem(),
                    createFolderItem(MEDIA_PLAYLISTS_ID, getString(R.string.playlists), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS, isGrid = true),
                    // YouTube's moods & genres (#1059), under the phone's name for them.
                    createFolderItem(MEDIA_EXPLORE_ID, getString(R.string.explore), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                    createFolderItem(MEDIA_DOWNLOADS_ID, getString(R.string.downloads), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                    createFolderItem(MEDIA_LOCAL_MUSIC_ID, getString(R.string.local_music), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                )
                MEDIA_PARTY_ID -> partyItems()
                MEDIA_PARTY_LISTENERS_ID -> if (ListenTogether.state.value.inParty) partyListeners()
                    else listOf(createInfoItem("msg:party_ended", getString(R.string.auto_party_ended)))
                // Categories as rows under YouTube's own headings; a cover each would cost a request each.
                MEDIA_EXPLORE_ID -> {
                    val sections = cachedExploreSections()
                    when {
                        sections == null -> listOf(loadFailedItem(parentId))
                        sections.none { it.items.isNotEmpty() } -> listOf(createInfoItem("msg:empty_explore", getString(R.string.nothing_to_explore)))
                        else -> sections.flatMap { section ->
                            section.items.map { mood ->
                                createFolderItem(moodMediaId(mood.browseId, mood.params), mood.title, mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS, isGrid = true)
                                    .inGroup(section.title)
                            }
                        }
                    }
                }
                // System UI's resume card: one playable item, what was last playing.
                // Empty when nothing has played, which is how it knows to show no card.
                MEDIA_RESUME_ID -> listOfNotNull(resumeItem())
                // Recent is the account's listening history: nothing to show signed out.
                MEDIA_RECENTS_ID -> if (com.music.bitchord.data.innertube.Innertube.identity == null) {
                    listOf(createLoginPromptItem()).also { promptSignIn() }
                } else {
                    val snapshot = snapshotRecents()
                    val songs = if (snapshot.isNotEmpty()) {
                        if (!isRecentsFresh()) {
                            refreshFolderInBackground(session, browser, parentId, params) {
                                cachedRecentsSongs()?.size ?: 0
                            }
                        }
                        snapshot
                    } else {
                        val asked = com.music.bitchord.data.innertube.Innertube.identity
                        cachedRecentsSongs() ?: if (asked != com.music.bitchord.data.innertube.Innertube.identity && com.music.bitchord.data.innertube.Innertube.identity != null) cachedRecentsSongs() else null
                    }
                    songs?.let(::cacheSongs) // [KO] bounded: see cacheSong
                    if (songs == null && com.music.bitchord.data.innertube.Innertube.identity == null) listOf(createLoginPromptItem()).also { promptSignIn() }
                    else if (songs == null) listOf(loadFailedItem(parentId)) else if (songs.isNotEmpty()) autoBrowseItems(songs, QueueSource(getString(R.string.shelf_recents), PlaybackSourceType.BROWSE, parentId)) else listOf(
                        createInfoItem(
                            "msg:empty_recents",
                            getString(R.string.auto_empty_recents_title),
                            getString(R.string.auto_empty_recents_subtitle),
                        ),
                    )
                }
                MEDIA_QUICK_PICKS_ID -> {
                    val snapshot = snapshotQuickPicks()
                    val songs = if (snapshot.isNotEmpty()) {
                        if (!isQuickPicksFresh()) {
                            refreshFolderInBackground(session, browser, parentId, params) {
                                cachedQuickPicksSongs()?.size ?: 0
                            }
                        }
                        snapshot
                    } else {
                        val asked = com.music.bitchord.data.innertube.Innertube.identity
                        val fetched = cachedQuickPicksSongs() ?: if (asked != com.music.bitchord.data.innertube.Innertube.identity) cachedQuickPicksSongs() else null
                        if (fetched == null) {
                            // Showing a fallback: try once more after the failure memo, and
                            // put real picks in place if the signal has come back.
                            refreshFolderInBackground(session, browser, parentId, params) {
                                delay(FAILURE_MEMO_MS)
                                cachedQuickPicksSongs()?.size ?: 0
                            }
                        }
                        fetched.orEmpty().ifEmpty {
                            snapshotHome()?.shelves?.flatMap { it.items }
                                ?.mapNotNull { it.toSongOrNull() }
                                ?.distinctBy { it.videoId }
                                .orEmpty()
                        }.ifEmpty {
                            // No signal on a cold start: the first tab still plays, from downloads.
                            // Unshuffled, so reopening the tab reuses one browse context.
                            Downloads.getDownloadedSongs(this@PlaybackService).take(MAX_AUTO_PAGE_SIZE)
                        }
                    }
                    cacheSongs(songs) // [KO] bounded: see cacheSong
                    // A real home feed is never empty, so nothing here means nothing loaded
                    // and nothing is downloaded either.
                    if (songs.isNotEmpty()) autoBrowseItems(songs, QueueSource(getString(R.string.shelf_quick_picks), PlaybackSourceType.BROWSE, parentId)) else listOf(loadFailedItem(parentId))
                }
                MEDIA_LIKED_ID -> {
                    if (com.music.bitchord.data.innertube.Innertube.identity == null) {
                        listOf(createLoginPromptItem()).also { promptSignIn() }
                    } else {
                        val snapshot = snapshotLiked()
                        // Read before a refresh starts: it holds likedMutex for its whole
                        // network fetch, so waiting on the lock here stalled the tab.
                        var page = cachedLikedPage
                        var pageCookie = cachedLikedCookie
                        val songs = if (snapshot.isNotEmpty()) {
                            if (!isLikedFresh()) {
                                refreshFolderInBackground(session, browser, parentId, params) {
                                    cachedLikedSongs()?.size ?: 0
                                }
                            }
                            snapshot
                        } else {
                            val asked = com.music.bitchord.data.innertube.Innertube.identity
                            (cachedLikedSongs() ?: if (asked != com.music.bitchord.data.innertube.Innertube.identity && com.music.bitchord.data.innertube.Innertube.identity != null) cachedLikedSongs() else null).also {
                                page = cachedLikedPage
                                pageCookie = cachedLikedCookie
                            }
                        }
                        songs?.let(::cacheSongs) // [KO] bounded: see cacheSong
                        if (songs == null && com.music.bitchord.data.innertube.Innertube.identity == null) {
                            listOf(createLoginPromptItem()).also { promptSignIn() }
                        } else if (songs == null) {
                            listOf(loadFailedItem(parentId))
                        } else if (songs.isNotEmpty()) {
                            if (pageCookie != com.music.bitchord.data.innertube.Innertube.identity) listOf(unavailableItem(parentId))
                            else autoBrowseItems(
                                page?.songs ?: songs,
                                QueueSource(getString(R.string.auto_liked), PlaybackSourceType.BROWSE, YtMusicRepository.LIKED_MUSIC),
                                page?.continuation,
                                pageCookie,
                                withShuffle = true,
                            )
                        } else {
                            listOf(
                                createInfoItem(
                                    "msg:empty_liked",
                                    getString(R.string.auto_empty_liked_title),
                                    getString(R.string.auto_empty_liked_subtitle),
                                ),
                            )
                        }
                    }
                }
                MEDIA_DOWNLOADS_ID -> {
                    val downloaded = Downloads.getDownloadedSongs(this@PlaybackService)
                    cacheSongs(downloaded) // [KO] bounded: see cacheSong
                    if (downloaded.isNotEmpty()) autoBrowseItems(downloaded, QueueSource(getString(R.string.downloads), PlaybackSourceType.BROWSE, parentId), cookie = null, withShuffle = true) else listOf(
                        createInfoItem(
                            "msg:empty_downloads",
                            getString(R.string.auto_empty_offline_title),
                            getString(R.string.auto_empty_offline_subtitle),
                        ),
                    )
                }
                MEDIA_PLAYLISTS_ID -> {
                    if (com.music.bitchord.data.innertube.Innertube.identity == null) {
                        listOf(createLoginPromptItem()).also { promptSignIn() }
                    } else {
                        val snapshot = snapshotPlaylistCards()
                        val playlists = if (snapshot.isNotEmpty()) {
                            if (!isPlaylistsFresh()) {
                                refreshFolderInBackground(session, browser, parentId, params) {
                                    cachedPlaylistCards()?.size ?: 0
                                }
                            }
                            snapshot
                        } else {
                            val asked = com.music.bitchord.data.innertube.Innertube.identity
                            cachedPlaylistCards() ?: if (asked != com.music.bitchord.data.innertube.Innertube.identity && com.music.bitchord.data.innertube.Innertube.identity != null) cachedPlaylistCards() else null
                        }
                        if (playlists == null && com.music.bitchord.data.innertube.Innertube.identity == null) {
                            listOf(createLoginPromptItem()).also { promptSignIn() }
                        } else if (playlists == null) {
                            listOf(loadFailedItem(parentId))
                        } else if (playlists.any { !it.isLikedMusic() }) {
                            // Liked Music is the Liked songs tab already, under that name.
                            playlists.filterNot { it.isLikedMusic() }.map(::shelfToGridPlaylistItem)
                        } else {
                            // Loaded, and there are none: no "check your connection" here.
                            listOf(createInfoItem("msg:empty_playlists", getString(R.string.auto_empty_playlists_title)))
                        }
                    }
                }
                MEDIA_LOCAL_MUSIC_ID -> {
                    val local = LocalMediaRepository.getLocalMusic(this@PlaybackService)
                    cacheSongs(local)
                    if (local.isNotEmpty()) {
                        autoBrowseItems(local, QueueSource(getString(R.string.local_music), PlaybackSourceType.BROWSE, parentId), cookie = null, withShuffle = true)
                    } else if (!LocalMediaRepository.hasStoragePermission(this@PlaybackService)) {
                        // Without the permission the scan sees nothing, which isn't "no files".
                        listOf(
                            createInfoItem(
                                "msg:local_permission",
                                getString(R.string.auto_local_permission_title),
                                getString(R.string.auto_local_permission_subtitle),
                            ),
                        )
                    } else {
                        listOf(
                            createInfoItem(
                                "msg:empty_local",
                                // Device files, not downloads: "download songs" was the wrong advice here.
                                getString(R.string.no_local_audio_found),
                            ),
                        )
                    }
                }
                else -> {
                    when {
                        // A mood or genre: its playlists as covers, one heading per YouTube shelf.
                        parseMoodMediaId(parentId) != null -> {
                            val (browseId, moodParams) = parseMoodMediaId(parentId)!!
                            val shelves = withTimeoutOrNull(4000L) { YtMusicRepository.moodGenreShelves(browseId, moodParams).getOrNull() }
                            val rows = shelves?.flatMap { shelf ->
                                // "Playlist • YouTube Music" on every tile only gets cut off; the title is enough.
                                shelf.items.filter { it.browseId != null }.map { shelfToGridPlaylistItem(it.copy(subtitle = "")).inGroup(shelf.title) }
                            }
                            when {
                                rows == null -> listOf(loadFailedItem(parentId))
                                rows.isEmpty() -> listOf(createInfoItem("msg:empty|$parentId", getString(R.string.nothing_to_explore)))
                                else -> rows
                            }
                        }
                        parentId.startsWith("playlist:") || parentId.startsWith("browse:") -> {
                            val id = parentId.substringAfter(':')
                            val browseId = if (parentId.startsWith("playlist:")) "VL$id" else id
                            val cookie = com.music.bitchord.data.innertube.Innertube.identity
                            // null means the fetch failed or timed out; an empty
                            // list means the playlist really has no songs.
                            val (songPage, artistName) = try {
                                browsePage(id, browseId)
                            } catch (_: Exception) {
                                null to null
                            }
                            cacheSongs(songPage?.songs.orEmpty())
                            val browsed = songPage?.let { page ->
                                val source = QueueSource(
                                    artistName ?: page.header?.title ?: getString(R.string.playlists),
                                    PlaybackSourceType.BROWSE,
                                    browseId,
                                )
                                autoBrowseItems(page.songs, source, page.continuation, cookie, withShuffle = true).let { rows ->
                                    if (artistName == null) rows else rows.map { row ->
                                        // The Shuffle row leads, so a song row's index comes from its id.
                                        val index = parseAutoBrowseRowId(row.mediaId)?.index
                                        index?.let { i -> row.onArtistPage(page.songs[i], artistName) } ?: row
                                    }
                                }
                            }
                            AutoBrowseFallback.items(
                                songs = browsed,
                                unavailable = {
                                    TrackLog.w("BitChord", "auto: browse failed id=$browseId")
                                    createInfoItem(
                                        "msg:unavailable|$parentId",
                                        getString(R.string.auto_unavailable_title),
                                        getString(R.string.auto_unavailable_subtitle),
                                    )
                                },
                                empty = {
                                    createInfoItem(
                                        "msg:empty|$parentId",
                                        getString(R.string.auto_empty_songs_title),
                                        getString(R.string.auto_empty_songs_subtitle),
                                    )
                                },
                            )
                        }
                        else -> {
                            val cachedSong = songCache[parentId]
                            if (cachedSong != null) {
                                listOf(cachedSong.toMediaItem())
                            } else {
                                listOf(unavailableItem(parentId))
                            }
                        }
                    }
                }
            }
            val returnParams = LibraryParams.Builder().setExtras(
                buildContentStyleBundle(
                    if (isGridFolder) CONTENT_STYLE_GRID_ITEM_HINT_VALUE else CONTENT_STYLE_LIST_ITEM_HINT_VALUE,
                    playableStyleFor(parentId),
                ),
            ).build()
            LibraryResult.ofItemList(ImmutableList.copyOf(paginate(items, page, pageSize).withInlineCovers().map { it.forCar() }), returnParams)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = scope.future(Dispatchers.IO) {
            if (mediaId.startsWith(AUTO_SHUFFLE_PREFIX)) {
                return@future LibraryResult.ofItem(shuffleRow(mediaId), null)
            }
            if (mediaId.startsWith("auto-browse:")) {
                val selection = runCatching { autoBrowseSelection(mediaId) }.getOrNull()
                if (selection != null) {
                    val (context, index) = selection
                    return@future LibraryResult.ofItem(
                        context.page.songs[index].toMediaItem().buildUpon().setMediaId(mediaId).build().forCar(), null,
                    )
                }
            }
            val item = when (mediaId) {
                MEDIA_ROOT_ID -> MediaItem.Builder()
                    .setMediaId(MEDIA_ROOT_ID)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(getString(R.string.app_name))
                            .setIsBrowsable(true)
                            .setIsPlayable(false)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                            .build(),
                    ).build()
                MEDIA_RECENTS_ID -> createFolderItem(MEDIA_RECENTS_ID, getString(R.string.shelf_recents), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
                MEDIA_QUICK_PICKS_ID -> createFolderItem(MEDIA_QUICK_PICKS_ID, getString(R.string.shelf_quick_picks), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
                MEDIA_PLAYLISTS_ID -> createFolderItem(MEDIA_PLAYLISTS_ID, getString(R.string.playlists), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS, isGrid = true)
                MEDIA_EXPLORE_ID -> createFolderItem(MEDIA_EXPLORE_ID, getString(R.string.explore), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                MEDIA_MORE_ID -> createFolderItem(MEDIA_MORE_ID, getString(R.string.library), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                MEDIA_LIKED_ID -> createFolderItem(MEDIA_LIKED_ID, getString(R.string.auto_liked), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
                MEDIA_DOWNLOADS_ID -> createFolderItem(MEDIA_DOWNLOADS_ID, getString(R.string.downloads))
                MEDIA_LOCAL_MUSIC_ID -> createFolderItem(MEDIA_LOCAL_MUSIC_ID, getString(R.string.local_music))
                "msg:login_required" -> createLoginPromptItem()
                MEDIA_RESUME_ID -> resumeItem() ?: unavailableItem(mediaId)
                MEDIA_PARTY_ID -> partyFolderItem() ?: unavailableItem(mediaId)
                MEDIA_PARTY_LISTENERS_ID -> partyInviteTile() ?: unavailableItem(mediaId)
                else -> {
                    if (mediaId.startsWith("msg:")) {
                        createInfoItem(
                            mediaId,
                            getString(R.string.auto_unavailable_title),
                            getString(R.string.auto_unavailable_subtitle),
                        )
                    } else {
                        val cached = songCache[mediaId]
                        if (cached != null) {
                            cached.toMediaItem()
                        } else if (mediaId.startsWith("playlist:") || mediaId.startsWith("browse:")) {
                            // The folder's real name when this session has shown it, from search or the playlist grid.
                            val browseId = mediaId.substringAfter(':')
                            searchRanked.values.asSequence().flatten().mapNotNull { (it as? SearchResult.Browse)?.item }.firstOrNull { it.browseId == browseId }
                                ?.let(::browseItemToGridItem)
                                ?: snapshotPlaylistCards().map(::shelfToGridPlaylistItem).firstOrNull { it.mediaId == mediaId }
                                ?: createGridPlaylistItem(
                                mediaId = mediaId,
                                title = getString(if (mediaId.contains("MPREb_")) R.string.album_folder else R.string.playlists),
                                mediaType = if (mediaId.contains("MPREb_")) MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS else MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                            )
                        } else if (parseMoodMediaId(mediaId) != null) {
                            val title = cachedExplore?.second?.flatMap { it.items }
                                ?.firstOrNull { moodMediaId(it.browseId, it.params) == mediaId }?.title
                            createFolderItem(mediaId, title ?: getString(R.string.explore), mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS, isGrid = true)
                        } else {
                            unavailableItem(mediaId)
                        }
                    }
                }
            }
            LibraryResult.ofItem(item.forCar(), null)
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            // Upstream 1.11 signature. [KO] The fork answers both callers the same way:
            // only the saved queue, read from disk, so the resume card fetches nothing.
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future(Dispatchers.Main.immediate) { // [KO] P1-2
            // [KO] P1-2: ExoPlayer may only be read on its own (main) thread;
            // on IO the first getter threw and the future failed. Only the disk
            // read below goes to IO.
            // 1. If player currently holds items in its queue, resume from it
            val activePlayer = player
            // A head unit gets the same bounded window used for queue
            // restoration, not a multi-megabyte Binder payload of thousands
            // of fully-described MediaItems. ([KO] up1101: upstream PBK-08 on
            // the fork's AutoResumptionPolicy path.)
            val activeWindow = if (activePlayer != null && activePlayer.mediaItemCount > 0) {
                LastPlayed.window(activePlayer.mediaItemCount, activePlayer.currentMediaItemIndex)
            } else {
                IntRange.EMPTY
            }
            val activeItems = if (activePlayer != null && !activeWindow.isEmpty()) {
                activeWindow.map { activePlayer.getMediaItemAt(it) }
            } else {
                emptyList()
            }
            val activeIndex = if (activeItems.isNotEmpty()) {
                (activePlayer?.currentMediaItemIndex ?: 0).coerceIn(activeWindow) - activeWindow.first
            } else {
                0
            }
            val activePositionMs = if (activeItems.isNotEmpty()) activePlayer?.currentPosition ?: 0L else 0L

            // 2. Only the queue the listener last played is a resume. The old
            // downloaded/local/home fallbacks started the first row of an
            // arbitrary list, so just connecting a car could play a track the
            // listener never chose. With no history the car browses instead.
            val lastPlayed = if (activeItems.isEmpty()) withContext(Dispatchers.IO) { LastPlayed.load() } else null // [KO] P1-2
            // [KO] P1-2: toMediaItem checks download files on disk; kept on IO as before.
            val lastPlayedItems = if (lastPlayed == null) {
                emptyList()
            } else {
                withContext(Dispatchers.IO) { lastPlayed.songs.map { it.toMediaItem() } }
            }

            val plan = AutoResumptionPolicy.choose(
                activeItems = activeItems,
                activeIndex = activeIndex,
                activePositionMs = activePositionMs,
                lastPlayedItems = lastPlayedItems,
                lastPlayedIndex = lastPlayed?.index ?: 0,
                lastPlayedPositionMs = lastPlayed?.positionMs ?: 0L,
            )
            if (plan == null) {
                // Return empty instead of throwing an unhandled exception to prevent crash
                MediaSession.MediaItemsWithStartPosition(
                    ImmutableList.of(),
                    0,
                    0L,
                )
            } else {
                MediaSession.MediaItemsWithStartPosition(
                    ImmutableList.copyOf(plan.items),
                    plan.startIndex,
                    plan.startPositionMs,
                )
            }
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = scope.future(Dispatchers.IO) {
            val ranked = searchAll(query)
            storeSearchResults(query, ranked)
            // A hint only; the offline scan behind an empty result runs once, in onGetSearchResult.
            val count = ranked.size.coerceAtLeast(1)
            withContext(Dispatchers.Main) { session.notifySearchResultChanged(browser, query, count, params) }
            LibraryResult.ofVoid(params)
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future(Dispatchers.IO) {
            val justEmpty = SystemClock.elapsedRealtime() - (searchEmptyAt[query] ?: Long.MIN_VALUE / 2) < FAILURE_MEMO_MS
            val ranked = searchRanked[query]
                ?: if (justEmpty) emptyList() else searchAll(query).also { storeSearchResults(query, it) }
            val items = searchItems(query, ranked)
            LibraryResult.ofItemList(ImmutableList.copyOf(paginate(items, page, pageSize).withInlineCovers().map { it.forCar() }), params)
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future(Dispatchers.IO) {
            try {
                setMediaItemsFor(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: PlayedInPlaceException) {
                // Not a failure: the queue is playing. Failing the request only stops
                // Media3 from replacing that queue with a copy of itself.
                throw e
            } catch (e: Exception) {
                // A failed request keeps the queue as it was; without this the car just did nothing.
                if (e is PartyLockedException) {
                    reportPartyLocked()
                    throw e
                }
                reportCarError(
                    getString(
                        when (e) {
                            is ExpiredBrowseContextException -> R.string.auto_unavailable_subtitle
                            is NothingToPlayException -> R.string.no_results
                            else -> R.string.auto_unavailable_title
                        },
                    ),
                )
                throw e
            }
        }

        private suspend fun setMediaItemsFor(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): MediaSession.MediaItemsWithStartPosition {
            val selected = (if (startIndex in mediaItems.indices) mediaItems[startIndex] else null)
                ?: mediaItems.singleOrNull()
                ?: mediaItems.firstOrNull { it.mediaId.startsWith("auto-browse:") || it.mediaId.startsWith(AUTO_SHUFFLE_PREFIX) }
            // The resume card picks up the queue where it stopped, not that one track alone;
            // so does a voice "play music", which arrives as one item with no id and no query.
            if (selected?.mediaId == MEDIA_RESUME_ID ||
                (
                    mediaItems.size == 1 && selected?.mediaId.isNullOrEmpty() &&
                        selected?.requestMetadata?.searchQuery.isNullOrBlank() &&
                        selected?.requestMetadata?.mediaUri == null && selected?.localConfiguration == null
                    )
            ) {
                // onCreate restores the saved queue, so there usually is one: just play it.
                // Handing Media3 a copy would reload the current track and cut the queue
                // down to its resumption window.
                val restarted = withContext(Dispatchers.Main) {
                    val active = mediaSession.player
                    if (active.mediaItemCount == 0) return@withContext null
                    // "Play music" on an ended queue starts it again from the top. The player
                    // keeps only 25 songs behind the current one, so a context is rebuilt from
                    // its registry record. The resume card instead replays the song it shows,
                    // which is what Media3's play-button handling does on its own.
                    if (active.playbackState == Player.STATE_ENDED && selected?.mediaId != MEDIA_RESUME_ID) {
                        restartEndedContext()?.let { return@withContext it }
                        active.seekToDefaultPosition(0)
                    }
                    androidx.media3.common.util.Util.handlePlayButtonAction(active)
                    throw PlayedInPlaceException()
                }
                if (restarted != null) return restarted
                return onPlaybackResumption(mediaSession, controller, isForPlayback = true).await()
                    .also { if (it.mediaItems.isEmpty()) throw NothingToPlayException() }
            }
            // A party guest whose host locked the controls can't replace the queue. Refused
            // here, before any path below prepares a context or clears the one the guest
            // returns to after the party; the wrapped player would only drop it silently.
            if (controller.packageName != packageName && ListenTogether.state.value.controlsLocked) {
                throw PartyLockedException()
            }
            val shuffleAll = selected?.mediaId?.startsWith(AUTO_SHUFFLE_PREFIX) == true
            if (selected?.mediaId?.startsWith("auto-browse:") == true || shuffleAll) {
                // An expired row throws here; onSetMediaItems reports it and the
                // failed future keeps the active queue.
                val (context, index) = try {
                    if (shuffleAll) autoShuffleSelection(selected!!.mediaId) else autoBrowseSelection(selected!!.mediaId)
                } catch (expired: ExpiredBrowseContextException) {
                    // A row from a list this run no longer holds: the Google app's "For you"
                    // card keeps rows across restarts. Its list is loaded again, and the same
                    // row played from that.
                    val fresh = refreshedRow(mediaSession, controller, selected!!.mediaId) ?: throw expired
                    return setMediaItemsFor(mediaSession, controller, listOf(fresh), 0, startPositionMs)
                }
                require(!context.page.songs[index].isUnresolvedSpotify) { "Selected track is unavailable" }
                val bounded = withContext(Dispatchers.Main) {
                    if (context.cookie != null && context.cookie != com.music.bitchord.data.innertube.Innertube.identity) throw ExpiredBrowseContextException()
                    // As the phone's playlist Shuffle button: shuffle on, for the queue about to start.
                    if (shuffleAll) QueueShuffle.enableForNextQueue()
                    if (CastController.state.value.casting || castPlayback.active) return@withContext null
                    // [KO] Before the bounded window is replaced: the player would refuse the queue after.
                    check(!ListenTogether.state.value.controlsLocked) { "The host controls playback" }
                    val token = BoundedContextRequests.put(
                        BoundedContextRequests.Request(
                            songs = context.page.songs,
                            startIndex = index,
                            source = context.source,
                            continuationToken = context.page.continuation,
                            shuffle = QueueShuffle.enabled.value,
                        ),
                    )
                    val request = checkNotNull(BoundedContextRequests.take(token))
                    val result = prepareBoundedContext(request)
                    if (result == null) {
                        BoundedContextRequests.discard(token)
                        error("Player unavailable or browse context contains no playable tracks")
                    }
                    MediaSession.MediaItemsWithStartPosition(
                        result.mediaItems, result.startIndex, startPositionMs.coerceAtLeast(0L),
                    )
                }
                if (bounded != null) return bounded
                // Cast uses an explicit queue. Resolve browser-only ids to real tracks.
                val songs = context.page.songs
                val castIndex = if (shuffleAll) 0 else (0 until index).count { !songs[it].isUnresolvedSpotify }
                val items = songs.filterNot { it.isUnresolvedSpotify }.map { it.toMediaItem() }
                    .let { if (shuffleAll) it.shuffled() else it }
                withContext(Dispatchers.Main) { clearBoundedContext() }
                return MediaSession.MediaItemsWithStartPosition(
                    ImmutableList.copyOf(items), castIndex, startPositionMs.coerceAtLeast(0L),
                )
            }
            val resolved = resolveMediaItems(mediaItems)
            // Nothing playable (offline voice, an empty search): fail and keep the queue,
            // rather than hand the player items with no stream.
            if (resolved.isEmpty()) throw NothingToPlayException()
            // A new plain queue replaces whatever album was playing, as the phone's own
            // playSongs does; left registered, that album topped itself up behind it.
            // Not for the app itself: playSongs has cleared it already and set up the
            // canonical order a second clear would wipe.
            if (controller.packageName != packageName) {
                withContext(Dispatchers.Main) { clearBoundedContext() }
            }
            val validIndex = startIndex.coerceIn(0, (resolved.size - 1).coerceAtLeast(0))
            return MediaSession.MediaItemsWithStartPosition(
                ImmutableList.copyOf(resolved),
                validIndex,
                startPositionMs.coerceAtLeast(0L),
            )
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> = scope.future(Dispatchers.IO) {
            resolveMediaItems(mediaItems).also {
                if (it.isEmpty() && mediaItems.isNotEmpty()) {
                    val first = mediaItems.first()
                    reportCarError(
                        getString(
                            when {
                                !first.requestMetadata.searchQuery.isNullOrBlank() -> R.string.no_results
                                first.mediaId.startsWith("playlist:") || first.mediaId.startsWith("browse:") ->
                                    R.string.auto_empty_playlists_subtitle
                                else -> R.string.auto_unavailable_subtitle
                            },
                        ),
                    )
                }
            }
        }

        private fun autoBrowseSelection(mediaId: String): Pair<AutoBrowseContext, Int> {
            val row = requireNotNull(parseAutoBrowseRowId(mediaId)) { "Invalid browse id" }
            val context = synchronized(autoBrowseContexts) { autoBrowseContexts[row.token] }
            if (context == null) throw ExpiredBrowseContextException()
            if (context.cookie != null && context.cookie != com.music.bitchord.data.innertube.Innertube.identity) throw ExpiredBrowseContextException()
            val index = row.index
            require(index in context.page.songs.indices) { "Invalid browse index" }
            return context to index
        }

        /**
         * [mediaId]'s row again, from its list loaded afresh under the account signed in now:
         * the Shuffle row, or the row for the same song. A song no longer in that list plays on
         * its own if this run knows it; null when there's nothing to recover.
         */
        private suspend fun refreshedRow(session: MediaSession, controller: MediaSession.ControllerInfo, mediaId: String): MediaItem? {
            val library = session as? MediaLibrarySession ?: return null
            val shuffle = parseAutoShuffleId(mediaId)
            val row = parseAutoBrowseRowId(mediaId)
            val rows = (shuffle?.second ?: row?.parentId)?.let { parent ->
                runCatching { onGetChildren(library, controller, parent, 0, Int.MAX_VALUE, null).await().value }.getOrNull()
            }.orEmpty()
            if (shuffle != null) return rows.firstOrNull { parseAutoShuffleId(it.mediaId) != null }
            val videoId = row?.videoId ?: return null
            return rows.firstOrNull { parseAutoBrowseRowId(it.mediaId)?.videoId == videoId }
                ?: songCache[videoId]?.toMediaItem()
        }

        /** A Shuffle row's list, and the random song it starts from. */
        private fun autoShuffleSelection(mediaId: String): Pair<AutoBrowseContext, Int> {
            val token = requireNotNull(parseAutoShuffleId(mediaId)) { "Invalid shuffle id" }.first
            val context = synchronized(autoBrowseContexts) { autoBrowseContexts[token] }
                ?: throw ExpiredBrowseContextException()
            if (context.cookie != null && context.cookie != com.music.bitchord.data.innertube.Innertube.identity) throw ExpiredBrowseContextException()
            val index = shuffleStartIndex(context.page.songs) ?: throw NothingToPlayException()
            return context to index
        }

        private suspend fun resolveMediaItems(mediaItems: List<MediaItem>): List<MediaItem> {
            val resolved = mutableListOf<MediaItem>()
            for (item in mediaItems) {
                val id = item.mediaId
                val searchQuery = item.requestMetadata.searchQuery
                when {
                    // Adding one browsed track to an existing queue must resolve
                    // the browser-only id too, without replacing that queue.
                    id.startsWith("auto-browse:") -> {
                        val selection = runCatching { autoBrowseSelection(id) }.getOrNull()
                        if (selection != null) {
                            val (context, index) = selection
                            resolved.add(context.page.songs[index].toMediaItem())
                        }
                    }
                    !searchQuery.isNullOrBlank() -> {
                        resolved.addAll(voiceSongs(searchQuery).map { it.toMediaItem() })
                    }
                    id.startsWith("playlist:") -> {
                        val playlistId = id.removePrefix("playlist:")
                        val songs = try {
                            withTimeoutOrNull(3000L) {
                                YtMusicRepository.browseSongs("VL$playlistId").getOrNull()?.songs
                                    ?: YtMusicRepository.browseSongs(playlistId).getOrNull()?.songs
                            } ?: emptyList()
                        } catch (_: Exception) {
                            emptyList()
                        }
                        if (songs.isEmpty()) {
                            TrackLog.w("BitChord", "auto: playlist resolve empty id=$playlistId")
                        }
                        cacheSongs(songs)
                        resolved.addAll(songs.map { it.toMediaItem() })
                    }
                    id.startsWith("browse:") -> {
                        val browseId = id.removePrefix("browse:")
                        val songs = try {
                            withTimeoutOrNull(3000L) {
                                YtMusicRepository.browseSongs(browseId).getOrNull()?.songs
                            } ?: emptyList()
                        } catch (_: Exception) {
                            emptyList()
                        }
                        if (songs.isEmpty()) {
                            TrackLog.w("BitChord", "auto: browse resolve empty id=$browseId")
                        }
                        cacheSongs(songs)
                        resolved.addAll(songs.map { it.toMediaItem() })
                    }
                    id == MEDIA_RESUME_ID -> {
                        LastPlayed.load()?.let { resolved.add(it.songs[it.index].toMediaItem()) }
                    }
                    id == MEDIA_ROOT_ID || id == MEDIA_RECENTS_ID -> {
                        val songs = cachedRecentsSongs().orEmpty()
                        resolved.addAll(songs.map { it.toMediaItem() })
                    }
                    id == MEDIA_QUICK_PICKS_ID -> {
                        val songs = cachedQuickPicksSongs().orEmpty()
                        resolved.addAll(songs.map { it.toMediaItem() })
                    }
                    id == MEDIA_LIKED_ID -> {
                        val songs = cachedLikedSongs().orEmpty()
                        if (songs.isNotEmpty()) {
                            resolved.addAll(songs.map { it.toMediaItem() })
                        }
                    }
                    id == MEDIA_DOWNLOADS_ID -> {
                        val downloaded = Downloads.getDownloadedSongs(this@PlaybackService)
                        cacheSongs(downloaded)
                        resolved.addAll(downloaded.map { it.toMediaItem() })
                    }
                    id == MEDIA_PLAYLISTS_ID -> {
                        val songs = try {
                            withTimeoutOrNull(2500L) {
                                val playlists = YtMusicRepository.userPlaylists().getOrNull() ?: emptyList()
                                val first = playlists.firstOrNull()
                                if (first != null) {
                                    YtMusicRepository.browseSongs("VL${first.playlistId}").getOrNull()?.songs
                                        ?: YtMusicRepository.browseSongs(first.playlistId).getOrNull()?.songs
                                } else null
                            } ?: emptyList()
                        } catch (_: Exception) {
                            emptyList()
                        }
                        cacheSongs(songs)
                        resolved.addAll(songs.map { it.toMediaItem() })
                    }
                    id == MEDIA_LOCAL_MUSIC_ID -> {
                        val local = LocalMediaRepository.getLocalMusic(this@PlaybackService)
                        cacheSongs(local)
                        resolved.addAll(local.map { it.toMediaItem() })
                    }
                    // A fully described queue item from the app itself: keep its tier, entry id
                    // and source instead of rebuilding it from what car browsing cached.
                    item.mediaMetadata.extras?.getString(EXTRA_QUEUE_ENTRY_ID) != null -> {
                        resolved.add(if (item.localConfiguration != null) item else item.toSong().toMediaItem())
                    }
                    songCache.containsKey(id) -> {
                        resolved.add(songCache[id]!!.toMediaItem())
                    }
                    item.localConfiguration != null -> {
                        resolved.add(item)
                    }
                    item.requestMetadata.mediaUri != null -> {
                        val uri = item.requestMetadata.mediaUri!!
                        val videoId = uri.getQueryParameter("v") ?: uri.lastPathSegment.orEmpty()
                        if (videoId.isNotEmpty() && !videoId.startsWith("http")) {
                            val cached = songCache[videoId]
                            if (cached != null) {
                                resolved.add(cached.toMediaItem())
                            } else {
                                resolved.add(
                                    Song(
                                        videoId = videoId,
                                        title = item.mediaMetadata.title?.toString()
                                            ?: getString(R.string.unknown_track),
                                        artist = item.mediaMetadata.artist?.toString()
                                            ?: getString(R.string.unknown_artist),
                                        thumbnailUrl = null,
                                    ).toMediaItem(),
                                )
                            }
                        } else {
                            resolved.add(item.buildUpon().setUri(uri).build())
                        }
                    }
                    else -> {
                        val cached = songCache[id]
                        if (cached != null) {
                            resolved.add(cached.toMediaItem())
                        } else {
                            val song = item.toSong()
                            resolved.add(song.toMediaItem())
                        }
                    }
                }
            }
            // Never the unresolved originals: they carry no stream, so the player would just stall.
            return resolved
        }
    }

    private fun buildContentStyleBundle(browsableHint: Int, playableHint: Int): Bundle =
        Bundle().apply {
            putInt(EXTRA_CONTENT_STYLE_BROWSABLE_HINT, browsableHint)
            putInt(EXTRA_CONTENT_STYLE_PLAYABLE_HINT, playableHint)
            putInt(EXTRA_CONTENT_STYLE_BROWSABLE_HINT_AX, browsableHint)
            putInt(EXTRA_CONTENT_STYLE_PLAYABLE_HINT_AX, playableHint)
            putInt(EXTRA_CONTENT_STYLE_BROWSABLE_HINT_LEGACY, browsableHint)
            putInt(EXTRA_CONTENT_STYLE_PLAYABLE_HINT_LEGACY, playableHint)
            putInt("android.media.extras.CONTENT_STYLE_BROWSABLE_HINT", browsableHint)
            putInt("android.media.extras.CONTENT_STYLE_PLAYABLE_HINT", playableHint)
            putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", browsableHint)
            putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", playableHint)
            putBoolean(EXTRA_CONTENT_STYLE_SUPPORTED, true)
            putBoolean(EXTRA_CONTENT_STYLE_SUPPORTED_AX, true)
        }

    private fun <T> paginate(items: List<T>, page: Int, pageSize: Int): List<T> {
        if (page < 0 || pageSize <= 0 || items.isEmpty()) return emptyList()
        val safePageSize = pageSize.coerceAtMost(MAX_AUTO_PAGE_SIZE)
        // Offsets follow the size asked for, so a client paging by 100 never gets
        // overlapping pages; it gets the first MAX_AUTO_PAGE_SIZE of each.
        val fromLong = page.toLong() * pageSize.toLong()
        if (fromLong >= items.size.toLong()) return emptyList()
        val from = fromLong.toInt()
        val to = (fromLong + safePageSize).coerceAtMost(items.size.toLong()).toInt()
        return items.subList(from, to)
    }

    private fun createGridPlaylistItem(
        mediaId: String,
        title: String,
        subtitle: String? = null,
        artworkUrl: String? = null,
        mediaType: Int = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
    ): MediaItem = MediaItem.Builder()
        .setMediaId(mediaId)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setArtworkUri(MediaSessionArtwork.uriForUrl(this, artworkUrl)?.let(Uri::parse))
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(mediaType)
                .setExtras(buildContentStyleBundle(CONTENT_STYLE_GRID_ITEM_HINT_VALUE, CONTENT_STYLE_LIST_ITEM_HINT_VALUE))
                .build(),
        )
        .build()

    /**
     * Under an artist's own name every row saying that name again is noise: the album
     * says more, and a collaboration keeps its credits.
     */
    private fun MediaItem.onArtistPage(song: Song, artistName: String): MediaItem {
        val subtitle = song.albumName?.takeIf { it.isNotBlank() && it != song.title }
            ?: song.artist.takeUnless { it.equals(artistName, ignoreCase = true) }
        // Without a display title Media3 fills the row from title, artist and album in turn,
        // so the artist (or a single's own name) would come back as the subtitle.
        return buildUpon().setMediaMetadata(
            mediaMetadata.buildUpon().setDisplayTitle(song.title).setSubtitle(subtitle).build(),
        ).build()
    }

    private fun ShelfItem.isLikedMusic(): Boolean = browseId == "VLLM" || browseId == "LM"

    private fun shelfToGridPlaylistItem(playlist: ShelfItem): MediaItem {
        val browseId = playlist.browseId ?: "VL${playlist.videoId}"
        val mediaId = if (browseId.startsWith("VL")) "playlist:${browseId.removePrefix("VL")}" else "browse:$browseId"
        return createGridPlaylistItem(
            mediaId = mediaId,
            title = playlist.title,
            subtitle = playlist.subtitle,
            artworkUrl = playlist.thumbnailUrl,
        )
    }

    /** Songs and albums/artists/playlists in YouTube's own ranking, so a top-hit artist leads. */
    private suspend fun searchAll(query: String): List<SearchResult> {
        val safeQuery = query.trim().take(MAX_AUTO_SEARCH_QUERY_CHARS)
        if (safeQuery.isEmpty()) return emptyList()
        val results = try {
            withTimeoutOrNull(3_500L) {
                YtMusicRepository.search(safeQuery, SearchFilter.ALL).getOrNull()
            } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        return results.filter { it.song != null || it is SearchResult.Browse }
            .distinctBy { it.song?.videoId ?: (it as SearchResult.Browse).item.browseId }
    }

    private val SearchResult.song: Song?
        get() = (this as? SearchResult.Track)?.song ?: (this as? SearchResult.TopTrack)?.song

    private fun storeSearchResults(query: String, ranked: List<SearchResult>) {
        // An empty result is usually no signal: not cached (that would hide the real
        // one later), only remembered briefly so the result page doesn't search again.
        if (ranked.isEmpty()) {
            if (searchEmptyAt.size >= MAX_AUTO_SEARCH_CACHE_ENTRIES) searchEmptyAt.clear()
            searchEmptyAt[query] = SystemClock.elapsedRealtime()
            return
        }
        while (searchRanked.size >= MAX_AUTO_SEARCH_CACHE_ENTRIES) {
            searchRanked.remove(searchRanked.keys.firstOrNull() ?: break)
        }
        searchRanked[query] = ranked
        ranked.forEach { r -> r.song?.let(::cacheSong) } // [KO] bounded: see cacheSong
    }

    /**
     * What the car lists for a search: YouTube's results, else matching downloads
     * and device files (which play with no signal), else a "No results" row.
     *
     * Sectioned with a header each; a header groups only consecutive rows, so results are
     * gathered by kind. A top artist or album leads on its own, then Songs, since a driver
     * mostly searches to play; the other kinds follow in YouTube's ranking. Gathering every
     * artist into the top hit's section put look-alike artists above the songs.
     */
    private suspend fun searchItems(query: String, ranked: List<SearchResult>): List<MediaItem> {
        val top = (ranked.firstOrNull() as? SearchResult.Browse)?.takeIf { it.song == null }
        val topTitle = when (top?.item?.type) {
            BrowseType.ARTIST -> R.string.top_artist
            BrowseType.ALBUM -> R.string.top_album
            else -> null
        }
        val lead = if (topTitle != null) listOf(topTitle to listOf<SearchResult>(top!!)) else emptyList()
        val rest = (if (topTitle != null) ranked.drop(1) else ranked).groupBy(::searchSectionOf).toList()
            .sortedBy { (section, _) -> if (section == R.string.songs) 0 else 1 }
        return (lead + rest).flatMap { (section, results) ->
            results.map { r ->
                val item = r.song?.toMediaItem() ?: browseItemToGridItem((r as SearchResult.Browse).item)
                section?.let { item.inGroup(getString(it)) } ?: item
            }
        }
            .ifEmpty { offlineMatches(query).map { it.toMediaItem() } }
            .ifEmpty { listOf(createInfoItem("msg:no_results", getString(R.string.no_results))) }
    }

    /** The section a search result is listed under; null for kinds with no heading of their own. */
    private fun searchSectionOf(result: SearchResult): Int? = when {
        result.song?.isPodcast == true -> R.string.episodes
        result.song != null -> R.string.songs
        else -> when ((result as SearchResult.Browse).item.type) {
            BrowseType.ARTIST -> R.string.artists
            BrowseType.ALBUM -> R.string.albums
            BrowseType.PLAYLIST -> R.string.playlists
            else -> null
        }
    }

    /** Android Auto's section header for consecutive rows sharing [title]. */
    private fun MediaItem.inGroup(title: String): MediaItem = buildUpon().setMediaMetadata(
        mediaMetadata.buildUpon().setExtras(
            Bundle(mediaMetadata.extras ?: Bundle.EMPTY).apply { putString(CONTENT_STYLE_GROUP_TITLE, title) },
        ).build(),
    ).build()

    /** Downloads and device files whose title and artist hold every word of [query]. */
    private suspend fun offlineMatches(query: String): List<Song> {
        if (query.isBlank()) return emptyList()
        return (Downloads.getDownloadedSongs(this) + LocalMediaRepository.getLocalMusic(this))
            .filter { offlineQueryMatches(query, it.title, it.artist) }
            // Best first: voice plays the top row, and "One by U2" should mean U2's One.
            .sortedByDescending { offlineMatchScore(query, it.title, it.artist) }
            .distinctBy { it.videoId }
            .take(MAX_AUTO_PAGE_SIZE)
            .onEach(::cacheSong) // [KO] bounded: see cacheSong
    }

    /**
     * A voice request's queue. "Play <artist|album|playlist>" plays that top hit's
     * songs; anything else, a song search; with no signal, matching offline songs.
     */
    private suspend fun voiceSongs(query: String): List<Song> = coroutineScope {
        val songSearch = async {
            withTimeoutOrNull(3000L) {
                runCatching { YtMusicRepository.search(query, SearchFilter.SONGS).getOrNull() }.getOrNull()
                    ?.mapNotNull { (it as? SearchResult.Track)?.song }
            }.orEmpty()
        }
        val ranked = searchRanked[query] ?: searchAll(query).also { storeSearchResults(query, it) }
        val topHit = (ranked.firstOrNull() as? SearchResult.Browse)?.item
        val fromTopHit = topHit?.let { browsePage(it.browseId).first?.songs }.orEmpty()
        if (fromTopHit.isNotEmpty()) songSearch.cancel()
        fromTopHit.ifEmpty { songSearch.await() }
            .ifEmpty { offlineMatches(query) }
            .onEach(::cacheSong) // [KO] bounded: see cacheSong
    }

    private val browsePages = ShortLivedCache<String, Pair<YtMusicRepository.SongPage, String?>>(
        ttlMs = 60_000L,
        maxEntries = 8,
        now = SystemClock::elapsedRealtime,
    )

    /** [fetchBrowsePage], served again for a minute: the car often goes back and reopens a list. */
    private suspend fun browsePage(id: String, browseId: String = id): Pair<YtMusicRepository.SongPage?, String?> {
        // Keyed by account too, so a switch never shows the last account's list (VLLM, private
        // playlists); and only kept if the account didn't change during the fetch.
        val identity = com.music.bitchord.data.innertube.Innertube.identity
        val key = "$identity|$id|$browseId"
        browsePages.get(key)?.let { return it }
        val (page, artistName, complete) = fetchBrowsePage(id, browseId)
        // A blip's empty page or an artist's top-songs fallback is worth retrying on the next open.
        if (complete && page != null && page.songs.isNotEmpty() &&
            identity == com.music.bitchord.data.innertube.Innertube.identity
        ) {
            browsePages.put(key, page to artistName)
        }
        return page to artistName
    }

    /**
     * A browse folder's first page of songs, plus the artist's name when [id] is
     * an artist; a null page when it didn't load in time.
     */
    /** The page, the artist's name for an artist, and false when the page is only a fallback. */
    private suspend fun fetchBrowsePage(id: String, browseId: String): Triple<YtMusicRepository.SongPage?, String?, Boolean> {
        var artistName: String? = null
        var complete = true
        val page = withTimeoutOrNull(2500L) {
            // An artist has no track list of its own: its landing page links one,
            // and carries its top songs meanwhile.
            if (id.startsWith("UC")) {
                val landing = YtMusicRepository.artistLanding(id).getOrNull() ?: return@withTimeoutOrNull null
                artistName = landing.name
                landing.moreSongsBrowseId
                    ?.let { withTimeoutOrNull(1500L) { YtMusicRepository.browseSongs(it).getOrNull() } }
                    ?.takeIf { it.songs.isNotEmpty() }
                    ?: YtMusicRepository.SongPage(landing.songs, null).also { complete = false }
            } else {
                YtMusicRepository.browseSongs(browseId).getOrNull()
                    ?: if (browseId != id) YtMusicRepository.browseSongs(id).getOrNull() else null
            }
        }
        return Triple(page, artistName, complete)
    }

    private fun browseItemToGridItem(item: BrowseItem): MediaItem = createGridPlaylistItem(
        mediaId = "browse:${item.browseId}",
        title = item.title,
        subtitle = item.subtitle,
        artworkUrl = item.thumbnailUrl,
        mediaType = when (item.type) {
            BrowseType.ALBUM -> MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS
            BrowseType.ARTIST -> MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS
            else -> MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS
        },
    )

    /**
     * How a folder's songs are laid out. Quick picks and Recents are for browsing by eye,
     * so a grid of large covers; everything long (Liked songs, playlists, downloads)
     * stays a list, which reads and scrolls better past a screenful.
     */
    private fun playableStyleFor(folderId: String): Int =
        if (folderId == MEDIA_QUICK_PICKS_ID || folderId == MEDIA_RECENTS_ID) CONTENT_STYLE_GRID_ITEM_HINT_VALUE
        else CONTENT_STYLE_LIST_ITEM_HINT_VALUE

    private fun createFolderItem(
        mediaId: String,
        title: String,
        subtitle: String? = null,
        mediaType: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
        isGrid: Boolean = false,
    ): MediaItem {
        val style = if (isGrid) CONTENT_STYLE_GRID_ITEM_HINT_VALUE else CONTENT_STYLE_LIST_ITEM_HINT_VALUE
        val extras = buildContentStyleBundle(style, playableStyleFor(mediaId))
        // Root tabs and Library's rows draw an icon beside their label on the head unit.
        val icon = when (mediaId) {
            MEDIA_QUICK_PICKS_ID -> R.drawable.ic_auto_tab_quick_picks
            MEDIA_RECENTS_ID -> R.drawable.ic_auto_tab_recent
            MEDIA_LIKED_ID -> R.drawable.ic_auto_tab_liked
            MEDIA_MORE_ID -> R.drawable.ic_auto_tab_library
            MEDIA_PLAYLISTS_ID -> R.drawable.ic_auto_row_playlists
            MEDIA_EXPLORE_ID -> R.drawable.ic_auto_row_explore
            MEDIA_DOWNLOADS_ID -> R.drawable.ic_auto_row_downloads
            MEDIA_LOCAL_MUSIC_ID -> R.drawable.ic_auto_row_on_device
            MEDIA_PARTY_ID -> R.drawable.ic_auto_row_party
            else -> null
        }
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setArtworkUri(icon?.let { Uri.parse("android.resource://$packageName/$it") })
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(if (isGrid && mediaType == MediaMetadata.MEDIA_TYPE_FOLDER_MIXED) MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS else mediaType)
                    .setExtras(extras)
                    .build(),
            )
            .build()
    }

    private fun ShelfItem.toSongOrNull(): Song? {
        val id = videoId ?: return null
        return Song(
            videoId = id,
            title = title,
            artist = InnertubeParser.artistFromSubtitle(subtitle),
            thumbnailUrl = thumbnailUrl,
        )
    }

    private fun createLoginPromptItem(): MediaItem =
        createInfoItem("msg:login_required", getString(R.string.auto_login_title), getString(R.string.auto_login_subtitle))

    private fun createInfoItem(mediaId: String, title: String, subtitle: String? = null): MediaItem =
        MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setIsBrowsable(false)
                    .setIsPlayable(false)
                    .setExtras(
                        buildContentStyleBundle(CONTENT_STYLE_LIST_ITEM_HINT_VALUE, CONTENT_STYLE_LIST_ITEM_HINT_VALUE).apply {
                            // Always a row, even in a grid folder (Quick picks, the party): as a tile
                            // it's a cover-sized warning sign with its words cut off.
                            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, CONTENT_STYLE_LIST_ITEM_HINT_VALUE)
                        },
                    )
                    .build(),
            )
            .build()

    /**
     * The ended bounded context played again from its first song, rebuilt from the
     * registry's full record rather than the player's trimmed window. Main thread.
     */
    private fun restartEndedContext(): MediaSession.MediaItemsWithStartPosition? {
        // In a party the shared queue is PartySync's to change, not this request's.
        if (ListenTogether.state.value.inParty) return null
        val context = boundedContextRegistry.snapshot()
            ?.takeIf { it.contextToken == boundedContextToken && it.songs.isNotEmpty() } ?: return null
        val first = context.songs.first()
        val source = boundedContextSource ?: QueueSource(
            first.playbackSource ?: return null,
            first.playbackSourceType ?: return null,
            first.playbackSourceId,
        )
        val token = BoundedContextRequests.put(
            BoundedContextRequests.Request(
                songs = context.songs,
                startIndex = 0,
                source = source,
                continuationToken = context.continuationToken,
                shuffle = QueueShuffle.enabled.value,
            ),
        )
        val result = prepareBoundedContext(checkNotNull(BoundedContextRequests.take(token)))
        if (result == null) {
            BoundedContextRequests.discard(token)
            return null
        }
        return MediaSession.MediaItemsWithStartPosition(result.mediaItems, result.startIndex, 0L)
    }

    /**
     * The party, SharePlay-style: first a large tile with the invite QR, so a passenger
     * can scan it off the car screen and join from their own phone; then who's listening.
     */
    private fun partyItems(): List<MediaItem> =
        if (!ListenTogether.state.value.inParty) listOf(createInfoItem("msg:party_ended", getString(R.string.auto_party_ended)))
        else listOfNotNull(partyInviteTile()) + partyListeners()

    /** Library's party row, with how many are listening; null when there's no party. */
    private fun partyFolderItem(): MediaItem? {
        val state = ListenTogether.state.value
        if (!state.inParty) return null
        val listening = if (state.connection != ListenTogether.Connection.LIVE) {
            getString(R.string.listen_together_reconnecting)
        } else {
            getString(R.string.listen_together_listening, state.members.size, state.maxMembers)
        }
        return createFolderItem(MEDIA_PARTY_ID, getString(R.string.listen_together), subtitle = listening, mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, isGrid = true)
    }

    private fun partyInviteTile(): MediaItem? {
        val code = ListenTogether.state.value.code ?: return null
        return MediaItem.Builder()
            .setMediaId(MEDIA_PARTY_LISTENERS_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    // Short enough not to be cut off under a grid tile.
                    .setTitle(getString(R.string.listen_together_scan_qr))
                    .setSubtitle(code)
                    .setArtworkUri(Uri.parse(CarArtwork.QR_PREFIX + ListenTogether.inviteLink(code)))
                    // Browsable so the car draws it as a grid tile, big enough to scan; it opens the listeners.
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .setExtras(buildContentStyleBundle(CONTENT_STYLE_LIST_ITEM_HINT_VALUE, CONTENT_STYLE_LIST_ITEM_HINT_VALUE))
                    .build(),
            )
            .build()
    }

    /** Who's in the party: Host, You and Away as the phone's member list shows them. */
    private fun partyListeners(): List<MediaItem> {
        val state = ListenTogether.state.value
        if (!state.inParty) return emptyList()
        return state.members.map { member ->
            val tags = listOfNotNull(
                getString(R.string.listen_together_host).takeIf { member.isHost },
                getString(R.string.listen_together_you).takeIf { member.memberId == state.you?.memberId },
                getString(R.string.listen_together_away).takeIf { !member.connected },
            )
            val row = createInfoItem("msg:party_member|${member.memberId}", member.displayName, tags.joinToString(" · ").ifEmpty { null })
            // An info row, so a list row under the QR's tile: a name with a small avatar.
            row.buildUpon()
                .setMediaMetadata(row.mediaMetadata.buildUpon().setArtworkUri(member.avatarUrl?.let(Uri::parse)).build())
                .build()
        }
    }

    /** Now Playing's "Create a party": the same party the phone's Listen together starts. */
    private fun startPartyFromCar() {
        if (ListenTogether.state.value.inParty || partyStartJob?.isActive == true) return
        if (!ListenTogether.canJoin()) {
            promptSignIn()
            return
        }
        partyStartJob = scope.launch {
            try {
                ListenTogether.createParty().onFailure { e ->
                    if ((e as? ListenTogether.PartyException)?.code == "not_signed_in") promptSignIn()
                    else reportCarError(getString(R.string.auto_unavailable_title))
                }
            } finally {
                partyStartJob = null
                refreshCustomLayouts()
            }
        }
        refreshCustomLayouts()
    }

    private var partyStartJob: Job? = null

    /**
     * Leaving takes two taps a few seconds apart: the car has no way back in (no join,
     * and the QR goes with the party), and the button sits beside Like and Shuffle.
     */
    private fun leavePartyFromCar() {
        if (!ListenTogether.state.value.inParty) return
        val now = SystemClock.elapsedRealtime()
        if (now < partyLeaveArmedUntil) {
            partyLeaveArmedUntil = 0L
            refreshCustomLayouts()
            scope.launch { ListenTogether.leaveParty() }
            return
        }
        partyLeaveArmedUntil = now + PARTY_LEAVE_CONFIRM_MS
        refreshCustomLayouts()
        // The icon swap alone is easy to miss at a glance; the car says it in words too.
        reportCarError(getString(R.string.auto_party_leave_confirm))
        scope.launch {
            delay(PARTY_LEAVE_CONFIRM_MS)
            refreshCustomLayouts()
        }
    }

    private var partyLeaveArmedUntil = 0L

    private fun resumeItem(): MediaItem? = LastPlayed.load()?.let {
        it.songs[it.index].toMediaItem().buildUpon().setMediaId(MEDIA_RESUME_ID).build()
    }

    /**
     * Sign-in as a button the car can show: Android Auto reads error-resolution
     * extras off the platform session, which only the notification controller reaches.
     */
    private fun promptSignIn() {
        // Once a minute at most: the car may load several signed-out tabs at once.
        val now = SystemClock.elapsedRealtime()
        if (now - lastSignInPromptAt < SIGN_IN_PROMPT_INTERVAL_MS) return
        lastSignInPromptAt = now
        val extras = Bundle().apply {
            putString(MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_LABEL_COMPAT, getString(R.string.sign_in))
            putParcelable(MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_INTENT_COMPAT, sessionActivity())
        }
        reportCarError(getString(R.string.auto_login_title), SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, extras)
    }

    @Volatile private var lastSignInPromptAt = Long.MIN_VALUE / 2

    /**
     * "Only the host can control the music": what the phone says, for a refusal at the
     * session's door. At most every few seconds: a held skip or a scrub refuses many times.
     */
    private fun reportPartyLocked() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPartyLockedReportAt < PARTY_LOCKED_REPORT_INTERVAL_MS) return
        lastPartyLockedReportAt = now
        reportCarError(getString(R.string.listen_together_host_only_notice))
    }

    private var lastPartyLockedReportAt = Long.MIN_VALUE / 2

    /** A non-fatal error the car shows the driver; it reads errors off the platform session. */
    private fun reportCarError(message: String, code: Int = SessionError.ERROR_UNKNOWN, extras: Bundle = Bundle.EMPTY) {
        scope.launch(Dispatchers.Main) {
            val session = mediaSession ?: return@launch
            val controller = session.getMediaNotificationControllerInfo() ?: return@launch
            session.sendError(controller, SessionError(code, message, extras))
        }
    }

    private fun loadFailedItem(id: String): MediaItem = createInfoItem(
        "msg:load_failed|$id",
        getString(R.string.auto_unavailable_title),
        getString(R.string.auto_empty_playlists_subtitle),
    )

    private fun unavailableItem(id: String): MediaItem = createInfoItem(
        "msg:unavailable|$id",
        getString(R.string.auto_unavailable_title),
        getString(R.string.auto_unavailable_subtitle),
    )

    /**
     * A music video's still as the session shows it: [CarArtworkProvider]'s square crop. The car
     * loads its player's and queue's artwork from this URI itself, and a still drawn whole sits
     * letterboxed there; the app's own controllers read the original back through [CarArtwork.original].
     */
    private fun squareStills(metadata: MediaMetadata): MediaMetadata =
        metadata.artworkUri?.toString()?.let { CarArtwork.squareStill(it, "$packageName.carart") }
            ?.let { metadata.buildUpon().setArtworkUri(Uri.parse(it)).build() }
            ?: metadata

    /**
     * The speed the session shows: in a car, the listener's own, not the tempo match's.
     * After a mixed song change CrossfadeController eases the new song's speed back a step
     * a beat, each step a fresh playback state, and Android Auto redraws its queue from the
     * top on every one: a driver scrolling it was thrown back up for the length of the ease.
     * The car's progress bar runs up to about a second behind until the next skip or seek.
     */
    private fun carSpeed(parameters: PlaybackParameters): PlaybackParameters =
        if (inCar) parameters.withSpeed(AppSettings.playbackSpeed.value) else parameters

    /** A remote cover swapped for [CarArtworkProvider]'s, the only kind a car's browse screen draws. */
    /**
     * The first [INLINE_COVERS] rows with their cover inside them, [INLINE_COVER_PX] square.
     * Android Auto draws a row's own bitmap at full size, but a cover it loads from a URI (the
     * provider's) comes out at about a third of the tile: blocky in its grids, whatever size the
     * provider serves. A cover not ready within [INLINE_COVER_TIMEOUT_MS] leaves its row with
     * the URI alone, as before.
     */
    private suspend fun List<MediaItem>.withInlineCovers(): List<MediaItem> = coroutineScope {
        mapIndexed { index, item ->
            val url = item.mediaMetadata.artworkUri?.toString()?.takeIf {
                index < INLINE_COVERS && !it.startsWith(CarArtwork.QR_PREFIX) && CarArtwork.register(it) != null
            }
            async {
                val bytes = url?.let {
                    withTimeoutOrNull(INLINE_COVER_TIMEOUT_MS) {
                        runCatching { CarArtwork.coverBytes(this@PlaybackService, it, INLINE_COVER_PX) }.getOrNull()
                    }
                }
                if (bytes == null) item
                else item.buildUpon()
                    .setMediaMetadata(item.mediaMetadata.buildUpon().setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER).build())
                    .build()
            }
        }.awaitAll()
    }

    private fun MediaItem.forCar(): MediaItem {
        val key = mediaMetadata.artworkUri?.toString()?.let { it.artworkAt(CarArtwork.sizePx) ?: it }
            ?.let(CarArtwork::register)
        val explicit = mediaMetadata.extras?.getBoolean(EXTRA_EXPLICIT) == true
        // toMediaItem points a track that is on disk at its file, so this means "plays with no
        // signal" wherever the row came from: Downloads, device files, offline Quick picks, search.
        val offline = localConfiguration?.uri?.scheme.let { it == "file" || it == "content" }
        if (key == null && !explicit && !offline) return this
        val metadata = mediaMetadata.buildUpon()
        if (key != null) metadata.setArtworkUri(Uri.parse("content://$packageName.carart/$key"))
        // The car's own badges; it can't read the app's private extras.
        if (explicit || offline) {
            metadata.setExtras(
                Bundle(mediaMetadata.extras ?: Bundle.EMPTY).apply {
                    if (explicit) putLong(MediaConstants.EXTRAS_KEY_IS_EXPLICIT, MediaConstants.EXTRAS_VALUE_ATTRIBUTE_PRESENT)
                    if (offline) putLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS, MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED)
                },
            )
        }
        return buildUpon().setMediaMetadata(metadata.build()).build()
    }

    internal companion object {
        /** How often Karaoke's masks hear the playhead and its button its status. */
        const val KARAOKE_TICK_MS = 250L
        const val MEDIA_ROOT_ID = "root"
        const val MEDIA_RECENTS_ID = "recents"
        const val MEDIA_QUICK_PICKS_ID = "quick_picks"
        const val MEDIA_PLAYLISTS_ID = "playlists"
        const val MEDIA_MORE_ID = "more"
        const val MEDIA_LIKED_ID = "liked"
        const val MEDIA_RESUME_ID = "resume"
        /** A song list's Shuffle row: this prefix and the list's browse-context token. */
        const val AUTO_SHUFFLE_PREFIX = "auto-shuffle:"
        /** Rows per page that carry their cover inline; a car's first screens, not a whole library. */
        const val INLINE_COVERS = 20
        /** Fills a grid tile at 160 and 240 dpi: Android Auto draws a 256px cover short of a 166px tile. */
        const val INLINE_COVER_PX = 320
        const val INLINE_COVER_TIMEOUT_MS = 1_500L
        /** Library's Explore: YouTube's moods & genres. */
        const val MEDIA_EXPLORE_ID = "explore"
        /** androidx.car.app's car-connection contract: provider, column, "not connected", and its broadcast. */
        val CAR_CONNECTION_URI: Uri = Uri.parse("content://androidx.car.app.connection")
        const val CAR_CONNECTION_STATE = "CarConnectionState"
        const val CAR_CONNECTION_NONE = 0
        const val CAR_CONNECTION_UPDATED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"
        /** Android Auto's root hint: the pixel size it draws browse artwork at. */
        const val MEDIA_ART_SIZE_HINT = "android.media.extras.MEDIA_ART_SIZE_HINT_PIXELS"
        /** Android Auto's own version of that hint, which is what it actually sends. */
        const val AUTO_BROWSER_ICON_SIZE = "com.google.android.gms.car.media.BrowserIconSize"
        /** Android Auto's section header for consecutive browse rows. */
        const val CONTENT_STYLE_GROUP_TITLE = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"
        const val MEDIA_PARTY_ID = "party"
        const val MEDIA_PARTY_LISTENERS_ID = "party_listeners"
        const val PARTY_LEAVE_CONFIRM_MS = 4_000L
        const val PARTY_LOCKED_REPORT_INTERVAL_MS = 5_000L
        const val SIGN_IN_PROMPT_INTERVAL_MS = 60_000L
        /** How long a failed fetch is trusted before trying again. */
        const val FAILURE_MEMO_MS = 15_000L
        /** See [scheduleForeignCachePurge]: comfortably past the longest crossfade. */
        const val FOREIGN_CACHE_PURGE_DELAY_MS = 30_000L
        /** How many upcoming tracks [scheduleForeignCachePurge] leaves alone for read-ahead and Automix. */
        const val FOREIGN_CACHE_KEEP_AHEAD = 3
        const val MEDIA_DOWNLOADS_ID = "downloads"
        const val MEDIA_LOCAL_MUSIC_ID = "local_music"
        const val MAX_AUTO_PAGE_SIZE = 50
        const val MAX_AUTO_SEARCH_QUERY_CHARS = 200
        const val MAX_AUTO_SEARCH_CACHE_ENTRIES = 20
        /** Ceiling for [songCache]; see [cacheSong]. */
        const val MAX_SONG_CACHE_ENTRIES = 2_048
        /** Rate limit for listener-requested quality retries. */
        const val MANUAL_UPGRADE_COOLDOWN_MS = 30_000L

        // Android Auto Content Style Hints
        const val EXTRA_CONTENT_STYLE_SUPPORTED = "android.media.browse.extra.CONTENT_STYLE_SUPPORTED"
        const val EXTRA_CONTENT_STYLE_SUPPORTED_AX = "androidx.media.contentstyle.CONTENT_STYLE_SUPPORTED"
        const val EXTRA_CONTENT_STYLE_BROWSABLE_HINT = "android.media.browse.extra.CONTENT_STYLE_BROWSABLE_HINT"
        const val EXTRA_CONTENT_STYLE_PLAYABLE_HINT = "android.media.browse.extra.CONTENT_STYLE_PLAYABLE_HINT"
        const val EXTRA_CONTENT_STYLE_BROWSABLE_HINT_AX = "androidx.media.contentstyle.CONTENT_STYLE_BROWSABLE_HINT"
        const val EXTRA_CONTENT_STYLE_PLAYABLE_HINT_AX = "androidx.media.contentstyle.CONTENT_STYLE_PLAYABLE_HINT"
        const val EXTRA_CONTENT_STYLE_BROWSABLE_HINT_LEGACY = "androidx.media.utils.CONTENT_STYLE_BROWSABLE_HINT"
        const val EXTRA_CONTENT_STYLE_PLAYABLE_HINT_LEGACY = "androidx.media.utils.CONTENT_STYLE_PLAYABLE_HINT"
        const val CONTENT_STYLE_LIST_ITEM_HINT_VALUE = 1
        const val CONTENT_STYLE_GRID_ITEM_HINT_VALUE = 4
        /**
         * Shared by both players. Identical on purpose: they take turns being
         * the session, and a difference here would be an audible change of
         * routing at the handoff.
         */
        val AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        /** Length of a FLAC STREAMINFO block, which the format fixes at 34 bytes. */
        const val STREAM_INFO_BYTES = 34

        const val CHANNEL_ID = "bitchord_playback"
        const val SESSION_ID = "BitChordPlayback"

        /** How often played-seconds are sampled off the player. */
        const val PROGRESS_SAMPLE_MS = 5_000L

        /**
         * How long the playhead has to run on its own after a seek before the
         * direct window may open. Long enough that a scrub, which is a burst
         * of seeks, never counts as having reached the end of a track.
         */
        const val SEEK_SETTLE_MS = 2_000L

        /** Floor on the speed the window divides by, so a near-zero speed cannot stretch it to forever. */
        const val MIN_WINDOW_SPEED = 0.25f

        /** How long an AudioTrack-reason hint stays valid for the next event. */
        const val AUDIO_TRACK_REASON_TTL_MS = 10_000L

        /**
         * How often the playhead is written back while playing. The restore
         * point only has to be roughly where the listener was; pause, track
         * change and service stop write it exactly.
         */
        const val PLAYBACK_STATE_SAVE_MS = 30_000L

        /** Bounds on a track's normalization gain, in millibels: the range the platform LoudnessEnhancer this replaced accepted. */
        const val MIN_LOUDNESS_GAIN_MB = -1500
        const val MAX_LOUDNESS_GAIN_MB = 300

        /** How long [scheduleLoudnessRetry] waits for a still-resolving figure. */
        const val LOUDNESS_RETRY_MS = 6_000L

        /**
         * How long [scheduleResonanceThreshold] waits before looking again when
         * the track's duration is not known yet.
         */
        const val RESONANCE_THRESHOLD_RETRY_MS = 10_000L

        /**
         * How long a Discord teardown may spend clearing the presence before the
         * socket is closed out from under it.
         *
         * Closing the gateway ends the session, which clears the card on
         * Discord's side anyway — the explicit clear only makes it immediate. So
         * this is a bound on politeness, not on correctness, and it is short
         * because whatever is tearing down is waiting on it.
         */
        const val DISCORD_TEARDOWN_TIMEOUT_MS = 3_000L

        /** Upper bound per range; [PlayerClient.rangeBytesFor] narrows it per client. */
        const val STREAM_CHUNK_BYTES = 1L * 1024 * 1024

        /** Shortest gap "skip silence" is allowed to touch. */
        const val MIN_SILENCE_US = SilenceSkipper.MIN_SILENCE_US

        /** Past any song, so the byte ceiling is what stops loading. */
        const val FAR_BUFFER_MS = 15 * 60 * 1000

        /**
         * A short nudge backwards, and no more: this shares the byte ceiling
         * chosen by [bufferCeilingBytes] with the read-ahead it would otherwise
         * starve.
         */
        const val BACK_BUFFER_MS = 30 * 1000

        /** Enough to cover the decoder's own latency, not seconds of dead air. */
        const val START_PLAYBACK_MS = 500

        /** More room after a stall than at the start — see the load control. */
        const val RESUME_PLAYBACK_MS = 2_000

        /**
         * Outer cap on stream resolution. Individual client calls and probes
         * have their own timeouts, but iterating all seven plus the NewPipe
         * fallback can accumulate far beyond what a listener should wait.
         *
         * The NewPipe fallback alone — a scrape of the watch page, shaped
         * harder than anything else this app asks Google for — routinely
         * takes 45-90s on its own when every player client is bot-checked, a
         * state that has become the common case rather than the rare one. A
         * cap shorter than that doesn't bound the wait; it cancels the
         * resolve just as it was about to succeed, and the retry that
         * follows restarts the same slow walk from zero, so the listener
         * waits *longer* under a tighter cap than a looser one.
         */
        const val RESOLVE_TIMEOUT_MS = 120_000L

        /**
         * Cap on offering a YouTube track to a higher-ranked source.
         *
         * Nothing like [RESOLVE_TIMEOUT_MS], because the two are not the same
         * kind of wait: that one bounds the only way to hear the track, this
         * one bounds an optional upgrade over a stream YouTube will serve
         * anyway. Generous enough for a cold module — index fetch, JS
         * download, engine init, search, then the stream URL — and short
         * enough that a dead server costs a pause rather than a stall.
         */
        const val SUBSTITUTE_TIMEOUT_MS = 20_000L

        /**
         * How much of a track has to be left for a mid-track quality swap to
         * be worth the break in the audio it costs.
         */
        const val UPGRADE_MIN_REMAINING_MS = 20_000L

        /** How often to recheck [CrossfadeController.isTransitioning] while an upgrade waits on one. */
        const val UPGRADE_CROSSFADE_POLL_MS = 250L

        /**
         * Longest an upgrade waits on a crossfade before giving up and
         * checking once more, authoritatively, right at the swap point. Well
         * past the longest transition either mode plans — 12s for a manual
         * crossfade, or a Automix's own beat-bounded overlap, plus its arm
         * lead — so this is a guard against something stuck, not a limit
         * expected to bind in the ordinary case.
         */
        const val UPGRADE_CROSSFADE_WAIT_TIMEOUT_MS = 20_000L

        /**
         * How long a transition has to have been over before an upgrade may cut
         * into the track it handed to.
         *
         * Not a second guard on the same thing as
         * [UPGRADE_CROSSFADE_WAIT_TIMEOUT_MS]'s loop, which only keeps the swap
         * out of a blend *in flight*. This is about the moment just after one:
         * the mix resolves, and the music stops a quarter of a second later for
         * a rebuild the listener has no reason to connect to bitrate. Long
         * enough for the new track to have established itself as the thing
         * playing, short enough that an upgrade is not being meaningfully
         * delayed — and it applies only where a transition actually ran, so the
         * ordinary swap, minutes from any blend, is as immediate as it was.
         */
        const val UPGRADE_AFTER_CROSSFADE_MS = 5_000L

        /**
         * How long a replacement gets to report a length before it is
         * disbelieved.
         *
         * This is silence, not patience: the swap has already cut the audio,
         * and the track sits in `STATE_BUFFERING` for the whole of it before
         * the old stream comes back. It was cut from eight seconds to two and
         * a half on the strength of "a replacement that works reports its
         * length in well under a tenth of this" — which was true of what the
         * swap landed on at the time, and is not true of a FLAC. Measured
         * here, an upgrade to a 16-bit Qobuz stream was still buffering its
         * first chunk when the window closed:
         *
         * ```
         *   upgrade reverted: replacement reports -9223372036854775807ms
         *     against 259141ms (state=2, buffered=5002ms)
         * ```
         *
         * — a working FLAC thrown away for being slower to open than a lossy
         * MP4, which is the one thing this feature exists to fetch. The
         * failure the short window was protecting against is caught by state
         * now rather than by the clock (see [watchUpgrade]), so the ceiling
         * only bounds the genuinely stuck case, and can afford to be long
         * enough for a large file over a phone connection.
         */
        const val UPGRADE_PROVE_MS = 10_000L
        const val UPGRADE_PROVE_STEP_MS = 200L

        /**
         * How long an upgrade gets to prove itself before the swap is dropped.
         *
         * Nothing like [UPGRADE_PROVE_MS], and for one reason: that window is
         * silence and this one is music. The audition runs on a player nobody
         * is listening to while the old stream plays through the whole of it,
         * so the only thing a longer ceiling costs is a decoder held open a
         * few seconds more. Generous enough for a cold hi-res FLAC over a
         * phone connection, since a stream slow to open is exactly the one
         * this feature exists to fetch and exactly the one the old
         * cut-then-wait order threw away.
         */
        const val UPGRADE_AUDITION_MS = 25_000L

        /**
         * How long a candidate has to deliver its first megabyte before the
         * next one is tried. A stream that needs longer than this is the
         * reported `auditioning … at 0 / 65536 / 1048576` crawl: spending the
         * full audition timeout on it only delays the source that would work.
         */
        const val UPGRADE_FIRST_MB_MS = 3_000L

        /** How many same-tier candidates a manual upgrade may try in one go. */
        const val MAX_UPGRADE_CANDIDATES = 3

        /** How long a resume candidate gets to prove itself before the next is tried. */
        const val RESUME_VERIFY_TIMEOUT_MS = 10_000L

        /**
         * How far past the listener an upgrade has to be buffered before it is
         * allowed to take over.
         *
         * This is the number that makes the swap inaudible. Everything inside
         * this window is on disk by the time the real player asks for it, so
         * the seam is a decoder init rather than a round trip to a CDN. It has
         * to cover the drift as well: the track keeps playing while the
         * audition buffers, so the swap lands some seconds past where the
         * audition started, and a window shorter than the audition takes would
         * put the swap point back on the network. Twelve seconds is comfortably
         * more than either.
         */
        const val UPGRADE_PREBUFFER_MS = 12_000L

        /**
         * How much of the upgraded file's opening is fetched before the
         * audition starts — see [AudioCache.warmRange] for why the audition
         * cannot be relied on to leave it behind.
         *
         * A megabyte because a FLAC header is not a header: STREAMINFO is 34
         * bytes, but the seek table, the tags and an embedded cover in front of
         * the first audio frame routinely run to hundreds of kilobytes, and a
         * range that stops short of the first frame buys nothing at all.
         */
        const val UPGRADE_HEADER_BYTES = 1L * 1024 * 1024

        /** Loaded media bytes an audition needs before its buffered position is believed. */
        const val MIN_PROVEN_LOAD_BYTES = UPGRADE_HEADER_BYTES

        /** The floor for a fully buffered short track: 32 kbps, below any real stream. */
        const val MIN_SHORT_TRACK_BYTES_PER_SECOND = 4_000L
        const val MIN_SHORT_TRACK_BYTES = 16L * 1024

        /**
         * Opening fetched after an upgrade so the track stays analysable. Four
         * megabytes is a little over twelve seconds of lossless — the shortest
         * window Automix's head pass accepts — and many times that for a
         * compressed rendition, which simply finishes sooner.
         */
        const val ANALYSIS_HEAD_BYTES = 4L * 1024 * 1024

        /**
         * The audition's own buffer, in time and in bytes.
         *
         * Both well past [FAR_BUFFER_MS]'s byte ceiling, and deliberately: this
         * player has to end up [UPGRADE_PREBUFFER_MS] ahead of a position that
         * keeps moving while it works, so what it needs is the window plus
         * however long it took to fill — and at 4.6Mbit/s a hi-res FLAC eats
         * eight megabytes in under fifteen seconds. Transient, and freed with
         * the player a moment later.
         */
        const val AUDITION_BUFFER_MS = 40_000

        const val AUDITION_BUFFER_BYTES = 24 * 1024 * 1024

        /**
         * The pause between releasing the audition player and swapping onto
         * what it cached. Same reason as [RECOVERY_DELAY_MS] — Media3 lets go
         * of a cache entry as the source is released, not as the call returns —
         * and free here, because the old stream is still playing.
         */
        const val AUDITION_RELEASE_MS = 250L

        /**
         * How long the second look waits for the playing track to report its
         * own length before giving up and going on the claimed one.
         *
         * Costs nothing when it isn't needed — a prepared track answers on the
         * first poll — and it runs with the music still playing, so what it
         * spends is patience rather than silence.
         */
        const val DURATION_SETTLE_MS = 8_000L

        /** How many times one track is picked up off the floor — see [recoverFrom]. */
        const val MAX_RECOVERIES = 2

        /**
         * How many tracks in a row may be skipped for a plain playback error
         * before the queue is left alone — see [skipReason]. Sized to walk a
         * short run of broken tracks without walking an entire queue that is
         * only failing because there is no connection behind it.
         */
        const val MAX_CONSECUTIVE_SKIPS = 4

        /**
         * How far into an exception's causes a resolver verdict is looked for.
         * Media3 wraps twice on this path and the coroutine machinery may add
         * one; nothing nests deeper. See [permanentReason].
         */
        const val PERMANENT_CAUSE_DEPTH = 8

        /**
         * The pause before a retry. Media3 refuses to remove a cache entry a
         * reader still holds, and the reader is let go asynchronously as the
         * failed source is released, so the discard needs a moment to land
         * before the same track is asked for again.
         */
        const val RECOVERY_DELAY_MS = 350L

        /**
         * How long a mid-play re-resolve may take before the failure path moves
         * on. The buffer is the budget; this only bounds one walk of the client
         * ladder plus its proxy fallback.
         */
        const val MID_PLAY_RESOLVE_TIMEOUT_MS = 10_000L

        /**
         * How long an alternate-version search may take before the track is
         * skipped. The old path spent three full resolve walks (~25s) on an id
         * that could never play; this bounds the replacement search to less
         * than one of those attempts while still allowing a song search and a
         * video search to answer.
         */
        const val ALTERNATE_LOOKUP_TIMEOUT_MS = 12_000L

        /**
         * How long a definitive failure waits for another upload before moving
         * to the next track. The reported takedown spent 26s on three walks of
         * an id that could never play; the target after the verdict is three
         * seconds, including [RECOVERY_DELAY_MS] and the discard.
         */
        const val DEFINITIVE_ALTERNATE_TIMEOUT_MS = 2_500L

        /** Avoid hammering the radio endpoint while an empty AutoPlay queue heals. */
        const val AUTOPLAY_EMPTY_REFRESH_DELAY_MS = 2_000L

        /** One fresh request is the fallback; normal track/queue changes re-arm it. */
        const val MAX_AUTOPLAY_EMPTY_REFRESHES = 1

        /**
         * How long AutoPlay waits for the party to echo back the tracks it just
         * sent, before assuming they were refused.
         *
         * A queue control is applied and broadcast in the same handler, so the
         * echo is one round trip — generous here because the cost of being
         * wrong is only a retry, while being impatient on a slow connection
         * would throw away a top-up that did land.
         */
        const val PARTY_QUEUE_ECHO_TIMEOUT_MS = 5_000L
    }
}

/** The short reason names a diagnostic log reads without the Media3 constants. */
private fun transitionReason(reason: Int): String = when (reason) {
    Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "AUTO"
    Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "SEEK"
    Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "REPEAT"
    Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> "PLAYLIST_CHANGED"
    else -> "OTHER($reason)"
}

private fun playReason(reason: Int): String = when (reason) {
    Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "ui"
    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "focus"
    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "noisy"
    Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "remote"
    Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "end"
    Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "suppressed"
    else -> "other($reason)"
}

/** Which pieces a queue item is missing, for the `play:` line's `meta=`. */
private fun missingMeta(song: com.music.bitchord.data.model.Song?): String {
    if (song == null) return "title,artist,artwork"
    val missing = buildList {
        if (song.title.isBlank()) add("title")
        if (song.artist.isBlank()) add("artist")
        if (song.thumbnailUrl.isNullOrBlank()) add("artwork")
    }
    return missing.ifEmpty { listOf("ok") }.joinToString(",")
}

/**
 * How many entries [PlaybackService.cacheSong] has to drop so that adding one
 * more keeps the cache at or below [max].
 *
 * Pure so the ceiling can be checked without a running service; returns zero
 * while there is still room.
 */
internal fun songCacheEvictionCount(size: Int, max: Int): Int =
    if (size >= max) size - max + 1 else 0

/**
 * Whether the row that just became current is already producing sound.
 *
 * A crossfade says so directly. A gapless auto advance does not: Media3 keeps
 * the player READY across the item boundary, so [Player.Listener.onIsPlayingChanged]
 * never fires and [PlaybackService.audibleMediaId] would still name the
 * outgoing row. Requiring an ended track and a playing player is what separates
 * that continuous handoff from a skip into a row that is still buffering
 * (isPlaying can be true for one event while the incoming row has not sounded).
 */
internal fun rowAlreadySounding(
    alreadyAudible: Boolean,
    previousEnded: Boolean,
    isPlaying: Boolean,
): Boolean = alreadyAudible || (previousEnded && isPlaying)

/**
 * Whether that row is still audible once the song-version decision has run.
 *
 * A gapless advance into a video row is paused by [SongVersionController]'s
 * first-sound hold, so the transition's playing state no longer describes it;
 * treating it as audible there would write firstAudio=0 and start read-ahead
 * for a row nobody can hear yet.
 */
internal fun rowSoundingAfterVersionHold(
    alreadySounding: Boolean,
    versionHeld: Boolean,
): Boolean = alreadySounding && !versionHeld

/**
 * The stock renderers, plus FFmpeg after the MediaCodec one.
 *
 * FFmpeg comes last so it only gets a track no platform decoder takes: AC-4
 * and Dolby Digital (Plus, Atmos) on phones without Dolby's own decoder. Atmos
 * then plays as its 5.1 bed, folded down to stereo — the object layer needs
 * Dolby's decoder, which is the only thing that can read it. Same sink as the
 * MediaCodec renderer, so the DSP chain and the precision path see no
 * difference between the two.
 *
 * ALAC goes to FFmpeg on every device, because MediaCodec is never offered
 * it ([withoutUnreliablePlatformDecoders]). AC-4 tries the platform decoder
 * first, Dolby's where the phone has it, and falls to FFmpeg only where none
 * claims it. Samsung ships no ALAC codec, which is where FFmpeg
 * was proved; Qualcomm vendor images ship `c2.qti.alac.sw.decoder`, which
 * released itself on its first input buffer (realme RMX3842, Android 16) and
 * misreports position on the tracks it does play. A codec that fails mid-
 * playback is never retried on the next renderer — the track just falls to
 * YouTube — so the only fix is not to start there. Nothing is given up: the
 * vendor codec is software as well, and lossless decoders agree to the bit.
 *
 * Shared by the real players and the upgrade audition, which must be able to
 * decode whatever it is auditioning or it can never prove it. ALAC goes to
 * FFmpeg on every device; see [withoutUnreliablePlatformDecoders].
 */
private open class FfmpegFallbackRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        super.buildAudioRenderers(
            context,
            extensionRendererMode,
            withoutUnreliablePlatformDecoders(mediaCodecSelector),
            enableDecoderFallback,
            audioSink,
            eventHandler,
            eventListener,
            out,
        )
        out.add(FfmpegAudioRenderer(eventHandler, eventListener, audioSink))
    }
}

/**
 * [selector] with no decoders for ALAC, so `MediaCodecAudioRenderer` reports
 * it unsupported and the track selector hands it to FFmpeg — unless this
 * build's FFmpeg cannot decode it (an ABI it was not built for), where a
 * vendor codec is still better than none. Wraps rather than replaces, so a
 * subclass's own selector (the FLAC one) keeps working underneath.
 *
 * AC-4 is deliberately not excluded: it goes to Android's own AC-4 decoder
 * for Dolby, which is what renders its Atmos. The platform decoders that
 * claim ALAC misbehave mid-track, and a codec that fails mid-playback is
 * never retried on the next renderer — that reasoning never covered AC-4's
 * Dolby decoder.
 */
private fun withoutUnreliablePlatformDecoders(selector: MediaCodecSelector) =
    MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
        if (mimeType == MimeTypes.AUDIO_ALAC && ffmpegDecodesAlac) {
            emptyList()
        } else {
            selector.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
        }
    }

/**
 * The format that describes what the decoder has in hand now.
 *
 * [Player.getAudioFormat] is a renderer field and can still name the stream a
 * mid-song swap replaced until that renderer has read a sample of the new one.
 * There is no progress sampler while playback is paused, so a swap made then
 * left the badge describing the old stream. The format from the decoder's own
 * event is authoritative for that moment; the renderer field is only a fallback
 * for callers that run before any format event.
 */
internal fun statsFormat(decoderEvent: Format?, renderer: Format?): Format? =
    decoderEvent ?: renderer

/**
 * Asked once per process, and only when such a track is first looked at: the
 * native library then loads on the playback thread, as it did before, rather
 * than on the main thread while a player is built.
 */
private val ffmpegDecodesAlac by lazy { FfmpegLibrary.supportsFormat(MimeTypes.AUDIO_ALAC) }

/**
 * A restored snapshot only lands on a player that has no queue yet: anything
 * the listener chose while the snapshot was being read must not be replaced.
 */
internal fun queueRestoreApplies(existingMediaItemCount: Int): Boolean = existingMediaItemCount == 0

/** How a cold-start restore ended, so the caller can leave a live queue alone. */
internal enum class QueueRestore { RESTORED, SUPERSEDED, NOTHING }

/** A stash is spent only when a restored queue actually reached the player. */
internal fun queueStashMayClear(outcome: QueueRestore, hadStash: Boolean): Boolean =
    hadStash && outcome == QueueRestore.RESTORED

/** A queue the listener just chose is not overwritten with an empty widget. */
internal fun queueRestoreSavesEmptyWidget(outcome: QueueRestore): Boolean =
    outcome == QueueRestore.NOTHING

/**
 * A malformed bounded snapshot is discarded before LastPlayed gets its fallback
 * chance. `clearImmediately` commits synchronously, so it must not run on the
 * main thread; the dispatcher is a parameter so a JVM test can see where the
 * commit lands.
 */
internal suspend fun discardMalformedBoundedContext(
    io: CoroutineDispatcher = Dispatchers.IO,
    clear: () -> Unit = BoundedContextPersistence::clearImmediately,
) = withContext(io) { clear() }

/**
 * Every lyric setting the service's lyrics depend on, emitting once per real
 * change. The order and the syllable preference pick a different answer from
 * the same providers, so each of them is a reload as much as the switch is.
 */
internal fun lyricsSettingChanges(
    synced: Flow<Boolean>,
    sources: Flow<Set<LyricsSource>>,
    order: Flow<List<LyricsSource>>,
    prioritizeSyllableSync: Flow<Boolean>,
): Flow<List<Any>> = combine(synced, sources, order, prioritizeSyllableSync) { s, src, o, p ->
    listOf(s, src, o, p)
}.distinctUntilChanged()

/** The session wrapper when present, because it routes pause to the active speaker. */
internal fun sleepPauseTarget(sessionPlayer: Player?, localPlayer: Player?): Player? = sessionPlayer ?: localPlayer

/** A valid index even when the player is empty. */
internal fun safeCurrentIndex(current: Int, count: Int): Int =
    if (count <= 0) 0 else current.coerceIn(0, count - 1)

/** Version swaps are local-only; a remote speaker would be left playing the old cut. */
internal fun shouldDeferVersionSwap(remoteSpeakerActive: Boolean): Boolean = remoteSpeakerActive

/** Releases old focus owners before starting the replacement player. */
internal fun retireThenStart(oldActive: ExoPlayer, oldSpare: ExoPlayer, newActive: ExoPlayer, playWhenReady: Boolean) {
    oldActive.release()
    oldSpare.release()
    newActive.playWhenReady = playWhenReady
}

/**
 * Whether the user or the platform has granted [controller] media control: an
 * enabled notification listener (Dynamic Island, edge panel and game-booster
 * apps reach the session through getActiveSessions, which requires it) or a
 * holder of MEDIA_CONTENT_CONTROL / STATUS_BAR_SERVICE.
 *
 * Media3 computes the same thing for [MediaSession.ControllerInfo.isTrusted],
 * but it first calls PackageManager.getApplicationInfo on the caller, which
 * throws under Android 11+ package visibility (we declare no <queries>), so
 * every third-party controller comes back untrusted. The listener list and a
 * uid permission check need no package visibility.
 */
private fun Context.holdsMediaControlGrant(controller: MediaSession.ControllerInfo): Boolean {
    if (controller.packageName in NotificationManagerCompat.getEnabledListenerPackages(this)) return true
    // pid is not exposed on ControllerInfo; the check is uid based. Never pass our own pid.
    return listOf(
        "android.permission.MEDIA_CONTENT_CONTROL",
        "android.permission.STATUS_BAR_SERVICE",
    ).any { checkPermission(it, -1, controller.uid) == PackageManager.PERMISSION_GRANTED }
}

/** System/companion controllers that legitimately drive the media session. */
private val TRUSTED_CONTROLLER_PACKAGES = setOf(
    "android",
    "com.android.systemui",
    "com.android.bluetooth",
    "com.google.android.gms",
    "com.google.android.googlequicksearchbox",
    "com.google.android.projection.gearhead",
    "com.google.android.wearable.app",
)

private const val MOOD_PREFIX = "mood:"

/**
 * [value] when it was cached for the account signed in now ([current]; null is signed out),
 * else null: after an account switch the car never shows the previous account's lists.
 */
internal fun <T> ofAccount(value: T?, cachedFor: String?, current: String?): T? = value.takeIf { cachedFor == current }

/**
 * A car list row: [token] and [index] point into the in-memory list it was browsed from;
 * [videoId] and [parentId] are what finds it again once that list is gone. The Google app's
 * "For you" card keeps rows across BitChord restarts, and a row that only pointed into a list
 * from an earlier run played nothing. Null for ids made before they were carried.
 */
internal data class AutoBrowseRowId(val token: String, val index: Int, val videoId: String?, val parentId: String?)

private fun String.idPart() = java.net.URLEncoder.encode(this, "UTF-8")
private fun String.fromIdPart() = takeIf { it.isNotEmpty() }?.let { java.net.URLDecoder.decode(it, "UTF-8") }

internal fun autoBrowseRowId(token: String, index: Int, videoId: String, parentId: String?): String =
    "auto-browse:$token:$index:${videoId.idPart()}:${parentId.orEmpty().idPart()}"

internal fun parseAutoBrowseRowId(id: String): AutoBrowseRowId? {
    val parts = id.split(':')
    if (parts.size !in setOf(3, 5) || parts[0] != "auto-browse") return null
    val index = parts[2].toIntOrNull() ?: return null
    return AutoBrowseRowId(parts[1], index, parts.getOrNull(3)?.fromIdPart(), parts.getOrNull(4)?.fromIdPart())
}

/** A Shuffle row: the list it shuffles, and that list's browse id to load it again by. */
internal fun autoShuffleId(token: String, parentId: String?): String =
    "auto-shuffle:$token:${parentId.orEmpty().idPart()}"

internal fun parseAutoShuffleId(id: String): Pair<String, String?>? {
    val parts = id.split(':')
    if (parts.size !in 2..3 || parts[0] != "auto-shuffle") return null
    return parts[1] to parts.getOrNull(2)?.fromIdPart()
}

/** A mood or genre category's car id; its params token is base64, which never holds '|'. */
internal fun moodMediaId(browseId: String, params: String?): String = "$MOOD_PREFIX$browseId|${params.orEmpty()}"

/** [moodMediaId]'s browse id and params (null when it had none); null for any other id. */
internal fun parseMoodMediaId(id: String): Pair<String, String?>? {
    if (!id.startsWith(MOOD_PREFIX)) return null
    val browseId = id.removePrefix(MOOD_PREFIX).substringBefore('|', missingDelimiterValue = "")
    if (browseId.isEmpty()) return null
    return browseId to id.substringAfter('|').ifEmpty { null }
}

/** Where a shuffled list starts: any row that plays, at random; null when none does. */
internal fun shuffleStartIndex(songs: List<Song>, random: kotlin.random.Random = kotlin.random.Random): Int? =
    songs.indices.filter { !songs[it].isUnresolvedSpotify }.randomOrNull(random)

/**
 * Whether an offline song answers a spoken or typed [query]: every word of it
 * appears in the title or artist, so "Hello by Adele" finds Hello by Adele.
 * Words under three letters ("by") are skipped unless they are all there is.
 * Split on whitespace and Unicode punctuation, so non-Latin titles match too.
 */
internal fun offlineQueryMatches(query: String, title: String, artist: String): Boolean {
    val words = query.foldForMatch().split(MATCH_SEPARATORS).filter { it.isNotEmpty() }
    val needles = words.filter { it.length > 2 }.ifEmpty { words }
    if (needles.isEmpty()) return false
    val haystack = "$title $artist".foldForMatch()
    val haystackWords = haystack.split(MATCH_SEPARATORS)
    // A word must start a word ("one" is not "someone"); scripts written without
    // spaces have no words to start, so there it is anywhere in the text.
    return needles.all { needle ->
        if (needle.writtenWithoutSpaces()) needle in haystack else haystackWords.any { it.startsWith(needle) }
    }
}

/**
 * How well an offline song answers [query], for ordering matches: each query
 * word (short ones too) found at the start of a word scores one, and an exact
 * title scores one more. "One by U2" ranks U2's One over One Kiss.
 */
internal fun offlineMatchScore(query: String, title: String, artist: String): Int {
    val words = query.foldForMatch().split(MATCH_SEPARATORS).filter { it.isNotEmpty() }
    val haystackWords = "$title $artist".foldForMatch().split(MATCH_SEPARATORS)
    val wordHits = words.count { word -> haystackWords.any { it.startsWith(word) } }
    val titleWords = title.foldForMatch().split(MATCH_SEPARATORS).filter { it.isNotEmpty() }.joinToString(" ")
    val asked = words.joinToString(" ")
    val titleIsAsked = titleWords.isNotEmpty() && (asked == titleWords || asked.startsWith("$titleWords "))
    return wordHits + if (titleIsAsked) 1 else 0
}

private val MATCH_SEPARATORS = Regex("[\\s\\p{P}]+")
private val COMBINING_MARKS = Regex("\\p{Mn}+")
private val UNSPACED_SCRIPTS = setOf(
    Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
    Character.UnicodeScript.THAI, Character.UnicodeScript.LAO, Character.UnicodeScript.KHMER,
    Character.UnicodeScript.MYANMAR,
)

/** Lowercase with accents dropped, so "beyonce" finds "Beyoncé". */
private fun String.foldForMatch(): String =
    java.text.Normalizer.normalize(lowercase(Locale.ROOT), java.text.Normalizer.Form.NFD)
        .replace(COMBINING_MARKS, "")

private fun String.writtenWithoutSpaces(): Boolean = any { Character.UnicodeScript.of(it.code) in UNSPACED_SCRIPTS }

/**
 * Only this app, its system media surfaces, the automotive/assistant
 * controllers, and apps the user granted media control (notification access)
 * may connect. A random installed app must not be able to browse
 * the library or send transport/custom commands.
 */
internal fun isControllerAllowed(
    packageName: String,
    ownPackage: String,
    trusted: Boolean,
    automotive: Boolean,
    autoCompanion: Boolean,
    mediaControlGranted: Boolean = false,
): Boolean = packageName == ownPackage ||
    trusted ||
    mediaControlGranted ||
    automotive ||
    autoCompanion ||
    packageName in TRUSTED_CONTROLLER_PACKAGES
