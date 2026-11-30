package com.music.bitchord.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.TrackDiagnostics
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.net.DownloadedMvPolicy
import com.music.bitchord.data.net.LateVersionSwapPolicy
import com.music.bitchord.data.net.SongVersionPolicy
import com.music.bitchord.data.net.UnprovenVersions
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.ko.KoConvertedRows
import com.music.bitchord.download.Downloads
import com.music.bitchord.download.MvSoundRedownload
import com.music.bitchord.playback.smart.AutomixAnalysisSource
import com.music.bitchord.playback.smart.LyricsTiming
import com.music.bitchord.playback.smart.VersionAudioAligner
import com.music.bitchord.playback.smart.VersionSwapPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** One bounded measurement per adopted row, whoever is listening. */
private const val UNPROVEN_CHECK_TIMEOUT_MS = 60_000L
private const val UNPROVEN_HEAD_TIMEOUT_MS = 25_000L

/**
 * The song-version half of playback: deciding whether a music video should
 * play as its catalogue release, holding the first sound while that is
 * decided, and measuring lyrics against a late answer.
 *
 * Extracted from [PlaybackService] without changing behaviour, log lines or
 * timing. The service owns the player and the queue; this class owns only the
 * version lookups and the hold state around them, and reaches back through
 * the small callbacks below.
 */
internal class SongVersionController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val currentPlayer: () -> ExoPlayer?,
    private val currentAudibleMediaId: () -> String?,
    private val setSwappingMediaId: (String?) -> Unit,
    private val onVersionInstalled: () -> Unit,
    /**
     * Why a late song version must not take the video's place now — see
     * [LateVersionSwapPolicy.refusal] — read from the service's live state
     * (music-only, party, cast, the listener's choices, power, playhead).
     * `audible` false asks for a row that has not made its first sound yet.
     * The default refuses, which is the behaviour before late handovers.
     */
    private val lateVersionRefusal: (
        exoPlayer: ExoPlayer,
        mediaId: String,
        video: Song,
        version: Song,
        audible: Boolean,
    ) -> LateVersionSwapPolicy.Refusal? = { _, _, _, _, _ -> LateVersionSwapPolicy.Refusal.MUSIC_ONLY_OFF },
    /**
     * Starts handing the audible video [mediaId] over to its late song
     * version at the same bar. Returns at once with the handover's job (or
     * null when none started); the service measures the alignment and
     * re-checks [lateVersionRefusal] at every step. The job ends when the
     * handover is done, refused or cancelled, and is bounded by the playhead.
     */
    private val swapAudibleToVersion: (
        exoPlayer: ExoPlayer,
        mediaId: String,
        video: Song,
        version: Song,
    ) -> Job? = { _, _, _, _ -> null },
) {

    /** Resolves the song versions of the next few queue rows before they play. */
    private var songVersionJob: Job? = null

    /** The track [songVersionJob]'s look-ahead pass was started for. */
    private var songVersionJobFor: String? = null

    /** The pre-audio lookup for the row that just became current. */
    private var beforeAudioVersionJob: Job? = null

    /** True while a before-audio version lookup is still running. */
    val isResolvingBeforeAudio: Boolean
        get() = beforeAudioVersionJob?.isActive == true

    /** The last id whose mismatched download was announced, so one track logs once. */
    private var streamingSongFileLoggedFor: String? = null

    /** The last id whose length verdict was announced, so one track logs once. */
    private var mvSoundFileLoggedFor: String? = null

    /**
     * Waits for a version lookup that outlived the 1.5 s budget. The queue
     * plays the video meanwhile; when the answer arrives, the video is handed
     * over to the release at the same bar (see [onLateVersion]), or, when that
     * is refused, its lyrics are measured against the catalogue release.
     */
    private var lateVersionMeasureJob: Job? = null
    private var versionHoldWantsPlay = false
    private var versionHoldHeld = false

    /**
     * The songs already skipped for having no audio release. A queue that
     * cycles back to one must not skip it a second time — see
     * [SongVersionPolicy.skipsOfficialMvWithoutAudio]. Forgotten when the queue
     * or the music-only setting changes; see [resetSkippedOfficialMv].
     */
    private val skippedOfficialMv = SkippedOfficialMv()

    /** The last id whose "user asked, playing its own audio" line was written. */
    private var userAskedPlayedLoggedFor: String? = null

    /** The running sound check of a version adopted without one — see [checkUnprovenVersion]. */
    private var unprovenCheckJob: Job? = null
    private var unprovenCheckFor: String? = null

    /**
     * Forgets which songs music-only refused. A new queue and a music-only
     * change make the old verdicts meaningless: the same video may be the row
     * that has to play now, and the set would otherwise only ever grow.
     */
    fun resetSkippedOfficialMv() {
        skippedOfficialMv.clear()
        userAskedPlayedLoggedFor = null
    }

    /**
     * Whether the row that just became current is being held silent for its
     * song version. A gapless auto advance looks audible to the player even
     * though [beginVersionHold] has paused it, so the caller has to ask this
     * after resolving rather than trusting the transition's playing state.
     */
    val isHoldingFirstSound: Boolean get() = versionHoldHeld

    /**
     * Tracks whose before-audio lookup timed out or was cancelled, so the one
     * retry after the first sound is still due. The gate is thread-safe,
     * because the timeout and the player callback can land on different
     * threads.
     */
    private val versionRetryGate = SongVersionRetryGate()

    private fun markVersionRetryPending(song: Song) {
        versionRetryGate.markPending(song)
    }

    /**
     * The one background retry of a before-audio lookup that timed out.
     *
     * Runs only after this track has made its first sound (the player callback
     * that schedules the look-ahead also calls this), and at most once per
     * track. A found release is cached for the next playback and handed to
     * [onLateVersion]: the audible video moves over to it at the same bar when
     * the alignment allows, and is otherwise measured against it for lyrics.
     * Covers, live rows and other deliberate performances stay exactly as the
     * existing [SongVersionPolicy.mayInstallSongVersion] says.
     */
    private fun retryTimedOutVersion(exoPlayer: ExoPlayer) {
        val item = exoPlayer.currentMediaItem ?: return
        val id = item.mediaId
        // The pending row is the exact lookup row the before-audio pass used,
        // so a synthetic typeUnknown / stripped local file / stored upload type
        // is not lost by rebuilding it from the raw MediaItem.
        val song = versionRetryGate.takePending(id) ?: return
        if (song.videoId != id) return
        if (song.videoRadio) return
        if (!SongVersionPolicy.wantsSongVersion(song.isVideo, song.typeUnknown)) return
        if (!SongVersionPolicy.mayInstallSongVersion(song)) return
        if (YtMusicRepository.cachedSongVersionFor(song) != null) return
        scope.launch(TrackLog.about(song.videoId)) {
            val found = try {
                YtMusicRepository.songVersion(song, retryTimedOut = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                TrackLog.w(
                    "BitChord",
                    "song version retry failed: ${failure.message}",
                    about = song.videoId,
                )
                return@launch
            } ?: return@launch
            if (!SongVersionPolicy.isSongVersionOf(song, found)) return@launch
            if (!SongVersionPolicy.mayInstallSongVersion(song)) return@launch
            TrackLog.i(
                "BitChord",
                "song version: ${song.videoId} -> ${found.videoId} via retry",
                about = song.videoId,
            )
            // The cached answer is what the next playback installs. Right now
            // the audible video is handed over to it at the same bar, or, when
            // that is refused, its lyrics are measured against it.
            if (currentPlayer() === exoPlayer && exoPlayer.currentMediaItem?.mediaId == id) {
                onLateVersion(exoPlayer, id, song, found)
            }
        }
    }

    /**
     * The version lookup outlived the first-sound budget. This video plays
     * meanwhile; if the shared lookup still lands while it is current, it is
     * handed to [onLateVersion].
     */
    fun watchForLateVersion(exoPlayer: ExoPlayer, mediaId: String, song: Song) {
        if (!AppSettings.preferMusicOnly.value) return
        if (song.videoRadio) return
        if (YtMusicRepository.isSongVersionMissing(song.videoId)) return
        lateVersionMeasureJob = scope.launch {
            val late = try {
                YtMusicRepository.songVersion(song)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                TrackLog.w("BitChord", "late song version failed: ${failure.message}", about = song.videoId)
                null
            } ?: return@launch
            if (!SongVersionPolicy.isSongVersionOf(song, late)) return@launch
            if (currentPlayer() !== exoPlayer || exoPlayer.currentMediaItem?.mediaId != mediaId) return@launch
            onLateVersion(exoPlayer, mediaId, song, late)
        }
    }

    /**
     * Music-only's own audio-version lookup answered after its hold gave up,
     * with the video now playing as itself: the same route as this
     * controller's late answers (hand over at the same bar, or install while
     * still silent, or lyrics only). Before, the lookup was cancelled at the
     * cap and the answer never reached [onLateVersion].
     */
    fun onLateMusicOnlyVersion(exoPlayer: ExoPlayer, mediaId: String, video: Song, audio: Song) {
        if (!SongVersionPolicy.isSongVersionOf(video, audio)) return
        if (currentPlayer() !== exoPlayer || exoPlayer.currentMediaItem?.mediaId != mediaId) return
        scope.launch(TrackLog.about(mediaId)) {
            onLateVersion(exoPlayer, mediaId, video, audio)
        }
    }

    /**
     * A song version found while its video is already audible.
     *
     * Music-only promises the song, so the video is handed over to it at the
     * same bar through the player's aligned cross-fade (see
     * [com.music.bitchord.data.net.LateVersionSwapPolicy] for when that is
     * refused). A cover, a live take
     * or another deliberate performance is never handed over, exactly as
     * before audio.
     *
     * The lyrics are measured against the release whenever the video stays
     * audible: at once when no handover starts, and when the handover's job
     * ends otherwise — any refusal or abort ends it, so none can leave the
     * video unmeasured, and the job is bounded by the playhead.
     *
     * Event-driven: called once per late answer, never on a timer. The late
     * lookup and the post-audio retry can both answer for one row; the
     * service folds a second call into the handover already running.
     */
    private suspend fun onLateVersion(exoPlayer: ExoPlayer, mediaId: String, song: Song, late: Song) {
        if (!com.music.bitchord.ko.KoStoredVersionRows.lateAllowed(context, song, late)) return // [KO] VER6 a saved row keeps itself
        if (SongVersionPolicy.mayInstallSongVersion(song)) markDownloadedVideoSound(song, late) // [KO] WDYM a known video row's file
        // Past the first-sound budget but still silent (the stream is slow, or
        // music-only's own hold is still waiting): nothing has been heard, so
        // the release simply takes the row, exactly as before audio — under
        // the same listener and session rules as the audible handover.
        val stillSilent = SongVersionPolicy.mayAutoSwapBeforeAudio(
            positionMs = exoPlayer.currentPosition,
            isPlaying = exoPlayer.isPlaying,
            alreadyAudible = SongVersionPolicy.hasMadeFirstSound(mediaId, currentAudibleMediaId()),
        )
        val mayInstall = SongVersionPolicy.mayInstallSongVersion(song)
        val refusal = lateVersionRefusal(exoPlayer, mediaId, song, late, !stillSilent)
        val route = LateVersionSwapPolicy.route(mayInstall, stillSilent, refusal)
        if (mayInstall && refusal != null) {
            TrackLog.i(
                "BitChord",
                if (stillSilent) {
                    "song version: ${song.videoId} -> ${late.videoId} late, before audio refused (${refusal.reason})"
                } else {
                    "song version: ${song.videoId} -> ${late.videoId} late swap refused (${refusal.reason})"
                },
                about = song.videoId,
            )
        }
        when (route) {
            LateVersionSwapPolicy.Route.INSTALL_BEFORE_AUDIO -> {
                TrackLog.i(
                    "BitChord",
                    "song version: ${song.videoId} -> ${late.videoId} late, before audio",
                    about = song.videoId,
                )
                // Done either way: a same-id release keeps the media id, so
                // the id says nothing about whether the install happened.
                if (LateVersionSwapPolicy.silentInstallIsNewTrack(late.videoId, mediaId, late = true)) {
                    installLateVersionAsNewTrack(exoPlayer, mediaId, song, late)
                } else {
                    installSongVersionBeforeAudio(exoPlayer, mediaId, song, late)
                }
                return
            }
            // The video's lyrics wait a short, bounded moment for the
            // handover, so the alignment can take the one-at-a-time decode
            // slot first (round-score 9, 102a r_0JjYUe5jo: a 5 s alignment
            // that started 56 s late behind this measurement), and then run
            // whether or not the pass has ended: waiting for its end left a
            // refused row untimed (round-score 10, 107a V6WWJNpIJN4). A
            // handover that has landed by then makes the measurement moot
            // (the row is the release, measureLateLyrics returns).
            LateVersionSwapPolicy.Route.HAND_OVER ->
                swapAudibleToVersion(exoPlayer, mediaId, song, late)?.let { handover ->
                    withTimeoutOrNull(LateVersionSwapPolicy.LYRICS_WAIT_MS) { handover.join() }
                }
            LateVersionSwapPolicy.Route.LYRICS_ONLY -> Unit
        }
        // In the caller's own job, so a track change still cancels it.
        measureLateLyrics(exoPlayer, mediaId, song, late)
    }

    /** The late answer as the lyrics reference of the video that keeps playing. */
    private suspend fun measureLateLyrics(exoPlayer: ExoPlayer, mediaId: String, song: Song, late: Song) {
        if (currentPlayer() !== exoPlayer || exoPlayer.currentMediaItem?.mediaId != mediaId) return
        // Nothing to move if the lyrics never arrived; the normal lyrics path
        // then measures against the answer already in the cache.
        if (TrackDiagnostics.lyricsFor(song.videoId) == null) return
        LyricsTiming.measureLateVersion(
            context,
            song.copy(isVideo = true),
            late,
            song.durationMillis(),
        )
    }

    /**
     * With music-only on, the rows either side of the current one are replaced
     * by their catalogue releases as the queue approaches them: the next
     * [SongVersionPolicy.QUEUE_VERSION_AHEAD] and the previous one, so a skip
     * backwards is as prepared as a skip forwards. The current row was resolved
     * when the queue was built (or held before its first sound); replacing it
     * here would restart a track already playing, so this never touches it.
     */
    fun scheduleUpcomingSongVersions(exoPlayer: ExoPlayer) {
        checkUnprovenVersion(exoPlayer)
        if (!AppSettings.preferMusicOnly.value) return
        if (ListenTogether.state.value.inParty) return
        // Nothing is looked ahead until this track is audible. Run at the
        // transition this put five version searches beside the current row's
        // own resolve and the first sound went from about 2 s to 5.5 s on a
        // cold queue. [onIsPlayingChanged] schedules it the moment sound
        // starts, and the in-flight guard keeps a resume from starting a
        // second pass over the same rows.
        val currentId = exoPlayer.currentMediaItem?.mediaId ?: return
        if (currentId != currentAudibleMediaId()) return
        // The first-sound callback is where a timed-out before-audio lookup
        // earns its one retry. It is an event, never a poll.
        retryTimedOutVersion(exoPlayer)
        // Only a pass for this same track is a duplicate. A pass left over from
        // the previous track is walking the wrong rows and is replaced; the
        // lookups it started live in the repository's own scope, so cancelling
        // the pass does not throw their answers away.
        if (songVersionJob?.isActive == true && songVersionJobFor == currentId) return
        songVersionJob?.cancel()
        songVersionJobFor = currentId
        songVersionJob = scope.launch {
            val current = exoPlayer.currentMediaItemIndex
            if (current !in 0 until exoPlayer.mediaItemCount) return@launch
            val indices = buildList {
                if (current > 0) add(current - 1)
                addAll(SongVersionPolicy.versionLookaheadIndices(current, exoPlayer.mediaItemCount))
            }
            for (index in indices) {
                if (!isActive) return@launch
                if (index == current) continue
                if (index >= exoPlayer.mediaItemCount) return@launch
                val item = exoPlayer.getMediaItemAt(index)
                val song = item.toSong()
                if (song.videoRadio) continue
                if (!SongVersionPolicy.wantsSongVersion(song.isVideo, song.typeUnknown)) continue
                // A downloaded video is still a video and is resolved like any
                // other. Offline, its file is the only thing that can play, so
                // the look-ahead does not spend a request that cannot finish.
                if (song.localUri != null && AudioCache.isOffline()) continue
                val resolved = try {
                    YtMusicRepository.songVersion(song, beforeAudio = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    TrackLog.w("BitChord", "song version failed: ${failure.message}", about = song.videoId)
                    null
                } ?: continue
                if (!SongVersionPolicy.isSongVersionOf(song, resolved)) continue
                if (!SongVersionPolicy.mayInstallSongVersion(song)) continue
                if (index == exoPlayer.currentMediaItemIndex) continue
                if (index >= exoPlayer.mediaItemCount) continue
                val now = exoPlayer.getMediaItemAt(index)
                if (now.mediaId != song.videoId) continue
                val savedFile = Downloads.savedMetadataFor(resolved.videoId)
                val savedSource = savedFile?.soundSourceVideoId
                    ?.takeIf { it != resolved.videoId }
                    ?.let { Downloads.savedMetadataFor(it) }
                val soundSourceId = savedFile?.soundSourceVideoId
                val suspectMs = Downloads.mvSoundSuspectMs(Downloads.songIdForFile(resolved.videoId))
                val catalogMs = Downloads.catalogDurationMs(
                    resolved.videoId,
                    resolved.durationMillis(),
                )
                // Only a legacy record with no provenance needs the file's own
                // length; the read opens the container, so it must not happen
                // when the answer is already known (and would be discarded).
                val fileMs = if (SongVersionPolicy.needsFileDurationForReplacement(
                        soundSourceId = soundSourceId,
                        mvSoundSuspectMs = suspectMs,
                        catalogDurationMs = catalogMs,
                    )
                ) {
                    Downloads.savedUri(context, resolved.videoId)?.let {
                        Downloads.localDurationMsOffMain(context, it.toString())
                    }
                } else {
                    null
                }
                val useDownloadedFile = VersionReplacementFilePolicy.usesDownloadedFile(
                    playId = resolved.videoId,
                    saved = savedFile,
                    source = savedSource,
                    catalogDurationMs = catalogMs,
                    online = !AudioCache.isOffline(),
                    mvSoundSuspectMs = suspectMs,
                    fileDurationMs = fileMs,
                )
                // The saved URI above suspends off the main thread; a queue
                // edit can land in that window. Do not replace a row that is
                // no longer the one this version was resolved for.
                if (index !in 0 until exoPlayer.mediaItemCount) continue
                val live = exoPlayer.getMediaItemAt(index)
                if (!SongVersionPolicy.replacementRowStillMatches(
                        expectedIndex = index,
                        expectedMediaId = song.videoId,
                        itemCount = exoPlayer.mediaItemCount,
                        actualMediaId = live.mediaId,
                        playingIndex = exoPlayer.currentMediaItemIndex,
                    )
                ) continue
                val replacement = QueueShuffle.withQueueMetadata(
                    resolved.toMediaItem(useDownloadedFile = useDownloadedFile),
                    newEntryId = live.queueEntryId,
                    newCanonicalIndex = live.canonicalIndex,
                    newTier = live.queueTier,
                    newContextCycleId = live.contextCycleId,
                )
                runCatching { exoPlayer.replaceMediaItem(index, replacement) }
                    .onFailure {
                        TrackLog.w(
                            "BitChord",
                            "song version replace failed at $index: ${it.message}",
                            about = song.videoId,
                        )
                    }
            }
        }
    }

    /**
     * How the saved file for [videoId] may be used, with its source's own
     * metadata read. A different source is only the MV's sound when that
     * source was recorded as a video; a quality replacement from another song
     * id stays the recording this row asked for.
     */
    private fun savedFileUse(
        videoId: String,
        online: Boolean,
    ): SongVersionPolicy.DownloadedFileUse {
        val sourceId = Downloads.savedSoundSourceFor(videoId)
        val source = sourceId
            ?.takeIf { it != videoId }
            ?.let { Downloads.savedMetadataFor(it) }
        return SongVersionPolicy.downloadedFileUse(
            playId = videoId,
            soundSourceId = sourceId,
            online = online,
            sourceIsVideo = source?.isVideo,
            sourceTitle = source?.title.orEmpty(),
        )
    }

    /**
     * Says that [playId]'s saved file is the video's sound, not the song's.
     *
     * The file stays on the device as the offline fallback; this is only the
     * explanation for why the online playback is a stream.
     */
    private fun logStreamingSongFile(playId: String, about: String) {
        if (streamingSongFileLoggedFor == playId) return
        streamingSongFileLoggedFor = playId
        TrackLog.i(
            "BitChord",
            "song version: $playId file is the video's sound; streaming the song",
            about = about,
        )
    }

    private fun logMvSoundFile(playId: String, deltaMs: Long) {
        if (mvSoundFileLoggedFor == playId) return
        mvSoundFileLoggedFor = playId
        TrackLog.i(
            "BitChord",
            "song version: $playId file longer than the song by ${deltaMs}ms; streaming the song",
            about = playId,
        )
    }

    /**
     * Records that verification found a different recording behind this file
     * and queues the song version for download. Idempotent, so a file already
     * marked by [DownloadedMvPolicy] is not announced or queued twice.
     */
    private fun markVerifiedMvSound(song: Song) {
        val playId = Downloads.songIdForFile(song.videoId)
        if (Downloads.mvSoundSuspectMs(playId) != null) return
        Downloads.markMvSoundSuspect(playId, 0L)
        MvSoundRedownload.scheduleIfEnabled(context)
        TrackLog.i(
            "BitChord",
            "song version: $playId verified as the video's sound; scheduling the song download",
            about = song.videoId,
        )
    }

    /**
     * [KO] WDYM 11-18: a downloaded video row whose song version was just found
     * holds the video's own sound; mark it so the repair fetches the song (see
     * [SongVersionPolicy.repairsDownloadedVideoSound]). Reads saved records
     * only and is idempotent through [markVerifiedMvSound].
     */
    private fun markDownloadedVideoSound(song: Song, resolved: Song) {
        val id = song.videoId
        if (!Downloads.isDownloaded(id)) return
        val isVideo = song.isVideo || Downloads.savedIsVideoFor(id) == true
        if (!SongVersionPolicy.repairsDownloadedVideoSound(
                downloaded = true,
                isVideo = isVideo,
                isCover = DownloadedMvPolicy.isCover(id, song.title, song.artist, isVideo),
                rowVideoId = id,
                soundSourceId = Downloads.savedSoundSourceFor(id),
                resolvedVideoId = resolved.videoId,
                resolvedAlreadySaved = Downloads.isDownloaded(resolved.videoId),
            )
        ) return
        markVerifiedMvSound(song)
    }

    /**
     * Fills in a pre-field download's upload type after the catalogue agreed it
     * is the song, so the same file is trusted without another lookup.
     */
    private fun backfillVerifiedSong(song: Song) {
        Downloads.backfillUploadType(song.videoId, isVideo = false, typeUnknown = false)
    }

    /**
     * Treats a downloaded song whose file is a music video's sound as one.
     *
     * The verdict comes from [DownloadedMvPolicy], so a legacy download with no
     * recorded upload type is still caught by its title or by its length beside
     * the catalogue release. The verdict is remembered on the device the first
     * time it is reached, so the same file is not re-measured and its song
     * version is not re-requested on every play. Online the song is streamed
     * through the same path as a recorded provenance mismatch; offline the file
     * stays, because it is the only sound there is.
     *
     * @return true when the row was handled and the caller must not fall
     *   through to the ordinary song-version lookup. False after marking a file
     *   whose catalogue release is not known yet: the ordinary verification
     *   lookup resolves it, with the repair already scheduled.
     */
    fun streamLongDownloadedSong(
        exoPlayer: ExoPlayer,
        mediaId: String,
        song: Song,
        offline: Boolean,
        fileDurationMs: Long?,
    ): Boolean {
        if (song.isVideo || song.typeUnknown || song.localUri == null) return false
        // The item is already the recording an accepted upgrade chose. A
        // version lookup here would rebuild it from the song and drop the swap.
        if (QualityUpgrade.isUpgradedRendition(
                exoPlayer.currentMediaItem
                    ?.takeIf { it.mediaId == mediaId }
                    ?.localConfiguration?.uri?.toString(),
            )
        ) return false
        if (!Downloads.isDownloaded(song.videoId)) return false
        // A downloaded video and its song share one file; the shorter id is
        // the recording the app calls the song.
        val playId = Downloads.songIdForFile(song.videoId)
        val remembered = Downloads.mvSoundSuspectMs(playId)
        val cached = YtMusicRepository.cachedSongVersionFor(song)
        val catalogDuration = listOfNotNull(
            Downloads.catalogDurationMs(song.videoId, song.durationMillis()),
            cached?.durationMillis()?.takeIf { it > 0L },
        ).minOrNull()
        val file = fileDurationMs?.takeIf { it > 0L }
        val soundSource = Downloads.savedSoundSourceFor(song.videoId)
        // A different source only means the official MV when that source was
        // itself recorded as a video. A song version fetched from another id
        // (a quality replacement) must not be replaced again.
        val sourceMeta = soundSource
            ?.takeIf { it != song.videoId }
            ?.let { Downloads.savedMetadataFor(it) }
        val sourceRecordedAsMv = sourceMeta != null &&
            (sourceMeta.isVideo == true ||
                (sourceMeta.isVideo == null && DownloadedMvPolicy.hasMvTitleMarker(sourceMeta.title)))
        val catalogId = cached?.videoId?.takeIf { it != song.videoId }
            ?: playId.takeIf { it != song.videoId }
        val mvSound = DownloadedMvPolicy.isMvSound(
            rowVideoId = song.videoId,
            title = song.title,
            fileDurationMs = file,
            storedIsVideo = Downloads.savedIsVideoFor(song.videoId),
            storedTypeUnknown = Downloads.savedTypeUnknownFor(song.videoId),
            soundSourceVideoId = soundSource,
            catalogVideoId = catalogId,
            catalogDurationMs = catalogDuration,
            artist = song.artist,
            sourceRecordedAsMv = sourceRecordedAsMv,
        )
        // The older two-and-a-half-second rule still guards a file with no
        // recorded source; it is the rule the downloads scan uses and must not
        // be weakened here.
        val lengthDelta = SongVersionPolicy.mvSoundDeltaMs(
            fileDurationMs = file,
            catalogDurationMs = catalogDuration,
            isVideo = false,
            localFile = true,
            soundSourceId = soundSource,
        )
        if (remembered == null && !mvSound && lengthDelta == null) return false
        val delta = remembered ?: lengthDelta ?: run {
            val catalog = catalogDuration
            if (file != null && catalog != null) (file - catalog).coerceAtLeast(0L) else 0L
        }
        if (remembered == null) {
            Downloads.markMvSoundSuspect(playId, delta)
            MvSoundRedownload.scheduleIfEnabled(context)
        }
        if (offline) return true
        if (delta > 0L) logMvSoundFile(playId, delta) else logStreamingSongFile(playId, song.videoId)
        val streamId = cached?.videoId?.takeIf { it != song.videoId }
            ?: playId.takeIf { it != song.videoId }
        if (streamId == null) {
            // The catalogue release is not known yet; the ordinary verification
            // lookup resolves it, with the file already marked for repair.
            return false
        }
        installStreamedRecording(exoPlayer, mediaId, song, streamId)
        return true
    }

    /**
     * Decides the song version of the row that just became current, before it
     * has made a sound.
     *
     * Queue builds resolve the current row up front (see
     * [YtMusicRepository.resolveQueueAhead]); this is the safety net for every
     * way a row can become current without that — a skip, a previous, a
     * restored queue. The first sound is held for at most
     * [SongVersionPolicy.BEFORE_AUDIO_TIMEOUT_MS]; if no version is found in
     * that window the video plays, and a version that lands later is handed
     * over only through the aligned cross-fade in [onLateVersion]. A cached
     * answer returns without a wait.
     *
     * A row playing from a downloaded file is no exception when it is a video:
     * the file is the video, so the catalogue release is still what should
     * play. [SongVersionPolicy.keepsLocalFile] is what leaves a downloaded
     * song, and the listener's own music, alone. Offline the downloaded video
     * file stays instead of being replaced by a stream that cannot open.
     *
     * @param userAsked the listener moved to this row themselves (a tap, a
     *   skip) rather than the queue running on. Music-only never refuses such a
     *   row: it plays its own sound instead of going silent.
     */
    fun resolveSongVersionBeforeAudio(
        exoPlayer: ExoPlayer,
        mediaItem: MediaItem?,
        alreadyAudible: Boolean,
        userAsked: Boolean = false,
    ) {
        lateVersionMeasureJob?.cancel()
        val item = mediaItem
        // An accepted upgrade is a stream already chosen for this recording.
        // The version paths rebuild the item from the song, which would take
        // the swap away; leave the playing rendition alone.
        if (QualityUpgrade.isUpgradedRendition(item?.localConfiguration?.uri?.toString())) {
            // [KO] The hold the previous row's lookup took is given back, as on
            // every other way out of here. Returning with it left that lookup
            // running and the player paused on this row until play was pressed.
            releaseVersionHold(exoPlayer)
            return
        }
        val song = item?.toSong()
        val localFile = song?.localUri != null
        val offline = AudioCache.isOffline()
        // A file saved before provenance or upload type was recorded cannot say
        // which stream produced it. Online it is verified as a possible video
        // copy: the catalogue release is streamed and the file stays as the
        // offline fallback. Offline the file is the only sound, so it is kept.
        val soundSourceId = song?.let { Downloads.savedSoundSourceFor(it.videoId) }
        val storedIsVideo = song?.let { Downloads.savedIsVideoFor(it.videoId) }
        val storedTypeUnknown = song?.let { Downloads.savedTypeUnknownFor(it.videoId) } == true
        val effectiveIsVideo: Boolean? = song?.let {
            when {
                it.isVideo || storedIsVideo == true -> true
                storedIsVideo == null -> null
                else -> false
            }
        }
        val verifyUnknownDownload = song != null &&
            SongVersionPolicy.verifiesUnknownDownload(
                localFile = localFile,
                downloaded = Downloads.isDownloaded(song.videoId),
                provenanceKnown = soundSourceId != null,
                provenanceIsOwnId = soundSourceId == song.videoId,
                isVideo = effectiveIsVideo,
                typeUnknown = song.typeUnknown || storedTypeUnknown,
                offline = offline,
            )
        val storedSuspect = if (song != null && !verifyUnknownDownload) com.music.bitchord.ko.KoStoredVersionRows.suspectReason(song) else null // [KO] VER6 saved row of another version
        val versionSong = if (verifyUnknownDownload || storedSuspect != null) { // [KO] VER6
            song?.copy(typeUnknown = true, localUri = null, localPath = null)
        } else {
            // What the download recorded about the upload counts even when the
            // queue row lost it, or a saved video/unknown row skips the lookup.
            song?.copy(
                isVideo = song.isVideo || storedIsVideo == true,
                typeUnknown = song.typeUnknown || storedTypeUnknown,
            )
        }
        // A catalogue row whose file was recorded from another upload's stream
        // must not play that sound. Online, the row's own recording is
        // streamed and the file stays only as the offline fallback. A file with
        // no provenance or no upload type is judged by [DownloadedMvPolicy]
        // here instead of being trusted blindly; when its catalogue release is
        // not known yet, the verification lookup below resolves it after the
        // file has already been marked for repair.
        if (!alreadyAudible && item != null && song != null && localFile &&
            !SongVersionPolicy.hasMadeFirstSound(item.mediaId, currentAudibleMediaId()) &&
            !SongVersionPolicy.wantsSongVersion(song.isVideo, song.typeUnknown)
        ) {
            // The player's own duration is preferred; the recorded durations
            // are what the Downloads page compares without opening anything.
            val playerDuration = exoPlayer.duration
                .takeIf { exoPlayer.playbackState == Player.STATE_READY && it > 0L }
            if (streamLongDownloadedSong(exoPlayer, item.mediaId, song, offline, playerDuration)) {
                // [KO] Offline the file plays as it is and nothing was installed,
                // so a hold left by the previous row's lookup is given back here.
                if (offline) releaseVersionHold(exoPlayer)
                return
            }
            if (!verifyUnknownDownload &&
                savedFileUse(song.videoId, online = !offline) ==
                SongVersionPolicy.DownloadedFileUse.STREAM_SONG
            ) {
                logStreamingSongFile(song.videoId, about = song.videoId)
                installStreamedRecording(exoPlayer, item.mediaId, song)
                return
            }
        }
        if (item == null || song == null) {
            releaseVersionHold(exoPlayer)
            return
        }
        val lookupSong = versionSong ?: song
        // A downloaded copy of an official MV is the same video as the streamed
        // one, so the music-only verdict is taken before the "this row has a
        // local file" reason below can keep it playing. The file is never
        // refused: offline it is the only sound there is, and a row whose
        // release is not known to be missing falls through and plays it. The
        // party and the first-sound gate below are unchanged, so this says the
        // same thing earlier rather than more.
        if (!alreadyAudible && !ListenTogether.state.value.inParty &&
            !(localFile && offline) &&
            YtMusicRepository.isSongVersionMissing(lookupSong.videoId) &&
            skipOfficialMv(exoPlayer, lookupSong, audioReleaseMissing = true, userAsked = userAsked)
        ) {
            return
        }
        val skipReason = when {
            alreadyAudible -> "already audible"
            !AppSettings.preferMusicOnly.value -> "music only off"
            ListenTogether.state.value.inParty -> "listen together"
            lookupSong.videoRadio -> "video radio"
            !SongVersionPolicy.wantsSongVersion(
                lookupSong.isVideo,
                lookupSong.typeUnknown,
            ) -> "not a video"
            SongVersionPolicy.keepsLocalFile(
                lookupSong.localUri != null,
                lookupSong.isVideo,
                lookupSong.typeUnknown,
            ) -> "local file"
            SongVersionPolicy.hasMadeFirstSound(item.mediaId, currentAudibleMediaId()) -> "first sound"
            else -> null
        }
        if (skipReason != null) {
            val id = song.videoId
            if (SongVersionPolicy.wantsSongVersion(song.isVideo, song.typeUnknown)) {
                TrackLog.i(
                    "BitChord",
                    "song version: $id hold skipped ($skipReason)",
                    about = id,
                )
            }
            releaseVersionHold(exoPlayer)
            return
        }
        val mediaId = item.mediaId
        // A definitive answer from the queue build needs no network wait, but
        // the first sound is still held for the single dispatch that installs
        // it, so the replacement cannot land after audio. Deferring it also
        // keeps the timeline change out of the transition callback.
        val cached = YtMusicRepository.cachedSongVersionFor(lookupSong)
        if (cached != null && storedSuspect != null && !com.music.bitchord.ko.KoStoredVersionRows.allows(context, song, cached, storedSuspect)) { releaseVersionHold(exoPlayer); return } // [KO] VER6 a saved row keeps itself
        val cachedUse = cached?.let {
            savedFileUse(it.videoId, online = !offline)
        }
        val cachedFile = if (cached != null &&
            cachedUse != SongVersionPolicy.DownloadedFileUse.STREAM_SONG
        ) {
            Downloads.verifiedSavedUri(cached.videoId)
        } else {
            null
        }
        if (cached != null && cachedFile != null &&
            SongVersionPolicy.mayInstallSongVersion(lookupSong)
        ) {
            // A cached answer whose recording is already on the device plays
            // from that file, with no network, even offline.
            installPreResolvedVersion(
                exoPlayer,
                mediaId,
                song,
                cached.copy(localUri = cachedFile),
                viaDownload = true,
            )
            return
        }
        if (localFile) {
            // The download record can name this file's song version even when
            // this run has not looked it up ? see Downloads.remember. Playing
            // that id needs no network at all.
            downloadedSongVersionFor(lookupSong, offline)
                ?.takeIf { SongVersionPolicy.mayInstallSongVersion(lookupSong) }
                ?.takeIf { com.music.bitchord.ko.KoStoredVersionRows.aliasAllowed(song, it, offline) } // [KO] VER6 another act's saved alias
                ?.takeIf { storedSuspect == null || com.music.bitchord.ko.KoStoredVersionRows.allows(context, song, it, storedSuspect) } // [KO] VER6
                ?.let { downloaded ->
                    val streamOnly = downloaded.localUri == null
                    installPreResolvedVersion(
                        exoPlayer,
                        mediaId,
                        song,
                        downloaded,
                        viaDownload = !streamOnly,
                        forceStream = streamOnly,
                    )
                    return
                }
        }
        if (cached != null && !offline &&
            SongVersionPolicy.mayInstallSongVersion(lookupSong)
        ) {
            // Offline, a cached answer is only usable when its recording is
            // already on the device. Otherwise the downloaded video file keeps
            // playing rather than being replaced by a stream that cannot open.
            val streamOnly = cachedUse == SongVersionPolicy.DownloadedFileUse.STREAM_SONG
            if (streamOnly && !localFile) logStreamingSongFile(cached.videoId, song.videoId)
            if (!verifyUnknownDownload) markDownloadedVideoSound(song, cached) // [KO] WDYM
            installPreResolvedVersion(
                exoPlayer,
                mediaId,
                song,
                cached,
                viaDownload = false,
                forceStream = streamOnly,
            )
            return
        }
        if (localFile && offline) {
            TrackLog.i(
                "BitChord",
                "song version: ${song.videoId} kept (local file, offline)",
                about = song.videoId,
            )
            releaseVersionHold(exoPlayer)
            return
        }
        if (YtMusicRepository.isSongVersionMissing(lookupSong.videoId)) {
            // The queue build already established this row has no song version.
            // The skip verdict itself was taken above, before the local-file
            // reason; this is the log for a row that stays.
            if (skipOfficialMv(exoPlayer, lookupSong, audioReleaseMissing = true, userAsked = userAsked)) return
            val keptLine = if (localFile) {
                "song version: ${song.videoId} kept (local file, none)"
            } else {
                "song version: ${song.videoId} kept (none)"
            }
            // [KO] G7: the same verdict is reached again on prepare; say it once.
            if (com.music.bitchord.ko.KoRepeatLog.shouldLog(song.videoId, keptLine)) {
                TrackLog.i("BitChord", keptLine, about = song.videoId)
            }
            releaseVersionHold(exoPlayer)
            return
        }
        // A miss that a caller's deadline cut short is not a verdict. It keeps
        // its own id for now and schedules the single post-audio retry.
        if (YtMusicRepository.isSongVersionRetrySuggested(lookupSong.videoId)) {
            markVersionRetryPending(lookupSong)
        }
        // A hold a transition interrupted keeps the listener's play intent, so
        // a skip made during the wait does not leave the player paused.
        beforeAudioVersionJob?.cancel()
        beginVersionHold(exoPlayer)
        beforeAudioVersionJob = scope.launch {
            var lookupFailed = false
            val resolved = try {
                withTimeout(SongVersionPolicy.BEFORE_AUDIO_TIMEOUT_MS) {
                    YtMusicRepository.songVersion(lookupSong, beforeAudio = true)
                }
            } catch (timeout: TimeoutCancellationException) {
                lookupFailed = true
                TrackLog.i(
                    "BitChord",
                    if (localFile) {
                        "song version: ${song.videoId} kept (local file, timeout)"
                    } else {
                        "song version: ${song.videoId} kept (timeout)"
                    },
                    about = song.videoId,
                )
                // The lookup itself keeps running in the repository's shared
                // scope. If it lands while this video is still playing, the
                // video is handed over to it at the same bar, or, when that is
                // refused, it is used as the lyrics reference.
                watchForLateVersion(exoPlayer, mediaId, lookupSong)
                // A timeout is not "no version": one retry is due after the
                // first sound. If the track is already sounding, run it now,
                // otherwise the first-sound callback starts it.
                markVersionRetryPending(lookupSong)
                if (SongVersionPolicy.hasMadeFirstSound(mediaId, currentAudibleMediaId())) {
                    retryTimedOutVersion(exoPlayer)
                }
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                lookupFailed = true
                TrackLog.w(
                    "BitChord",
                    "song version failed before audio: ${failure.message}",
                    about = song.videoId,
                )
                if (localFile) {
                    TrackLog.i(
                        "BitChord",
                        "song version: ${song.videoId} kept (local file, failed)",
                        about = song.videoId,
                    )
                }
                null
            }
            var skipped = false
            try {
                if (resolved != null &&
                    SongVersionPolicy.mayInstallSongVersion(lookupSong) &&
                    (storedSuspect == null || com.music.bitchord.ko.KoStoredVersionRows.allows(context, song, resolved, storedSuspect)) // [KO] VER6
                ) {
                    // Verification of an old download resolved a different
                    // recording: the file is the video's sound even when its
                    // title and length did not prove it up front. Mark it and
                    // let the repair queue fetch the catalogue release.
                    if (verifyUnknownDownload && resolved.videoId != song.videoId) {
                        markVerifiedMvSound(song)
                    } else if (verifyUnknownDownload) {
                        backfillVerifiedSong(song)
                    } else {
                        markDownloadedVideoSound(song, resolved) // [KO] WDYM a known video row's file
                    }
                    val resolvedUse = savedFileUse(resolved.videoId, online = !offline)
                    val streamOnly =
                        resolvedUse == SongVersionPolicy.DownloadedFileUse.STREAM_SONG
                    if (streamOnly) logStreamingSongFile(resolved.videoId, song.videoId)
                    val resolvedFile = if (streamOnly) {
                        null
                    } else {
                        Downloads.verifiedSavedUri(resolved.videoId)
                    }
                    val version = if (resolvedFile != null) {
                        resolved.copy(localUri = resolvedFile)
                    } else {
                        resolved
                    }
                    installSongVersionBeforeAudio(
                        exoPlayer,
                        mediaId,
                        song,
                        version,
                        forceStream = streamOnly,
                    )
                } else if (resolved == null && !lookupFailed &&
                    YtMusicRepository.isSongVersionRetrySuggested(lookupSong.videoId)
                ) {
                    // Another caller timed out on this lookup while this one
                    // waited; the answer is provisional, so owe the retry.
                    markVersionRetryPending(lookupSong)
                    if (SongVersionPolicy.hasMadeFirstSound(mediaId, currentAudibleMediaId())) {
                        retryTimedOutVersion(exoPlayer)
                    }
                } else if (resolved == null && !lookupFailed) {
                    // The lookup answered "there is no version" rather than
                    // failing, so this row's own sound is all there is. An
                    // official music video is skipped rather than played; every
                    // other video keeps it, with a reason in the log that says
                    // why it stayed. Nothing is recorded about the file here:
                    // [YtMusicRepository.songVersion] also answers null when its
                    // search failed, and a legacy MV must not be filed as a
                    // verified song on a network error. Only a lookup that
                    // positively named this very id (above) records that.
                    // [KO] Only while this row is still the current one: the
                    // skip moves the player, and an answer that outlived its row
                    // would move it off the row the listener jumped to.
                    skipped = SongVersionPolicy.lookupStillOwnsRow(
                        lookupMediaId = mediaId,
                        currentMediaId = exoPlayer.currentMediaItem?.mediaId,
                        samePlayer = currentPlayer() === exoPlayer,
                    ) && skipOfficialMv(
                        exoPlayer,
                        lookupSong,
                        audioReleaseMissing =
                            YtMusicRepository.isSongVersionMissing(lookupSong.videoId),
                        userAsked = userAsked,
                    )
                    val keptLine = "song version: ${song.videoId} kept (local file, none)"
                    // [KO] G7: say a repeated verdict once.
                    if (!skipped && localFile && com.music.bitchord.ko.KoRepeatLog.shouldLog(song.videoId, keptLine)) {
                        TrackLog.i("BitChord", keptLine, about = song.videoId)
                    }
                }
            } finally {
                // The replacement itself changes the media id, so the hold is
                // still ours when the current item is either the original
                // video or the song version just installed. A skip moves the
                // hold to the next row instead, and must not resume this one.
                val currentId = exoPlayer.currentMediaItem?.mediaId
                if (!skipped && currentPlayer() === exoPlayer &&
                    (currentId == mediaId || (resolved != null && currentId == resolved.videoId))
                ) {
                    resumeVersionHold(exoPlayer)
                }
            }
        }
    }

    /**
     * Applies music-only's verdict to a row that has no catalogue release: an
     * official music video the lookup could not find a release for is skipped,
     * and one the listener moved to themselves plays its own sound instead. See
     * [SongVersionPolicy.mvWithoutAudioVerdict] for why, and for the covers,
     * video stations and video-mode listeners that still play.
     *
     * The move is the player's own timeline, so the skip lands as an ordinary
     * track change and the next row gets its own before-audio lookup. Nothing
     * is searched here: at the end of the queue the playback stops instead of
     * looking for another song to play in its place.
     *
     * The first-sound hold is deliberately left alone. It belongs to the row
     * being moved to, which is the same way a skip the listener makes during
     * the wait keeps their play intent (see [beginVersionHold]).
     *
     * @param userAsked the listener moved to this row themselves. It is never
     *   refused: the row plays its own audio, which is the one thing a
     *   deliberate tap must never answer with silence.
     * @return true when the row was skipped, so its caller leaves it unplayed.
     */
    private fun skipOfficialMv(
        exoPlayer: ExoPlayer,
        song: Song,
        audioReleaseMissing: Boolean,
        userAsked: Boolean,
    ): Boolean {
        val verdict = SongVersionPolicy.mvWithoutAudioVerdict(
            song = song,
            musicOnly = AppSettings.preferMusicOnly.value,
            audioReleaseMissing = audioReleaseMissing,
            alreadySkipped = skippedOfficialMv.contains(song.videoId),
            userAsked = userAsked,
        )
        if (verdict == SongVersionPolicy.MvWithoutAudio.PLAY) return false
        // Never yank a row the listener is already hearing, even one that
        // reached its first sound through a hold that was released early.
        if (SongVersionPolicy.hasMadeFirstSound(song.videoId, currentAudibleMediaId())) return false
        if (verdict == SongVersionPolicy.MvWithoutAudio.PLAY_OWN_AUDIO) {
            // The listener asked for this row, so the video's own sound is what
            // plays. Said once per song, because nothing else would explain why
            // music-only let this one through.
            if (userAskedPlayedLoggedFor != song.videoId) {
                userAskedPlayedLoggedFor = song.videoId
                TrackLog.i(
                    "BitChord",
                    "music-only: user asked for ${song.videoId}, playing its own audio (no release)",
                    about = song.videoId,
                )
            }
            return false
        }
        skippedOfficialMv.mark(song.videoId)
        TrackLog.i(
            "BitChord",
            "music-only: official MV has no audio release, skipped ${song.videoId} ${song.title}",
            about = song.videoId,
        )
        if (exoPlayer.hasNextMediaItem()) {
            exoPlayer.seekToNextMediaItem()
        } else {
            // Nothing left in the queue. Stop here; the refill paths are not
            // asked to find something else to play.
            versionHoldWantsPlay = false
            versionHoldHeld = false
            exoPlayer.pause()
        }
        return true
    }

    /**
     * Compares a song version adopted on credit and runtime alone with the row
     * it replaced, now that it is audible, and takes it off when the two are
     * not one song — see [UnprovenVersions]. The lyrics cannot catch this: the
     * sheet is looked up under the adopted row's own title, so it matches the
     * wrong song perfectly well.
     *
     * Runs on the first sound and only for these rows, which are rare; it is
     * the same measurement a manual version switch makes. A measurement that
     * could not run, or lands between the bars, leaves the row playing.
     */
    private fun checkUnprovenVersion(exoPlayer: ExoPlayer) {
        if (ListenTogether.state.value.inParty) return
        val item = exoPlayer.currentMediaItem ?: return
        val adoptedId = item.mediaId
        if (adoptedId != currentAudibleMediaId()) return
        val source = UnprovenVersions.sourceOf(adoptedId) ?: return
        // [KO] Only the row standing in for that video; the same song reached
        // as its own row is what the listener asked for and stays.
        if (!SongVersionPolicy.standsInForVideo(
                rowIsVideoOrigin = item.isVideoOrigin,
                rememberedVideoId = YtMusicRepository.cachedVideoVersion(adoptedId)?.videoId,
                sourceVideoId = source.videoId,
                entryVideoId = KoConvertedRows.videoOf(item.queueEntryId), // [KO] RG1-3
            )
        ) return
        if (VersionAudioAligner.isRejected(source.videoId, adoptedId)) {
            // Already measured wrong; this is another row carrying the same id.
            takeOffRefutedVersion(exoPlayer, adoptedId, source)
            return
        }
        if (unprovenCheckFor == adoptedId && unprovenCheckJob?.isActive == true) return
        unprovenCheckFor = adoptedId
        val adopted = item.toSong()
        unprovenCheckJob = scope.launch {
            try {
                withTimeoutOrNull(UNPROVEN_CHECK_TIMEOUT_MS) {
                    // The row playing the adopted song fetches its own bytes.
                    // Nothing fetches the video's, so they are asked for here.
                    if (source.localUri == null) {
                        withContext(Dispatchers.IO) {
                            AudioCache.keepForTiming(source.videoId)
                            AudioCache.awaitAnalysisHead(
                                Uri.parse(AutomixAnalysisSource.opusUri(source.videoId)),
                                UNPROVEN_HEAD_TIMEOUT_MS,
                            )
                        }
                    }
                    VersionAudioAligner.findOffsetMs(context, source, adopted, ignoreScreen = true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                TrackLog.w("BitChord", "song version check failed: ${failure.message}", about = adoptedId)
            }
            val confidence = VersionAudioAligner.getConfidence(source.videoId, adoptedId)
            TrackLog.i(
                "BitChord",
                "song version check: ${source.videoId} -> $adoptedId conf=${confidence ?: "none"}",
                about = adoptedId,
            )
            when {
                confidence == null -> Unit
                VersionSwapPolicy.refutesPlaying(confidence) -> {
                    VersionAudioAligner.reject(source.videoId, adoptedId)
                    takeOffRefutedVersion(exoPlayer, adoptedId, source)
                }
                VersionSwapPolicy.shouldSwap(confidence) -> UnprovenVersions.settle(adoptedId)
            }
        }
    }

    /**
     * Puts [source] back in place of a version the sound proved is another song,
     * from its start: the listener has not heard a note of what they asked for.
     * The verdict outlives this row, so the next lookup answers "no version".
     */
    private fun takeOffRefutedVersion(exoPlayer: ExoPlayer, adoptedId: String, source: Song) {
        YtMusicRepository.refuseSongVersion(source)
        // [KO] The song is not that video's: its own rows must not be sent
        // back to the video on a later play. A row already converted from the
        // video still carries its video origin and is taken off as before.
        YtMusicRepository.forgetVideoVersion(adoptedId, source.videoId)
        if (currentPlayer() !== exoPlayer || exoPlayer.currentMediaItem?.mediaId != adoptedId) return
        val index = exoPlayer.currentMediaItemIndex
        if (index !in 0 until exoPlayer.mediaItemCount) return
        val now = exoPlayer.getMediaItemAt(index)
        TrackLog.w(
            "BitChord",
            "song version: $adoptedId is another song; back to ${source.videoId}",
            about = source.videoId,
        )
        setSwappingMediaId(source.videoId)
        runCatching {
            exoPlayer.replaceMediaItem(
                index,
                QueueShuffle.withQueueMetadata(
                    source.toMediaItem(),
                    newEntryId = now.queueEntryId,
                    newCanonicalIndex = now.canonicalIndex,
                    newTier = now.queueTier,
                    newContextCycleId = now.contextCycleId,
                ),
            )
            exoPlayer.seekTo(index, 0L)
        }.onSuccess {
            onVersionInstalled()
        }.onFailure {
            setSwappingMediaId(null)
            TrackLog.w("BitChord", "song version revert failed: ${it.message}", about = source.videoId)
        }
    }

    /**
     * Installs a song version that was already in hand — a cached answer, or a
     * downloaded release found in the download record — holding the first
     * sound only for the dispatch that performs the replacement.
     */
    private fun installPreResolvedVersion(
        exoPlayer: ExoPlayer,
        mediaId: String,
        song: Song,
        version: Song,
        viaDownload: Boolean,
        forceStream: Boolean = false,
    ) {
        beforeAudioVersionJob?.cancel()
        beginVersionHold(exoPlayer)
        beforeAudioVersionJob = scope.launch {
            val via = when {
                forceStream -> "stream"
                viaDownload -> "download"
                else -> "cache"
            }
            TrackLog.i(
                "BitChord",
                "song version: ${song.videoId} -> ${version.videoId} via $via before-audio",
                about = song.videoId,
            )
            installSongVersionBeforeAudio(exoPlayer, mediaId, song, version, forceStream)
            if (currentPlayer() === exoPlayer) resumeVersionHold(exoPlayer)
        }
    }

    /**
     * Replaces a row whose saved file is another upload's sound with the same
     * recording streamed from the network. The file is kept as the offline
     * fallback; only this play avoids it.
     */
    private fun installStreamedRecording(
        exoPlayer: ExoPlayer,
        mediaId: String,
        song: Song,
        streamId: String? = null,
    ) {
        val id = streamId ?: Downloads.songIdForFile(song.videoId)
        installPreResolvedVersion(
            exoPlayer,
            mediaId,
            song,
            song.copy(videoId = id, localUri = null, localPath = null),
            viaDownload = false,
            forceStream = true,
        )
    }

    /**
     * A downloaded catalogue release of [song], when the download record kept
     * the video and the release it resolved to against one file — see
     * [Downloads.remember]. Null for a file saved on its own, which is every
     * ordinary download; the caller then falls back to the network lookup.
     */
    private fun downloadedSongVersionFor(song: Song, offline: Boolean): Song? {
        val alias = Downloads.savedAliasFor(song.videoId) ?: return null
        val uri = Downloads.verifiedSavedUri(alias) ?: return null
        val meta = Downloads.savedMetadataFor(alias)
        val streamOnly = savedFileUse(alias, online = !offline) ==
            SongVersionPolicy.DownloadedFileUse.STREAM_SONG
        return Song(
            videoId = alias,
            title = meta?.title?.takeIf { it.isNotBlank() } ?: song.title,
            artist = meta?.artist?.takeIf { it.isNotBlank() } ?: song.artist,
            thumbnailUrl = meta?.thumbnailUrl ?: song.thumbnailUrl,
            durationText = meta?.durationText ?: song.durationText,
            artistId = song.artistId,
            artists = song.artists,
            // The alias is a different upload; the original row's channel is
            // not its uploader. Keep it only when the ids really are the same
            // so Autoplay resolves the alias's own channel instead of fetching
            // the seed's wrong one.
            channelId = if (alias == song.videoId) song.channelId else null,
            albumId = song.albumId,
            albumName = meta?.albumName ?: song.albumName,
            setVideoId = song.setVideoId,
            queueTier = song.queueTier,
            queueEntryId = song.queueEntryId,
            radioName = song.radioName,
            playbackSource = song.playbackSource,
            playbackSourceType = song.playbackSourceType,
            playbackSourceId = song.playbackSourceId,
            localUri = if (streamOnly) null else uri,
            isVideoOrigin = true,
        )
    }

    /**
     * Installs [resolved] in place of the current video row without seeking or
     * touching the playhead. The caller has established that the track has not
     * made a sound and is still the current item.
     */
    private fun installSongVersionBeforeAudio(
        exoPlayer: ExoPlayer,
        mediaId: String,
        song: Song,
        resolved: Song,
        forceStream: Boolean = false,
    ) {
        if (currentPlayer() !== exoPlayer ||
            exoPlayer.currentMediaItem?.mediaId != mediaId ||
            SongVersionPolicy.hasMadeFirstSound(mediaId, currentAudibleMediaId()) ||
            (!SongVersionPolicy.isSongVersionOf(song, resolved) && !forceStream) ||
            resolved.isVideo
        ) return
        val index = exoPlayer.currentMediaItemIndex
        if (index !in 0 until exoPlayer.mediaItemCount) return
        val now = exoPlayer.getMediaItemAt(index)
        val replacement = QueueShuffle.withQueueMetadata(
            // [KO] MUZO-AUTOVER-1: a version installed over a video row is video-origin (no Muzo),
            // as every songVersion answer already is; music-only's raw late answer was not.
            resolved.copy(isVideoOrigin = true).toMediaItem(useDownloadedFile = !forceStream),
            newEntryId = now.queueEntryId,
            newCanonicalIndex = now.canonicalIndex,
            newTier = now.queueTier,
            newContextCycleId = now.contextCycleId,
        )
        // The same recording is already current; replacing it is a version
        // swap, not a new track. Marking the replacement keeps the transition
        // from booking a second history entry or scrobble for it.
        setSwappingMediaId(resolved.videoId)
        runCatching { exoPlayer.replaceMediaItem(index, replacement) }
            .onSuccess {
                // The transition callback returns early for a version swap, so
                // the per-id work it would have done is done here instead.
                onVersionInstalled()
            }
            .onFailure {
                setSwappingMediaId(null)
                TrackLog.w(
                    "BitChord",
                    "song version replace failed before audio: ${it.message}",
                    about = song.videoId,
                )
            }
    }

    /**
     * A late release taking a row that has not sounded yet, as a new track:
     * the same replacement music-only's own conversion makes (see
     * PlaybackService.applyMusicOnly), with no version-swap mark, so the
     * transition runs the release's whole per-track start — selection, its
     * analysis heads and song check, lyric timing, its own summary. The
     * in-place swap skipped that start, which had run for the video tens of
     * seconds earlier: see [LateVersionSwapPolicy.silentInstallIsNewTrack].
     */
    private fun installLateVersionAsNewTrack(exoPlayer: ExoPlayer, mediaId: String, song: Song, late: Song) {
        if (currentPlayer() !== exoPlayer ||
            exoPlayer.currentMediaItem?.mediaId != mediaId ||
            SongVersionPolicy.hasMadeFirstSound(mediaId, currentAudibleMediaId()) ||
            !SongVersionPolicy.isSongVersionOf(song, late) ||
            late.isVideo
        ) return
        val index = exoPlayer.currentMediaItemIndex
        if (index !in 0 until exoPlayer.mediaItemCount) return
        val now = exoPlayer.getMediaItemAt(index)
        // The player menu's switch back to the video returns to this row.
        YtMusicRepository.rememberVideoVersion(late.videoId, song)
        val replacement = QueueShuffle.withQueueMetadata(
            late.asMusicOnlyOf(song).toMediaItem(),
            newCanonicalIndex = now.canonicalIndex,
            newContextCycleId = now.contextCycleId,
        )
        runCatching { exoPlayer.replaceMediaItem(index, replacement) }
            .onFailure {
                TrackLog.w(
                    "BitChord",
                    "song version replace failed before audio: ${it.message}",
                    about = song.videoId,
                )
            }
    }

    /** Gives back a hold without touching the track it was taken for. */
    private fun releaseVersionHold(exoPlayer: ExoPlayer) {
        beforeAudioVersionJob?.cancel()
        beforeAudioVersionJob = null
        resumeVersionHold(exoPlayer)
    }

    /**
     * Holds the first sound while the song version is decided. A hold a
     * transition interrupted keeps the listener's play intent, so a skip made
     * during the wait does not leave the player paused.
     */
    private fun beginVersionHold(exoPlayer: ExoPlayer) {
        if (!versionHoldHeld) versionHoldWantsPlay = exoPlayer.playWhenReady
        if (versionHoldWantsPlay) {
            exoPlayer.pause()
            versionHoldHeld = true
        }
    }

    /** Resumes a hold's pause without cancelling the job that owns it. */
    private fun resumeVersionHold(exoPlayer: ExoPlayer) {
        if (versionHoldWantsPlay && !exoPlayer.playWhenReady) exoPlayer.play()
        versionHoldWantsPlay = false
        versionHoldHeld = false
    }
}
