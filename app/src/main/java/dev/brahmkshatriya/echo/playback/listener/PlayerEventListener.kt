package dev.brahmkshatriya.echo.playback.listener

import android.content.Context
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.StuckPlayerException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.StatsDataSource
import androidx.media3.datasource.TeeDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoTimeoutException
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSessionService
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.cast.CastState
import dev.brahmkshatriya.echo.common.clients.LikeClient
import dev.brahmkshatriya.echo.common.clients.TrackClient
import dev.brahmkshatriya.echo.common.helpers.MediaUnavailableException
import dev.brahmkshatriya.echo.common.models.ImportType
import dev.brahmkshatriya.echo.common.models.Message
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.extension.AudioStreamProvider
import dev.brahmkshatriya.echo.extensions.ExtensionCrashGuard
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtension
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getIf
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.isClient
import dev.brahmkshatriya.echo.extensions.builtin.offline.OfflineExtension
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension.Companion.extensionIdOrNull
import dev.brahmkshatriya.echo.extensions.exceptions.AppException
import dev.brahmkshatriya.echo.extensions.exceptions.ExtensionNotFoundException
import dev.brahmkshatriya.echo.extensions.exceptions.WrongItemException
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import dev.brahmkshatriya.echo.playback.CrossfadeController
import dev.brahmkshatriya.echo.playback.MediaItemUtils
import dev.brahmkshatriya.echo.playback.MediaItemUtils.downloaded
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLiveStream
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLoaded
import dev.brahmkshatriya.echo.playback.MediaItemUtils.retries
import dev.brahmkshatriya.echo.playback.MediaItemUtils.serverIndex
import dev.brahmkshatriya.echo.playback.MediaItemUtils.sourceIndex
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.playback.MediaItemUtils.context as playingFrom
import dev.brahmkshatriya.echo.playback.PlayerCommands.getLikeButton
import dev.brahmkshatriya.echo.playback.PlayerCommands.getRepeatButton
import dev.brahmkshatriya.echo.playback.PlayerCommands.getShuffleButton
import dev.brahmkshatriya.echo.playback.PlayerState
import dev.brahmkshatriya.echo.playback.ResumptionUtils
import dev.brahmkshatriya.echo.playback.ShufflePlayer
import dev.brahmkshatriya.echo.playback.exceptions.PlayerException
import dev.brahmkshatriya.echo.playback.exceptions.TrackUnavailableException
import dev.brahmkshatriya.echo.playback.source.RefusedLinkPolicy
import dev.brahmkshatriya.echo.playback.source.StreamableDataSource
import dev.brahmkshatriya.echo.playback.source.StreamableDataSource.Companion.uri
import dev.brahmkshatriya.echo.playback.source.StreamableResolver
import dev.brahmkshatriya.echo.playback.queueEpochOrZero
import dev.brahmkshatriya.echo.ui.common.ErrorCategory
import dev.brahmkshatriya.echo.ui.common.classify
import dev.brahmkshatriya.echo.ui.common.hasRedirectedTls
import dev.brahmkshatriya.echo.utils.CrashKeys
import dev.brahmkshatriya.echo.utils.HealthMonitor
import dev.brahmkshatriya.echo.utils.Serializer.rootCause
import dev.brahmkshatriya.echo.utils.scrubbedForCrashlytics
import java.io.FileNotFoundException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@OptIn(UnstableApi::class)
class PlayerEventListener(
    private val context: Context,
    private val scope: CoroutineScope,
    private val session: MediaLibrarySession,
    private val currentFlow: MutableStateFlow<PlayerState.Current?>,
    private val extensions: ExtensionLoader,
    private val throwableFlow: MutableSharedFlow<Throwable>,
    private val fullQueueFlow: MutableStateFlow<List<MediaItem>>,
    private val isAndroidAutoConnected: () -> Boolean = { false },
    private val requestAudioFocus: () -> Unit = {},
    // Live PlayerState.activeLoadCount (>0 ⇒ a stream resolution is in flight). Wired from
    // PlayerService where PlayerState is in scope; this listener is not given PlayerState directly.
    private val activeLoadCount: () -> Int = { 0 },
    // [2026-12-04] Live PlayerState.resolvesFor: resolves in flight for ONE song, by mediaId. Arm one of the watchdog
    // and its report read this for the current song, because NextItemPreload now resolves the next song while the
    // current one plays. Defaults to the global count, which is the behaviour before that.
    private val resolvesFor: (String) -> Int = { activeLoadCount() },
    // Live PlayerState.loadEpisodeStartMs (epoch ms of the 0 -> 1 edge, 0 when nothing is
    // outstanding). Wired from PlayerService alongside activeLoadCount. PROBE - remove with
    // stuck_detail's loadAge field.
    private val loadEpisodeStartMs: () -> Long = { 0L },
    // Live StreamableDataSource.openInFlight (>0 ⇒ a DataSource open() is blocked - the Deezer HEAD, a
    // ranged GET, an HTTP connect). Read by the watchdog's SECOND suppression arm; see OPEN_GRACE_MS.
    // Live PlayerState.destroying (true once PlayerService.onDestroy has begun). Wired from
    // PlayerService like activeLoadCount above; this listener is not given PlayerState directly.
    // Gates isDataSourceTeardownRace - see the note there. Defaults FALSE, which is the safe
    // default: an un-wired listener classifies every such ISE as a real error and recovers, rather
    // than silently swallowing one.
    private val isDestroying: () -> Boolean = { false },
    // [2026-12-17] Per song: takes the mediaId to read (StreamableDataSource.openInFlightFor), so a preload's open
    // for the next song never holds arm two for the current one.
    private val openInFlight: (String) -> Int = { 0 },
    // Live StreamableDataSource.lastOpenEndMs (epoch ms the last open() returned or threw, 0 if none).
    // Read with openInFlight so media3's inter-retry gaps still count as activity - see
    // OPEN_IDLE_SLACK_MS. [2026-12-17] Per song, like openInFlight.
    private val lastOpenEndMs: (String) -> Long = { 0L },
    // Live PlayerState.releasedPrepareSkips. TRACER - remove with probeDetail's relSkip field.
    private val releasedPrepareSkips: () -> Int = { 0 },
    // Invoked when the timeline becomes non-empty (a queue was applied, from any source) — the success
    // clear for PlayerState.resumptionApplying. Fires on the app looper (Main), preserving that invariant.
    private val onQueueApplied: () -> Unit = {},
    // Returns-and-clears PlayerState.pendingRestoreSeek (the cold-start re-seek latch). Wired from
    // PlayerService like onQueueApplied; this listener is not given PlayerState directly. Returns null once
    // consumed, so it fires at most once per cold restore.
    private val consumeRestoreSeek: () -> PlayerState.RestoreSeek? = { null },
    // Non-consuming PEEK at PlayerState.pendingRestoreSeek — true iff the cold-start re-seek latch is armed.
    // Never clears it (unlike consumeRestoreSeek), so it can gate the saveCurrentPos 0-write below WITHOUT
    // stealing the latch the STATE_READY re-seek depends on. Wired from PlayerService like the others; fires
    // on the app looper (Main). A latch is armed only when the restored position was > 0, so "armed" means
    // "we restored to a known non-zero position that the placeholder timeline hasn't resolved yet" — exactly
    // the window in which a currentPosition of 0 is spurious and must never overwrite the good saved value.
    private val isRestoreSeekArmed: () -> Boolean = { false },
    private val healthMonitor: HealthMonitor? = null,
    // ⚠⚠ NULL WHENEVER CROSSFADE IS OFF, WHICH IS WHAT MAKES THE FEATURE INERT AT SLIDER 0.
    // PlayerService constructs the controller only while the slider is > 0, so every call site below
    // is a field read against null. Supplied as a GETTER rather than a value because the controller is
    // created and destroyed as the setting changes, long after this listener is built.
    // ⚠️ THIS LISTENER TELLS THE CONTROLLER; THE CONTROLLER NEVER INFERS. In particular a STALL
    // hold and a USER pause are indistinguishable from outside: the stall branch calls player.pause()
    // itself, so media3 reports PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST for both. Inferring it is
    // how the reference implementation loses the tail on an interruption.
    private val crossfade: () -> CrossfadeController? = { null },
    // ⚠⚠ OFFLINE IS NEVER A DEAD SONG - THE NETWORK HOLD'S HOOKS, all wired by PlayerService.
    // isOffline: the app's own offline state plus a live ConnectivityManager read (PlayerService.isOffline).
    // resolveFailed: PlayerState.resolveFailed, for the next song's sticky resolve error.
    // onKeepIdleNotification: switches media3's idle-notification mode for the hold episode - see
    // [keepIdleNotification]. focusAllowsResume / onNetworkHoldEnded: AudioFocusListener's halves.
    // The defaults make the whole feature inert, as the crossfade getter's null does.
    private val isOffline: () -> Boolean = { false },
    private val resolveFailed: (String) -> Boolean = { false },
    private val onKeepIdleNotification: (Boolean) -> Unit = {},
    private val focusAllowsResume: () -> Boolean = { true },
    private val onNetworkHoldEnded: () -> Unit = {},
    // Whether a sleep timer is running, which refuses LateAppendResume's arm; see its note.
    private val sleepTimerRunning: () -> Boolean = { false },
) : Player.Listener {

    // CACHED at construction, deliberately not `get() = session.player`.
    // MediaSession.getPlayer() -> MediaSessionImpl.getPlayerWrapper() calls verifyApplicationThread()
    // and throws IllegalStateException off the application looper (Media3 1.11.0; 1.10.1 had NO check,
    // so off-main reads silently returned torn state — that is what the AA metadata desync fixed in
    // 2ee949c6 looked like). Several uses below run inside scope.launch on Dispatchers.IO, so a
    // per-use accessor was already wrong today and would become fatal on 1.11.0.
    // This listener is constructed in PlayerService.onCreate on the MAIN thread, which is the player's
    // application looper, so the single read happens on the app thread and every use is then a plain
    // field access with no dispatch cost.
    // SAFE because MediaSession.setPlayer() is never called anywhere in the app (verified by grep) —
    // the reference cannot go stale. If that ever changes, this must become a withContext(Main) read.
    // ⚠️ [CORRECTED 2026-10-23] "setPlayer() IS NEVER CALLED" IS FALSE:
    // CastSessionController sets session.player to its CastSwitchPlayer on cast start and back to
    // the local player on cast end, and MediaSessionImpl.setPlayer (media3-session 1.11.0,
    // :280-288) builds a NEW PlayerWrapper each time rather than re-pointing this one - so this
    // reference IS stale from the first cast onwards. THE CONCLUSION SURVIVES, AND THE STALENESS
    // IS THE BEHAVIOUR WE WANT: it resolves to the local ShufflePlayer/ExoPlayer, which is
    // exactly the player this listener HEARS - PlayerService registers it on ShufflePlayer, so
    // ForwardingPlayer.addListener targets the inner player and CastSwitchPlayer's RemoteRelay
    // never applies to it. A live withContext(Main) read would point every stop/prepare retry and
    // breaker below at the CAST leg while the events still came from the local one. Do not
    // "fix" this to a live read. (The old wrapper is not released - setPlayerInternal only
    // removes media3's own listener from it, :293-294 - so calls still forward; what is stale is
    // that wrapper's available-command view, which nothing here reads.)
    private val player = session.player

    // True only while an INTERNAL seek is in flight — a buffering-watchdog re-prepare OR an onPlayerError
    // retry (both stop→seek→prepare the current track). onPositionDiscontinuity's
    // latch-disarm reads it to tell such a seek — which Media3 delivers as
    // DISCONTINUITY_REASON_SEEK, indistinguishable by reason from a user seek (ExoPlayerImpl.seekTo sets
    // it unconditionally) — from a real user seek, so the watchdog does NOT steal the cold-start re-seek
    // latch. Plain var (not Atomic): every touch is on the app looper (Main). The watchdog body runs in
    // withContext(Dispatchers.Main), and the seek's discontinuity is delivered SYNCHRONOUSLY on that same
    // thread inside player.seekTo (updatePlaybackInfo → ListenerSet.flushEvents runs events inline), so the
    // set/clear reliably brackets the callback — the same single-thread invariant as resumptionApplying.
    private var internalSeekInFlight = false

    // Brackets the cold-start re-seek, for the crossfade's log label only. Separate from internalSeekInFlight because that also
    // decides the teardown-race check in onPlayerError, which this seek must not change.
    private var restoreSeekInFlight = false

    // Brackets an internal seek (buffering-watchdog re-prepare or onPlayerError retry) with
    // internalSeekInFlight so the SEEK discontinuity it triggers is not mistaken for a user seek. try/finally
    // so an unexpected throw can never strand the flag set.
    private inline fun internalSeek(block: () -> Unit) {
        internalSeekInFlight = true
        try { block() } finally { internalSeekInFlight = false }
    }

    // [2026-11-28] THE RE-PREPARE SEEK OF EVERY RETRY AND RESUME: the buffering watchdog's two, onPlayerError's four and
    // resumeFromNetworkHold's. A LIVE STREAM (MediaItemUtils.isLiveStream, an extension's marker) restarts at its default
    // position, the live edge, instead of the position it stalled at, which an endless stream has no way back to. Anything
    // else takes the exact call each site made before (seekTo(position) when index is null, else seekTo(index, position)),
    // so a song cannot reach the live branch: songs never carry the marker. Every caller passes the current index.
    // [2026-12-21] Live always uses the call WITHOUT an index. ShufflePlayer.seekToDefaultPosition(index) is the Android Auto queue
    // tap and forces playWhenReady = true, so a live stream that failed while paused started playing (404, 401/403, reset, network
    // down). A retry never starts playback: each caller plays only if the item was playing when it failed.
    private fun retrySeek(index: Int?, positionMs: Long) {
        val live = player.currentMediaItem?.isLiveStream == true
        when {
            live -> player.seekToDefaultPosition()
            index == null -> player.seekTo(positionMs)
            else -> player.seekTo(index, positionMs)
        }
    }

    /**
     * [2026-12-21] The one retry of a failed song: a fresh copy, resolved again, AT THE SAME POSITION. The caller prepares.
     * The 5xx branch and the generic tail replaced the song without this, so a mid-song failure started over from 0:00 (1209:
     * OpenGonic, server stopped; the cached part played again, failed at the same place and skipped). withRetry's copy cannot
     * be updated in place (StreamableMediaSource.canUpdateMediaItem), so Media3 adds it, removes the old one and goes to the new
     * one's default position (ExoPlayerImpl.java:811 and :2916, 1.11.1). The other retries always sought back.
     */
    private fun retryCurrent(item: MediaItem) {
        val position = player.currentPosition
        // The full timeline's index, or the wrong track would be swapped.
        player.replaceMediaItem(player.currentMediaItemIndex, MediaItemUtils.withRetry(item))
        internalSeek { retrySeek(null, position) }
    }

    // Durable-position ticker (the SAVE-side half of the mid-song-reboot fix). POSITION is otherwise written
    // only on discrete events (onPositionDiscontinuity / onIsPlayingChanged), so a song played straight
    // through never updates it after the AUTO_TRANSITION into it wrote 0 at song start — a reboot / OS memory-
    // kill / crash (none of which fire an event or reach onDestroy's flush) then resumes at 0. This snapshots
    // the live position periodically so the on-disk value stays fresh. Runs on the app looper (Main) so its
    // write SERIALIZES with the event saves — both go through the synchronous, atomic saveCurrentPosGated →
    // saveToQueue (tmp+rename), so there is never a concurrent POSITION-file write (do NOT move the write to
    // IO — that would break the serialization). Gated to actual playback via player.isPlaying (skips
    // buffering / paused / idle / released), and routed through saveCurrentPosGated so the isRestoreSeekArmed
    // gate still suppresses the placeholder 0 during the restore window. A child of `scope`, so it is
    // cancelled with the service in onDestroy (scope.cancel), and cannot fire between player.release() and
    // that cancel because both run synchronously on Main.
    // Launched from init{} (fire-and-forget, no stored Job handle): teardown is via scope.cancel() in
    // onDestroy, as the comment above describes. Same construction-phase launch and dependencies as the
    // former property-initializer form — only scope (a constructor param) is needed at launch-call time;
    // the body runs async (posted to Main + 5s delay) so player/saveCurrentPosGated are fully ready.
    init {
        scope.launch(Dispatchers.Main) {
            while (isActive) {
                delay(POSITION_SAVE_INTERVAL_MS)
                if (player.isPlaying) saveCurrentPosGated()
            }
        }
    }

    // True only while an INVOLUNTARY auto-skip's seekToNextMediaItem is in flight. onMediaItemTransition
    // reads it to SKIP persisting the resume pointer (saveIndex) for this advance, so CURRENT_ID stays on
    // the failed/stuck track: cold start then retries that track (recovering a transient token/network
    // failure) instead of over-advancing past it (the "resume one track ahead" bug). Same single-thread
    // bracket invariant as internalSeekInFlight — seekToNextMediaItem delivers onMediaItemTransition
    // SYNCHRONOUSLY on this (Main) thread inline (ListenerSet.flushEvents inside seekTo), so the flag is
    // reliably set when the callback observes it. Dedicated flag (NOT internalSeekInFlight, which gates the
    // restore-seek latch) and MARKER-gated, not reason-gated: an involuntary skip and a user's manual Next
    // both surface as reason=SEEK, so only this marker distinguishes them. finally-reset so it can't stick.
    private var involuntarySkipInFlight = false

    // Every skip in this listener is an INVOLUNTARY auto-skip (a failed/stuck current track). Route
    // them through here so ShufflePlayer removes the departing track WITHOUT pushing it to the play-
    // history back-stack (Seam 3) — Previous must never land back on a dead track that would re-fail.
    // ⚠⚠ REFUSED WHILE CASTING, AND THIS ONE FUNCTION IS WHY THE ERROR PATH AND THE
    // WATCHDOG PATH BOTH NEEDED ONLY ONE GATE. While a Cast session is live the audio the user hears
    // is the receiver's; the local player is parked and anything that goes wrong with it is, by
    // definition, not what is playing. Letting a local failure advance the queue would skip a track
    // the TV is in the middle of - the queue is shared, the audio is not.
    // ⚠️ A REAL CAST-SIDE FAILURE STILL MOVES THE QUEUE, just not through here:
    // CastSessionController's own remote listener ends the session on a receiver error, and the
    // STATE_ENDED path advances normally. So refusing here loses no recovery, it only stops the
    // parked leg from driving.
    private fun skipInvoluntarily() {
        if (CastState.isCasting) return
        (player as? ShufflePlayer)?.suppressPushOnNextAdvance = true
        involuntarySkipInFlight = true
        try {
            player.seekToNextMediaItem()
        } finally {
            involuntarySkipInFlight = false
        }
    }

    // [2026-12-18] ⚠⚠ THE FREEZE CHECK: PROGRESS, NOT STATE. Build 1204, Hey Katie (OpenGonic original, FLAC): the file on
    // disk is cut short at frame 125 (13.06 s; frame CRC-16 fails and the next frame is numbered 153) and has five more
    // holes like it. Android's software FLAC decoder lost sync there and then returned EMPTY output for every frame without
    // ever reporting an error (AOSP C2SoftFlacDec.process latches an error only when decodeOneFrame fails, and the log had
    // no such line), so the player sat at 13060 ms with ~50 s buffered ahead, flipping READY/BUFFERING about 11 times a
    // second (MediaCodecAudioRenderer.isReady's READY_GRACE_PERIOD_MS, Media3 1.11.1) until another song was picked. Every
    // timer reset on those flips: the buffering watchdog (cancelled on any non-BUFFERING state) and Media3's
    // StuckPlayerDetector (its playing timeout drops whenever isPlaying is false). Pause/play did not help either.
    // SO: every FREEZE_TICK_MS while playWhenReady, fire when the position has moved less than FREEZE_PROGRESS_MS for
    // FREEZE_WINDOW_MS while more than FREEZE_AHEAD_MS is buffered ahead (or the song is buffered to its end), whatever the
    // state does. Buffered ahead is what separates this from a slow network: a starved player has nothing ahead, and the
    // load control restarts playback at 2 s after a rebuffer (PlayerService's setBufferDurationsMs), so ahead > 4 s with no
    // progress is not a network wait. That case stays with the buffering watchdog.
    // Every format and every extension: nothing here looks at the codec. Service side, so phone, TV and Android Auto alike.
    // STANDS DOWN (window reset, never fires) when: paused; the song has not yet played FREEZE_PROGRESS_MS (cold start,
    // first buffering, the restore-seek latch); casting; a live item; playback suppressed (audio focus and the like);
    // the network hold; crossfade pre-roll and overlap; an involuntary skip in flight; any seek or song change
    // (onPositionDiscontinuity, onMediaItemTransition); a state other than READY or BUFFERING; the service going away.
    // RECOVERY ([skipFrozenSong]): skip the song.
    // [2026-12-19] The first version jumped 3 s ahead first and skipped only when a jump was not allowed,
    // and a mid-song ERROR_CODE_DECODING_FAILED in onPlayerError took the same jump. Both removed (the user's decision): a
    // stuck song is skipped, as other players do, and the decoder failure is back on onPlayerError's retry-then-skip. The
    // window went from 4 s to 5 s to match BUFFERING_WATCHDOG_MS, and it is timed on uptimeMillis, which stops in deep
    // sleep, so a sleep between two ticks cannot read as 5 s without progress.
    private val freezeHandler = Handler(Looper.getMainLooper())
    private var freezeTicking = false
    private var freezeMediaId: String? = null
    private var freezeStarted = false
    private var freezeAnchorPos = 0L
    private var freezeAnchorMs = 0L

    private val freezeTick = object : Runnable {
        override fun run() {
            if (isDestroying() || !player.playWhenReady || player.mediaItemCount == 0) {
                freezeTicking = false
                return
            }
            checkFreeze()
            freezeHandler.postDelayed(this, FREEZE_TICK_MS)
        }
    }

    private fun startFreezeTicks() {
        if (freezeTicking) return
        freezeTicking = true
        resetFreezeWindow()
        freezeHandler.postDelayed(freezeTick, FREEZE_TICK_MS)
    }

    private fun resetFreezeWindow() {
        freezeAnchorPos = player.currentPosition
        freezeAnchorMs = SystemClock.uptimeMillis()
    }

    private fun freezeWatchable(): Boolean {
        val state = player.playbackState
        return (state == Player.STATE_READY || state == Player.STATE_BUFFERING) &&
            !CastState.isCasting && !player.isCurrentMediaItemLive &&
            player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
            networkHold == null && crossfade()?.isPrerollOrOverlap != true &&
            involuntarySkipJob?.isActive != true && !isRestoreSeekArmed()
    }

    private fun checkFreeze() {
        val id = player.currentMediaItem?.mediaId
        if (id != freezeMediaId) {
            freezeMediaId = id
            freezeStarted = false
            resetFreezeWindow()
            return
        }
        val pos = player.currentPosition
        if (pos - freezeAnchorPos >= FREEZE_PROGRESS_MS) {
            freezeStarted = true
            resetFreezeWindow()
            return
        }
        val duration = player.duration
        val buffered = player.bufferedPosition
        val dataInHand = buffered - pos > FREEZE_AHEAD_MS || (duration != C.TIME_UNSET && buffered >= duration)
        if (!freezeStarted || !freezeWatchable() || !dataInHand) {
            resetFreezeWindow()
            return
        }
        if (SystemClock.uptimeMillis() - freezeAnchorMs < FREEZE_WINDOW_MS) return
        resetFreezeWindow()
        skipFrozenSong(wasPlaying = true)
    }

    // [2026-12-18] The skip is the error path's maxRetries skip (recordSkip, breaker, Android Auto pause-first), minus its
    // seekTo(index, 0): that seek is a SEEK to 0 within the same song, which TrackingListener.onPositionDiscontinuity reads
    // as a restart of the song. It is not a user skip: radio learning hears only PlayerCallback's controller commands
    // (PlayerRadio.recordSkip), and this goes to the player directly.
    // [2026-12-19] Was recoverDamagedSpot, which jumped ahead first and also served onPlayerError; now the freeze check's
    // skip only (see the note at freezeHandler).
    // [2026-12-19] "frozen" leads the detail: with no cause this is SkipFamily.Stall and safeCause names it StuckBuffering,
    // the buffering watchdog's word, so the tag (one fixed word, one extra dedupe signature) tells the two apart.
    private fun skipFrozenSong(wasPlaying: Boolean) {
        if (CastState.isCasting) return
        recordSkip(null, null, "frozen " + probeDetail())
        if (breakerTripped()) {
            reportAndResetConsecutiveSkips(player.currentMediaItem?.extensionId, "stop")
            player.stop()
            return
        }
        if (!player.hasNextMediaItem()) {
            player.stop()
            return
        }
        if (isAndroidAutoConnected()) {
            launchInvoluntarySkip {
                player.pause()
                delay(50)
                skipInvoluntarily()
                player.prepare()
                if (wasPlaying) player.play()
            }
        } else {
            skipInvoluntarily()
            player.prepare()
            if (wasPlaying) player.play()
        }
    }

    // ⚠⚠ THE NETWORK HOLD: OFFLINE, A SONG THAT NEEDS THE NETWORK PAUSES IN PLACE AND RESUMES ONCE
    // PER DROP. Entered from onPlayerError (case e, and the offline halves of c) and the buffering
    // watchdog (case d) when isOffline() and the song needs the network - never recordSkip, never a
    // retry, never a health check or outage report. The Deezer ladder's bare MediaUnavailableException
    // (deliberate, Oct 24) is why the app's own offline state decides and the cause chain does not.
    // RESUME RULES: only on a NotConnected -> connected transition ([onConnectivity]), after
    // RESUME_SETTLE_MS re-checked against isOffline, only if the hold still names the current song,
    // nothing set playWhenReady meanwhile, and it is younger than HOLD_RESUME_WINDOW_MS. The hold is
    // consumed BEFORE the reload, so a drop during the reload re-holds through onPlayerError (play()
    // has just set playWhenReady, so resume is re-armed) and the next transition resumes again.
    // A user transport press, a different song, or a permanent focus loss clears the resume intent.
    // THE NOTIFICATION EPISODE OUTLIVES THE RESUME INTENT ON PURPOSE: the ALWAYS idle mode is kept
    // until STATE_READY, an error the hold does not take, login-stop or the cap - not on a user pause,
    // so a paused held song keeps its notification and Play button for the rest of the window.
    // RESOLVE COST: withReresolve on the current song plus at most the next, so <= 2 resolves per
    // reconnect - see MediaItemUtils.withReresolve for why not withRetry.
    // AA: the May 11 pause();delay(50) guard is NOT needed here. Per the Oct 17 record its silence came
    // from the May 10 - Jun 5 dual audio-focus period (fixed in June by handleAudioFocus=false), it
    // guards only error/watchdog ADVANCES, and the resume replaces the SAME song in place.
    // [CORRECTED 2026-12-21] The resume rule above is the OFFLINE hold's. A phone that is connected but cannot reach the
    // server gets the server hold ([holdForServer]): the same hold, with timed tries and a try on a network change.
    private data class NetworkHold(val mediaId: String?, val atMs: Long)
    private var networkHold: NetworkHold? = null
    private var holdExpiry: Job? = null
    private var pendingResume: Job? = null
    private var lastOnline: Boolean? = null
    private var idleNotificationKept = false

    /** True while a resume is owed. Read by AudioFocusListener to keep focus across the hold. */
    val isNetworkHeld get() = networkHold != null

    // [2026-12-21] ⚠⚠ THE SERVER HOLD: CONNECTED, BUT THE SERVER CANNOT BE REACHED. A timeout, DNS failure, refused
    // connection or no route on the current song keeps the song and its position and tries again, instead of stopping (before:
    // a timeout paused for good, the others made two tries at once and then waited for the phone to go offline and back).
    // Those two tries at once still come first (onPlayerError's retriesAtOnce); this starts after them.
    // Media3 has already spent its own retries by then, so ours are spaced: SERVER_RETRY_DELAYS_MS, all inside one
    // HOLD_RESUME_WINDOW_MS counted from the first failure. A try on a network change uses up one of the same four.
    // The episode is separate from [networkHold] because every try consumes the hold ([resumeFromNetworkHold]): start time
    // and tries used live here, so a failed try cannot restart the window.
    // ENDS: the song plays (STATE_READY), an error of another kind, any transport press, another song, a cast, a permanent focus
    // loss, headphones unplugged, the last try or the window. Only for a song that was playing when it failed.
    // NOT STARTED BY the next song's failed preload: Media3 raises a load error only for the playing period
    // (ExoPlayerImplInternal.handleIoException, 1.11.1), so onPlayerError never sees one. Nor by the crossfade's second
    // player, which has none of these listeners.
    // [2026-12-21] outageReported: see holdForProxyError. [2026-12-24] fromServerFault: see holdForServerFault. burstCounted: this
    // hold has sent its one timeout to the burst count, see holdForServer.
    private class ServerEpisode(val mediaId: String, val startMs: Long) {
        var tries = 0
        var outageReported = false
        var fromServerFault = false
        var burstCounted = false
    }
    private var serverEpisode: ServerEpisode? = null
    private var serverRetryJob: Job? = null
    private var retryWakeLock: PowerManager.WakeLock? = null

    /** True from the first failure to the end of the last try, tries included. Read by PlayerService for the session's error. */
    val isServerHeld: Boolean
        get() = serverEpisode?.let { it.mediaId == player.currentMediaItem?.mediaId } == true

    /**
     * Pauses in place. A resume is owed only if music was meant to be playing, or a hold for the SAME
     * song already owes one (a second failure while held - e.g. the paused source's background load
     * failing - must not cancel it). State is set BEFORE pause(): on the watchdog path pause() flushes
     * inline, and AudioFocusListener must already see the hold when its USER_REQUEST pause arrives.
     * The message is quiet by design: messageFlow, no Crashlytics, lost if no UI is attached.
     */
    private fun holdForNetwork(wasPlaying: Boolean, announce: Boolean = true) {
        val id = player.currentMediaItem?.mediaId
        val prior = networkHold?.takeIf { it.mediaId == id }
        // [2026-12-21] Offline in the middle of a server hold: the reconnect brings the next try, inside the same window.
        serverRetryJob?.cancel(); serverRetryJob = null
        releaseRetryWakeLock()
        if (wasPlaying || prior != null) {
            if (prior == null) {
                val startMs = serverEpisode?.takeIf { it.mediaId == id }?.startMs ?: SystemClock.elapsedRealtime()
                networkHold = NetworkHold(id, startMs)
                armHoldExpiry(startMs)
                if (announce) scope.launch {
                    extensions.app.messageFlow.emit(
                        Message(context.getString(R.string.network_hold_will_resume))
                    )
                }
            }
            keepIdleNotification(true)
        }
        player.pause()
    }

    // [2026-12-21] Was inline in holdForNetwork. Runs on through a try, unlike before, so the notification of a song paused
    // during one still has an end.
    private fun armHoldExpiry(startMs: Long) {
        holdExpiry?.cancel()
        holdExpiry = scope.launch(Dispatchers.Main) {
            delay((startMs + HOLD_RESUME_WINDOW_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            when {
                serverEpisode == null -> endNetworkEpisode()
                networkHold != null -> giveUpOnServer()
                // A try is running: playing ends the episode, failing gives up (the window is checked in holdForServer).
            }
        }
    }

    /**
     * [2026-12-21] Enters the server hold, or goes back to it after a failed try. See the note at [ServerEpisode].
     * [counted] is the failure as an exception when it should count towards the timeout burst report (App's collector:
     * timeouts and refused connections; DNS is never counted). It goes to silentThrowFlow, so one try is not one snackbar. The
     * skip breaker is never touched: nothing here calls recordSkip.
     * [2026-12-24] ONE HOLD COUNTS ONCE, however many tries it makes (ServerEpisode.burstCounted; Crashlytics 81f38c00, 1212). Every
     * failed try used to count, so one stuck song reached the burst's three in about 160 s, and a refused connection in about 60.
     * Another song, or the same song in a new hold, still counts.
     */
    private fun holdForServer(item: MediaItem, wasPlaying: Boolean, counted: Throwable?) {
        // This pause is ours, not the user's: see the stall hold in onPlayerError.
        crossfade()?.onStallHold()
        // A second error while held (a paused load that was still running): the next try is already set.
        if (networkHold?.mediaId == item.mediaId) {
            player.pause()
            return
        }
        if (!wasPlaying) {
            // Paused, or paused during a try (a call, the user): it stays paused, with one message if nothing was said yet.
            if (counted != null) {
                val error = PlayerException(item, counted)
                if (serverEpisode == null && !idleNotificationKept) scope.launch { throwableFlow.emit(error) }
                // [2026-12-24] Not again when this song's hold has already counted. Matched by song, as below.
                else if (serverEpisode?.takeIf { it.mediaId == item.mediaId }?.burstCounted != true)
                    extensions.app.silentThrowFlow.tryEmit(error)
            } else if (serverEpisode == null && !idleNotificationKept) scope.launch {
                // [2026-12-21] An HTTP code (a proxy's, or a 5xx after "can't reach"): the message only, as a 5xx never went to Crashlytics.
                extensions.app.messageFlow.emit(Message(context.getString(R.string.server_unreachable)))
            }
            // The notification stays for the window, as after a user pause in the offline hold.
            if (holdExpiry?.isActive == true) endServerEpisode() else endNetworkEpisode()
            player.pause()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val episode = serverEpisode?.takeIf { it.mediaId == item.mediaId }
            ?: ServerEpisode(item.mediaId, now).also {
                serverEpisode = it
                armHoldExpiry(it.startMs)
                scope.launch {
                    extensions.app.messageFlow.emit(
                        Message(context.getString(R.string.server_unreachable_retrying))
                    )
                }
            }
        if (counted != null && !episode.burstCounted) {
            episode.burstCounted = true
            extensions.app.silentThrowFlow.tryEmit(PlayerException(item, counted))
        }
        if (episode.tries >= SERVER_RETRY_DELAYS_MS.size || now - episode.startMs >= HOLD_RESUME_WINDOW_MS) {
            giveUpOnServer()
            return
        }
        // Before pause(), as in holdForNetwork: AudioFocusListener must already see the hold.
        networkHold = NetworkHold(item.mediaId, episode.startMs)
        keepIdleNotification(true)
        player.pause()
        scheduleServerRetry(episode)
    }

    private fun scheduleServerRetry(episode: ServerEpisode) {
        serverRetryJob?.cancel()
        acquireRetryWakeLock(episode.startMs + HOLD_RESUME_WINDOW_MS - SystemClock.elapsedRealtime())
        serverRetryJob = scope.launch(Dispatchers.Main) {
            delay(SERVER_RETRY_DELAYS_MS[episode.tries])
            serverRetryJob = null
            // Offline now: no try is spent, and the reconnect starts the timer again (onConnectivity).
            if (isOffline()) releaseRetryWakeLock() else resumeFromNetworkHold()
        }
    }

    // The last try or the window is over: paused, with the message. Play then starts again from a clean slate.
    private fun giveUpOnServer() {
        scope.launch {
            extensions.app.messageFlow.emit(
                Message(context.getString(R.string.server_unreachable_gave_up))
            )
        }
        endNetworkEpisode()
        player.pause()
    }

    private fun endServerEpisode() {
        serverEpisode = null
        serverRetryJob?.cancel(); serverRetryJob = null
        releaseRetryWakeLock()
    }

    // [2026-12-21] Only while a try is due: delay() does not advance in deep sleep, and a paused player holds no wake lock of its
    // own. Released once the try has started (Media3's WAKE_MODE_NETWORK holds one from there), when offline, and at the end of
    // the episode; the timeout is the rest of the window, so it can never outlive it.
    private fun acquireRetryWakeLock(timeoutMs: Long) {
        if (timeoutMs <= 0) return
        runCatching {
            val lock = retryWakeLock ?: context.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gladix:serverRetry")
                .also { it.setReferenceCounted(false); retryWakeLock = it }
            lock.acquire(timeoutMs)
        }
    }

    private fun releaseRetryWakeLock() {
        runCatching { retryWakeLock?.takeIf { it.isHeld }?.release() }
    }

    /**
     * Drops the resume intent. releaseFocus = false from a user transport press: AudioFocusListener's
     * own posted onTransportIntent check abandons focus once the command's OUTCOME is known, and an
     * abandon here would be the abandon-then-request blip that note warns about.
     */
    fun clearNetworkHold(releaseFocus: Boolean = true) {
        pendingResume?.cancel(); pendingResume = null
        // [2026-12-21] Before the return: during a try there is no hold, and a press must still end the episode.
        endServerEpisode()
        if (networkHold == null) return
        networkHold = null
        if (releaseFocus) onNetworkHoldEnded()
    }

    private fun endNetworkEpisode() {
        holdExpiry?.cancel(); holdExpiry = null
        clearNetworkHold()
        keepIdleNotification(false)
    }

    /**
     * ⚠⚠ ALWAYS, NEVER AFTER_STOP_OR_ERROR, AND ONLY FOR THE EPISODE. Under PlayerService's
     * SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER an error hold's IDLE removes the notification and
     * stops the foreground at once (MediaNotificationManager.shouldShowNotification /
     * removeNotification, media3-session 1.11.1), so a later resume would have to start the
     * foreground from the background. ALWAYS has no hasBeenPrepared latch - the reason the STATE_ENDED
     * note in onPlaybackStateChanged closes AFTER_STOP_OR_ERROR - and respects the dismissed flag.
     * Set inside onPlayerError, which ExoPlayerImpl delivers before the IDLE state change
     * (ExoPlayerImpl.java:2382 vs :2419, 1.11.1), and the controller's update is posted, so the mode
     * is in place before the notification controller sees IDLE. Restored only when the player is no
     * longer IDLE or the episode is over - restoring it at the resume itself would remove the
     * notification against the controller's still-IDLE state.
     */
    private fun keepIdleNotification(keep: Boolean) {
        if (idleNotificationKept == keep) return
        idleNotificationKept = keep
        onKeepIdleNotification(keep)
    }

    /** Fed by PlayerService's networkFlow collector. Only NotConnected -> connected counts. */
    fun onConnectivity(online: Boolean) {
        val cameBack = online && lastOnline == false
        lastOnline = online
        if (!online) {
            pendingResume?.cancel(); pendingResume = null
            serverRetryJob?.cancel(); serverRetryJob = null
            releaseRetryWakeLock()
            return
        }
        if (!cameBack || networkHold == null) return
        // [2026-12-21] A server hold tries when the new network is VALIDATED (onDefaultNetworkChanged), not here as well: that was two
        // tries for one reconnect. Its timer starts again for a network that never validates.
        val episode = serverEpisode
        if (episode != null && episode.tries < SERVER_RETRY_DELAYS_MS.size) {
            scheduleServerRetry(episode)
            return
        }
        pendingResume?.cancel()
        pendingResume = scope.launch(Dispatchers.Main) {
            delay(RESUME_SETTLE_MS)
            if (!isOffline()) resumeFromNetworkHold()
        }
    }

    /**
     * [2026-12-21] Fed by App.defaultNetworkChanges: the default network became validated, once per network. A server hold tries
     * once it has settled; the try counts like a timed one. An offline hold needs only [onConnectivity].
     */
    fun onDefaultNetworkChanged() {
        if (networkHold == null || serverEpisode == null) return
        pendingResume?.cancel()
        pendingResume = scope.launch(Dispatchers.Main) {
            delay(RESUME_SETTLE_MS)
            if (!isOffline()) resumeFromNetworkHold()
        }
    }

    /**
     * Reloads the held song IN PLACE and plays - the same ShufflePlayer.replaceMediaItem the
     * generic-tail and 5xx retries use, so the shuffle order, the queue save and crossfade's
     * onQueueEdit behave as they do there. withReresolve, not withRetry: `retries` is the 5xx skip
     * budget. If a transient focus loss is still outstanding the song is reloaded paused and
     * AudioFocusListener resumes it on AUDIOFOCUS_GAIN.
     */
    private fun resumeFromNetworkHold() {
        val hold = networkHold ?: return
        val item = player.currentMediaItem
        if (CastState.isCasting || player.playWhenReady || item == null ||
            item.mediaId != hold.mediaId ||
            SystemClock.elapsedRealtime() - hold.atMs > HOLD_RESUME_WINDOW_MS
        ) {
            endNetworkEpisode()
            return
        }
        val episode = serverEpisode
        if (episode == null) { holdExpiry?.cancel(); holdExpiry = null }
        else {
            if (episode.tries >= SERVER_RETRY_DELAYS_MS.size) return giveUpOnServer()
            episode.tries++
            serverRetryJob?.cancel(); serverRetryJob = null
        }
        networkHold = null
        // [2026-12-21] The watchdog's clocks start over: they are keyed to the song, so a reload minutes later would find its
        // resolve grace already spent and be cut off after 5 s.
        resolveGraceMediaId = null
        bufferingEpisodeStartMs = 0L
        val index = player.currentMediaItemIndex
        val position = player.currentPosition
        player.replaceMediaItem(index, MediaItemUtils.withReresolve(item))
        reresolveNextIfFailed(index)
        internalSeek { retrySeek(index, position) }
        player.prepare()
        if (focusAllowsResume()) {
            player.play()
            requestAudioFocus()
        }
        releaseRetryWakeLock()
    }

    // [2026-12-21] STAGE 2: TWO DIFFERENT SONGS IN A ROW. One song that fails with connection resets or HTTP 5xx is skipped as
    // before: it can be that song. When the next one from the same extension fails the same way too, it is the server, and
    // skipping on would run through the queue, so that song gets the server hold. Asked where each branch has used up the
    // song's own retry and would skip. Cleared at STATE_READY: anything that plays breaks the row.
    // [2026-12-24] detail: the song's code and host, for the report ([streamFaultDetail]).
    private class ServerFault(val kind: String, val extensionId: String, val mediaId: String, val detail: String?)
    private var lastServerFault: ServerFault? = null

    private fun serverFailsEverySong(kind: String, item: MediaItem, error: Throwable): Boolean {
        val previous = lastServerFault
        val fault = ServerFault(kind, item.extensionId, item.mediaId, streamFaultDetail(error))
        lastServerFault = fault
        if (previous == null || previous.kind != fault.kind || previous.extensionId != fault.extensionId ||
            previous.mediaId == fault.mediaId
        ) return false
        healthMonitor?.report(
            HealthMonitor.ServerOutageException(
                fault.extensionId, kind,
                listOf(previous.detail, fault.detail).takeIf { it.any { d -> d != null } }?.joinToString { it ?: "?" }
            ),
            HealthMonitor.Scope.PERSISTENT, SERVER_OUTAGE_COOLDOWN_MS
        )
        return true
    }

    // [2026-12-24] "503 <host>" for a Deezer audio request (AudioStreamProvider.RefusedBy), the code alone for an HTTP source: its
    // host can be the user's own server at home, which must not go into a report. Null for a reset, which has no code.
    private fun streamFaultDetail(error: Throwable): String? = generateSequence(error) { it.cause }.firstNotNullOfOrNull { node ->
        (node as? HttpDataSource.InvalidResponseCodeException)?.responseCode?.toString()
            ?: node.suppressed.filterIsInstance<AudioStreamProvider.RefusedBy>().firstOrNull()?.let { "${it.code} ${it.host}" }
    }

    /**
     * [2026-12-24] The server hold for [serverFailsEverySong]. Marks the episode, so that when its first try fails with a 5xx or a
     * reset too, onPlayerError asks [askAfterFirstTry]'s question, as [holdForProxyError] does. Before, two bad songs in a row held the
     * second one for the whole window with a working server.
     */
    private fun holdForServerFault(item: MediaItem) {
        holdForServer(item, true, null)
        serverEpisode?.takeIf { it.mediaId == item.mediaId }?.fromServerFault = true
    }

    // [2026-12-21] Was inline in onPlayerError; the dead-run check ([checkStream]) asks the same question. See the note there.
    // [2026-12-21, later] Plus a proxy's "the server is down" codes ([isProxyDown]).
    private fun isServerUnreachable(error: Throwable) = !error.hasRedirectedTls() &&
        (classify(error) == ErrorCategory.Network || isProxyDown(error) ||
            error.anyCause { it.javaClass == InterruptedIOException::class.java && it.message == "timeout" })

    // [2026-12-21] The proxy or tunnel in front of the server answered for it ([PROXY_DOWN_CODES]). Gonic stopped behind a running
    // tunnel: the first song took this for its own 5xx, so it was retried once and skipped. An HTTP source's code only; a Raw
    // source's text (Deezer) keeps the two-songs rule.
    private fun isProxyDown(error: Throwable) = proxyDownCode(error) != null

    private fun proxyDownCode(error: Throwable): Int? = generateSequence(error) { it.cause }
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
        .firstOrNull { it.responseCode in PROXY_DOWN_CODES }?.responseCode

    // [2026-12-21] The last "can't reach the server" of a song, for the rule that a 5xx or reset from the same extension right after it
    // is the same outage: hold at once, no skip. Cleared when a song plays or the server answers a check; older than a hold can
    // last, it no longer counts.
    private class Unreachable(val source: String, val atMs: Long)
    private var lastUnreachable: Unreachable? = null

    private fun wasJustUnreachable(item: MediaItem) = lastUnreachable?.let {
        it.source == item.sourceKey && SystemClock.elapsedRealtime() - it.atMs < HOLD_RESUME_WINDOW_MS
    } == true

    // [2026-12-21] The last song from a server that played, per source, for [holdForProxyError]. Not [lastReadyItem]: a new queue and
    // a retry both clear that one, and here a song from the queue before is still a good question.
    private val lastGoodItems = mutableMapOf<String, MediaItem>()
    private var songCheckJob: Job? = null

    // The extension, and for a Unified song the one inside it: a playing Deezer song says nothing about the user's own server.
    private val MediaItem.sourceKey get() = "$extensionId/${track.extras.extensionIdOrNull}"

    /**
     * [2026-12-21] The server hold for [isProxyDown], with one question more (the user's design): is it the server, or this song?
     * Asked when the first try has failed with such a code too, not before it: a short outage can be over by then, and the
     * song itself plays. [checkStream] opens the last good song of the same source. An answer means only this song fails, so
     * it is skipped with the single-song message. Anything else keeps the hold, a refusal included (it can be a login or
     * account problem, which the next songs would hit as well). No other good song, or a live station (each has its own host): no
     * question, just the hold.
     * [2026-12-21] REPORTED ONCE PER EPISODE, at its first proxy code (the user's request: such an outage left no trace). Not counted by
     * the burst detector instead: that needs three failures in five minutes, so an outage that ends, or a user who gives up,
     * after one or two tries would still leave none. The code is in the kind; [HealthMonitor.report]'s cooldown makes it one
     * per extension and code in SERVER_OUTAGE_COOLDOWN_MS. It is sent before the question above is asked, so one broken song
     * behind a working server can cause one too.
     */
    private fun holdForProxyError(item: MediaItem, wasPlaying: Boolean, code: Int) {
        val before = networkHold
        holdForServer(item, wasPlaying, null)
        serverEpisode?.takeIf { it.mediaId == item.mediaId && !it.outageReported }?.let {
            it.outageReported = true
            healthMonitor?.report(
                HealthMonitor.ServerOutageException(item.extensionId, "proxy-$code"),
                HealthMonitor.Scope.PERSISTENT, SERVER_OUTAGE_COOLDOWN_MS
            )
        }
        askAfterFirstTry(item, before)
    }

    // [2026-12-24] Was the end of holdForProxyError, shared with holdForServerFault's episodes. [before] is the hold from before this
    // failure. Nothing is asked when there is no new hold: the song was paused meanwhile, or it was the last try.
    private fun askAfterFirstTry(item: MediaItem, before: NetworkHold?) {
        val held = networkHold
        if (held == null || held === before || serverEpisode?.tries != 1) return
        skipIfServerAnswers(item, held)
    }

    /**
     * [2026-12-22] The question of [askAfterFirstTry], shared with [holdForHungOpen]: opens the last good song of the same source
     * while [item] is held by [held]. An answer means only this song fails, so it is skipped, or, with no next song, playback stops
     * with a message.
     * [2026-12-24] AT MOST MAX_CHECK_SKIPS IN A ROW (the user's decision). The last good song can keep opening while every new one
     * fails, for example with one of several audio hosts down, and the whole queue then went by at about 25 s a song. After
     * that the next song is held as if nobody had asked: its tries, then paused. See [checkSkips].
     */
    private fun skipIfServerAnswers(item: MediaItem, held: NetworkHold) {
        if (item.isLiveStream) return
        val epoch = player.queueEpochOrZero
        if (checkSkipsEpoch != epoch) {
            checkSkipsEpoch = epoch
            checkSkips = 0
        }
        if (checkSkips >= MAX_CHECK_SKIPS) return
        val good = lastGoodItems[item.sourceKey]?.takeIf { it.mediaId != item.mediaId } ?: return
        songCheckJob?.cancel()
        songCheckJob = scope.launch(Dispatchers.Main) {
            if (checkStream(good) != StreamCheck.Answered) return@launch
            lastUnreachable = null
            // The hold ended meanwhile (a press, another song, a cast) or its next try is running: that decides.
            if (CastState.isCasting || networkHold !== held ||
                player.currentMediaItem?.mediaId != item.mediaId
            ) return@launch
            if (player.hasNextMediaItem()) announceSongSkip()
            checkSkips++
            skipHeldSong(null, saysStop = true)
        }
    }

    // [2026-12-24] Songs skipped by [skipIfServerAnswers] in a row, and by nothing else: "not available" songs (no limit, the Oct 24
    // rule) and the skip breaker neither count here nor reset it. Back to 0 only when a song really plays (onIsPlayingChanged, not
    // STATE_READY, which a paused song reaches too), at a user's press ([onTransportPress]) and for a new queue. The queue is told by
    // queueEpoch, not by PLAYLIST_CHANGED: a retry's replaceMediaItem reports that too. A radio top-up does not move the epoch.
    private var checkSkips = 0
    private var checkSkipsEpoch = 0L

    /** [2026-12-24] A transport command from a controller (PlayerCallback.onPlayerCommandRequest). See [checkSkips]. */
    fun onTransportPress() {
        checkSkips = 0
    }

    /**
     * [2026-12-22] The buffering watchdog's end for a stream open that still hangs after a fresh link (Crashlytics 10d0bd1c, 1210:
     * Deezer, opens and no byte for 60 s, until Media3's detector fired). The server hold, and the server is asked at once, not
     * after a failed try as [holdForProxyError] does: the fresh link was that try. stop() after the pause, as for a try that
     * hangs: it closes the hung open, which could otherwise finish into a paused READY and end the hold without playing.
     */
    private fun holdForHungOpen(item: MediaItem) {
        lastUnreachable = Unreachable(item.sourceKey, SystemClock.elapsedRealtime())
        holdForServer(item, true, SocketTimeoutException("no data while buffering"))
        val held = networkHold
        player.stop()
        if (held != null) skipIfServerAnswers(item, held)
    }

    // [2026-12-21] Was inline in the 5xx branch. Once per run of server errors (serverErrorNotified). Only when there is a song to
    // skip to: on the last song nothing is skipped, and stopOnError says what it has to.
    private fun announceSongSkip() {
        if (serverErrorNotified) return
        serverErrorNotified = true
        scope.launch {
            extensions.app.messageFlow.emit(Message(context.getString(R.string.server_error_skipping)))
        }
    }

    // "5xx", "reset" or null. Chain walks, not rootCause (see anyCause). The Deezer text is AudioStreamProvider.openStreamWithTotal's.
    private fun serverFaultOf(error: Throwable): String? = when {
        error.anyCause {
            (it is HttpDataSource.InvalidResponseCodeException && it.responseCode in 500..599) ||
                it.message?.startsWith(DEEZER_STREAM_5XX_PREFIX) == true
        } -> "5xx"
        error.anyCause { it is SocketException } -> "reset"
        else -> null
    }

    /**
     * ⚠️ A NEXT SONG RESOLVED WHILE OFFLINE KEEPS ITS ERROR. StreamableMediaSource stores a failed
     * load in `error` and rethrows it from maybeThrowSourceInfoRefreshError until it is prepared again,
     * so online it would fail - and Deezer's bare exception would skip a good song. !isLoaded covers a
     * resolve that THREW (PlayerState.resolveFailed cannot see that shape - see its note); resolveFailed
     * covers a returned failure. Also clears crossfade's refusal to cross into it.
     */
    private fun reresolveNextIfFailed(index: Int) {
        val next = index + 1
        if (next >= player.mediaItemCount) return
        val item = player.getMediaItemAt(next)
        if (!item.needsNetwork()) return
        if (!item.isLoaded || resolveFailed(item.track.id))
            player.replaceMediaItem(next, MediaItemUtils.withReresolve(item))
    }

    // ⚠⚠ THIS DEBOUNCE STARVES UNDER A QUEUE DRAG, AND THAT BROKE REORDERING FOR THREE MONTHS.
    // THE ARITHMETIC, which reads as obvious once stated and is invisible otherwise:
    //   a drag fires QueueFragment's onMove roughly every 16ms (once per frame);
    //   each one calls moveMediaItem -> onTimelineChanged -> here;
    //   this CANCELS the pending job and restarts a 50ms timer;
    //   so the timer NEVER EXPIRES while the finger is moving.
    // No emission means no queueFlow, no submitList, and an adapter that never reorders - so
    // ItemTouchHelper re-asked for the same move every frame (`onMove 22->21` x10, measured 1102) while
    // LinearLayoutManager.prepareForDrop scrolled the list instead of moving the tile. THAT is why "barely
    // move it" works - a pause lets the 50ms elapse - and a continuous drag does not.
    // ⚠⚠ INTRODUCED BY 2e11248c (2026-06-24), WHICH ADDED fullQueueFlow AND THIS DEBOUNCE
    // TOGETHER. QueueFragment.onMove is UNCHANGED across all four of its commits and QueueAdapter has not
    // been touched since 2025 - SO THE BREAK CAME FROM A CHANGE MADE ON ANOTHER SCREEN'S BEHALF, and the
    // next person reading onMove will not find the cause there. That is the whole reason this note is here
    // rather than only at the drag site.
    // ⚠⚠ DO NOT FIX IT BY EXEMPTING THE DRAG. Two independent justifications, NEITHER about
    // drag, and a caller-dependent branch on a timer that fires every 16ms is the wrong place to get
    // timing right:
    //   RENDERING - changeQueue's incremental removeMediaItems/addMediaItems each fire a separate
    //     onTimelineChanged, and without coalescing the UI renders intermediate, partially-torn-down queue
    //     states.
    //   MEMORY - the Car/AA OOM audit lists "everything replace-latest (fullQueueFlow StateFlow) or
    //     debounce-cancel" as one of the reasons there are no per-switch leaks. Cancel-and-restart is doing
    //     work that investigation relied on.
    // The drag was fixed on its own side instead: QueueFragment.onMove now reorders the adapter locally, so
    // the gesture no longer depends on this round trip at all.
    private var pendingFullQueueUpdate: Job? = null
    private fun emitFullQueue() {
        pendingFullQueueUpdate?.cancel()
        pendingFullQueueUpdate = scope.launch(Dispatchers.Main) {
            delay(50)
            fullQueueFlow.value = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        }
    }

    // remove-on-advance fires onTimelineChanged (→ this listener) on EVERY advance, so an un-debounced
    // saveQueue would launch a fresh IO coroutine per track change — under rapid Next-mashing that's an
    // IO storm plus a read-snapshot-then-write race that can persist a stale index/queue (the cold-
    // start-wrong-track class). Debounce so a burst of advances coalesces into one save after it
    // settles. saveIndex (fired synchronously on each transition) keeps the index fresh meanwhile, and
    // recoverPlaylist's index coerce bounds any crash-in-window gap. isRearranging re-checked at fire.
    private var pendingSaveQueue: Job? = null
    private fun scheduleSaveQueue() {
        pendingSaveQueue?.cancel()
        pendingSaveQueue = scope.launch {
            delay(300)
            if ((player as? ShufflePlayer)?.isRearranging == true) return@launch
            ResumptionUtils.saveQueue(context, player)
        }
    }

    private fun updateCustomLayout() = scope.launch(Dispatchers.Main) {
        val item = player.currentMediaItem ?: return@launch
        val supportsLike = withContext(Dispatchers.IO) {
            extensions.music.getExtension(item.extensionId)?.isClient<LikeClient>() ?: false
        }
        val commandButtons = listOfNotNull(
            getShuffleButton(context, player.shuffleModeEnabled),
            getRepeatButton(context, player.repeatMode),
            getLikeButton(context, item).takeIf { supportsLike }
        )
        session.setCustomLayout(commandButtons)
    }

    private fun updateCurrentFlow() {
        val item = player.currentMediaItem
        if (item != null) {
            val isPlaying = player.isPlaying && player.playbackState == Player.STATE_READY
            currentFlow.value = PlayerState.Current(
                player.currentMediaItemIndex, item, item.isLoaded, isPlaying, false
            )
        } else if (player.mediaItemCount == 0 && currentFlow.value?.isPlaceholder == true) {
            // Keep the placeholder until we have real items or decide to clear
        } else {
            currentFlow.value = null
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        LateAppendResume.clear()
        // [2026-12-18] Freeze check: a new song has not started yet, and a queue set while playWhenReady stays true restarts the ticks.
        freezeMediaId = null
        freezeStarted = false
        if (mediaItem == null) return  // fired on player.release() with index=0; don't overwrite saved position
        if (player.playWhenReady) startFreezeTicks()
        updateCustomLayout()
        // Persist the current index so cold-start restore seeks to the correct track. mediaItem is the
        // new current item.
        val fullIndex = player.currentMediaItemIndex
        // Skip persisting the resume pointer for an INVOLUNTARY auto-skip (see involuntarySkipInFlight):
        // keep CURRENT_ID/INDEX on the failed track so cold start retries it instead of resuming one ahead.
        // Genuine advances and the user's manual Next (marker not set) persist as before; the debounced
        // saveQueue is untouched and still reconciles the persisted queue to the live post-skip state.
        if (!involuntarySkipInFlight)
            ResumptionUtils.saveIndex(context, fullIndex, mediaItem.mediaId)
        session.notifyChildrenChanged("recent", 1, null)
        retriedMediaId = null
        retriedWatchdogCount = 0
        // The user (or anything else) moved to another song: the held one is no longer owed a resume.
        // [2026-12-21] Or the one a try is loading: the try's replaceMediaItem reports a transition to the same song, and its hold
        // is already consumed.
        if (mediaItem.mediaId != (networkHold?.mediaId ?: serverEpisode?.mediaId)) clearNetworkHold()
        // A fresh queue (replace / cold-restore) moves the current item with this reason; queue EDITS that
        // leave the current item in place (radio top-up append, etc.) and our own skips (SEEK) do not. So
        // this marks "a new queue that hasn't played anything yet", arming the removed-extension exhaustion
        // message for the next all-dead run.
        // A transition ALWAYS aborts and re-arms from scratch - which is what makes a manual
        // Next/Previous incapable of crossfading. See the class note on CrossfadeController.
        crossfade()?.onTransition()
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
            resolvedSinceQueueReplace = false
            // Re-arm the once-per-episode 5xx snackbar too: a new queue is a fresh context, so if the user
            // swaps queues mid-CDN-outage the new queue's server errors should notify again. (serverErrorNotified
            // otherwise only re-arms on a successful STATE_READY, i.e. the CDN recovering.)
            serverErrorNotified = false
            // A new queue has proved nothing yet - see [lastReadyItem].
            lastReadyItem = null
        }
    }

    override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
        updateCustomLayout()
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        emitFullQueue()
        if (timeline.windowCount > 0) onQueueApplied()
        // Post-resumption custom-layout push (display-only). A restored/fresh queue applies via
        // PLAYLIST_CHANGED here — AFTER onConnect (connect → resume → queue applied), so AA is stably
        // connected. Re-push so the full layout (incl. the like button the synchronous onConnect seed
        // couldn't include) reaches the connected controller instead of being lost in the connect race.
        // updateCustomLayout no-ops when currentMediaItem is null, so an empty timeline here is safe.
        if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
            updateCustomLayout()
            // A queue edit can change the NEXT item without changing the current one - and the arm
            // decision was made against that next item (album adjacency, hasNext). Re-decide.
            crossfade()?.onQueueEdit()
        }
        if ((player as? ShufflePlayer)?.isRearranging != true) {
            scheduleSaveQueue()
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                bufferingWatchdog?.cancel()
                bufferingWatchdog = null
                if (player.playbackState == Player.STATE_BUFFERING && player.playWhenReady) {
                    armBufferingWatchdog()
                }
            }
        }
        if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
            retriedMediaId = null
            retriedWatchdogCount = 0
        }
        if (!timeline.isEmpty() && reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) updateQueueTitle()
    }

    // [2026-11-25] THE QUEUE TITLE NAMES THE EXTENSION: "<extension name> • <Playing from name>", or
    // "<extension name> • Queue" when the current song has no context. It is the session's playlist title, which Android
    // Auto shows as the Queue screen's header - so the car says which extension is playing without adding anything to Now
    // Playing. The "Playing from" name is the same one the player shows (item.context's title, PlayerFragment.applyCurrent).
    // Until now it was set ONCE to "Queue" when empty (b0867fd5, 2026-04-21, the Android Auto integration; the commit gives
    // no reason), so it never changed after the first queue. Nothing in the app reads playlistMetadata, so setting it on
    // every queue change only changes what controllers show. Set only when it differs, to spare controllers a no-op update.
    // Main for the player (Media3 app-thread rule), IO for the extension lookup, as updateCustomLayout does.
    private var queueTitleJob: Job? = null
    private fun updateQueueTitle() {
        queueTitleJob?.cancel()
        queueTitleJob = scope.launch(Dispatchers.Main) {
            val item = player.currentMediaItem ?: return@launch
            val name = withContext(Dispatchers.IO) {
                extensions.music.getExtension(item.extensionId)?.name
            }
            // MediaItemUtils.context, imported as playingFrom: this class's own `context` is the Android Context.
            val from = item.playingFrom?.title?.takeIf { it.isNotBlank() } ?: context.getString(R.string.queue)
            val title = listOfNotNull(name?.takeIf { it.isNotBlank() }, from).joinToString(" • ")
            if (player.playlistMetadata.title?.toString() != title)
                player.setPlaylistMetadata(MediaMetadata.Builder().setTitle(title).build())
        }
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        updateCustomLayout()
        ResumptionUtils.saveRepeat(context, repeatMode)
        emitFullQueue()
    }

    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
        updateCustomLayout()
        ResumptionUtils.saveShuffle(context, shuffleModeEnabled)
        scope.launch { ResumptionUtils.saveQueue(context, player) }
        emitFullQueue()
    }

    // THE BREAKER LEAVES THE PLAYER SOMEWHERE NOTHING CAN RE-ARM FROM. reportAndResetConsecutiveSkips
    // ends in player.pause(), which flips playWhenReady ONLY - playbackState stays STATE_BUFFERING, because
    // the load never completed. Every arm site needs an event that then cannot happen:
    //   onPlaybackStateChanged fires on a TRANSITION, and BUFFERING -> BUFFERING is not one;
    //   onTimelineChanged needs TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED;
    //   the cold-grace self re-arm lives inside a job that has already completed.
    // So a play press after a trip changed playWhenReady and nothing else, and the player span 12+ minutes
    // with no watchdog behind it. The field evidence for that is exact: the 10:22:09 play produced a SINGLE
    // audio-focus request, where a real state transition produces two (onPlayWhenReadyChanged plus
    // AudioFocusListener's STATE_BUFFERING branch). One request means no transition happened.
    //
    // Safe to fire before a breaker trip: arming during ordinary buffering is exactly the intended
    // behaviour, and armBufferingWatchdog cancels any existing job first, so it cannot double-arm.
    // This is a MITIGATION, not the fix - it bounds the hang, it does not stop periods failing to prepare.
    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (playWhenReady && player.playbackState == Player.STATE_BUFFERING) armBufferingWatchdog()
        // [2026-12-18] Freeze check: ticks only while playWhenReady (see freezeTick).
        if (playWhenReady) startFreezeTicks()
        // [2026-12-21] Headphones or the car went away: a held song must not start later on the phone's speaker. Media3 reports this
        // on a paused player too, as a change of reason alone (see the ENDED note below).
        if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
            clearNetworkHold(releaseFocus = false)
        // Not USER_REQUEST: that is also the settle's own pause, delivered after it returns, and a real user pause clears through
        // the session callback. A noisy event at ENDED changes only the reason here, and that still fires (ExoPlayerImpl:2423, 1.11.1).
        if (playWhenReady || reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) LateAppendResume.clear()
        // Resume BEFORE the early return below, and immediately rather than on the next tick: a
        // focus-driven pause carries the sidecar with it, so the resume has to carry it back.
        if (playWhenReady) crossfade()?.onResumed()
        // ⚠️ BUILD 1 TREATS BOTH KINDS THE SAME (both abort), so this split costs nothing yet
        // and exists so Build 2 can act on it - there, an interruption must PAUSE and RESUME the
        // sidecar while a user pause must abort. KNOWN GAP FOR BUILD 2: our own focus handling pauses
        // THROUGH the player (ShufflePlayer forces handleAudioFocus=false, so media3 never raises
        // AUDIO_FOCUS_LOSS itself), so an AudioFocusListener duck-pause arrives here as
        // USER_REQUEST and lands in onUserPause. Build 2 must take the signal from
        // AudioFocusListener instead of from this reason code - do not read the split as complete.
        if (playWhenReady) return
        val cf = crossfade() ?: return
        when (reason) {
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> cf.onInterruptionPause()
            else -> cf.onUserPause()
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        Log.d("GladixPlayback", "onPlaybackStateChanged: state=$playbackState")
        // ⚠⚠ THE MAIN PROCESSOR CAN BE MUTED WHEN THIS FIRES, AND NOTHING ELSE WOULD
        // LIFT IT. A crossfade mutes the main player across the hand-off seek; if the buffering
        // watchdog stops and re-prepares it, or an error skip does, or the queue ends, the controller
        // needs to know so it can un-mute. Seeks and errors already reach it through onSeek /
        // onPlayerError - STATE_IDLE is the one that does not.
        if (playbackState == Player.STATE_IDLE) {
            LateAppendResume.clear()
            crossfade()?.onPlayerIdle()
            armIdleSettle()
        }
        // ⚠⚠ THIS ARM IS UNGATED ON playWhenReady, AND IT IS THE ONLY ONE OF THE THREE THAT IS.
        // onTimelineChanged's arm tests `STATE_BUFFERING && player.playWhenReady`, onPlayWhenReadyChanged's
        // tests `playWhenReady && STATE_BUFFERING`, and armBufferingWatchdog itself does NOT re-gate - it
        // stamps the probe baselines and launches. So ANY transition into STATE_BUFFERING arms the
        // watchdog, paused or not.
        // ⚠️ WHAT A PAUSED TRIP DOES: the body reads `val wasPlaying = player.playWhenReady` FRESH at
        // trip time (it is a local, not a latch - there is no field of that name, so nothing can go stale),
        // reports it as `play=no`, force-skips, and then does NOT resume, because the post-skip resume is
        // `if (wasPlaying) player.play()`. Correct in isolation; the consequence is that a PAUSED user's
        // queue advances under them silently.
        // ⚠️ SO A RUN OF THREE CAUSES MAY NOT BE A RUN OF THREE. Crashlytics 17f8c8/#ef98 (1114,
        // echo-offline, 6 events / 1 user) carried three StuckBuffering causes reading play=yes, play=yes,
        // play=no - the first two are the stall under investigation, the third reached the same signature
        // through THIS arm with no playback in progress. Do not count such a third cause toward stall
        // frequency. The same report's other fields are weaker than they look for the same kind of reason:
        // see the field note on the probe about loaded/loads/buf being forced by one another.
        //
        // ⚠⚠ DO NOT ADD A playWhenReady GATE HERE WITHOUT READING THE NEXT PARAGRAPH - THE
        // UNGATED FORM MAY BE LOAD-BEARING. A player left parked in STATE_BUFFERING with nothing watching
        // it keeps Media3's `isAnySessionUserEngaged` TRUE, which blocks the foreground/idle timeout and
        // leaves a persistent silent notification with no service teardown. That mechanism is CORROBORATED
        // in this file - the onPlaybackStateChanged ENDED note records that isAnySessionUserEngaged
        // "requires READY or BUFFERING" - and AndroidAutoCallback carries the matching half, that making
        // the 10-minute idle timeout a no-op meant the SERVICE NEVER WENT AWAY.
        // ⚠️ PROVENANCE, RESOLVED 2026-10-09 - TWO COMMITS, AND CONFLATING THEM IS THE TRAP.
        // ORIGIN of this line: bac8e604 (2026-04-30, "Bug fixes"), per `git log -S` on this condition.
        // The Jun 19 "watchdog gap" fix is a DIFFERENT line - the onTimelineChanged PLAYLIST_CHANGED
        // re-arm above - and it is the record that documents the idle-timeout mechanism. It was briefly
        // mis-read as the origin of THIS arm; it is not.
        // ⚠⚠ AND THAT MAKES THIS ARM LOAD-BEARING BY DEPENDENCY, NOT MERELY BY HAZARD. The Jun 19
        // fix exists BECAUSE this arm can be missed - Media3's ListenerSet can coalesce the
        // STATE_BUFFERING transition and swallow onPlaybackStateChanged - so it added a SECOND arm on the
        // assumption that THIS one is the primary, firing on every STATE_BUFFERING. Note what that implies:
        // the Jun 19 backup is itself gated on playWhenReady. So gating this one too would leave NO arm
        // covering buffering while paused, which is precisely the unmonitored-BUFFERING state that keeps
        // isAnySessionUserEngaged true and blocks the idle timeout. The ungated form is not an oversight
        // that happens to help; it is the only remaining cover for that case.
        // ⚠️ IF THIS IS EVER NARROWED, THE PAUSED TRIP PROBABLY WANTS stop()/release() RATHER THAN
        // A SKIP - that ends the engagement instead of advancing a queue nobody is listening to, and it
        // keeps the idle-timeout protection the ungated arm is here for. Recorded 2026-10-09 as the shape
        // of the fix, NOT done: behaviour is deliberately unchanged in this pass.
        if (playbackState == Player.STATE_BUFFERING) {
            armBufferingWatchdog()
        } else {
            bufferingWatchdog?.cancel()
            bufferingWatchdog = null
            // The episode ended. Cleared HERE rather than at the arm sites for the same reason the
            // cancel above lives here: this is the one callback that knows we left STATE_BUFFERING.
            // A BUFFERING -> BUFFERING non-event produces no callback, so the clock correctly survives
            // it; a watchdog retry's stop() drives IDLE through here and legitimately starts a new
            // episode, which is bounded in turn by maxWatchdogRetries.
            // [CORRECTED 2026-12-22] Not a new episode: watchdogRetry puts the clock back, so one stall has one clock.
            bufferingEpisodeStartMs = 0L
        }
        // ⚠⚠ SETTLE playWhenReady AT THE END OF THE QUEUE. ExoPlayer does NOT clear it on STATE_ENDED,
        // and nothing else here did either, so a queue that simply ran out sat at ENDED with the player
        // still declaring INTENT TO PLAY — indefinitely. ONE FLAG, FIVE CONSUMERS, all wrong at once:
        //   1. PlayerFragment:832 trackPlayPause.isChecked      -> the transport shows PAUSE
        //   2. PlayerFragment:833 collapsedTrackPlayPause       -> the mini-bar shows PAUSE too
        //   3. PlayerFragment.updateWaveMotion (via :776)       -> the seek wave keeps animating
        //   4. PlayerFragment:838 playingIndicator.alpha        -> via `buffering && playWhenReady`
        //   5. MainActivity.keepScreenOn (the `if (isTV)` observer) -> screen held awake on a finished queue
        // Reported from device as "a PAUSE button offering to pause something that is not playing", which
        // is the one a user actually notices — the others read as cosmetic until you know the cause.
        //
        // ⚠️ pause(), NEVER stop(), AND THE DIFFERENCE IS NOT STATE HYGIENE:
        //   • stop() sends the INNER player to STATE_IDLE, and PlayerService sets
        //     SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER — MediaNotificationManager.shouldShowNotification
        //     (media3-session 1.11.0, :382) returns true for any non-IDLE state and false for IDLE under
        //     NEVER — so the notification would be removed the instant the last track ended.
        //   • The recorded sequencing for adopting stop() is "switch to AFTER_STOP_OR_ERROR first". THAT
        //     SEQUENCING IS NOT SAFE HERE AND READS AS IF IT WERE. That mode returns
        //     `!wasNotificationDismissed && hasBeenPrepared` for an IDLE player (:394-396), and
        //     hasBeenPrepared LATCHES TRUE the first time anything plays and is never reset — so every
        //     later IDLE posts a MediaStyle notification with a PLAY button. This app already shipped that
        //     once, via a hardcoded `2` with a comment claiming 2 == NEVER (the real mapping is
        //     0=ALWAYS, 1=NEVER, 2=AFTER_STOP_OR_ERROR), and it drove onPlaybackResumption ->
        //     unconditional player.play(). Do not re-enter it as a stepping stone.
        //     ⚠⚠ AND THE SYMPTOM IT PRODUCED WAS NEVER EXPLAINED. That accidental `2` caused
        //     COLD-START AUTOPLAY, which was investigated, never captured, and then SET DOWN
        //     DELIBERATELY - a decision, not a pending task; the reasoning and everything the
        //     investigation established are at RadioFallback's status note. So the recorded
        //     sequencing is not merely unsafe in theory: IT IS A KNOWN REGRESSION THAT THIS APP HAS
        //     ALREADY SHIPPED ONCE, and adopting it would reintroduce a mechanism producing the
        //     exact symptom nobody was able to explain. The June fix set the constant to NEVER and
        //     an August re-check verified it intact, so this is NOT the surviving cause - but it IS
        //     why the stepping stone is closed.
        //     [CORRECTED 2026-11-06] "Nobody was able to explain" is out of date. The cold-start autoplay that survived the June fix
        //     was our own restored play/pause checkbox, see PlayerFragment.configurePlayerControls. The stepping stone stays closed:
        //     the `2` did post that PLAY button, whatever else was also starting music.
        //     ⚠️ REVISITING THIS BLOCKER MADE IT STRONGER, NOT WEAKER. Worth knowing as a
        //     counter-case to the house rule on stale blockers: re-reading one is how you find a free
        //     win, and equally how you avoid taking a recorded next step that has since been refuted.
        //   • stop() also leaves getPlayerError() non-null (stopInternal passes resetError=false) and only
        //     prepare() clears it. Not a problem AT ENDED — reaching ENDED requires a completed prepare(),
        //     so the error is null by construction — but stop() would move us to an IDLE that a later
        //     failure can populate.
        //
        // ⚠️ AND pause() DOES NOT ACTIVATE ShufflePlayer's FAKE STATE_READY. That fake needs
        // `inner == STATE_IDLE && mediaItemCount > 0 && !playWhenReady`. Here the inner player is ENDED,
        // not IDLE, so the condition fails on its first term. The trap to avoid is doing BOTH — stop() to
        // IDLE and clearing playWhenReady — which would satisfy it and blind all four prepare() guards
        // that test `playbackState == STATE_IDLE` (PlayerRadio's post-append prepare and PlayerCallback's
        // three). Checked against the Media3-internal readers too: shouldShowNotification and
        // MediaLibrarySessionImpl's recent-root branch both test against IDLE, and isAnySessionUserEngaged
        // (:288-300) requires READY or BUFFERING — so it is ALREADY false at ENDED regardless of this
        // pause, meaning the foreground timeout was already running before this change.
        //
        // WHAT THIS DELIBERATELY DOES NOT CHANGE: the frozen 02:10/02:10 readout (PlayerUiListener stops
        // the progress ticker for ENDED — correct, and only conspicuous because the wave next to it kept
        // moving), and the replay-on-press behaviour, since ShufflePlayer.play()/setPlayWhenReady() still
        // seekTo(0, 0) at ENDED. That branch carries its own never-monitored note and is the same family as
        // the cold-start autoplay bug (investigated, never explained, set down deliberately rather
        // than left pending - see RadioFallback's status note): a queue parked at ENDED is what
        // converts a phantom play request
        // into audible playback of a finished track. Pausing does not remove ENDED, so that interaction is
        // UNCHANGED — it is only the five playWhenReady consumers above that are fixed.
        // [CORRECTED 2026-11-06] "Never explained" is out of date: the phantom play was our own restored play/pause checkbox, see
        // PlayerFragment.configurePlayerControls. That a play at ENDED seeks to the start still stands.
        // [CORRECTED 2026-11-06, the same day] Only with nothing after the ended song. With songs after it, a play moves to the next
        // one, see ShufflePlayer.leaveEnded.
        //
        // hasNextMediaItem() rather than a bare ENDED test: ENDED with a next item is a state the radio
        // append path can transiently produce, and pausing there would fight the append.
        //
        // ⚠⚠ NOT GATED ON !isTv, AND THE FIRST VERSION OF THIS WAS — THAT WAS A BUG. The reasoning was
        // "PlayerRadio.onPlaybackStateChanged already owns end-of-queue on TV". It owns the RADIO
        // CONTINUATION there; it does not settle playWhenReady, and TV HAS THE SAME FIVE-CONSUMER PROBLEM:
        //   PlayerTvFragment.updateWaveMotion   reads viewModel.playWhenReady.value   (its own tvSeekWaveBar)
        //   PlayerTvFragment                    tvTrackPlayPause.isChecked = it
        //   PlayerTvFragment                    tvPlayingIndicator.alpha via buffering && it
        //   MainActivity                        `if (isTV) observe(playWhenReady) { keepScreenOn = it }`
        // THE LAST ONE IS TV-ONLY. keepScreenOn is only wired on TV, so gating this fix off on TV excluded
        // the single platform where that consumer exists — a finished queue would hold the screen awake
        // indefinitely, on the device most likely to be left unattended.
        // GENERAL LESSON, ALREADY PAID FOR ONCE: this project has shipped a fix that did nothing because
        // "the running fragment is PlayerTvFragment, not PlayerFragment — and the fix lives entirely in
        // PlayerFragment". MainActivity picks PlayerTvFragment on isTV else PlayerFragment. WHEN A FIX
        // TARGETS PLAYER UI STATE, CHECK BOTH FRAGMENTS BEFORE ASSUMING ONE OF THEM IS COVERED.
        // AND THE TV CASE IS THE WORSE ONE, not the safer one: tvDriveRadio(atEnd = true) calls
        // loadPlaylist() and only then seeks and plays, so on the empty-station data shape TV regenerates,
        // gets nothing, and sits at ENDED with no settle at all.
        // COST OF NOT GATING: when tvDriveRadio DOES append, this pause lands first and its `play()`
        // restores playWhenReady a moment later — a brief glyph/wave flicker for the length of the fetch.
        // That is honest state (nothing is playing during it) and it cannot break the append: pause()
        // leaves playbackState at ENDED, so tvDriveRadio's `if (STATE_ENDED && hasNextMediaItem())`
        // recovery still matches.
        // ⚠️ REMOVING THE GATE ALSO REMOVES A DEPENDENCE ON isTv BEING RIGHT, which is worth having:
        // isTv has been observed FALSE ON A GOOGLE TV before UiUtils.isTv was corrected to check
        // UiModeManager.currentModeType == UI_MODE_TYPE_TELEVISION BEFORE falling back to
        // FEATURE_LEANBACK (Google TV reports the former but not the latter). The current implementation is
        // the corrected one — but a fix that does not need to ask the question cannot be wrong about it.
        if (playbackState == Player.STATE_ENDED && !player.hasNextMediaItem()) {
            Log.d("GladixPlayback", "STATE_ENDED with no next item: settling playWhenReady")
            // Read before the pause below, which is what tells a song that ran out from a user pause; see LateAppendResume.
            if (player.playWhenReady && !sleepTimerRunning() && !CastState.isCasting && !context.isTv()) {
                LateAppendResume.arm(player)
            }
            player.pause()
        }
        if (playbackState == Player.STATE_READY) {
            // PROBE (2026-08-29) - see the field declarations. This is the only moment the current item's
            // timeline is final and the shouldLoadNextMediaPeriod gate is being evaluated against it, which
            // is why a LAST-READY value is the right subject for `dur`: shouldLoadNextMediaPeriod gates
            // loading the NEXT period against the CURRENTLY PLAYING one, so the track that reached READY is
            // exactly the period whose duration the gate reads. Main thread here, so session.player is safe
            // to touch under 1.11's app-thread enforcement. player.duration is on the Player interface, so
            // it reads correctly through the ShufflePlayer wrapper - unlike the `mime` field that used to
            // sit here, which did not (see below).
            //
            // ⚠️ DO NOT REINSTATE A `mime` FIELD AS `(player as? ExoPlayer)?.audioFormat` - IT IS DEAD.
            // `player` is `session.player`, and PlayerService builds the session with
            // ShufflePlayer(exoPlayer), which is a ForwardingPlayer - NOT an ExoPlayer. The safe cast
            // therefore always yields null, so the probe reported mime=none in every report it ever
            // produced, on every path, and read as a finding about the stalled track when it was a constant.
            // Removed 2026-09-01. A working version would need the wrapper unwrapped AND a per-item capture
            // point - audioFormat is only populated once decoding begins, so at a stall it can only ever
            // describe the PREVIOUS track. That is new instrumentation, not a repair.
            lastReadyDurationKnown = player.duration != C.TIME_UNSET
            resetConsecutiveSkips()
            // A track resolved successfully — the queue is not all-dead (removed-extension tracks never reach
            // READY). Suppresses the removed-extension exhaustion message for any queue that played anything.
            resolvedSinceQueueReplace = true
            // A track resolved, so any prior run of 5xx server errors has ended — re-arm the one-per-run
            // server-error snackbar for the next run.
            serverErrorNotified = false
            // The probe's subject: this track demonstrably played. See [lastReadyItem].
            // [2026-12-21] Only a song that came from a server: a download or a local file says nothing about one.
            player.currentMediaItem?.takeIf { it.needsNetwork() }?.let {
                lastReadyItem = it
                if (!it.isLiveStream) lastGoodItems[it.sourceKey] = it
            }
            retried404MediaId = null
            retriedSocketMediaId = null
            networkRetryCount = 0
            // Something played: any network-hold episode is over, and the player is not IDLE, so the
            // idle-notification mode can go back to NEVER without removing anything.
            endNetworkEpisode()
            lastServerFault = null
            lastUnreachable = null
            // Cold-start re-seek: the saved position was lost when prepare() resolved the deferred source's
            // placeholder->real timeline to the default (0). The real timeline now exists (STATE_READY), so a
            // seek sticks. Position-only on the current window (no index form — sidesteps ShufflePlayer's
            // windowed-index seeks). Guarded so it fires exactly once and loses to a user action: mediaId must
            // still be the restored track (not one the user tapped mid-buffer), and currentPosition must still
            // be at the start (a user seek before this READY moves it past the belt and we leave it alone).
            // ⚠⚠ EPOCH FIRST - THE TWO OLDER GUARDS CANNOT DECIDE THIS. See the mechanism note
            // at PlayerState.pendingRestoreSeek: mediaId and the belt are both SATISFIED by a fresh tap on
            // the restored track, which is exactly the case they were written to exclude. A null epoch means
            // the arm could not capture one (onPlaybackResumption) and keeps the old behaviour.
            // posBefore is read BEFORE the seek, because the belt is asking what the position was when the
            // fix judged it, not what the fix produced.
            val posBefore = player.currentPosition
            val seek = consumeRestoreSeek()
            if (seek != null
                && (seek.epoch == null || seek.epoch == player.queueEpochOrZero)
                && player.currentMediaItem?.mediaId == seek.mediaId
                && posBefore < RESTORE_SEEK_BELT_MS
            ) {
                restoreSeekInFlight = true
                try { player.seekTo(seek.positionMs) } finally { restoreSeekInFlight = false }
            }
        }
    }

    // [2026-12-22] [delayMs]: a re-arm can come sooner than the tick, so OPEN_RETRY_MS and OPEN_GRACE_MS are met on time.
    private fun armBufferingWatchdog(delayMs: Long = BUFFERING_WATCHDOG_MS) {
        Log.d("GladixPlayback", "STATE_BUFFERING: ${player.currentMediaItem?.mediaId} \"${player.currentMediaItem?.mediaMetadata?.title}\"")
        // PROBE - see lastWatchdogArmMs. Stamped FIRST, ahead of the grace rekey and the cancel below,
        // so it records this call unconditionally and cannot be skewed by anything the function decides.
        lastWatchdogArmMs = System.currentTimeMillis()
        // Buffering-episode clock for the open-in-flight arm. STAMP-IF-UNSET, never overwrite: this
        // function is also the re-arm. See the field's note.
        if (bufferingEpisodeStartMs == 0L) bufferingEpisodeStartMs = System.currentTimeMillis()
        // Start (or keep) the cold-resolution grace timer for the current item.
        val graceMediaId = player.currentMediaItem?.mediaId
        if (graceMediaId != resolveGraceMediaId) {
            resolveGraceMediaId = graceMediaId
            resolveGraceStart = System.currentTimeMillis()
            // [2026-12-22] Another song has its own clock. A tap on Next while buffering is BUFFERING -> BUFFERING, with no
            // callback to clear it, and the new song would have been held for the old one's wait.
            bufferingEpisodeStartMs = System.currentTimeMillis()
            // PROBE (2026-08-29) - baseline for the `opens` delta, taken per ITEM rather than per arm so a
            // watchdog retry on the same track does not reset it. Anything the retries open still counts.
            // This guard is `graceMediaId != resolveGraceMediaId`, i.e. it fires when the current mediaId
            // CHANGES - it is not inside the STATE_READY branch above, so the baseline does not depend on a
            // track ever having reached READY.
            // [2026-12-17] The new current song's own count (StreamableDataSource.SongCounts), so the delta is opens
            // since it became current. A buffered-ahead preload's open and its first ~1 MB happened before that and
            // are not in the delta.
            openCountAtItemStart = graceMediaId?.let { StreamableDataSource.openCountFor(it) } ?: 0
            // PROBE (2026-09-01) - same baseline, same reasoning, for the `bytes` delta.
            bytesReadAtItemStart = graceMediaId?.let { StreamableDataSource.bytesReadFor(it) } ?: 0L
            // TRACER (2026-10-03) - same baseline, same reasoning, for `relSkip`.
            relSkipAtItemStart = releasedPrepareSkips()
        }
        bufferingWatchdog?.cancel()
        bufferingWatchdog = scope.launch {
            delay(delayMs)
            withContext(Dispatchers.Main) {
                // ⚠⚠ A PARKED PLAYER IS NOT A STUCK ONE. While casting the local player
                // is deliberately not playing, and it can sit in STATE_BUFFERING having loaded what
                // its LoadControl allows with nothing consuming it. Every branch below reacts by
                // stopping, re-preparing or skipping - all three would disrupt the cast for a leg
                // nobody is listening to. Returning WITHOUT re-arming is deliberate: arming is driven
                // by player state changes, so the watchdog comes back on its own once the local leg
                // is doing something real again, instead of waking every few seconds for the length
                // of a cast session.
                if (CastState.isCasting) return@withContext
                if (player.playbackState != Player.STATE_BUFFERING) return@withContext
                // [2026-12-21] STANDS ASIDE DURING A HOLD: the hold decides when the song is loaded again. Its tries are below.
                if (networkHold != null) return@withContext
                // [2026-12-22] Armed for another song (see the clock's rekey above): start over for this one.
                if (player.currentMediaItem?.mediaId != resolveGraceMediaId) {
                    armBufferingWatchdog()
                    return@withContext
                }
                val now = System.currentTimeMillis()
                val episodeStart = bufferingEpisodeStartMs
                val episodeAge = if (episodeStart == 0L) Long.MAX_VALUE else now - episodeStart
                val outOfTime = episodeAge >= OPEN_GRACE_MS
                val freshLinkTried = freshLinkEpisodeMs == episodeStart
                // RESOLVE-IN-FLIGHT SUPPRESSION: a stream resolution is actively running and we are
                // still inside the grace window → the buffering is expected, not stuck. Re-arm and wait
                // WITHOUT touching the player: stop()+re-prepare() would cancel the running loadJob and
                // restart the resolution clock, skipping valid-but-slow tracks.
                //
                // ⚠️ COLD START IS ONE INSTANCE OF THIS, NOT THE WHOLE OF IT. This gate carried an
                // `isLoaded == false` conjunct until 2026-09-04, which confined it to first-time
                // resolutions and so never fired on an ADVANCE: by then the item has been through
                // buildLoaded, isLoaded is true, and a 2.4-3.8s resolve was killed and skipped by the 5s
                // watchdog with nothing wrong (measured — createPeriod 338ms before the trip).
                //
                // WHY WIDENING IS SAFE FOR THE JUNE 30 AA COLD-CONNECT FIX, which is the non-obvious part:
                // the old condition is a STRICT SUBSET of this one. `isLoaded == false && loads > 0`
                // implies `loads > 0`, so every input that took the cold branch still takes it. The fix is
                // preserved by construction, not by argument — there is no cold-path behaviour change to
                // re-test.
                //
                // AND THE TIMER WAS ALREADY PER-ITEM, not per-cold-start — see resolveGraceStart, which is
                // rekeyed whenever the current mediaId CHANGES. So on an advance the window measures from
                // the moment that item became current, which is exactly the semantics wanted here. June
                // 30's reason for keying it by mediaId rather than resetting from player callbacks (the
                // cold-restore path fires onMediaItemTransition / PLAYLIST_CHANGED as part of
                // setMediaItems, and callback-order resets were fragile there) is about NOT resetting from
                // callbacks and is untouched by widening.
                val graceElapsed = now - resolveGraceStart
                // ARM ONE: a stream RESOLUTION is in flight. Unchanged.
                // [CORRECTED 2026-12-04] Not unchanged: the CURRENT song's resolve, not any. NextItemPreload
                // resolves the next song from the current one's first READY, so with the global count a slow next
                // resolve would hold this arm open for a stalled current song for up to RESOLVE_GRACE_MS. The June 29 /
                // Sep 4 cold-connect cases are the current song's own resolve, so they still take this arm: the new
                // condition is the old one restricted to that song.
                val currentResolves = player.currentMediaItem?.mediaId?.let(resolvesFor) ?: 0
                // [2026-12-22] After the fresh-link retry below, its resolve shares that stall's one clock.
                if (currentResolves > 0 && graceElapsed < RESOLVE_GRACE_MS && !(freshLinkTried && outOfTime)) {
                    Log.d("GladixPlayback", "Buffering watchdog: resolve in flight, re-arming")
                    armBufferingWatchdog(
                        if (freshLinkTried) minOf(BUFFERING_WATCHDOG_MS, OPEN_GRACE_MS - episodeAge)
                        else BUFFERING_WATCHDOG_MS
                    )
                    return@withContext
                }
                // ARM TWO (2026-10-03): a DataSource open() is BLOCKED. Same action - re-arm WITHOUT
                // touching the player - and the same reason as arm one: the thing we would interrupt is
                // still working.
                //
                // ⚠⚠ THIS ARM IS WHAT MAKES THE A1 REWRAP ACTUALLY DO ANYTHING. Arm one reads
                // activeLoadCount, which tracks StreamableMediaSource's RESOLVE job - already finished by
                // the time media3's Loader starts retrying open(). So a stalled open read loads=0, this
                // body fell through to the retry branch at 5s, and its stop() + prepare() destroyed the
                // Loader and reset errorCount to 0. media3 never reached attempt 2. Rewrapping the
                // timeout without this arm would have been INERT - the retries would exist and never run.
                // ⚠️ MEASURED SHAPE IT ADDRESSES: 2 users x 4 reports, identical every time -
                // TimeoutCancellationException(10s) -> StuckBuffering -> StuckBuffering, then the breaker,
                // then the same three again ~23-26s after the user pressed play. Tracks 2 and 3 were
                // skipped by THIS branch, not by the timeout.
                // ⚠️ ORDER MATTERS ONLY FOR READABILITY, not behaviour: the two arms are an OR and
                // read different counters. Arm one stays first because it is the older, narrower case.
                //
                // ⚠⚠ [CORRECTED BEFORE FIRST BUILD] THIS ARM WAS FIRST WRITTEN AS
                // `openInFlight() > 0 && graceElapsed < OPEN_GRACE_MS`, REUSING ARM ONE's CLOCK, AND IT
                // WOULD HAVE BEEN INERT. graceElapsed derives from resolveGraceStart, which is rekeyed
                // only on a mediaId CHANGE and persists across re-arms of the same item - so on a
                // mid-track stall (the dominant shape: bytes=1M+, then a 10s timeout) it is already
                // minutes old, the test is false on the first tick, and the 5s retry below tears down
                // media3's ladder exactly as before. The clock is now bufferingEpisodeStartMs; see its
                // field note for why not "time since openInFlight rose from 0" either.
                // ⚠️ TWO CONDITIONS, NOT ONE, AND THE SLACK IS NOT PADDING: between retry
                // attempts media3 sleeps with no open outstanding, so openInFlight legitimately reads 0
                // for up to the policy's backoff. A 5s tick landing in a gap would see an idle counter
                // and fall through. lastOpenEndMs covers those windows - see OPEN_IDLE_SLACK_MS.
                // [2026-12-17] The CURRENT song's opens only, for the same reason as arm one's [CORRECTED 2026-12-04]:
                // NextItemPreload now opens and loads the next song while this one plays, and with the process-wide
                // counters that open would hold this arm for a stuck current song for up to OPEN_GRACE_MS.
                val openId = player.currentMediaItem?.mediaId
                val openActive = openId != null && (openInFlight(openId) > 0
                    || lastOpenEndMs(openId).let {
                        it != 0L && now - it < OPEN_IDLE_SLACK_MS
                    })
                // [2026-12-22] TWO STEPS INSTEAD OF ONE 50 s WAIT (Crashlytics 10d0bd1c): opens that have delivered nothing for
                // OPEN_RETRY_MS get one retry with a fresh link, and at OPEN_GRACE_MS, on the same clock, the song is held. Both are
                // further down, after the offline hold and a hold's own tries, which come first. A hold's try has a fresh link
                // already, so it gets no second one. Downloads and local files keep the plain wait and the retry-then-skip.
                val openItem = player.currentMediaItem?.takeIf { it.needsNetwork() }
                val openHung = openActive || (freshLinkTried && currentResolves > 0)
                val noBytesSince = openId?.let { StreamableDataSource.noBytesSinceMsFor(it) } ?: 0L
                val untilFreshLink =
                    if (openItem == null || !openActive || freshLinkTried || isServerHeld || noBytesSince == 0L)
                        Long.MAX_VALUE
                    else OPEN_RETRY_MS - (now - maxOf(noBytesSince, episodeStart))
                if (openHung && !outOfTime && untilFreshLink > 0) {
                    Log.d(
                        "GladixPlayback",
                        "Buffering watchdog: open in flight (episodeAge=$episodeAge), re-arming"
                    )
                    armBufferingWatchdog(minOf(BUFFERING_WATCHDOG_MS, untilFreshLink, OPEN_GRACE_MS - episodeAge))
                    return@withContext
                }
                // Preserve the pre-retry intent: a paused, still-loading restore (playWhenReady=
                // false) must re-prepare WITHOUT resuming, else the watchdog converts a paused
                // cold-start restore into active playback. Captured before stop()/pause() below.
                val wasPlaying = player.playWhenReady
                // ⚠️ OFFLINE: HOLD, DON'T RETRY OR SKIP - case (d). Ahead of the stop/prepare retries
                // because those would be immediate retries against no network. A paused stall
                // (wasPlaying false) holds without owing a resume. Downloads and local files are
                // excluded by needsNetwork and keep today's retry-then-skip.
                if (!CastState.isCasting && player.currentMediaItem?.needsNetwork() == true &&
                    isOffline()
                ) {
                    holdForNetwork(wasPlaying)
                    return@withContext
                }
                // [2026-12-21] A TRY OF THE SERVER HOLD: never the retries or the skip below. Both arms above have run out, so this
                // try hangs: it is a failed try, and the hold sets the next one. stop() after the pause, so the hung load cannot
                // finish into a paused READY, which would end the hold without playing.
                val tried = player.currentMediaItem
                if (isServerHeld && tried != null) {
                    if (wasPlaying) {
                        holdForServer(tried, true, SocketTimeoutException("no data while buffering"))
                        player.stop()
                    }
                    return@withContext
                }
                // [2026-12-22] The two steps for a hung open (see arm two).
                if (openHung && openItem != null) {
                    when {
                        !outOfTime -> {
                            freshLinkEpisodeMs = episodeStart
                            watchdogRetry(wasPlaying, freshLink = openItem)
                            // After the replace, which clears both: this is the watchdog's one retry for the song. The new
                            // resolve gets its own grace, or arm one would find it spent and cut it off after 5 s.
                            retriedMediaId = openItem.mediaId
                            retriedWatchdogCount = maxWatchdogRetries
                            resolveGraceStart = System.currentTimeMillis()
                        }
                        // Paused: nothing to hold or skip. The load ends by itself (onPlayerError), and Play arms this again.
                        !wasPlaying -> bufferingEpisodeStartMs = 0L
                        else -> holdForHungOpen(openItem)
                    }
                    return@withContext
                }
                val currentMediaId = player.currentMediaItem?.mediaId
                if (retriedMediaId != currentMediaId) {
                    retriedMediaId = currentMediaId
                    retriedWatchdogCount = 1
                    Log.d("GladixPlayback", "Buffering watchdog: retrying $currentMediaId (attempt 1/$maxWatchdogRetries)")
                    watchdogRetry(wasPlaying)
                } else if (retriedWatchdogCount < maxWatchdogRetries) {
                    retriedWatchdogCount++
                    Log.d("GladixPlayback", "Buffering watchdog: retrying $currentMediaId (attempt $retriedWatchdogCount/$maxWatchdogRetries)")
                    watchdogRetry(wasPlaying)
                } else {
                    retriedMediaId = null
                    retriedWatchdogCount = 0
                    Log.d("GladixPlayback", "Buffering watchdog fired: skipping ${player.currentMediaItem?.mediaId}")
                    // Stall-mode discriminator for the otherwise bare "StuckBuffering" cause. This path
                    // passes recordSkip(null) -- there is no exception to describe -- so before this the
                    // report said only "it stalled", which is exactly what the class name already said.
                    // Build-1055/1056 produced four reports reading
                    // lastCauses=StuckBuffering,StuckBuffering,StuckBuffering and they were unactionable.
                    // The four modes these three fields separate:
                    //   loaded=false loads=1+ -> extension resolve still in flight, never returned a stream
                    //   loaded=false loads=0  -> resolve ended without producing a source
                    //   loaded=true  buf=0    -> source opened, zero bytes arrived (CDN / network stall)
                    //   loaded=true  buf=some -> bytes arriving, just too slowly for BUFFERING_WATCHDOG_MS
                    // and three context fields that say WHICH failure this is a case of:
                    //   item= 1st / same / next -- three trips on three tracks is a queue- or source-wide
                    //         fault; three on ONE track is ours, and reachable: skipInvoluntarily() is
                    //         seekToNextMediaItem(), which under REPEAT_MODE_ONE resolves to the SAME
                    //         index, so the breaker can trip without the queue ever advancing.
                    //   net=  up / down / ? -- separates "this device lost the network" from "the source
                    //         is unreachable while we are online", which no other field here can. Read
                    //         from ConnectivityManager rather than App.networkFlow because this listener
                    //         is not given App; runCatching because a diagnostic must never throw.
                    //   play= yes / no -- playWhenReady at the trip. The watchdog arms on ANY
                    //         STATE_BUFFERING, so a PAUSED restore that stalls can trip the breaker with
                    //         the user never having pressed play. Not inferable from the crash keys:
                    //         is_playing is false throughout STATE_BUFFERING regardless of intent.
                    //
                    // Deliberately NOT added, because they carry no information here:
                    //   time-in-buffering -- continuous (see the cardinality note below), and the grace
                    //     expiry it would show is already implied: reaching this branch with loaded=false
                    //     loads=1+ can ONLY happen after RESOLVE_GRACE_MS elapsed, or the cold branch above
                    //     would have re-armed instead.
                    //   retriedWatchdogCount -- always maxWatchdogRetries here; a constant.
                    //   mediaId / track title -- extension-authored, would need scrubbing, and item=
                    //     answers the only question they were wanted for. extensionId already attributes.
                    //
                    // (!) EVERY FIELD MUST STAY LOW-CARDINALITY. HealthMonitor.report() dedupes on
                    // simpleName + message, and lastCauses is PART of that message, so any continuous value
                    // here -- elapsed ms, a buffered-ms count, a track id -- gives every trip a unique
                    // signature, defeats the 10-minute cooldown and turns this back into spam. That is the
                    // same trap the deliberately-constant message on DataSourceTeardownRaceException exists
                    // to avoid. Hence the booleans, the "2+" clamp and the bucketed net/item: the ceiling
                    // is 2 x 3 x 2 x 3 x 3 x 2 = 216 signatures, but that is a CEILING and not a rate --
                    // the fields are strongly correlated (loaded=true forces loads=0; net=down forces
                    // buf=0) and every one of them is stable for the duration of an episode, so a
                    // repeating condition still collapses to one report per cooldown while a CHANGE of
                    // condition reports immediately. What would actually break the cooldown is a field
                    // that MOVES for uninteresting reasons; that is the test to apply to anything you add
                    // here, not the size of the product. Bucket anything new; never interpolate a raw
                    // number. Every field is ours - a player/system read, never an extension-authored
                    // string - so none of them need scrubbing, and the mediaId stays out for exactly that
                    // reason (extensionId already attributes, and item= answers what it was wanted for).
                    // [CORRECTED 2026-12-04] The current song's resolves, as arm one reads them; was the global count,
                    // which a preload of the next song would now raise. Keeps "loads=1+ only after RESOLVE_GRACE_MS".
                    val loads = player.currentMediaItem?.mediaId?.let(resolvesFor) ?: 0
                    val bufferedAhead = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L)
                    // currentMediaId, not a fresh read: it is captured at the top of this withContext and
                    // nothing has touched the player on this branch yet, so the two are identical here.
                    val item = when {
                        lastWatchdogSkipMediaId == null -> "1st"
                        lastWatchdogSkipMediaId == currentMediaId -> "same"
                        else -> "next"
                    }
                    lastWatchdogSkipMediaId = currentMediaId
                    val net = runCatching {
                        val cm = context.getSystemService(ConnectivityManager::class.java)
                        if (cm?.activeNetwork == null) "down" else "up"
                    }.getOrDefault("?")
                    // PROBE (2026-08-29) - probeDetail() carries dur/opens/mime; the fields before it are
                    // watchdog-local (item, play) or cheap player reads, so they stay here.
                    recordSkip(
                        null,
                        detail = "loaded=${player.currentMediaItem?.isLoaded == true} " +
                            "loads=${if (loads > 2) "2+" else "$loads"} " +
                            "buf=${if (bufferedAhead > 0L) "some" else "0"} " +
                            "item=$item net=$net play=${if (wasPlaying) "yes" else "no"} " +
                            probeDetail()
                    )
                    // ══ THE GIVE-UP BRANCHES, AND WHY THEIR SILENCE IS STRUCTURAL ══════════════════
                    // Both `pause(); return` paths below end the watchdog with the player still in
                    // STATE_BUFFERING — pause() moves playWhenReady only, because the load never
                    // completed. Nothing re-arms from there: onPlaybackStateChanged needs a STATE change
                    // and BUFFERING -> BUFFERING is not one, and onPlayWhenReadyChanged's arm requires
                    // playWhenReady TRUE, which pause() has just cleared. The player is parked.
                    //
                    // ⚠️ AND A STALL PARKED HERE IS SILENT BY CONSTRUCTION, NOT BY OVERSIGHT. Both
                    // 2026-09-05 field reports (build 1078, same device, 14 minutes apart) happened with
                    // NO UI ATTACHED: last_disconnected_pkg was our OWN package — the app's controller
                    // disconnecting from its own session, i.e. the Activity going away — and in the long
                    // session that disconnect landed ONE SECOND before the stuck window opened. The
                    // service went on running headless with the notification still showing a track that
                    // never played.
                    //
                    // ⚠️ SO ANY "REPORT IT ONCE" DESIGN ADDED HERE MUST NOT USE app.messageFlow. Its only
                    // subscriber is SnackBarHandler's lifecycle-gated observe (ContextUtils.observe ->
                    // flowWithLifecycle, STARTED), and a shared flow with no subscriber DISCARDS the
                    // emission — a buffer does not hold values for a subscriber that is not there yet.
                    // With no Activity there is nothing to render into and no record that anything was
                    // said. To be seen at all, a give-up notice has to reach somewhere that survives the
                    // UI: the media notification, the playback error state the session already exposes
                    // (stop() preserves getPlayerError(), which is how the phone shows "Login" on the
                    // login-required path), or Crashlytics for the after-the-fact case.
                    //
                    // The breaker branch has an out the end-of-queue branch does not: it calls
                    // reportAndResetConsecutiveSkips, which does reach Crashlytics. End-of-queue reports
                    // nothing anywhere.
                    if (breakerTripped()) {
                        reportAndResetConsecutiveSkips(player.currentMediaItem?.extensionId, "pause")
                        player.pause()
                        return@withContext
                    }
                    // hasNextMediaItem() compares the inner full index against the full count — a
                    // correct end-of-queue guard.
                    //
                    // ⚠️ DELIBERATE END-OF-QUEUE BEHAVIOUR — do not "fix" the pause away. Introduced with
                    // the watchdog itself in 22a3c064 (2026-05-10, "Fix infinite STATE_BUFFERING on
                    // session restore: … add 20s buffering watchdog"), whose diff shows this same
                    // `pause(); return` pair from the first version; 8256ca3b (2026-06-29) only replaced
                    // the predicate, because the old `currentMediaItemIndex < mediaItemCount - 1` mixed a
                    // WINDOWED index with a FULL count and was always true past 50 items.
                    // Not skipping when there is nothing to skip to is correct and stays. What is
                    // incidental to that intent — and is the part worth changing — is the state it leaves
                    // behind, described above.
                    //
                    // Note this branch is reachable BY CONSTRUCTION on a one-item timeline, which is what
                    // both 2026-09-05 reports had. It is NOT what produced them: media3's
                    // StuckBufferingDetector requires playWhenReady to count at all, so a stall parked by
                    // this pause() is invisible to it, and those reports each carry a full 600s window.
                    if (!player.hasNextMediaItem()) {
                        player.pause()
                        return@withContext
                    }
                    if (isAndroidAutoConnected()) {
                        player.pause()
                        delay(50)
                    }
                    // Cross-cancel the error-driven skip so the two skip triggers can't both advance this
                    // one stuck track (this watchdog IS the bufferingWatchdog job; launchInvoluntarySkip
                    // cancels it in the reverse direction).
                    involuntarySkipJob?.cancel()
                    internalSeek { player.seekTo(0) }
                    skipInvoluntarily()
                    player.prepare()
                    if (wasPlaying) player.play()
                }
            }
        }
    }

    /**
     * [2026-12-22] The watchdog's retry, was inline twice. stop() first, and it is what ends a hung open: it releases the period, whose
     * Loader cancels the load and interrupts its thread. A Deezer open ends there (RawDataSource.provide's runBlocking is
     * interrupted and AudioStreamProvider.awaitHeaders cancels the call); an HTTP open runs out its own 8 s timeout in the
     * background, its result dropped (DefaultHttpDataSource, 1.11.2).
     * [freshLink]: the song, to have it resolved again. withReresolve, not withRetry: that spends the error budget.
     * ONE CLOCK: stop() clears bufferingEpisodeStartMs through onPlaybackStateChanged, so it is put back. Media3's own 60 s count
     * does not restart on a stop and prepare in one go, so a clock that did let it fire first (10d0bd1c).
     */
    private fun watchdogRetry(wasPlaying: Boolean, freshLink: MediaItem? = null) {
        val episodeStart = bufferingEpisodeStartMs
        // Position-only seek: stop() keeps the current item, so re-selecting it by index isn't needed.
        val position = player.currentPosition
        player.stop()
        if (freshLink != null)
            player.replaceMediaItem(player.currentMediaItemIndex, MediaItemUtils.withReresolve(freshLink))
        internalSeek { retrySeek(null, position) }
        player.prepare()
        if (player.playbackState == Player.STATE_BUFFERING) bufferingEpisodeStartMs = episodeStart
        if (wasPlaying) {
            player.play()
            requestAudioFocus()
        }
    }

    /**
     * ⚠⚠ STATE_IDLE WITH playWhenReady TRUE IS A STUCK UI BY CONSTRUCTION, AND
     * NOTHING WAS WATCHING FOR IT. Build 1141, 06:15:18: an unwanted focus resume played for
     * ~24 ms, buffered, then went IDLE and stayed. The session reported state=NONE(0) with
     * error=null, position 56600 and 72 items - and because ShufflePlayer.getPlaybackState only
     * fakes READY when playWhenReady is FALSE, the transport showed PAUSE. The user could not
     * press play, because the button they were offered was pause.
     *
     * ⚠⚠ IT SETTLES TO PAUSED AND DOES NOT RESUME, WHICH IS THE WHOLE DESIGN.
     * pause() makes getPlaybackState's fake apply (IDLE + items + !playWhenReady -> READY), so
     * the session reports PAUSED, the transport shows PLAY, and one tap reaches
     * ShufflePlayer.play, which prepares from IDLE. The recovery already exists and is free -
     * the same argument the isStreamStall hold makes for itself. An automatic prepare+play here
     * would be an unrequested resume, which is the defect AudioFocusListener's window exists to
     * prevent; after an unexplained failure we do not know the user still wants audio.
     *
     * ⚠⚠ THE 250 ms DELAY IS LOAD-BEARING, NOT CAUTION, and it is why no
     * `recovering` flag is needed. Every recovery in this class passes through IDLE with
     * playWhenReady still true - the watchdog's stop/seek/prepare/play, the error paths'
     * stop/prepare/play - and ALL of them complete inside ONE main-thread task, because
     * stop() flushes its listeners inline (ExoPlayerImpl.updatePlaybackInfo, 1.11.0). A
     * re-check one task later cannot observe any of them. Checked path by path 2026-10-21:
     *   watchdog retry / final skip      synchronous, or pause() first on the AA arm
     *   all four launchInvoluntarySkip   open with player.pause(), so playWhenReady is false
     *   404 / socket / generic retries   synchronous, and playerError non-null until prepare
     *   queue-exhausted stop(); return   playerError non-null - deliberately stays stopped
     *   isStreamStall hold               pause() AND playerError non-null
     *   radio top-up                     fires at STATE_ENDED, never IDLE
     *   cold-start restore               never writes playWhenReady = true
     *   Cast session end                 localPlayer.pause() first
     * ⚠️ AND THE STATE IS UNREACHABLE FROM ANY PLAY REQUEST, which bounds the
     * input set to two things: a recovery that cleared the error and failed back, or media3
     * itself. ShufflePlayer.play and setPlayWhenReady(true) both prepare() from IDLE, so asking
     * to play can never leave the player here.
     * ⚠️ THE TWO STAND-ASIDE CONDITIONS ARE NOT INTERCHANGEABLE.
     * playerError != null means an error path owns the player and has decided to stay stopped;
     * mediaItemCount == 0 means there is nothing to settle to. Neither is a degenerate case of
     * the other, and dropping either would make this fight a subsystem that is working.
     * ⚠️ [2026-10-28] A NOTIFICATION SWIPE NEVER REACHES THIS STATE: PlayerCallback's dismissal
     * branch pauses before it stops, so the swipe ends at IDLE with playWhenReady false and the
     * playWhenReady test below stands aside. Build 1148 reported here because media3's own stop
     * used to run with playWhenReady still true.
     */
    private fun armIdleSettle() {
        idleSettleJob?.cancel()
        // Captured HERE, not in the coroutine: stop() dispatches this callback inline on its
        // caller's stack, so the frame that drove IDLE is only on the stack right now.
        IdleStateProbe.onIdleEntered(SystemClock.elapsedRealtime())
        idleSettleJob = scope.launch {
            delay(IDLE_SETTLE_MS)
            withContext(Dispatchers.Main) {
                val stuck = player.playbackState == Player.STATE_IDLE &&
                    player.playWhenReady &&
                    player.playerError == null &&
                    player.mediaItemCount > 0
                if (!stuck) return@withContext IdleStateProbe.clear()
                Log.w(
                    "GladixPlayback", "idle with playWhenReady and no error -> settling to paused"
                )
                IdleStateProbe.onGuardFired(
                    nowMs = SystemClock.elapsedRealtime(),
                    position = player.currentPosition,
                    buffered = player.bufferedPosition,
                    items = player.mediaItemCount,
                    extensionId = runCatching { player.currentMediaItem?.extensionId }.getOrNull(),
                )
                player.pause()
            }
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        // ⚠⚠ TICK LIFECYCLE ONLY - DO NOT ROUTE A PAUSE THROUGH HERE. isPlaying goes
        // false while the main player buffers the item it was handed off to, and the crossfade tail
        // must keep playing through exactly that window. The pause/resume decision travels through
        // onPlayWhenReadyChanged instead; this only starts and stops the controller's 200 ms tick.
        // Placed BEFORE the release guard below on purpose: a release that empties the timeline still
        // has to stop the tick.
        crossfade()?.onIsPlayingChanged(isPlaying)
        if (isPlaying) checkSkips = 0
        if (player.mediaItemCount == 0) return  // fired during/after player.release(); position is 0
        saveCurrentPosGated()
    }

    // The saveCurrentPos gate (fix 1). NEVER persist a 0 over the good saved position while the cold-start
    // re-seek latch is armed: a currentPosition of 0 during that window is the unresolved placeholder
    // timeline, never a real user position (the latch is armed only when the restored position was > 0).
    // Trigger-independent — it drops BOTH the watchdog's seek-to-0 write and any timeline-resolution
    // 0-discontinuity, because both land in the same pre-first-STATE_READY window. Legit saves are untouched:
    // a real pause carries its real P (> 0, ungated); a genuinely-at-0 queue never armed the latch, so its 0
    // persists normally. Peeks the latch NON-destructively (isRestoreSeekArmed) — reading it via
    // consumeRestoreSeek would clear it and re-open the very latch theft fix 2 closes.
    private fun saveCurrentPosGated() {
        val position = player.currentPosition
        if (position == 0L && isRestoreSeekArmed()) return
        ResumptionUtils.saveCurrentPos(context, position)
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.containsAny(
                Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_MEDIA_METADATA_CHANGED,
                Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED,
                Player.EVENT_IS_PLAYING_CHANGED
            )
        ) {
            updateCurrentFlow()
        }
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int
    ) {
        if (player.mediaItemCount == 0) return  // fired during player.release(); position is 0
        resetFreezeWindow()  // [2026-12-18] any seek, ours included, starts the freeze window over
        // A user seek before the cold-start re-seek fires must win — disarm the latch. Our own re-seek also
        // lands here, but it consumed the latch first, so this is a no-op for it. EXCLUDE internal
        // (buffering-watchdog) seeks: Media3 delivers them as DISCONTINUITY_REASON_SEEK too (indistinguishable
        // by reason), so without the flag the watchdog would steal the latch and the corrective re-seek would
        // never fire (fix 2).
        if (reason == Player.DISCONTINUITY_REASON_SEEK && !internalSeekInFlight) consumeRestoreSeek()
        // Re-evaluates the arm window. A seek that lands INSIDE or PAST the arm point never crosses
        // the pending PlayerMessage position, so without this the window is simply missed.
        if (reason == Player.DISCONTINUITY_REASON_SEEK) LateAppendResume.clear()
        if (reason == Player.DISCONTINUITY_REASON_SEEK) crossfade()?.onSeek(
            internal = internalSeekInFlight || involuntarySkipInFlight || restoreSeekInFlight
        )
        saveCurrentPosGated()
    }

    companion object {
        // RUNTIME class names of the media3 datasource close() cascade, resolved from the classes
        // themselves so each string carries whatever R8 renamed (or merged) it to in this build. Compared
        // against StackTraceElement.className, which is also a runtime name — see the long note at the
        // isDataSourceTeardownRace check for why literal source strings cannot work here.
        // The set spans the whole cascade because inlining moves the throwing frame: the 1052 report had
        // SimpleCache.commitFile inlined into CacheDataSink, so a SimpleCache-only match found nothing.
        // DataSourceUtil is deliberately EXCLUDED: R8 merged it into a class that also hosts Ac4Util,
        // HctSolver and SntpClient, so matching its runtime name could swallow unrelated ISEs.
        private val dataSourceRuntimeClassNames: Set<String> = setOf(
            CacheDataSource::class.java.name,
            CacheDataSink::class.java.name,
            TeeDataSource::class.java.name,
            ResolvingDataSource::class.java.name,
            StatsDataSource::class.java.name,
            SimpleCache::class.java.name,
        )

        private const val BUFFERING_WATCHDOG_MS = 5_000L
        // [2026-12-18] The freeze check (see freezeTick). FREEZE_AHEAD_MS sits above the 2 s after-rebuffer start.
        // [2026-12-19] FREEZE_WINDOW_MS 4 s -> 5 s, BUFFERING_WATCHDOG_MS's value, now that a freeze skips the song.
        private const val FREEZE_TICK_MS = 1_000L
        private const val FREEZE_WINDOW_MS = 5_000L
        private const val FREEZE_PROGRESS_MS = 250L
        private const val FREEZE_AHEAD_MS = 4_000L
        private const val AUTH_RETRY_MAX = 2
        private const val AUTH_RETRY_WINDOW_MS = 30_000L

        /**
         * ⚠⚠ 10 MINUTES, NOT THE 30 FIRST ASKED FOR: MEDIA3 CANNOT HOLD THE FOREGROUND LONGER.
         * After a pause media3 keeps the service in the foreground for its user-engaged timeout, and
         * setForegroundServiceTimeoutMs clamps that to this constant (MediaSessionService.java:186,
         * :660-667, media3-session 1.11.1). Past it media3 calls stopForeground(false), and a resume
         * would have to START the foreground from the background, which Android 12+ refuses
         * (ForegroundServiceStartNotAllowedException - caught today, but playback would run in a
         * non-foreground process). So the auto-resume window IS the foreground window. User decision
         * 2026-10-28.
         */
        private const val HOLD_RESUME_WINDOW_MS =
            MediaSessionService.DEFAULT_FOREGROUND_SERVICE_TIMEOUT_MS

        /**
         * [2026-12-21] The server hold's tries, each counted from the failure before it (the user's schedule). 8 minutes of waiting, so
         * four tries fit HOLD_RESUME_WINDOW_MS when each fails within ~40 s.
         */
        private val SERVER_RETRY_DELAYS_MS = longArrayOf(15_000L, 45_000L, 120_000L, 300_000L)

        /** One outage report per extension and kind in this time, TimeoutBurstDetector's cooldown. */
        private const val SERVER_OUTAGE_COOLDOWN_MS = 6 * 60 * 60 * 1000L

        /** The dead-run check ([checkStream]): resolve, open and read together, StreamableLoader's budget for a resolve. */
        private const val STREAM_CHECK_BUDGET_MS = 30_000L

        /** What a proxy or tunnel answers when the server behind it is down (Cloudflare's 52x and 530 included). See isProxyDown. */
        private val PROXY_DOWN_CODES = setOf(502, 503, 504, 530) + (520..527)
        private const val STREAM_CHECK_BYTES = 1024

        /** A "server down" verdict younger than this is not asked again. Under the first try's 15 s, so every timed try asks. */
        private const val SERVER_DOWN_FRESH_MS = 5_000L

        /** AudioStreamProvider.openStreamWithTotal's text (in-repo Deezer extension), up to the 5 of a 5xx. */
        private const val DEEZER_STREAM_5XX_PREFIX = "Failed to fetch audio: HTTP 5"

        /** The same text for a refused link, without 403, which RefusedLinkPolicy.isRefusedLink already matches. */
        private val DEEZER_STREAM_REFUSALS = listOf(401, 404, 410).map { "Failed to fetch audio: HTTP $it" }

        /** [2026-12-24] Songs in a row the stream check may skip. See skipIfServerAnswers. */
        private const val MAX_CHECK_SKIPS = 3

        /** A reconnect must survive this long, re-checked against isOffline, before it reloads. */
        private const val RESUME_SETTLE_MS = 1_000L

        /**
         * How long after a STATE_IDLE transition the settle check runs. Long enough that every
         * synchronous stop/prepare recovery has finished - they all complete inside the one
         * main-thread task that drove IDLE - and short enough that a user looking at a wrong
         * transport button sees it corrected rather than discovering it later. See
         * [armIdleSettle] for the path-by-path argument that nothing legitimate is inside it.
         */
        private const val IDLE_SETTLE_MS = 250L
        // Cold-start re-seek belt: only re-apply the saved position if the current position is still at the
        // start. A user seek before the first STATE_READY moves it past this, and we leave their choice.
        private const val RESTORE_SEEK_BELT_MS = 1_000L
        // Durable-position snapshot interval. POSITION is otherwise written only on discrete events
        // (seek/pause/transition), so a straight-through song never refreshes it after the transition wrote 0
        // at song start — a reboot/OS-kill/crash then resumes at 0. 5s loses at most ~5s of position and
        // writes a tiny POSITION-only file at most 12×/min while playing (negligible).
        private const val POSITION_SAVE_INTERVAL_MS = 5_000L
        // How long the buffering watchdog defers while a stream resolution is IN FLIGHT (any item, cold or
        // mid-queue — see the gate in armBufferingWatchdog; cold start is one instance, not the whole of it).
        //
        // ≥ Deezer stream-resolution ceiling: DeezerApi clientNP connect 15s + read 10s, with no
        // callTimeout. If clientNP ever gains one, anchor to that instead.
        //
        // ⚠⚠ [CORRECTED 2026-10-03] THE JUN 30 DERIVATION ALSO LISTED "getContentLength 10s",
        // AND THAT TERM NEVER BELONGED HERE - it was wrong when written, not merely stale. This window
        // gates ARM ONE of the watchdog, whose condition is activeLoadCount() > 0; activeLoadCount
        // tracks StreamableMediaSource.prepareSourceInternal's loadJob, i.e. the RESOLVE
        // (StreamableLoader.load -> loadTrack + loadServer -> loadStreamableMedia). getContentLength is
        // NOT in that path: DeezerTrackClient.loadStreamableMedia returns a Streamable.InputProvider
        // whose LAMBDA BODY holds the call, and that body runs later, at RawDataSource.open - i.e. at
        // OPEN time, which is what the separate OPEN_GRACE_MS arm exists for. Verified by grep: the
        // function has exactly one call site, DeezerTrackClient:174, inside that lambda.
        // (It is also stale now - the backstop there moved to 30s on 2026-10-03 - but the term would
        // have to come out even if it were still 10s.)
        //
        // ⚠️ "WRONG WHEN WRITTEN" IS CHECKED AGAINST THE JUNE TREE, NOT TODAY's, BECAUSE THE
        // OBVIOUS OBJECTION IS THAT THE STREAM PATH MOVED SINCE. It HAD moved - just earlier than the
        // line, so the verdict holds:
        //   this line and COLD_GRACE_MS (as it then was) both arrived in 8256ca3b, 2026-06-29;
        //   at 8256ca3b the call sat at DeezerTrackClient:156 INSIDE Streamable.InputProvider, and at
        //     8256ca3b^ - the parent - it sat at :155, same shape. So it was ALREADY open-time when
        //     the derivation was written, which is the whole claim.
        //
        // ⚠⚠ [CORRECTED 2026-10-04] AN EARLIER VERSION OF THIS PARAGRAPH SAID THE OPEN-TIME
        // ARRANGEMENT "PREDATES BOTH, FROM d95228a0 (2025-06-05)" AND THAT IT WAS "ALREADY A YEAR
        // OLD, NOT A REWORK". THAT IS FALSE, AND THE REWORK IS OURS:
        //   d95228a0 (2025-06-05) introduced the InputProvider MECHANISM only - it did NOT put
        //     getContentLength inside the lambda;
        //   at 8f4c2f29 (2026-04-22), the commit that imported this extension, the call sat OUTSIDE
        //     the lambda - RESOLVE time - which is still upstream's arrangement today
        //     (LuftVerbot/echo-deezer-extension, main, read 2026-10-04);
        //   95e701f2 (2026-05-09, "playback fixes, persistant paused notification, loudness
        //     normalization, README updated") MOVED IT INSIDE - seventeen days after the import, and
        //     seven weeks before the derivation above.
        // HOW THE ERROR HAPPENED, because the shape will recur: the date was checked against 8256ca3b
        // and its parent ONLY - two commits that both sit AFTER the move - and "neither one differs"
        // was read as "nothing ever changed". Verifying a date inside the post-change window cannot
        // detect the change. git log -S will not catch it either: a MOVE within one file leaves the
        // string count unchanged. What found it was reading the file AT the import commit.
        // ⚠️ SO AN AUGUST RECORD DESCRIBING getContentLength AS RUNNING INSIDE
        // RawDataSource.open IS DESCRIBING A REAL REWORK (95e701f2), NOT A YEAR-OLD ARRANGEMENT. The
        // earlier instruction here - "do not re-derive this as 'accurate when written, later
        // overtaken'" - rested on that false premise and is WITHDRAWN. The honest statement is
        // narrower: wrong when written in 8256ca3b, because the move had already happened three weeks
        // earlier. The CONCLUSION is unchanged and is now verified across six commits, not two.
        //
        // ⚠️ THE CONSTANT IS UNAFFECTED AND STAYS AT 25_000. Removing that term does not change
        // what the number has to satisfy: the clientNP arithmetic is the reason it is ~25s rather than
        // ~5s, and the LOAD-BEARING half is the ordering below. Note the arithmetic was never a true
        // ceiling on a resolve anyway - loadStreamableMedia retries twice around up to three
        // media-URL calls, so a pathological resolve far exceeds 25s, which is exactly why the
        // StreamableLoader bound below is the one that must hold.
        //
        // ⚠️ MUST STAY BELOW StreamableLoader's withTimeout(30_000). That ordering is what keeps the
        // widened gate bounded: a hung resolve loses the grace at 25s and the watchdog returns, and even if
        // it did not, the loader throws TimeoutCancellationException at 30s onto the isTimeout error path.
        // Two independent ceilings; raising this above 30s would remove the first and leave only the second.
        private const val RESOLVE_GRACE_MS = 25_000L
        // How long the watchdog defers while a DataSource open() is BLOCKED, as opposed to while a
        // stream RESOLUTION is in flight. Separate constant, separate counter, separate ceiling.
        //
        // ⚠⚠ IT IS NOT RESOLVE_GRACE_MS RAISED, AND IT DELIBERATELY DOES NOT TOUCH IT. That one
        // carries a documented ordering constraint - "MUST STAY BELOW StreamableLoader's
        // withTimeout(30_000) ... raising this above 30s would remove the first and leave only the
        // second" - which is about bounding a hung RESOLVE with two independent ceilings. This arm gates
        // a different quantity whose ceiling is media3's retry budget, so it gets its own number and the
        // documented pairing above stays intact.
        //
        // ⚠⚠ DERIVED FROM MEDIA3's OWN LADDER, WHICH IS THE WHOLE POINT OF THE NUMBER. After the
        // A1 rewrap at RawDataSource.open, a stalled open is retried IN PLACE by media3:
        //   DefaultLoadErrorHandlingPolicy.getRetryDelayMsFor = min((errorCount - 1) * 1000, 5000)
        //   getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA) = DEFAULT_MIN_LOADABLE_RETRY_COUNT = 3
        //   Loader.LoadTask.maybeThrowError throws only once errorCount > that
        // so: 4 attempts x the 10s HEAD fuse, plus 0 + 1 + 2s of backoff = ~43s before the
        // error ever reaches onPlayerError. 50s covers that with margin for the resolve that precedes
        // the first open and for scheduling.
        // [CORRECTED 2026-11-06] The fuse is now normally on the GET's headers, the HEAD being a fallback
        // (AudioStreamProvider.openStreamWithTotal). Same okhttp readTimeout, so the arithmetic stands.
        // ⚠️ THE 10s FUSE IS OKHTTP's readTimeout, NOT getContentLength's withTimeout, since
        // 2026-10-03 - and the distinction matters to this arithmetic even though the NUMBER is the
        // same 10s either way. Ours is now a 30s backstop sitting deliberately ABOVE okhttp's, so that
        // okhttp's stream timeout is the one that fires and its degraded ping evicts a half-open HTTP/2
        // connection from the pool. Full derivation at Utils.getContentLength. If that backstop is ever
        // lowered below ~25s it becomes the fuse again, the eviction stops happening, and this 43s
        // figure changes with it.
        // ⚠️ MEASURED FROM bufferingEpisodeStartMs, NOT from resolveGraceStart. The first
        // version of this arm used the latter and was INERT on a mid-track stall - see the
        // [CORRECTED] block at the arm itself. The two windows gate different clocks as well as
        // different counters, which is the whole reason this is a separate constant.
        // ⚠️ AND IT CANNOT DEFER INDEFINITELY EVEN IF THAT ARITHMETIC CHANGES, because a single
        // open is independently bounded: DeezerApi.createOkHttpClient gives clientNP connect 15s /
        // read 10s / write 15s (no callTimeout, deliberately - the audio body read takes minutes), so
        // connect + read puts okhttp's own ceiling for a HEAD at ~25s.
        // ⚠️ [AMENDED 2026-10-03] THIS READ "getContentLength adds its own withTimeout(10_000)
        // on top", i.e. the ~25s came from min(okhttp, ours). It no longer does: that backstop is now
        // 30_000, ABOVE okhttp's ceiling and deliberately so - see the long note at
        // Utils.getContentLength for why okhttp's readTimeout must be the one that fires (its degraded
        // ping is what evicts a half-open HTTP/2 connection from the pool; a coroutine cancel does not
        // arm it). The ~25s bound is UNCHANGED and now rests on okhttp alone, which is the stronger
        // derivation - it does not depend on a number in another module staying small.
        // ⚠️ THE COST, STATED: a hanging open is now deferred up to 50s rather than 25s before
        // the watchdog acts. That is the price of letting media3 finish its ladder, and the ladder is
        // what turns a 10-15s cell handoff into a resumed track instead of a lost one.
        //
        // SAME VALUE ON PHONE AND IN ANDROID AUTO, and that follows the June 30 AA cold-connect
        // precedent rather than departing from it: that fix made the watchdog RE-ARM without touching
        // the player so the running load survived, with its window derived from clientNP's own timeouts.
        // This arm is the same pattern one layer down, so it takes the same treatment on both transports.
        // [CORRECTED 2026-12-22] THREE CLAIMS ABOVE ARE WRONG OR GONE.
        // "4 attempts x the 10s fuse = ~43s" is a connected server that does not answer. One that cannot be CONNECTED to takes
        // connect 15 s per attempt: 4 x 15 + 3 = 63 s, past this window and past Media3's 60 s detector.
        // "Lets media3 finish its ladder": the ladder now gets OPEN_RETRY_MS, which covers the 10-15 s handoff it was for, then
        // starts again on a fresh link.
        // "50 s before the watchdog acts", and then again after its retry, whose stop() started a new clock: every open hanging
        // meant Media3's detector fired first (Crashlytics 10d0bd1c). It is now the TOTAL for one stall, retry included, and at
        // its end the song is held, not retried or skipped (holdForHungOpen). ⚠️ KEEP IT BELOW PlayerService.createExoplayer's 60 s.
        private const val OPEN_GRACE_MS = 50_000L
        // [2026-12-22] How long the current song's opens may deliver nothing before the watchdog's one retry with a fresh link. One
        // whole attempt at its slowest: okhttp's connect 15 s + read 10 s (DeezerApi.createOkHttpClient).
        private const val OPEN_RETRY_MS = 25_000L
        // How long after an open() FINISHES it still counts as activity for the arm above. Exists only
        // to span media3's inter-attempt backoff, during which openInFlight is correctly 0.
        // Derived, not guessed: DefaultLoadErrorHandlingPolicy.getRetryDelayMsFor is
        // min((errorCount - 1) * 1000, 5000), so NO gap in any ladder can exceed 5s. 6s covers the
        // largest possible one with margin, and stays well under OPEN_GRACE_MS so it cannot extend the
        // overall bound - a ladder that genuinely stops still loses the arm at 50s.
        private const val OPEN_IDLE_SLACK_MS = 6_000L
        // Bounds for enriched skip-cause reporting (safeCause) — keep the Crashlytics non-fatal small and
        // spiral-proof: per-cause detail is capped, and only maxConsecutiveUnavailableSkips (3) causes are
        // ever joined, so lastCauses stays ~a few hundred chars regardless of how nested a message is.
        // 140 -> 200 (2026-08-29). safeCause now also carries probeDetail() on the ERROR path, where it
        // competes with code/ext/cls/http/msg for the budget; .take() truncates from the END, so at 140 a
        // long message lost its tail — and the message is what identifies the fault.
        //
        // 80/200 -> 256/400 (2026-09-01). ⚠️ THE TWO MUST BE RAISED TOGETHER. The message is nested INSIDE
        // the cause: safeCause builds `listOfNotNull(code, ext, cls, detail, http, msg).joinToString(" ")`
        // and then `.take(MAX_CAUSE_LEN)`, so raising MAX_MSG_LEN alone changes nothing — MAX_CAUSE_LEN
        // clips the joined string regardless. That is what made Cached's wrong-item guard unreadable: it
        // reports BOTH ids ("expected X, got Y"), but the reports arrived cut at 80 chars, mid-percent-
        // escape, before ", got" was ever reached — so it read as though only the expected id was logged.
        // Sizing: the guard now elides each id to 95 chars (Cached.idForMessage), giving a message of
        // ~240; MAX_MSG_LEN 256 clears that, and MAX_CAUSE_LEN 400 leaves ~140 for code/ext/cls/detail/
        // http alongside it on the ERROR path. 3 x 400 = 1200 chars for lastCauses.
        // THIS IS A SELF-IMPOSED BUDGET, NOT AN EXTERNAL LIMIT. Verified 2026-08-29: nothing parses these
        // strings, and lastCauses reaches Crashlytics only inside the HealthException MESSAGE — no custom
        // key carries it (the keys are health_report_type / throwing_extension_id / extension_id /
        // player_state / is_playing, all short), so Crashlytics'''s 1024-char CUSTOM KEY limit is not the
        // binding constraint here. The one place the message is reused is report()'''s dedupe signature
        // (simpleName + message); for ConsecutiveSkipException that is Scope.MEMORY_ONLY, i.e. a HashMap
        // key with no length limit, and a longer string does not change the signature CARDINALITY because
        // identical content still produces an identical signature. Safe to move again if needed.
        // Bounds the cause-chain walk in skipFamilyOf. A self-referential or pathologically nested chain
        // must not spin on a per-skip path; 16 is far past anything real (the deepest observed is a
        // PlaybackException -> AppException -> IOException -> ErrnoException at 4).
        private const val MAX_CAUSE_DEPTH = 16
        // [2026-12-09] Deezer's gateway refusal, byte-identical to DeezerApi.callApi's status gate at 403 (the extension's
        // CALL_API_STATUS_403 matches the same text). The message is the contract, not the type: the extension's R8 renames
        // its classes (the Nov 12 note at DeezerExtension's LikedFetchRefused). Change all three or none.
        private const val DEEZER_GATEWAY_403_MESSAGE = "API call failed with status 403"
        private const val MAX_MSG_LEN = 256
        private const val MAX_CAUSE_LEN = 400
        // Extension display names are author-declared and unbounded; cap independently so a long one can't
        // eat the MAX_CAUSE_LEN budget the errorCodeName/type/message actually need.
        private const val MAX_EXT_NAME_LEN = 24
    }

    private val maxRetries = 3
    private val maxSingleItemRetries = 1
    private var currentRetries = 0
    private var last: KClass<*>? = null

    private val maxConsecutiveUnavailableSkips = 3
    private var consecutiveUnavailableSkips = 0

    /**
     * ⚠⚠ NOT A LIMIT - THE POINT AT WHICH WE ASK DEEZER WHETHER IT IS
     * STILL WORKING. Catalogue-dead skips are exempt from [maxConsecutiveUnavailableSkips] (see
     * [isCatalogueDead] for why a removed track is content, not a spiral), but exempt-with-no-limit
     * would have removed the only stop for the case the July 18 breaker was built for: a queue
     * where EVERY track answers "not available" - the relay account hitting its daily cap, say -
     * would skip up to QUEUE_CAP_UPCOMING tracks at up to ~22 Deezer requests each, silently.
     * [CORRECTED 2026-11-07] "Its daily cap" is an example, not a known limit: no daily figure for the relay has a source or
     * a measurement. Any outage or refusal that makes every track answer "not available" is the case this covers.
     * ⚠⚠ A FIXED LIMIT COULD NOT TELL THOSE TWO APART, AND THAT IS WHY IT
     * WAS REPLACED. Whatever number is chosen, a user whose favourites contain a longer run of
     * removed tracks than the limit gets stopped mid-library for no reason - and 100 adjacent dead
     * likes is a perfectly ordinary years-old favourites list. The DISTINCTION is not the count, it
     * is whether anything can play AT ALL, and that is answerable directly:
     * [runCatalogueDeadHealthCheck] re-resolves the last track that actually reached STATE_READY.
     * [CORRECTED 2026-12-21] And opens its stream: a resolve alone proves nothing where the link is built on the phone
     * (see [checkStream]).
     * ⚠️ SO 10 ONLY SETS THE PRICE OF THE ANSWER: one probe per ten dead
     * skips. A hundred adjacent dead likes plays straight through for ten extra requests; a total
     * outage is caught after ten skips, as before.
     * ⚠️ [RE-READ 2026-10-26, AFTER THE BRANCH (b) TOKEN REFRESH] STILL
     * BEHAVES AS INTENDED, AND THE BOUND GOT TIGHTER RATHER THAN LOOSER. An UNMARKED dead track
     * now costs 7 requests per attempt instead of 3 before it throws, because
     * DeezerTrackClient.createStreamableForQuality spends a token refresh and a second ladder at
     * the blank-FALLBACK_ID terminal (the recomputation is at that function). Three things make
     * that safe here:
     *   THE TRIGGER IS UNAFFECTED. The counter advances per SKIP, not per request, so ten dead
     *     tracks still fire the probe at the same point - they are merely more expensive to reach.
     *   THE ARITHMETIC ABOVE WAS A CEILING, NOT A TYPICAL. "~22 Deezer requests each" is the
     *     per-resolve worst case for a track that walks three ladders; an unmarked dead track
     *     actually costs 14 per resolve now (7 per attempt, attempted twice), well under it.
     *   THE WORST REAL POPULATION IS A RESTORED QUEUE. HistoryEntity.resetPlayable strips the
     *     verdict from anything persisted, so a dead run restored from disk is entirely UNMARKED
     *     and every track pays: ten of them is ~140 requests before the probe, against ~60
     *     before. Bounded, one probe, then the stop - but it is the number to look at first if a
     *     cold start on a dead-heavy queue ever reads as slow.
     * [CORRECTED 2026-11-04] These are FLAC counts from before Deezer's relay128 rung. Now ~28 per resolve at the
     * ceiling and 18 for an unmarked dead track (9 per attempt), so ten of them is ~180 requests; 128 users pay 10 per
     * resolve, ~100 for ten. Recomputed at createStreamableForQuality.
     * [CORRECTED 2026-11-04] New ladder order (DeezerTrackClient.afterRung): ~24 per resolve at the ceiling and 14 for an
     * unmarked dead track (7 per attempt) on FLAC, so ten of them is ~140; 128 users unchanged at 10 per resolve.
     * A marked dead track still costs ZERO: MediaItemUtils.droppingUnplayable keeps it out of the
     * queue and StreamableLoader.loadServer throws before any request, so this only applies to the
     * unmarked populations (verdict absent, pipe failed, restored queue, other extensions).
     */
    private val catalogueDeadHealthCheckAt = 10
    private var consecutiveCatalogueDeadSkips = 0

    /**
     * Set only by [runCatalogueDeadHealthCheck] when the probe says nothing can play. The ONLY
     * thing that trips the breaker on catalogue-dead skips, and it is cleared by
     * [resetConsecutiveSkips] - i.e. by any track reaching STATE_READY, which is itself proof the
     * outage is over.
     *
     * ⚠️ THE STOP LANDS ONE SKIP LATE, DELIBERATELY. The probe is
     * suspending and the seven trip sites are not, so [breakerTripped] reads this flag rather than
     * waiting on a request. The skip in flight when the verdict arrives therefore completes, and
     * the stop happens at the next one. One extra skipped track is a better trade than making
     * every trip site await a network call.
     */
    private var deadOutageConfirmed = false
    private var deadHealthCheckJob: Job? = null

    /**
     * The last item that reached STATE_READY in this queue - the probe's subject.
     *
     * ⚠⚠ IT HAS TO BE A TRACK THAT DEMONSTRABLY PLAYED, or the probe
     * cannot tell "Deezer is down" from "this track is also dead". A track that reached READY
     * resolved and decoded moments ago, so a failure to re-resolve it now is environmental with
     * high probability - which is the whole inference the check rests on.
     * ⚠️ null MEANS NOTHING HAS PLAYED IN THIS QUEUE, and the probe then
     * treats the run as an outage: a queue whose FIRST ten tracks are all "not available" has
     * produced no evidence that anything works. Cleared on a queue replace for the same reason.
     * [2026-12-21] Songs that need the network only: null also means nothing has played from a server in this queue. A retry's
     * replaceMediaItem of the current song clears it too (it reports PLAYLIST_CHANGED), so [ServerDown] keeps its own copy.
     */
    private var lastReadyItem: MediaItem? = null

    /**
     * [2026-12-21] The dead-run check found the server down: [item]'s stream could not be opened at [atMs] (elapsedRealtime).
     * While set, a "not available" from the same extension gets the server hold (onPlayerError) instead of a skip. Cleared by
     * [resetConsecutiveSkips], or by a later check that gets an answer.
     */
    private class ServerDown(val item: MediaItem, val atMs: Long)
    private var serverDown: ServerDown? = null
    // The safeCause() of each skip in the current run, oldest→newest, bounded to maxConsecutiveUnavailableSkips.
    // Moves in lockstep with consecutiveUnavailableSkips AND recentSkipFamily below: recordSkip()
    // advances all three, resetConsecutiveSkips() clears all three — they are never mutated apart, so a
    // reported run can never carry a cause, a count or a family from a previous run.
    private val recentSkipCauses = ArrayDeque<String>()

    /**
     * Highest-precedence [SkipFamily] seen in the current run, which picks the HealthException class at
     * the trip. Crashlytics groups on the class, so this is what lets a permanently-mutable family be
     * silenced without silencing the ones being watched.
     *
     * PRECEDENCE, not last-wins: a run of three skips can mix causes, and the enum is ordered so
     * `maxOf` keeps the most decision-relevant one. Internal beats Unavailable beats Network beats Error
     * beats Stall — an app-side guard always surfaces, an explicit refusal beats a transport symptom, and
     * only a genuinely unrecognised throwable keeps the residual name.
     *
     * A FAMILY, NOT A BOOLEAN, and not a scan of recentSkipCauses: deriving it by matching the joined
     * string would reintroduce exactly the message-parsing fragility HealthException's `val` fields exist
     * to remove. Third member of the reset trio — consecutiveUnavailableSkips, recentSkipCauses and this
     * are mutated together or a report carries one run's count with another run's family.
     */
    private var recentSkipFamily = SkipFamily.Stall

    // True once a track has resolved to STATE_READY since the queue was last set fresh (reset below on a
    // PLAYLIST_CHANGED media-item transition). Removed-extension tracks fail during resolution and never
    // reach READY, so this stays false only when the WHOLE queue was unplayable — the sole case where the
    // removed-extension exhaustion message should fire (so a normal session that merely ends on a couple of
    // removed tracks stays silent).
    private var resolvedSinceQueueReplace = false

    // Gates the 5xx "server error" snackbar to once per run of server errors — set on the first skip caused
    // by a 5xx, reset on the next STATE_READY (a track resolved, so the run ended). Keeps a burst of CDN 5xx
    // to a single message instead of one per skipped track.
    private var serverErrorNotified = false


    private var bufferingWatchdog: Job? = null

    /** See [armIdleSettle]. Re-armed on every IDLE transition, so only the latest one decides. */
    private var idleSettleJob: Job? = null

    /**
     * Epoch ms at which the CURRENT buffering episode began, 0 while not buffering. Read ONLY by the
     * watchdog's open-in-flight arm (see OPEN_GRACE_MS).
     *
     * ⚠⚠ IT EXISTS BECAUSE resolveGraceStart IS THE WRONG CLOCK FOR THAT ARM, AND USING IT WAS
     * A BUG CAUGHT BEFORE THE BUILD. resolveGraceStart is rekeyed only when the current mediaId CHANGES
     * (armBufferingWatchdog's `graceMediaId != resolveGraceMediaId` guard) and, per its own field note,
     * "persists across watchdog re-arms of the same item". So on a MID-TRACK stall - which is the
     * dominant measured shape, bytes=1M+ then a 10s timeout - it is already minutes old, the arm's
     * window test is false on the first tick, and the 5s watchdog tears down media3's retry ladder
     * anyway. The arm would have been inert in exactly the case it was written for.
     * ⚠️ WHY NOT "TIME SINCE openInFlight WENT 0 -> >0": that restarts on every attempt of the
     * ladder, so it can never bound the ladder as a whole - which is the one thing OPEN_GRACE_MS is for.
     * The buffering EPISODE spans every attempt and resets when the player actually leaves
     * STATE_BUFFERING, so it bounds the stall rather than one open.
     * ⚠️ STAMPED ONLY WHEN UNSET (0), inside armBufferingWatchdog so every arm site is covered -
     * including onPlayWhenReadyChanged's BUFFERING -> BUFFERING non-event, which produces no state
     * callback at all. The `== 0L` guard is load-bearing: armBufferingWatchdog is ALSO the re-arm, and
     * an unguarded write there would restart the clock every 5s and make the bound unreachable.
     * CLEARED in onPlaybackStateChanged's non-BUFFERING branch, which is the one place that already
     * knows the episode ended (it cancels the watchdog there for the same reason).
     * [CORRECTED 2026-12-22] Two more writers: watchdogRetry puts it back after its own stop(), and armBufferingWatchdog starts it
     * over for another song.
     */
    private var bufferingEpisodeStartMs = 0L

    // [2026-12-22] The bufferingEpisodeStartMs whose fresh-link retry is spent (armBufferingWatchdog, OPEN_RETRY_MS).
    private var freshLinkEpisodeMs = 0L

    // PROBE (2026-10-03, stuck_detail's armAge) - REMOVE WITH THAT FIELD. Epoch ms of the last
    // armBufferingWatchdog call, 0 if it has never been armed. NOT cleared when the watchdog is
    // cancelled, deliberately: the question armAge answers is "when was the watchdog last ARMED", and
    // the case it has to catch is a cancel with no following re-arm - which is exactly the case where
    // clearing on cancel would erase the evidence.
    private var lastWatchdogArmMs = 0L
    // Serializes the involuntary auto-skip coroutine (error-driven skip-to-next). A 403 cascade fires an
    // auto-skip per failed track; without this guard those pause->delay->skip->prepare->play coroutines
    // could stack and over-skip. launchInvoluntarySkip() cancels any prior in-flight skip AND the
    // buffering watchdog (the other skip trigger) so at most one involuntary skip is pending. Cancel only
    // lands at the delay(50) suspension — everything after it is synchronous on Main — so a cancelled
    // coroutine never advanced, hence no over-skip and no dropped skip (the latest trigger always skips).
    private var involuntarySkipJob: Job? = null
    private fun launchInvoluntarySkip(body: suspend CoroutineScope.() -> Unit) {
        bufferingWatchdog?.cancel(); bufferingWatchdog = null
        involuntarySkipJob?.cancel()
        involuntarySkipJob = scope.launch(Dispatchers.Main, block = body)
    }
    // Resolve grace timer, keyed to the CURRENT ITEM: restarts when the current mediaId changes (a new
    // buffering episode) and persists across watchdog re-arms of the same item. Was named for cold start,
    // but it was never cold-specific — the rekey is on mediaId change, so it has always measured per item.
    // That is what lets the 2026-09-04 widening cover the advance path with no change to this timer.
    //
    // Keyed by mediaId rather than reset via player callbacks, so it survives the onMediaItemTransition /
    // PLAYLIST_CHANGED events that fire as part of the cold-restore setMediaItems. That June 30 reasoning
    // is about not resetting FROM CALLBACKS and is untouched by the widening.
    //
    // ⚠️ THE ONE REAL COST OF WIDENING, recorded so it is not rediscovered as a new fault:
    // activeLoadCount (PlayerState) is a GLOBAL counter incremented per prepareSourceInternal, not per
    // item. So an unrelated concurrent resolve can suppress the watchdog for a genuinely stuck CURRENT
    // item. Bounded at RESOLVE_GRACE_MS by the window, and the window restarts per item, so it cannot
    // compound across tracks. The counter's global nature was understood when the gate was built — the
    // guarantee has always been "activeLoadCount reaches zero, or the cap expires", which is the same
    // reasoning the report branch relies on ("loads=1+ can ONLY happen after RESOLVE_GRACE_MS elapsed").
    //
    // [CORRECTED 2026-12-04] Arm one now reads the current song's own count (PlayerState.resolvesFor), so an unrelated
    // concurrent resolve no longer suppresses it; this cost and the paragraph below describe the code before that.
    // HOW NARROW THAT IS, in this app specifically: nothing prefetches. PreloadConfiguration was scoped on
    // Aug 1, found to be buffering-only, and never shipped — there is no call to it in the tree. The only
    // producer of a concurrent resolve is ExoPlayer preparing the NEXT period ahead of a transition, and it
    // does that off the current period's buffered position — so an item that has buffered nothing never
    // gets a neighbour prepared, and the `loaded=true buf=0` CDN stall still trips at 5s with loads=0.
    // The suppressible case therefore needs a coincidence: the current item buffers some, then stalls
    // mid-stream, WHILE the next item's resolve is slow. Narrow, but not theoretical — do not delete this
    // note on the grounds that it cannot happen.
    // [CORRECTED 2026-12-04] Not "buffering-only": the Aug 3 probe (PRELOAD-DEPTH-DIAG) showed the preload resolves the
    // next item ahead (URL ready) but does not buffer it. Still never shipped; the rest of this note is unchanged.
    // [CORRECTED 2026-12-04, later] Shipped: NextItemPreload resolves the next song, resolve-only, from the current
    // song's first READY (GitHub #5; the Aug 1-3 history is at its class note). So "nothing prefetches" and "never gets a
    // neighbour prepared" no longer hold; arm one's switch to the per-song count is what keeps the watchdog as it was.
    private var resolveGraceStart = 0L
    private var resolveGraceMediaId: String? = null
    private var retriedMediaId: String? = null
    private var retriedWatchdogCount = 0
    private val maxWatchdogRetries = 1
    // [2026-12-18] The 401/403 fresh-link retry's own budget (onPlayerError's is401 branch): the song, and the times of its
    // retries inside the window. Main thread only, like retriedMediaId.
    private var authRetryMediaId: String? = null
    private val authRetryTimes = ArrayDeque<Long>()
    // Item of the PREVIOUS watchdog skip in the current breaker run - the only thing that can tell three
    // trips on three tracks from three trips on ONE. Cleared in resetConsecutiveSkips() so it moves in
    // lockstep with recentSkipCauses and never compares across runs. NOT foldable into retriedMediaId:
    // that one is cleared at the top of this same branch (it scopes the per-track RETRY, not the run).
    private var lastWatchdogSkipMediaId: String? = null

    // PROBE (2026-08-29) - the two faults the 1059 captures separated, neither of which the existing
    // detail fields can see. REMOVE WITH THE PROBE.
    //
    // FAULT 1, the advance that was never queued. MediaPeriodQueue.shouldLoadNextMediaPeriod():209-215 is
    //   loading == null || (!loading.info.isFinal && loading.isFullyBuffered()
    //                       && loading.info.durationUs != C.TIME_UNSET && length < MAX_BUFFER_AHEAD)
    // There is NO LoadControl term and NO allocator term in it - which is what refuted the allocator
    // hypothesis before it cost a build. A track played for 131 seconds and emitted no prepareSourceInternal
    // for the next item at all, so that gate was shut for the whole track. Of its two candidate terms,
    // durationUs == C.TIME_UNSET is the one a stream property could explain. `dur` reads it.
    //
    // FAULT 2, the forced retry that never started. queue.clear() nulls `loading`, so after player.stop()
    // the gate reopens via the first branch and a holder IS enqueued and prepared - yet nine createPeriod
    // calls produced zero opens. `opens` is the observable that separates this from fault 1.
    //
    // `mime` tests whether fault 1 is per-stream: FLAC carries total samples in STREAMINFO so duration is
    // always known, while MP3 without a Xing/VBRI header needs a content length to divide. If failures are
    // MP3 and successes are FLAC, the duration hypothesis holds; if both containers appear on both sides it
    // is refuted, and `opens` still answers fault 2. media3-authored, never extension text - no scrubbing.
    //
    // Sampled at STATE_READY, NOT at the watchdog tick: by the tick the player has been stopped and
    // re-prepared repeatedly and the reading describes the wreckage, not the state that shut the gate.
    private var lastReadyDurationKnown: Boolean? = null
    private var bytesReadAtItemStart = 0L
    private var openCountAtItemStart = 0
    // TRACER (2026-10-03, relSkip) - baseline for the per-item delta. REMOVE WITH THAT FIELD.
    private var relSkipAtItemStart = 0

    // The three probe fields rendered for a detail string. ONE helper, called from EVERY recordSkip site,
    // because the fields were originally built inline in the buffering watchdog and therefore reported on
    // the watchdog/breaker path ONLY. The error path has six recordSkip sites of its own (404, socket,
    // network, the missing-file/401/malformed/timeout family, maxRetries, per-item retries) and every one
    // of them passed detail = null, so a stall that surfaced through onPlayerError carried no probe data at
    // all - the instrument was blind on exactly the path a StuckPlayerDetector report takes.
    // Cheap and side-effect free: three field reads and an AtomicInteger get. REMOVE WITH THE PROBE.
    /**
     * What was true when media3's StuckPlayerDetector gave up. Read alongside probeDetail's fields, which
     * are appended verbatim.
     *
     * ⚠⚠ [2026-09-16] FIRST POPULATED REPORT. THE FINDING IS A CONTRADICTION INSIDE THE
     * FIELD SET, AND IT LEADS BECAUSE EVERYTHING ELSE BELOW IS NOW SETTLED CONTEXT FOR IT:
     *   type=buffering-no-progress to=60000 wd=live pwr=true state=1 items=3132 next=yes
     *   bufAhead=0 totalBuf=0 loads=1 graceAge=101900 wdRetries=0 errRetries=0
     *   dur=? opens=0 bytes=0
     * READ: RESOLVE_GRACE_MS is 25_000, so at graceAge=101900 the resolve-in-flight suppression
     * gate at armBufferingWatchdog (`activeLoadCount() > 0 && graceAge < RESOLVE_GRACE_MS`) was
     * FALSE. The body should have fallen through to the retry branch, which sets
     * retriedWatchdogCount = 1. With BUFFERING_WATCHDOG_MS at 5_000 and 102s of grace age that
     * should have happened about fifteen times over. wdRetries=0 says it never happened ONCE.
     * Two candidates, NEITHER SEPARABLE FROM THIS FIELD SET:
     *   (a) A PLAYLIST_CHANGED DURING THE STALL. READ: onTimelineChanged resets retriedMediaId and
     *       retriedWatchdogCount to 0 on TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED and cancels the
     *       watchdog, WHILE resolveGraceStart keeps running - it is rekeyed on the current mediaId
     *       CHANGING, not on the timeline. That asymmetry produces exactly wdRetries=0 beside a
     *       large graceAge. INFERRED: that it actually fired here. items=3132 makes a queue rebuild
     *       plausible and nothing in the field set records one.
     *   (b) THE BODY WAS STARVED - the watchdog's `withContext(Dispatchers.Main)` never ran, so the
     *       Job stayed active (wd=live) with its body unexecuted. WEAKENED BUT NOT KILLED: the
     *       detector itself fires on the main looper and did fire, so the thread was alive.
     * WHAT WOULD SEPARATE THEM: a PLAYLIST_CHANGED count, or the age of the last watchdog arm.
     * Neither exists yet - do not add both blind, pick after reading loadAge on the next report.
     *
     * ⚠⚠ [2026-10-03] SECOND POPULATED REPORT (build 1113, Deezer, phone, NOT Android Auto):
     *   type=buffering-no-progress to=60000 wd=live pwr=true state=1 items=64 next=yes
     *   bufAhead=0 totalBuf=0 loads=1 loadAge=98829 graceAge=98817 wdRetries=0 errRetries=0
     *   dur=? opens=0 bytes=0
     * The contradiction above REPRODUCED - wd=live, loads=1, wdRetries=0 beside a ~99s graceAge - on a
     * 64-item queue rather than a 3132-item one, which weakens (a)'s "items=3132 makes a queue rebuild
     * plausible" supporting detail without touching (a) itself.
     *
     * ⚠⚠ loadAge ANSWERED ITS OWN QUESTION AND NOT THIS ONE. It settled where the job sits -
     * see the [CORRECTED] block at its own prediction table below, because the answer REFUTES the
     * prediction that was written there. It did NOT separate (a) from (b): loadAge and graceAge agree
     * to 12ms because both are stamped at the same edge (the 0 -> 1 of activeLoadCount, and the mediaId
     * rekey of a first buffering episode), so their agreement says only that the load episode never
     * ended - which is true under either candidate.
     * ⚠️ ONE NARROWING, MARKED AS INFERENCE because it was reasoned from the two field values
     * and not observed: wd reads bufferingWatchdog?.isActive, and (a)'s PLAYLIST_CHANGED branch CANCELS
     * the watchdog - a cancelled Job is not active. So wd=live means that if (a) fired, a NEW watchdog
     * was armed after it and then ALSO failed to run its body, which is (b)'s behaviour. (a) alone does
     * not reach wd=live; it needs (b) on top. That is a reason to measure (b) first, not a refutation.
     *
     * ⚠⚠ armAge [2026-10-03] IS THE DISCRIMINATOR, AND IT IS THE ONLY FIELD ADDED - the
     * PLAYLIST_CHANGED count is deliberately still absent, per the "do not add both blind" line above.
     * Age in ms of the last armBufferingWatchdog call, -1 if it was never armed. Data only; nothing
     * about the watchdog's behaviour changed with it.
     * STATED BEFORE THE FIRST READING, and every outcome moves the question:
     *   armAge <= ~5000 (BUFFERING_WATCHDOG_MS)  -> THE WATCHDOG IS BEING RE-ARMED AND ITS BODY IS NOT
     *       RUNNING. Candidate (b). Re-arming that recently, ~99s in, can only come from the arm sites
     *       firing repeatedly, so the fault is downstream of arming: read the delay -> withContext(Main)
     *       hop, not the reset logic.
     *   armAge ~= graceAge (one arm, at the start)  -> IT WAS ARMED ONCE AND NEVER AGAIN, so something
     *       cancelled or outlived it with no re-arm. Candidate (a) territory, AND the point at which the
     *       PLAYLIST_CHANGED count becomes worth adding - note this outcome does NOT by itself name
     *       PLAYLIST_CHANGED, since launchInvoluntarySkip also cancels the watchdog.
     *   armAge between the two (seconds to tens of seconds, not ~5s, not ~graceAge)  -> arming STOPPED
     *       part-way through the stall. Neither candidate as written predicts that; the interval itself
     *       becomes the lead, since whatever last happened at that moment is what stopped the re-arms.
     *   armAge = -1  -> IT WAS NEVER ARMED AT ALL, which falsifies BOTH candidates and the wd=live
     *       reading with them (a live job with no arm is impossible as written). Suspect the field set
     *       before the model in that case.
     * ⚠️ armAge CANNOT COME OUT INCONSISTENT WITH wd BY CONSTRUCTION, which is what makes it a
     * discriminator rather than a second symptom: the stamp is unconditional and sits ahead of every
     * decision in armBufferingWatchdog, so it reports the arm ATTEMPT, while wd reports the resulting
     * job's fate. REMOVAL CONDITION, named so it is checkable: armAge goes when one report has come
     * back carrying it AND (a)/(b) are separated - not merely when the wedge stops being seen.
     *
     * ⚠️ AND state=1 (STATE_IDLE) IS NOT A CLUE - DO NOT SPEND A ROUND ON IT. Any playback
     * error transitions ExoPlayer to STATE_IDLE and StuckPlayerException arrives through the error
     * path, so the state has already moved by the time this samples. pwr=true also means
     * ShufflePlayer.getPlaybackState's fake-READY masking (IDLE && items>0 && !playWhenReady) did
     * not apply, so this is the real state. (The error -> IDLE transition is INFERRED from media3's
     * documented behaviour, not re-read from ExoPlayerImpl for this report.)
     *
     * ⚠️ THE 60s THRESHOLD AND graceAge=102s ARE NOT IN CONFLICT, and the reconciliation an
     * older record asked for is DONE, NOT OPEN: PlayerService sets
     * setStuckBufferingDetectionTimeoutMs(60_000) with the reasoning at that call site - 60s was
     * chosen to clear BOTH RESOLVE_GRACE_MS (25_000) and StreamableLoader's withTimeout(30_000), so
     * a 30s threshold would race two error paths onto one item. The two numbers measure DIFFERENT
     * THINGS FROM DIFFERENT ORIGINS: graceAge is time-since-this-item-became-current, while the
     * detector counts time-since-buffered-position-last-changed AND RESTARTS ITS CLOCK on any change
     * of period uid or buffered position. An item can be current for 102s and have last progressed
     * 60s ago. Anything that still reads "600s -> ~30s proposed, not built" is stale.
     *
     * ⚠️ STATE THE EXPECTED VALUES BEFORE READING THE FIRST REPORT, or the numbers are data rather than
     * evidence. The question this exists to settle is WHY OUR OWN 5s WATCHDOG DID NOT ACT — both
     * 2026-09-05 reports were 600s of unchanged buffered position, and BUFFERING_WATCHDOG_MS is 5_000,
     * so a live watchdog would have retried twice and skipped or paused inside ~15s. Three outcomes,
     * each falsifying the others:
     *   wd=null pwr=true   -> NO WATCHDOG WAS ARMED while the detector's own preconditions held. The
     *                         fault is in ARMING: an arm site never fired, or the job was cancelled with
     *                         no following state transition to re-arm it (the BUFFERING -> BUFFERING
     *                         non-event described at onPlayWhenReadyChanged). This is the predicted case.
     *   wd=live pwr=true   -> the watchdog WAS running and did not fix it. Arming is fine; the fault is
     *                         inside the watchdog body — most likely the resolve-in-flight re-arm at
     *                         armBufferingWatchdog, in which case loads>0 will corroborate.
     *                         ⚠⚠ THIS BRANCH WAS SELECTED [2026-09-16], WITH ITS OWN STATED
     *                         CORROBORATION: wd=live AND loads=1. The prediction above was written
     *                         before any report existed and picked both the branch and its secondary
     *                         signal, so read it as settled rather than as an open question.
     *                         WHAT IT RULES OUT: (i) ARMING - no arm site failed, and the
     *                         BUFFERING -> BUFFERING non-event at onPlayWhenReadyChanged is not the
     *                         mechanism; (ii) THE END-OF-QUEUE BRANCH, twice over - next=yes and
     *                         items=3132, where BOTH September reports had one-item timelines;
     *                         (iii) the model itself - pwr=true, so the "impossible" branch did not
     *                         appear. The live fault is in the BODY; see the contradiction at the
     *                         top of this block for where it now sits.
     *   pwr=false          -> IMPOSSIBLE as written, and its appearance falsifies the model rather than
     *                         the code: StuckBufferingDetector.update (media3 1.11.0) requires
     *                         playWhenReady before it will count at all. Seeing it means the flag changed
     *                         between the detector's last sample and this line.
     * `next` is the other half of the pair: both reports had a ONE-ITEM timeline, and next=no is the
     * input that makes the watchdog's end-of-queue branch reachable. next=yes with wd=null would rule
     * that branch out entirely.
     *
     * ⚠⚠ loadAge - ADDED 2026-09-16 BECAUSE `loads` ALONE CANNOT DECIDE ANYTHING. loads=1
     * says a resolve is outstanding and says NOTHING about how long, so it is equally consistent with
     * "the loader's withTimeout(30_000) has not had a chance yet" and "the timeout should have fired
     * and did not" - OPPOSITE CONCLUSIONS FROM THE SAME OUTPUT, which is what stopped the first
     * populated report from being decisive. loadAge is ms since PlayerState.loadEpisodeStartMs, the
     * 0 -> 1 edge of activeLoadCount, and -1 when nothing is outstanding.
     * STATED BEFORE THE FIRST READING, so the next report is evidence rather than data:
     *   loadAge=-1 with loads=0    -> nothing outstanding; the stall is NOT in resolution and the
     *                                 whole resolve line is the wrong place to look.
     *   loadAge < 30000            -> A LATE-STARTED LOAD. The timeout is FINE and simply has not
     *                                 expired; the fault is that a new resolve began this late into
     *                                 the stall, which points back at the watchdog contradiction
     *                                 above rather than at StreamableLoader.
     *   loadAge > 30000            -> THE TIMEOUT DID NOT FIRE, AND THAT IS A DEFECT IN OUR CODE.
     *                                 withTimeout is COOPERATIVE - it throws only at a suspension
     *                                 point - so a resolve blocking without one holds past 30s with
     *                                 the cancellation pending. Note the count itself already proves
     *                                 the timeout had not fired at sample time: StreamableMediaSource
     *                                 wraps the call in runCatching, which catches Throwable
     *                                 including TimeoutCancellationException, and its finally
     *                                 decrements - so loads could not still read 1 afterwards.
     *   loadAge > 60000            -> the same defect, and it alone explains the whole stall.
     *
     * ⚠⚠ [CORRECTED 2026-10-03] THE TWO BULLETS DIRECTLY ABOVE ARE WRONG, and the report that
     * refuted them is the 2026-10-03 one at the top of this block: loadAge=98829, i.e. past both
     * thresholds. THE CLAIM WAS: loadAge past 30s means StreamableLoader's withTimeout(30_000) failed to
     * fire and the fault is in our timeout. WHAT REPLACED IT: loadAge CAN exceed 30s with the timeout
     * working perfectly, because THE COUNTER SPANS THE WHOLE loadJob WHILE THE TIMEOUT BOUNDS ONLY
     * loader.load. Read from StreamableMediaSource.prepareSourceInternal: activeLoadCount is incremented
     * at the top of the launch and decremented in that launch's finally, and between loader.load
     * RETURNING and that finally sit several steps the 30s ceiling never covered -
     * state.serverChanged.emit, source-factory creation, changeFlow.emit, and the handler.post that
     * calls prepareChildSource. A job parked anywhere in that tail reads loadAge=99s with the timeout
     * entirely intact.
     * ⚠️ WHY THE OLD BULLET'S SUB-ARGUMENT DID NOT CATCH THIS, since it looks airtight and is
     * worth keeping for what it does prove: "runCatching catches TimeoutCancellationException and the
     * finally decrements, so loads could not still read 1" is CORRECT, and it proves only that the
     * timeout had not THROWN. It silently assumed the throw was still possible - that the job was still
     * inside the timed call. Once loader.load has returned there is nothing left to throw, and both
     * "the timeout never fired" and "the timeout was never needed" produce loads=1 with a large
     * loadAge. Same shape as the `loads` defect this field was added to fix, one level further in.
     * ⚠⚠ SO THE SEPTEMBER FRAMING THAT BOUNDED THIS WEDGE TO MEDIA3's CONTROLLER -> SESSION
     * DISPATCH IS NOT ESTABLISHED, AND NEITHER IS "a defect in StreamableLoader". The park is inside
     * OUR coroutine, PAST our own timeout, in code we own. Do not spend a round re-reading the loader's
     * timeout or media3's dispatch on the strength of a large loadAge.
     * ⚠️ WHERE IT NARROWS TO, as inference from the existing fields rather than from a new
     * reading: opens=0 bytes=0 means no DataSource was ever opened, which puts the park BEFORE
     * prepareChildSource and leaves the two emits and the factory creation. changeFlow is
     * PlayerService.mediaChangeFlow, a MutableSharedFlow with no replay and no extraBufferCapacity -
     * default SUSPEND - whose single collector runs on Dispatchers.Main, so it is a genuine indefinite
     * suspension point; state.serverChanged has replay = 1 and so suspends only against a subscriber
     * that has not consumed. NOT DEMONSTRATED, and the hole is stated rather than papered over: with
     * ZERO subscribers a SharedFlow emit returns immediately, and a wedged main looper would have
     * stopped the detector firing - and it fired. An emit park therefore needs a collector that is
     * subscribed yet not consuming, which THIS FIELD SET CANNOT SHOW. It is the next thing to
     * instrument, not the next thing to fix.
     * loadAge dates the EPISODE, not one load - see PlayerState.loadEpisodeStartMs for why, and for
     * the over-reporting direction that choice deliberately accepts.
     *
     * Raw numbers are fine here — this string feeds a Crashlytics key, not report()'s dedupe signature.
     */
    private fun stuckDetail(e: StuckPlayerException): String {
        val type = when (e.stuckType) {
            StuckPlayerException.STUCK_BUFFERING_NOT_LOADING -> "buffering-not-loading"
            StuckPlayerException.STUCK_BUFFERING_NO_PROGRESS -> "buffering-no-progress"
            StuckPlayerException.STUCK_PLAYING_NO_PROGRESS -> "playing-no-progress"
            StuckPlayerException.STUCK_PLAYING_NOT_ENDING -> "playing-not-ending"
            StuckPlayerException.STUCK_SUPPRESSED -> "suppressed"
            else -> "unknown(${e.stuckType})"
        }
        val graceAge = System.currentTimeMillis() - resolveGraceStart
        // PROBE - see lastWatchdogArmMs and the armAge block above. A local rather than an inline
        // template, matching graceAge directly above it.
        val armAge = if (lastWatchdogArmMs == 0L) -1L else System.currentTimeMillis() - lastWatchdogArmMs
        return "type=$type to=${e.timeoutMs} " +
            // wd is THE field. Everything else is context for whichever branch it selects.
            "wd=${if (bufferingWatchdog?.isActive == true) "live" else "null"} " +
            "pwr=${player.playWhenReady} state=${player.playbackState} " +
            "items=${player.mediaItemCount} next=${if (player.hasNextMediaItem()) "yes" else "no"} " +
            "bufAhead=${player.bufferedPosition - player.currentPosition} " +
            "totalBuf=${player.totalBufferedDuration} loads=${activeLoadCount()} " +
            "loadAge=${loadEpisodeStartMs().let { if (it == 0L) -1L else System.currentTimeMillis() - it }} " +
            "graceAge=$graceAge armAge=$armAge " +
            "wdRetries=$retriedWatchdogCount errRetries=$currentRetries " +
            probeDetail()
    }

    private fun probeDetail(): String {
        // [2026-12-17] Per song: resolveGraceMediaId is the song the baselines were taken for (armBufferingWatchdog).
        val countsId = resolveGraceMediaId
        val opens = ((countsId?.let { StreamableDataSource.openCountFor(it) } ?: 0) - openCountAtItemStart)
            .coerceAtLeast(0)
        val dur = when (lastReadyDurationKnown) {
            true -> "set"
            false -> "unset"
            null -> "?"
        }
        // Bucketed, not absolute: the question is "did bytes arrive", not how many, and a raw count would
        // be a continuous value in a string that feeds report()'s dedupe signature - the trap the whole
        // field set is built to avoid. Thresholds chosen against what the fault actually needs: an audio
        // extractor declares its tracks from a few KB of header, so 64k already exceeds anything
        // preparation could be waiting on, and 1M+ with nothing prepared is unambiguous.
        //   0     -> the source opened and delivered nothing: the connection is the fault
        //   <64k  -> trickling: too little to prepare, consistent with a dying connection
        //   <1M   -> substantial delivery; not a connection problem
        //   1M+   -> plenty arrived and the player still never prepared: the fault is downstream of
        //            delivery, in the extractor/prepare path (see StreamableDataSource.bytesRead)
        // Deliberately NOT expressed as a fraction of the source length: that would need the length
        // threaded out of open(), and the discrimination being asked for does not need it - a megabyte
        // with nothing prepared already settles it.
        val delta = ((countsId?.let { StreamableDataSource.bytesReadFor(it) } ?: 0L) - bytesReadAtItemStart)
            .coerceAtLeast(0L)
        val bytes = when {
            delta == 0L -> "0"
            delta < 64 * 1024 -> "<64k"
            delta < 1024 * 1024 -> "<1M"
            else -> "1M+"
        }
        // TRACER (2026-10-03). A BOOLEAN, NOT A COUNT, for the cardinality reason spelled out in
        // armBufferingWatchdog: lastCauses is part of HealthMonitor.report's dedupe signature, so a raw
        // number here would give every trip a unique signature and defeat the 10-minute cooldown. It is
        // also stable for the duration of an episode, which is the test that note actually asks for.
        // WHAT yes MEANS: StreamableMediaSource's posted prepareChildSource found `released` true and
        // returned, so the load completed, `error` stayed null, and NO child source was ever registered -
        // the candidate mechanism for the loaded=true/loads=0/opens=0/bytes=0 stall. See
        // PlayerState.releasedPrepareSkips for why nothing throws in that state.
        // Rides in probeDetail rather than in the watchdog's own fields so it reaches EVERY recordSkip
        // site and stuck_detail at once - no new Crashlytics key (the budget was 63 of 64; 58 since
        // 2026-12-23, see CrashKeys.sampleHeap).
        val relSkip = (releasedPrepareSkips() - relSkipAtItemStart).coerceAtLeast(0)
        return "dur=$dur opens=${if (opens > 1) "2+" else "$opens"} bytes=$bytes " +
            "relSkip=${if (relSkip > 0) "yes" else "no"}"
    }
    private var retried404MediaId: String? = null
    private var retriedSocketMediaId: String? = null
    // Retry BUDGET for the network-down branch, not a per-track latch. It was a single mediaId compared
    // only against the current one, which cannot bound retries ACROSS tracks: alternating A -> B -> A the
    // id never matches the previous, so every track retried every time it came round and the hold was
    // never reached. STATE_READY is the only reset (see the block that clears retried404/retriedSocket),
    // and while the network is down STATE_READY never fires - so the old form was an unbounded retry
    // storm for exactly as long as the outage lasted. A counter bounds the outage, not the track.
    private var networkRetryCount = 0
    private val maxNetworkRetries = 2

    // Chain-walk, NOT rootCause. `rootCause` (Serializer.kt:35) is the DEEPEST node, and Android's real
    // network chains bottom out in PLATFORM types: UnknownHostException -> android.system.GaiException,
    // and ConnectException -> android.system.ErrnoException. So `rootCause is UnknownHostException` and
    // `rootCause is SocketException` were BOTH always false, and the DNS-hold and socket-retry branches
    // in onPlayerError have never fired since they were written. Build 1037 proved it: the recorded skip
    // causes read "GaiException android_getaddrinfo failed: EAI_NODATA" and "ErrnoException isConnected
    // failed: ECONNREFUSED" — exactly the nodes rootCause resolves to.
    // ⚠️ PATTERN: never type-check a wrapped exception against a non-chain-walking accessor.
    // Moved to file level (bottom of this file) 2026-09-11 so PlayerRadio's YTM throw-bridge can classify
    // an exception that toAppException has wrapped, instead of a second copy of the same three lines.

    // The ONLY way to advance the breaker: increments the counter and records this skip's cause together,
    // so they cannot drift. Called at every skip site; never at the exempt (5xx / removed-extension) sites,
    // which do not skip. cause == null for the buffering watchdog (a stuck resolve, no error object).
    /**
     * ⚠⚠ A TRACK THE CATALOGUE NO LONGER HAS IS CONTENT, NOT A SPIRAL, AND IT
     * MUST NOT COUNT TOWARD THE BREAKER. [consecutiveUnavailableSkips] exists to stop REPEATING
     * SOMETHING HARMFUL - a rate-limit, a dead token, a CDN storm - where carrying on makes it
     * worse. A removed track is a fact about the library: Deezer favourites accumulate for years
     * and dead entries CLUSTER (one delisted album = several adjacent dead likes), so three in a
     * row in a 2000-track liked list is ordinary. Counting them turned a normal library into
     * "couldn't play this track" and a STOP - observed on a 1147 AA capture after What I Say, Viva
     * Las Vegas and There's Gold, outcome=stop.
     * ⚠️ SAME ARGUMENT, SAME SHAPE, AS THE HTTP 5xx EXEMPTION one screen
     * down: "a CDN wobble can't trip the circuit breaker and halt an otherwise-good queue",
     * bounded instead by end-of-queue. A fully-dead queue now skips monotonically to the end and
     * stops there - no loop, no spin.
     * ⚠⚠ NARROWER THAN SkipFamily.Unavailable, DELIBERATELY. That family also
     * holds ExtensionNotFoundException (a ROUTING failure - stopping is right), HTTP 4xx and the
     * IO error codes (a 403 storm or an auth failure is exactly the spiral the breaker is for).
     * Only the extension's own "this content is not available" verdict is exempt:
     * MediaUnavailableException and TrackUnavailableException, matched down the cause chain because
     * ExtensionUtils.get wraps them in AppException.
     * ⚠️ THE CAUSE AND THE FAMILY ARE STILL RECORDED, so a MIXED run that
     * trips on something else still names the dead tracks in its report. What is NOT added here is
     * a user-facing once-per-run message (the 5xx path has one): the skips are already visible as
     * tracks going past, and a new string is a separate decision.
     */
    private fun isCatalogueDead(cause: Throwable?): Boolean {
        if (cause == null) return false
        return generateSequence(cause) { it.cause }.take(MAX_CAUSE_DEPTH).any {
            it is MediaUnavailableException || it is TrackUnavailableException
        }
    }

    private fun recordSkip(
        cause: Throwable?, playbackError: PlaybackException? = null, detail: String? = null
    ) {
        if (isCatalogueDead(cause)) {
            consecutiveCatalogueDeadSkips++
            // One probe in flight at a time, re-armed on every tenth dead skip because the previous
            // one zeroed the counter. See [catalogueDeadHealthCheckAt].
            if (consecutiveCatalogueDeadSkips >= catalogueDeadHealthCheckAt &&
                deadHealthCheckJob == null
            ) deadHealthCheckJob = scope.launch(Dispatchers.Main) { runCatalogueDeadHealthCheck() }
        } else consecutiveUnavailableSkips++
        recentSkipCauses.addLast(safeCause(cause, playbackError, detail))
        // maxOf, so the most decision-relevant cause in a mixed run survives — see recentSkipFamily.
        recentSkipFamily = maxOf(recentSkipFamily, skipFamilyOf(cause, playbackError))
        if (recentSkipCauses.size > maxConsecutiveUnavailableSkips) recentSkipCauses.removeFirst()
    }

    /**
     * Either breaker, so every trip site asks one question.
     *
     * ⚠️ SEVEN CALL SITES, AND THEY ALL HAD THE SAME `>=` SPELLED OUT.
     * Collapsing them is what makes the catalogue-dead limit effective everywhere rather than at
     * whichever site someone remembered to update - the two counters advance on disjoint skips
     * (see [recordSkip]), so a run of either kind reaches its own limit independently.
     */
    /**
     * "Is Deezer answering at all?" - one request, asked when a run of catalogue-dead skips
     * reaches [catalogueDeadHealthCheckAt].
     *
     * ⚠⚠ IT RE-RESOLVES THE STREAMABLE OF [lastReadyItem], NOT THE TRACK.
     * loadStreamableMedia on the server streamable that already played is the smallest question
     * that distinguishes the two cases: for Deezer it is the relay's get_url call. It does NOT
     * reload the track record, so no gateway call and no token refresh is involved.
     * ⚠️ COST: one request on success. On FAILURE it can cost more - the
     * extension's own quality ladder runs inside loadStreamableMedia, so a hard outage pays that
     * track's full ladder once (worst case ~11 requests for Deezer, per the note at
     * createStreamableForQuality) before the verdict. That is paid ONCE per outage, against the
     * 2000-track runaway it replaces.
     * ⚠️ SUCCESS → NO LIMIT. The counter is zeroed and skipping
     * continues, so a hundred adjacent dead likes play straight through at one probe per ten.
     * ⚠️ OFFLINE IT TRIPS, AND THAT IS CORRECT. The probe fails with a
     * network error, which is indistinguishable from an outage from here and has the same
     * consequence for the user: nothing can play. Note the path is rarely reached offline anyway -
     * an offline failure is the Network family, which is NOT exempt and trips the 3-skip breaker
     * first; reaching this code needs genuinely cached "not available" verdicts.
     * ⚠️ CancellationException IS NOT SWALLOWED: getIf routes through
     * ExtensionUtils.get, whose runCatching captures it into the Result - so a cancelled probe
     * reads as a failure and would trip. It is launched on the service scope, which is cancelled
     * only at teardown, where tripping no longer matters.
     * [CORRECTED 2026-12-21] Three of the notes above have changed:
     *   SUCCESS was the resolve alone. An extension that builds its stream link on the phone "succeeded" with its server down, so
     *     the player skipped through the whole queue in silence, with no report. Success is now the stream's first bytes
     *     ([checkStream]): one small request more. Deezer, read from source: 2 requests at 320 or FLAC (the relay's get_url, then
     *     the CDN range), 2 at 128 (3 when the track token has expired), one more if the CDN leaves out the file's size, plus any
     *     rung the song fails first.
     *   A NETWORK ERROR OR 5xx no longer trips: it hands over to the server hold ([ServerDown], [holdDeadRun]). Offline, the
     *     next error takes the offline hold first. Only a refusal, or nothing to ask, still trips.
     *   A CANCELLED CHECK did reach the verdict: [resetConsecutiveSkips] cancels it when a song plays, and it then still set
     *     deadOutageConfirmed, so the next dead song stopped playback. checkStream now ends there.
     * ⚠️ Skipping goes on while the check runs, as before. With a server that does not answer that is a connect timeout (8 s),
     * STREAM_CHECK_BUDGET_MS at most; the first dead song after the verdict is held.
     */
    private suspend fun runCatalogueDeadHealthCheck() {
        val item = lastReadyItem
        val result = if (item == null) StreamCheck.Refused else checkStream(item)
        deadHealthCheckJob = null
        // A cast began meanwhile: no verdict for a parked player. The count stands, so a later dead skip asks again.
        if (CastState.isCasting) return
        when (result) {
            StreamCheck.Answered -> consecutiveCatalogueDeadSkips = 0
            StreamCheck.Refused -> deadOutageConfirmed = true
            StreamCheck.Unreachable -> if (item != null) {
                consecutiveCatalogueDeadSkips = 0
                serverDown = ServerDown(item, SystemClock.elapsedRealtime())
            }
        }
    }

    private enum class StreamCheck { Answered, Unreachable, Refused }

    // Below the cache on purpose: the player's own chain would answer from the song's cached bytes. No refusal callback either.
    private val streamCheckSource by lazy { StreamableDataSource.Factory(context) }

    /**
     * [2026-12-21] "Does the server still answer?", for any extension: resolves [item] (it played), opens its stream through the
     * player's own StreamableDataSource and reads its first bytes. A failed resolve is judged like a failed open.
     * Unreachable: what onPlayerError calls unreachable, a reset or a 5xx. Refused: anything else (401, 403, 404, "not
     * available", login, an empty body, a connection the network redirected).
     * [CORRECTED 2026-12-21, same day] "Anything else" was too wide: it stops playback, and a removed-songs run with a working
     * server must go on with no limit (the Oct 24 rule). Once the resolve has succeeded, only a real refusal ([isStreamRefusal])
     * or a redirected connection is Refused. Any other failure to open or read (a decryption or format error in an extension's own
     * stream provider, an unexpected status) and an empty body count as Answered: what a successful resolve alone meant before
     * today. A failed resolve is still Refused unless it is a network error, as it was.
     * A Raw source opens here as in the player: StreamableDataSource takes it from Resolved to RawDataSource, whose provider call
     * and decryption are the player's. Only the cache above it is missing, and the length is bounded.
     */
    private suspend fun checkStream(item: MediaItem): StreamCheck {
        var resolved = false
        val result = runCatching {
            withTimeout(STREAM_CHECK_BUDGET_MS) {
                resolveForCheck(item)?.let { resolved = true; readFirstBytes(it) }
            }
        }
        // Cancelled (a song played, or teardown): no verdict. Our own timeout leaves this job active and is judged below.
        currentCoroutineContext().ensureActive()
        val error = result.exceptionOrNull()
        return when {
            error == null -> if (resolved) StreamCheck.Answered else StreamCheck.Refused
            error.hasRedirectedTls() -> StreamCheck.Refused
            // InterruptedIOException: how our timeout can surface from a blocking read.
            isServerUnreachable(error) || serverFaultOf(error) != null ||
                error.anyCause { it is InterruptedIOException } -> StreamCheck.Unreachable
            resolved && !isStreamRefusal(error) -> StreamCheck.Answered
            else -> StreamCheck.Refused
        }
    }

    // 401, 403, 404 or 410 (an HTTP source's code, or the Deezer stream's text), "not available", or login.
    private fun isStreamRefusal(error: Throwable) = RefusedLinkPolicy.isRefusedLink(error) || isCatalogueDead(error) ||
        classify(error) == ErrorCategory.LoginOrAuth || error.anyCause { it.message in DEEZER_STREAM_REFUSALS }

    private suspend fun resolveForCheck(item: MediaItem): Streamable.Source? {
        val extension = extensions.music.getExtension(item.extensionId) ?: return null
        val streamable = item.track.servers.getOrNull(item.serverIndex) ?: return null
        val server = extension.getIf<TrackClient, Streamable.Media> {
            loadStreamableMedia(streamable, false)
        }.getOrThrow() as? Streamable.Media.Server ?: return null
        return server.sources.getOrNull(item.sourceIndex) ?: server.sources.firstOrNull()
    }

    private suspend fun readFirstBytes(source: Streamable.Source) {
        // Its own id, so these bytes never count as the song's (StreamableDataSource.SongCounts).
        val spec = DataSpec.Builder().setUri(source.uri).setLength(STREAM_CHECK_BYTES.toLong())
            .setCustomData(StreamableResolver.Resolved("stream-check", Result.success(source)))
            .build()
        runInterruptible(Dispatchers.IO) {
            val data = streamCheckSource.createDataSource()
            try {
                data.open(spec)
                data.read(ByteArray(STREAM_CHECK_BYTES), 0, STREAM_CHECK_BYTES)
            } finally {
                runCatching { data.close() }
            }
        }
    }

    /**
     * [2026-12-21] The server hold for a run of "not available" songs whose server is down ([ServerDown]). The first one is
     * reported; each failed try goes back into the same hold. A removed song must not be held once the server is back, so when
     * the last check is older than SERVER_DOWN_FRESH_MS it is asked again here, while held: an answer moves past the song, a
     * refusal is the breaker's stop.
     */
    private fun holdDeadRun(item: MediaItem, wasPlaying: Boolean, cause: Throwable, down: ServerDown) {
        if (!isServerHeld) healthMonitor?.report(
            HealthMonitor.ServerOutageException(item.extensionId, "dead-run"),
            HealthMonitor.Scope.PERSISTENT, SERVER_OUTAGE_COOLDOWN_MS
        )
        holdForServer(item, wasPlaying, null)
        if (networkHold?.mediaId != item.mediaId || deadHealthCheckJob != null ||
            SystemClock.elapsedRealtime() - down.atMs < SERVER_DOWN_FRESH_MS
        ) return
        deadHealthCheckJob = scope.launch(Dispatchers.Main) {
            val result = checkStream(down.item)
            deadHealthCheckJob = null
            if (result == StreamCheck.Unreachable) {
                serverDown = ServerDown(down.item, SystemClock.elapsedRealtime())
                return@launch
            }
            serverDown = null
            // The tries cleared it (see [lastReadyItem]); without it the next ten dead songs would stop playback.
            if (result == StreamCheck.Answered && lastReadyItem == null) lastReadyItem = down.item
            // The hold ended meanwhile (a press, another song, a cast) or its next try is running: that decides.
            if (CastState.isCasting || networkHold?.mediaId != item.mediaId ||
                player.currentMediaItem?.mediaId != item.mediaId
            ) return@launch
            if (result == StreamCheck.Refused) {
                endNetworkEpisode()
                consecutiveCatalogueDeadSkips = catalogueDeadHealthCheckAt
                reportAndResetConsecutiveSkips(item.extensionId, "stop")
                player.stop()
                throwableFlow.emit(PlayerException(item, cause))
            } else skipHeldSong(cause)
        }
    }

    // The held song is dead and its server answers: on to the next, playing. The hold is dropped as in resumeFromNetworkHold,
    // not through clearNetworkHold, which would give up audio focus just before play.
    // [2026-12-21] [cause] null: a server error, which never counts towards the skip breaker (as in the 5xx branch).
    // [2026-12-22] [saysStop]: with no next song, say so even if the queue has played (stopOnError stays silent then).
    private fun skipHeldSong(cause: Throwable?, saysStop: Boolean = false) {
        if (!player.hasNextMediaItem()) {
            endNetworkEpisode()
            stopOnError(always = saysStop)
            return
        }
        pendingResume?.cancel(); pendingResume = null
        holdExpiry?.cancel(); holdExpiry = null
        endServerEpisode()
        networkHold = null
        cause?.let { recordSkip(it) }
        skipInvoluntarily()
        player.prepare()
        if (focusAllowsResume()) {
            player.play()
            requestAudioFocus()
        }
    }

    private fun breakerTripped() =
        consecutiveUnavailableSkips >= maxConsecutiveUnavailableSkips || deadOutageConfirmed

    // The ONLY way to clear the breaker: zeroes the counter and the causes together. Both reset points
    // (STATE_READY and the trip) go through here, so the two fields always reset atomically.
    private fun resetConsecutiveSkips() {
        consecutiveUnavailableSkips = 0
        // Reset WITH the other counter and from the same one place, so a mixed run cannot leave one
        // of them carrying a count from a previous one. The outage verdict goes too: this function's
        // STATE_READY caller IS proof that something plays, which is exactly what the probe asks.
        consecutiveCatalogueDeadSkips = 0
        deadOutageConfirmed = false
        serverDown = null
        deadHealthCheckJob?.cancel()
        deadHealthCheckJob = null
        recentSkipCauses.clear()
        recentSkipFamily = SkipFamily.Stall
        lastWatchdogSkipMediaId = null
    }

    // Enriched skip-cause detail (build-985 "lastCauses=Exception,Exception,Exception" was uselessly bare —
    // it stored only the class simpleName, hiding the real reason). Now carries, most-diagnostic first:
    //   • the Media3 PlaybackException errorCodeName (ERROR_CODE_IO_BAD_HTTP_STATUS / _PARSING_ / etc.) —
    //     the true IO-vs-parse-vs-source discriminator, previously not captured at all;
    //   • the OWNING extension's name (ext:<name>), walked off the AppException in the chain;
    //   • the exception type + HTTP responseCode (401/403/404 = token/auth vs missing);
    //   • the DEEPEST cause's message, URL-STRIPPED and length-capped.
    // Message handling is the security-sensitive part: Media3 embeds the signed CDN URL (token/hmac) in the
    // raw message, so any URL is replaced with <url> and the whole thing is hard-capped — never emitted raw.
    // Bounded by construction (MAX_CAUSE_LEN per cause × 3 causes) so a nested message can't spiral.
    //
    // ext:<name> closes the Unified attribution blind spot. ConsecutiveSkipException's extensionId comes from
    // the MediaItem, which for a Unified-browsed track is "unified" — while the actual failure came from a
    // SUB-extension. UnifiedExtension.client wraps with the sub-extension's Metadata and toAppException
    // returns an existing AppException as-is, so the sub-extension's identity IS in the chain; it was simply
    // never read. deepestSafeMessage() can't recover it either: it walks to the DEEPEST message (the raw
    // "Error 403"), skipping AppException.Other's "Error 403 error in Spotify". Placed early so it survives
    // the MAX_CAUSE_LEN truncation — attribution is the part that was missing entirely.
    // Same scrub/cap treatment as the message: the name is an author-declared third-party string, so it is
    // never emitted raw, and its own cap keeps it from eating the budget the real diagnosis needs.
    // `detail` is caller-supplied context for a skip that has NO exception to describe -- today only the
    // buffering watchdog, whose recordSkip(null) otherwise renders as the bare word "StuckBuffering". It is
    // placed immediately after the class name because it QUALIFIES it; the http/msg fields are always null
    // on that path, so nothing is displaced. Callers must keep it low-cardinality -- see the note at the
    // watchdog's call site for why (report()'s dedupe signature includes this string).
    /**
     * Skip families, ORDERED BY PRECEDENCE — `maxOf` over a run keeps the later entry. See
     * [recentSkipFamily] for why precedence and not last-wins.
     * [2026-12-09] Device and Refused added (the user's decision). Device sits after Network and before Unavailable, so a
     * mixed run with a real refusal still reports as one; Refused sits above Unavailable, so a run that contains Deezer's
     * gateway refusal reports as Refused. The family names the report only: every family still trips the 3-skip breaker,
     * and only isCatalogueDead's two types are exempt (recordSkip).
     * [2026-12-11] ThirdParty added (the user's decision), just above Stall and below Error: a run that holds even one
     * unrecognised failure of our own still reports as Error, and every typed family outranks it. See skipFamilyOf.
     */
    private enum class SkipFamily { Stall, ThirdParty, Error, Network, Device, Unavailable, Refused, Internal }

    /**
     * Which family a single skip belongs to.
     *
     * ⚠️ EVERY TEST HERE IS AGAINST A TYPE WE OWN, THE JDK OWNS, OR MEDIA3 OWNS. Never a third-party
     * class name, never a message string. We know the built-in extensions; we do not know the
     * third-party universe, and there are dozens of extensions nobody here has read. A rule like
     * `cause::class.simpleName == "TrackUnavailableException"` classifies correctly for the extensions
     * that happen to have been seen and silently misfiles every other one — and misfiling INTO a muted
     * family is invisible, which is the worst direction for this to fail in.
     *
     * That is why PlaybackException.errorCode carries so much of the load: Media3 assigns it, so it means
     * the same thing whoever wrote the extension. An extension that throws its own type with no Media3
     * code and no recognised cause in the chain lands in [SkipFamily.Error], the residual family — which
     * is the correct answer, not a gap. An unanticipated cause SHOWING UP as unanticipated is the signal;
     * guessing it into Unavailable would mute a fault nobody has looked at yet.
     * [CORRECTED 2026-12-11] The paragraph above said an extension's own unrecognised throw lands in Error. It now lands
     * in [SkipFamily.ThirdParty] when it is PROVEN to be a third-party extension's own code: the first AppException names a
     * non-built-in extension AND the deepest cause's top frame was defined by that extension's own loader. Anything short of
     * both stays in Error, so the residual holds our own code, the built-ins, and whatever cannot be attributed.
     *
     * INTERNAL MATCHES NAMED TYPES ONLY. `is IllegalStateException` would route every unrelated app-side
     * throw into the one bucket that is actually read. A guard earns Internal by being given a name.
     *
     * [2026-12-09] ONE MESSAGE MATCH, AND IT IS NOT A THIRD PARTY'S: Refused matches DEEZER_GATEWAY_403_MESSAGE, a contract
     * with our own in-repo Deezer extension, whose classes its R8 renames (see the Refused branch). The rule above stands
     * for every extension nobody here has read.
     */
    private fun skipFamilyOf(cause: Throwable?, playbackError: PlaybackException?): SkipFamily {
        // recordSkip(null) with no PlaybackException is the buffering watchdog — no throwable at all.
        if (cause == null && playbackError == null) return SkipFamily.Stall

        val chain = generateSequence(cause) { it.cause }.take(MAX_CAUSE_DEPTH).toList()

        // 1. OURS. Named guards only — see the note above.
        if (chain.any { it is WrongItemException }) return SkipFamily.Internal

        // [2026-12-09] REFUSED: Deezer's gateway answered HTTP 403 (DeezerApi.callApi's status gate). Per the Nov 12 note at
        // DeezerExtension's LikedFetchRefused, that is a refusal in front of the gateway (region, IP or bot, cause unknown),
        // not an expired session and not one dead song, so it usually fails every song. Matched by its exact MESSAGE, the
        // one exception to the rule above: the text is a contract with our own in-repo extension (DEEZER_GATEWAY_403_MESSAGE),
        // not a third party's string, and the extension's classes are renamed by its R8. It arrives as ERROR_CODE_IO_UNSPECIFIED
        // in an AppException, which is why it used to land in the residual Error family. Walked over the PlaybackException's
        // own chain too, since a caller may pass a cause below the node that carries it.
        val refused = (chain.asSequence() + generateSequence<Throwable>(playbackError) { it.cause }.take(MAX_CAUSE_DEPTH))
            .any { it.message == DEEZER_GATEWAY_403_MESSAGE }
        if (refused) return SkipFamily.Refused

        // 2. REFUSED OR GONE. Our own unavailable types, Media3's HTTP/permission/not-found codes, and a
        //    4xx from Media3's own datasource exception. A 4xx is the source declining, not a transport
        //    problem, so it must be tested before the network branch.
        // ⚠️ TrackUnavailableException ADDED 2026-10-09, AND THE NOTE ABOVE LOOKS LIKE IT FORBIDS
        // THIS BUT DOES NOT - READ WHICH FORM IT WARNS ABOUT. It rejects
        // `cause::class.simpleName == "TrackUnavailableException"`, a STRING match that would also catch
        // any third-party extension class coincidentally sharing the name and misfile it into a family
        // that can be muted. An `is` check cannot do that: this type is OURS, declared at
        // playback/exceptions/TrackUnavailableException.kt, so it satisfies the note's actual rule -
        // "every test here is against a type we own, the JDK owns, or Media3 owns". onPlayerError already
        // uses the same type form on this file's rootCause, so the precedent is in here too.
        // WHY IT MATTERS: StreamableLoader throws it for "No playable source for this track" and
        // "Playable source no longer available", which were landing in the RESIDUAL Error family -
        // Crashlytics 17f8c8/#33e5, 15 events / 10 users on 1116, lastExtensionId spotify and
        // echo_combine. Those are an extension handing us a track with no servers, i.e. refused-or-gone,
        // not an unrecognised throwable. Leaving them residual hides them among genuinely unanalysed
        // faults, which is the one thing the residual family exists NOT to do.
        if (chain.any {
                it is MediaUnavailableException || it is ExtensionNotFoundException ||
                    it is TrackUnavailableException
            }) return SkipFamily.Unavailable
        when (playbackError?.errorCode) {
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
            // [2026-12-09] The DRM licence was refused or the operation disallowed: the source refused.
            PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
            PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION -> return SkipFamily.Unavailable
        }
        val http = chain.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
        if (http != null && http.responseCode in 400..499) return SkipFamily.Unavailable

        // [2026-12-09] DEVICE: this phone's own decoder, audio output or DRM system failed (Media3-owned codes), not the
        // source or the network. Seen on 1199 as DECODER_INIT_FAILED "Error 0x80000002" three songs in a row, and as a
        // Spotify DRM_SYSTEM_ERROR (CryptoException). Still trips the breaker at 3: a broken codec service fails every song.
        when (playbackError?.errorCode) {
            PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED -> return SkipFamily.Device
        }

        // 3. TRANSPORT. JDK/kotlinx types plus Media3's connection codes. SocketException is deliberately
        //    absent for the same reason ErrorCategory.classify omits it: a mid-stream reset is a
        //    per-track transient, not a connectivity failure, and lumping it here would hide it.
        if (chain.any {
                it is SocketTimeoutException || it is TimeoutCancellationException ||
                    it is ConnectException || it is UnknownHostException || it is NoRouteToHostException
            }) return SkipFamily.Network
        when (playbackError?.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> return SkipFamily.Network
        }

        // [2026-12-11] THIRD PARTY: proven to be a third-party extension's own code, by WHO threw it, never by message text.
        // Both tests must pass; anything unanswerable falls to Error, so an unknown fails visible.
        //   a. The first AppException names a non-built-in extension (Metadata.importType).
        //   b. The deepest cause's top frame was defined by THAT extension's own loader (ExtensionCrashGuard.topFrameOwner,
        //      the crash guard's own test). Needed because ExtensionUtils.get wraps everything thrown inside its block,
        //      our own code included (July: "String cannot be cast to Unit" was a host bug inside getIf), and because a
        //      built-in Deezer failure passed on by a third-party aggregator names the aggregator in (a) but has our frame on top.
        val owner = (playbackError ?: cause)?.firstAppException()?.extension
        if (owner != null && owner.importType != ImportType.BuiltIn) {
            val deepest = generateSequence(cause ?: playbackError) { it.cause }.take(MAX_CAUSE_DEPTH).last()
            val thrower = runCatching { ExtensionCrashGuard.topFrameOwner(deepest) }.getOrNull()
            if (thrower != null && thrower.id == owner.id && thrower.type == owner.type) return SkipFamily.ThirdParty
        }

        // 4. RESIDUAL. Recognised as a real throwable, not recognised as anything in particular.
        return SkipFamily.Error
    }

    private fun safeCause(
        cause: Throwable?, playbackError: PlaybackException? = null, detail: String? = null
    ): String {
        val code = playbackError?.errorCodeName
        val ext = playbackError?.appExtensionName()?.let { "ext:$it" }
        val cls = cause?.let { it::class.simpleName ?: "Unknown" } ?: "StuckBuffering"
        val http = (cause as? HttpDataSource.InvalidResponseCodeException)?.let { "HTTP ${it.responseCode}" }
        val msg = cause?.deepestSafeMessage()
        return listOfNotNull(code, ext, cls, detail, http, msg).joinToString(" ").take(MAX_CAUSE_LEN)
    }

    // Name of the extension that OWNS this failure: the first AppException in the chain (ExtensionUtils.get
    // wraps every extension call, so one is present for any extension-sourced error). Walked from the full
    // PlaybackException, not from rootCause — rootCause is the DEEPEST node and the AppException sits above
    // it. Null when no extension was involved (pure Media3 data-source failure, or the buffering watchdog's
    // recordSkip(null)), in which case the emitted string is byte-identical to before this field existed.
    private fun Throwable.appExtensionName(): String? =
        firstAppException()?.extension?.name?.scrubbedForCrashlytics(MAX_EXT_NAME_LEN)

    // [2026-12-11] The first AppException walking down from here: the owning extension, for appExtensionName and for
    // skipFamilyOf's ThirdParty test, so the two can never disagree about who owns a failure.
    private fun Throwable.firstAppException(): AppException? {
        var t: Throwable? = this
        while (t != null) {
            if (t is AppException) return t
            t = t.cause
        }
        return null
    }

    // Deepest non-null message in the cause chain, URL-stripped (signed-CDN-token guard) and capped. Returns
    // null if every message is null (the type alone then carries the cause).
    private fun Throwable.deepestSafeMessage(): String? {
        var t: Throwable? = this
        var last: String? = null
        while (t != null) {
            t.message?.let { last = it }
            t = t.cause
        }
        return last?.scrubbedForCrashlytics(MAX_MSG_LEN)
    }

    // MOVED 2026-10-03: `private fun String.scrubbed(max)` now lives in CrashKeys.kt as the top-level
    // `scrubbedForCrashlytics`, body unchanged, because App.kt's deezer_gateway key became a third
    // caller in a third package. Same argument this comment used to make for extracting it out of its
    // two call sites here - one rule, not a drifting copy per caller - applied one level up.

    // Single convergence point for EVERY breaker trip, so one log line here covers all call sites. `outcome`
    // is the caller's intent ("stop" for the error paths, "pause" for the buffering watchdog) — the two end
    // in different player states and therefore different session/notification behaviour, and the log is the
    // only way to tell them apart after the fact. It cannot be derived here: player.playbackState at this
    // moment is the PRE-action state (already IDLE from the error), not the resulting one.
    // Logged BEFORE resetConsecutiveSkips(), which zeroes both the count and the causes.
    private fun reportAndResetConsecutiveSkips(extensionId: String?, outcome: String) {
        // Whichever counter tripped is the one worth reporting: a catalogue-dead run leaves
        // consecutiveUnavailableSkips at 0, so reporting that field alone would say "0 skips".
        // recentSkipFamily is unaffected - recordSkip records the family for BOTH kinds, so a dead
        // run still reports as ConsecutiveSkipUnavailableException.
        val skips = maxOf(consecutiveUnavailableSkips, consecutiveCatalogueDeadSkips)
        Log.d(
            "GladixPlayback",
            "Consecutive-skip breaker TRIPPED after $skips skips " +
                "(ext=${extensionId ?: "unknown"}, outcome=$outcome, " +
                "dead=$consecutiveCatalogueDeadSkips): " +
                recentSkipCauses.joinToString(" | ")
        )
        // Family picks the CLASS, which is what Crashlytics groups on — a stall storm and a real error no
        // longer share an issue. Both carry the identical message, so lastCauses and its probe fields are
        // unchanged and the dedupe partitioning is the same as before the split.
        val causes = recentSkipCauses.joinToString(",")
        val ext = extensionId ?: "unknown"
        healthMonitor?.report(
            when (recentSkipFamily) {
                SkipFamily.Stall -> HealthMonitor.ConsecutiveSkipStallException(skips, ext, causes)
                SkipFamily.Error -> HealthMonitor.ConsecutiveSkipErrorException(skips, ext, causes)
                SkipFamily.Network -> HealthMonitor.ConsecutiveSkipNetworkException(skips, ext, causes)
                SkipFamily.Device -> HealthMonitor.ConsecutiveSkipDeviceException(skips, ext, causes)
                SkipFamily.Refused -> HealthMonitor.ConsecutiveSkipRefusedException(skips, ext, causes)
                SkipFamily.ThirdParty -> HealthMonitor.ConsecutiveSkipThirdPartyException(skips, ext, causes)
                SkipFamily.Unavailable ->
                    HealthMonitor.ConsecutiveSkipUnavailableException(skips, ext, causes)
                SkipFamily.Internal ->
                    HealthMonitor.ConsecutiveSkipInternalException(skips, ext, causes)
            },
            HealthMonitor.Scope.MEMORY_ONLY, 10 * 60 * 1000L
        )
        resetConsecutiveSkips()
    }

    /**
     * Stops playback when an error leaves nothing after the failing item, and says so ONLY if nothing has
     * played since the queue was set ([resolvedSinceQueueReplace], the removed-extension message's check).
     * Silence is fine while songs are going past: the skips are visible, and a session that ends on a dead
     * or removed track after others played stays silent, as the [isCatalogueDead] note and the
     * removed-extension rule decided. With nothing played, the user tapped play and got no sound and no
     * feedback, so that case alone gets a message.
     * ⚠️ messageFlow, not throwFlow: an expected failure, not a bug, so no Crashlytics record. Lost if no UI
     * is attached; Android Auto still shows its error tile from the player error that stop() keeps.
     * Used only at end-of-queue stops that had no message of their own; the generic tail, 5xx, breaker and
     * mid-queue paths keep theirs.
     * [CORRECTED 2026-12-21] The 5xx branch stops through here too: its own message says "skipping", and the last song is not.
     */
    // [2026-12-02] [text], when given, is shown instead of [message]: a live stream's own reason (the not-available branch).
    // [2026-12-22] [always]: also after something has played, for a song that was held: it stopped on screen long before.
    private fun stopOnError(
        message: Int = R.string.playback_error_generic, text: String? = null, always: Boolean = false
    ) {
        if (always || !resolvedSinceQueueReplace) scope.launch {
            extensions.app.messageFlow.emit(Message(text ?: context.getString(message)))
        }
        player.stop()
    }

    override fun onPlayerError(error: PlaybackException) {
        // Read before anything below can move it: crossfade's abort, the Android Auto arms' pause(). Every
        // retry and skip below resumes only on this, so a failure while paused re-prepares and stays paused
        // (2026-11-05). See ShufflePlayer's every-route note.
        val wasPlaying = player.playWhenReady
        // Abort first: every branch below either skips, holds or re-prepares, and none of them is a
        // state an armed sidecar should survive into.
        crossfade()?.onPlayerError()
        val cause = error.cause ?: error
        val rootCause = cause.rootCause
        val mediaItem = player.currentMediaItem

        if (rootCause is CancellationException && rootCause !is TimeoutCancellationException) {
            Log.d("GladixPlayback", "onPlayerError: ignoring CancellationException for ${mediaItem?.mediaId}")
            return
        }

        // [2026-12-21] WHILE CASTING THIS IS THE PARKED PHONE'S OWN COPY FAILING, not the TV. The branches below would keep
        // preparing it (skipInvoluntarily refuses while casting, so the 5xx branch had no end). A resolved song is left alone:
        // the TV has its stream, or is being given it. One without a stream gets one retry, and never plays here; after that
        // CastSessionController.awaitStream's limit ends the cast. A login error still goes to the next branch, which says so.
        if (CastState.isCasting && classify(error) != ErrorCategory.LoginOrAuth) {
            if (mediaItem == null || mediaItem.isLoaded || mediaItem.retries >= maxSingleItemRetries) return
            retryCurrent(mediaItem)
            player.prepare()
            return
        }

        // Login-required is non-transient: every queued track fails identically, so letting it fall
        // through to the generic tail cascades retries/skips across the whole queue. classify() chain-
        // walks the wrapped form the extension actually produces (ExoPlaybackException -> IOException ->
        // AppException.LoginRequired, which has no cause so a rootCause type-check misses it). Emit once
        // and stop cleanly on the failing track: stop() preserves getPlayerError() -> the phone "Login"
        // snackbar (getMessage.rootCause) and the Lever B "Sign in" AA tile both show once, and the queue
        // is kept so play() after logging in re-resolves this same track.
        if (classify(error) == ErrorCategory.LoginOrAuth) {
            scope.launch { throwableFlow.emit(PlayerException(mediaItem, rootCause)) }
            endNetworkEpisode()
            player.stop()
            return
        }

        // Computed HERE, above the socket branch, because ConnectException IS a SocketException: without
        // this precedence ECONNREFUSED would take the retry-then-SKIP path below and advance the breaker,
        // which is exactly the build-1037 outcome we are removing. A network-level failure is never a
        // per-track fault, so it must reach the hold branch instead. Consumed again at the hold branch.
        val isNetworkDown = error.anyCause {
            it is UnknownHostException || it is UnresolvedAddressException ||
                it is ConnectException || it is NoRouteToHostException
        }
        val isMissingFile = rootCause is FileDataSource.FileDataSourceException
                || rootCause is FileNotFoundException
                || rootCause.message?.contains("ENOENT", ignoreCase = true) == true

        // ⚠⚠ CASE (e): OFFLINE, A FAILING SONG THAT NEEDS THE NETWORK IS A NETWORK FAILURE, WHATEVER
        // THE EXTENSION TURNED IT INTO. Deezer's ladder throws a bare MediaUnavailableException on purpose
        // (Oct 24, for the Aug 13-24 routing), so the cause chain cannot decide; the app's offline state
        // does. AFTER login (an auth failure is real offline too) and BEFORE every retry and skip branch
        // below, each of which would retry, skip or spend the budget against no network. Also takes the
        // offline halves of (c) - a connection reset - and the SSL / timeout shapes.
        // ⚠️ needsNetwork and !isMissingFile keep downloads and local files on today's skip, so offline
        // listening cannot get stuck on one bad file (the May ENOENT case). Online, this is inert and the
        // routing below is unchanged. Not while casting: the receiver fetches the stream.
        if (!CastState.isCasting && mediaItem?.needsNetwork() == true && !isMissingFile &&
            isOffline()
        ) {
            holdForNetwork(player.playWhenReady)
            return
        }
        // [2026-12-21] CONNECTED, BUT THE SERVER CANNOT BE REACHED: hold and try again, never skip ([holdForServer]).
        // classify() walks the whole chain, so the failure is found under what Unified and Combine wrap around it
        // (UnifiedExtension.client and ExtensionUtils.get -> AppException.Other keep the cause; StreamableMediaSource puts an
        // IOException on top). It names the four connection types and both timeout types; OkHttp's callTimeout is a plain
        // InterruptedIOException("timeout"), so it is added here. Not a connection the network redirected (a captive portal, a
        // DNS block): trying again cannot help, and its own message says what to do.
        // A read timeout can carry a SocketException underneath ("Socket closed", okio's AsyncTimeout), so this stands above the
        // reset branch, which would have skipped it.
        // During a try, a reset or 5xx is the same server still failing, so it goes back to the hold too. Any other error is an
        // answer about the song and takes its usual branch below.
        // [2026-12-21, later] The same right after a "can't reach the server" ([wasJustUnreachable]), so also when the two immediate
        // retries get a 5xx or a reset. A proxy's code is unreachable from its first failure ([holdForProxyError]).
        val isUnreachable = isServerUnreachable(error)
        val serverFault = if (isUnreachable) null else serverFaultOf(error)
        val canHold = !CastState.isCasting && !isMissingFile && mediaItem?.needsNetwork() == true
        if (mediaItem != null && canHold && isUnreachable)
            lastUnreachable = Unreachable(mediaItem.sourceKey, SystemClock.elapsedRealtime())
        // [2026-12-21] DNS, refused and no route first get their two immediate retries (the isNetworkDown branch below, kept for the
        // Dec 9 cases: a blip on a phone that was briefly offline recovers at once). The hold starts when those are spent;
        // they are not among its four tries. Never during a try, which is already spaced. networkRetryCount is still
        // cleared by STATE_READY alone (its own note), so within one outage only the first failures retry at once.
        val retriesAtOnce = isNetworkDown && !isServerHeld && networkRetryCount < maxNetworkRetries
        if (mediaItem != null && canHold && !retriesAtOnce &&
            (isUnreachable || (serverFault != null && (isServerHeld || wasJustUnreachable(mediaItem))))
        ) {
            val proxyCode = proxyDownCode(error)
            if (proxyCode != null) holdForProxyError(mediaItem, wasPlaying, proxyCode)
            else {
                val before = networkHold
                holdForServer(mediaItem, wasPlaying, cause.takeIf { isUnreachable })
                // [2026-12-24] A hold for two failing songs in a row: is it the server, or this song? See holdForServerFault.
                if (serverFault != null && serverEpisode?.fromServerFault == true) askAfterFirstTry(mediaItem, before)
            }
            return
        }
        // [2026-12-21] A "not available" from an extension whose server the dead-run check found down is not an answer about the
        // song: hold it. Its removed songs still skip: once the server answers, [holdDeadRun] moves on by itself.
        val down = serverDown
        if (mediaItem != null && canHold && down != null && down.item.extensionId == mediaItem.extensionId &&
            (wasPlaying || isServerHeld) && isCatalogueDead(rootCause)
        ) {
            holdDeadRun(mediaItem, wasPlaying, rootCause, down)
            return
        }
        // Any error the hold does not take ends its episode (the online isNetworkDown hold below
        // re-enters it). Called while the notification controller still holds the pre-error state, so
        // restoring NEVER here removes nothing until that controller sees IDLE - as today.
        if (!isNetworkDown) endNetworkEpisode()

        if (rootCause is HttpDataSource.InvalidResponseCodeException && rootCause.responseCode == 404) {
            val currentMediaId = mediaItem?.mediaId
            if (retried404MediaId != currentMediaId) {
                retried404MediaId = currentMediaId
                Log.d("GladixPlayback", "onPlayerError: 404 for $currentMediaId, retrying with stop/prepare")
                val savedIndex = player.currentMediaItemIndex
                val savedPosition = player.currentPosition
                player.stop()
                internalSeek { retrySeek(savedIndex, savedPosition) }
                player.prepare()
                if (wasPlaying) {
                    player.play()
                    requestAudioFocus()
                }
            } else {
                retried404MediaId = null
                Log.d("GladixPlayback", "onPlayerError: 404 retry failed for $currentMediaId, skipping")
                recordSkip(rootCause, error, probeDetail())
                if (breakerTripped()) {
                    reportAndResetConsecutiveSkips(mediaItem?.extensionId, "stop")
                    player.stop()
                    return
                }
                val hasMore = player.hasNextMediaItem()
                if (!hasMore) {
                    stopOnError()
                    return
                }
                skipInvoluntarily()
                player.prepare()
                if (wasPlaying) player.play()
            }
            return
        }

        // HTTP 5xx (500/502/503/504) = a transient REMOTE server/CDN error — not our bug. Moved off the
        // generic tail: report to messageFlow (user snackbar, NO Crashlytics non-fatal, same category as the
        // removed-extension fix) and EXEMPT from consecutiveUnavailableSkips so a CDN wobble can't trip the
        // circuit breaker and halt an otherwise-good queue. Otherwise this is the generic tail's per-item path
        // unchanged: ONE immediate retry (replaceMediaItem/withRetry — no backoff; backoff-retry is parked as
        // its own task), then skip. Bounded by end-of-queue (hasNextMediaItem): a fully-500ing CDN skips
        // monotonically to the end and stops — no loop, no spin.
        // Deezer raw-stream 5xx (IllegalStateException "Failed to fetch audio: HTTP 5xx") deliberately stays on the generic
        // path: the breaker stops a Deezer CDN outage after 3 with a report (decided 2026-11-17; e33c22f2 muted).
        // [CORRECTED 2026-12-21] "Skips monotonically to the end" and "after 3" are gone when songs of one extension fail in a row:
        // the second one is held (serverFailsEverySong), here, at the reset branch and, for Deezer's text, in the generic tail.
        // [CORRECTED 2026-12-21, later] 502, 503 and 504 no longer get here for a song that can be held: they are a proxy saying the
        // server is down ([isProxyDown]), held from the first song. What is left is mostly a 500, the server's own error.
        if (rootCause is HttpDataSource.InvalidResponseCodeException
            && rootCause.responseCode in 500..599
        ) {
            if (mediaItem == null) return
            if (mediaItem.retries >= maxSingleItemRetries) {
                if (canHold && wasPlaying && serverFailsEverySong("5xx", mediaItem, error)) {
                    holdForServerFault(mediaItem)
                    return
                }
                // Retry exhausted for this track — skip. Report ONCE per run of server errors (serverErrorNotified,
                // reset on the next STATE_READY) so a burst of 5xx shows a single snackbar, not one per track.
                // [2026-12-21] After the last-song check: it said "skipping" where playback stops.
                if (!player.hasNextMediaItem()) {
                    stopOnError()
                    return
                }
                announceSongSkip()
                skipInvoluntarily()
            } else {
                retryCurrent(mediaItem)
            }
            player.prepare()
            if (wasPlaying) player.play()
            return
        }

        // A mid-stream SocketException (connection reset) stays here deliberately: it IS a per-track
        // transient, so retry-once-then-skip remains right. Only the connection-level subtypes above
        // are diverted.
        val isTransientServerError = !isNetworkDown && error.anyCause { it is SocketException }
        if (isTransientServerError) {
            val currentMediaId = mediaItem?.mediaId
            if (retriedSocketMediaId == null || retriedSocketMediaId != currentMediaId) {
                retriedSocketMediaId = currentMediaId
                Log.d("GladixPlayback", "onPlayerError: SocketException for $currentMediaId, retrying")
                val savedIndex = player.currentMediaItemIndex
                val savedPosition = player.currentPosition
                player.stop()
                internalSeek { retrySeek(savedIndex, savedPosition) }
                player.prepare()
                if (wasPlaying) {
                    player.play()
                    requestAudioFocus()
                }
            } else {
                retriedSocketMediaId = null
                if (mediaItem != null && canHold && wasPlaying && serverFailsEverySong("reset", mediaItem, error)) {
                    holdForServerFault(mediaItem)
                    return
                }
                Log.d("GladixPlayback", "onPlayerError: SocketException retry failed for $currentMediaId, skipping")
                recordSkip(rootCause, error, probeDetail())
                if (breakerTripped()) {
                    reportAndResetConsecutiveSkips(mediaItem?.extensionId, "stop")
                    player.stop()
                    return
                }
                val hasMore = player.hasNextMediaItem()
                if (!hasMore) {
                    stopOnError()
                    return
                }
                if (isAndroidAutoConnected()) {
                    launchInvoluntarySkip {
                        player.pause()
                        delay(50)
                        skipInvoluntarily()
                        player.prepare()
                        if (wasPlaying) player.play()
                    }
                } else {
                    skipInvoluntarily()
                    player.prepare()
                    if (wasPlaying) player.play()
                }
            }
            return
        }

        // Network-resolution failure (DNS down / host unresolved) is whole-connection, NOT a
        // per-track problem — so hold position, never skip. Mirrors the SocketException branch
        // (retry the SAME track once) but ends in pause() instead of seekToNextMediaItem(). First
        // occurrence: silent re-prepare (clears the player error, so a transient blip recovers to
        // clean playback with no message). Second occurrence: the retry also failed → pause and
        // hold, surface the no_internet message, and let the user / AA-BT resume via play (which
        // re-prepares and retries). The budget is kept on the hold so a failed resume holds again;
        // it resets in the STATE_READY block on recovery, i.e. only a track that actually PLAYS
        // refills it. Scoped to these two exceptions only, so
        // genuinely-unavailable tracks still skip via the branches above/below.
        // Cache timeout is a WHOLE-APP condition, like a network outage - so it holds, exactly as the
        // network-down branch below does, and for the same reason: skipping cannot help. app.fileCache is a
        // single lazily-started Deferred shared process-wide, so the NEXT track awaits the identical object
        // and will time out identically. Skipping would walk the whole queue silently at 60s a track.
        // Placed ABOVE the generic tail on purpose: with no explicit branch this fell through to it and got
        // the retry-then-skip bookkeeping, i.e. a slow cache produced tracks that quietly skipped - the
        // symptom family this codebase has repeatedly had to chase. No recordSkip, so the consecutive-skip
        // breaker is untouched; a cache stall must not consume the budget that exists for dead tracks.
        // See App.FileCacheTimeoutException for why it carries no cause (attaching one would route it into
        // the silent-skip family via rootCause).
        if (rootCause is App.FileCacheTimeoutException) {
            Log.d("GladixPlayback", "onPlayerError: file cache timed out, holding")
            scope.launch { throwableFlow.emit(PlayerException(mediaItem, rootCause)) }
            player.pause()
            return
        }

        // isNetworkDown is computed above the socket branch (see there for why the ordering matters).
        // [CORRECTED 2026-12-21] This branch and the timeout one below now see only what [holdForServer] does not take: a song that
        // does not need the network, and anything while casting. The two immediate retries here are gone for the rest,
        // replaced by its spaced ones.
        // [CORRECTED 2026-12-21, same day] The two immediate retries are back for every song (retriesAtOnce above). Only the
        // else below, the hold without tries, is left to what [holdForServer] does not take.
        if (isNetworkDown) {
            val currentMediaId = mediaItem?.mediaId
            if (networkRetryCount < maxNetworkRetries) {
                networkRetryCount++
                Log.d(
                    "GladixPlayback",
                    "onPlayerError: network down for $currentMediaId, " +
                        "retry $networkRetryCount/$maxNetworkRetries"
                )
                val savedIndex = player.currentMediaItemIndex
                val savedPosition = player.currentPosition
                player.stop()
                internalSeek { retrySeek(savedIndex, savedPosition) }
                player.prepare()
                if (wasPlaying) {
                    player.play()
                    requestAudioFocus()
                }
            } else {
                Log.d(
                    "GladixPlayback",
                    "onPlayerError: network down, retry budget spent for $currentMediaId, holding"
                )
                scope.launch { throwableFlow.emit(PlayerException(mediaItem, rootCause)) }
                // A hold like the offline one, so a later NotConnected -> connected transition can
                // resume it. Unannounced: the emit above already tells the user.
                holdForNetwork(wasPlaying = wasPlaying, announce = false)
            }
            return
        }

        // A STREAM TIMEOUT HOLDS POSITION. IT DOES NOT SKIP, AND IT DOES NOT TOUCH THE BREAKER.
        //
        // ⚠⚠ WHY SKIPPING WAS WRONG, FROM THE FIELD RATHER THAN FROM PRINCIPLE. Measured on
        // 1112-1113, 2 users, 4 reports, identical every time: timeout -> StuckBuffering ->
        // StuckBuffering -> breaker -> stop, and then the SAME three failures ~23-26s later after the
        // user pressed play. The bad condition outlives the track, so skipping cannot reach a good one -
        // it just burns the queue and stops playback. This is the same argument the isNetworkDown branch
        // above was built on ("whole-connection, NOT a per-track problem") and the same one the
        // FileCacheTimeoutException branch makes ("the NEXT track awaits the identical object"). A
        // stalled CDN or a stalled gateway is a third member of that family and was being handled as a
        // dead track.
        //
        // ⚠⚠ THERE IS NO RETRY LADDER HERE, AND THAT IS DELIBERATE - MEDIA3 HAS ALREADY SPENT
        // ~43 SECONDS BY THE TIME THIS LINE RUNS. With the A1 rewrap in place (see RawDataSource.open)
        // a stalled open is retried IN PLACE: 4 attempts x the 10s fuse plus 0/1/2s of backoff, and
        // Loader.LoadTask.maybeThrowError throws only once errorCount exceeds
        // getMinimumLoadableRetryCount (3). So onPlayerError fires ONCE, after the budget, not per
        // attempt.
        // ⚠️ AND MEDIA3's RETRIES ARE INVISIBLE WHERE OURS WOULD NOT BE. They never touch the
        // player, so playerError stays null throughout and ShufflePlayer.getPlayerError returns null -
        // no Android Auto error tile, no notification churn, no re-resolve, no relay/gateway request. A
        // ladder of ours would need stop() + prepare() per attempt, and stop() PRESERVES playerError
        // (ExoPlayerImplInternal.stopInternal passes resetError=false - see clearErrorBeforeQueueReplace),
        // so every attempt would flash an error tile at the driver AND reset media3's errorCount to 0.
        // The two layers would not stack, they would fight. Do not add one.
        // [CORRECTED 2026-12-21] The user's decision: there are retries now, in [holdForServer], above this branch. They answer both
        // objections. They start only after Media3 has given up and are 15 s to 5 min apart, so the layers do not overlap; and
        // ShufflePlayer.getPlayerError keeps one error for the whole hold, so no try flashes a tile. "No automatic re-attempt is
        // needed" below is withdrawn with it: a song that stops on a drive and waits for a press is what this changes.
        // ⚠️ SCOPED TO TIMEOUTS ONLY, so a genuinely dead track still skips via the branches
        // below, exactly as the isNetworkDown branch is scoped to its four connection-level types.
        // ⚠️ NO recordSkip, SO THE BREAKER IS UNTOUCHED - same reasoning as the cache-timeout
        // branch above: a stall must not consume the budget that exists for dead tracks.
        // ⚠️ ORDERED AFTER isNetworkDown AND GUARDED ON IT, which is load-bearing: a real outage
        // raises UnknownHost/Connect/NoRouteToHost (DNS and connect fail fast, they do not time out) and
        // must keep the no_internet hold with its own retry budget. Same precedence the socket branch
        // takes for the same reason.
        // ⚠️ RECOVERY IS USER-INITIATED AND FREE, which is why no automatic re-attempt is needed:
        // pause() leaves the player in STATE_IDLE, so play() - from the phone, the notification, an AA
        // tap or a BT button - reaches ShufflePlayer.play(), which prepares from IDLE. That clears
        // playerError, which makes getPlayerError return null and resets its identity cache, which is
        // what makes the AA error tile disappear cleanly rather than linger.
        // ⚠️ THE REFILL CASE IS THE WATCHDOG's, NOT THIS BRANCH's. ProgressiveMediaPeriod
        // .configureRetry passes resetErrorCount = madeProgress, so a stall that delivers SOME samples
        // between failures refills media3's budget and onPlayerError may never fire at all. That shape is
        // bounded by OPEN_GRACE_MS instead - the watchdog defers 50s, then acts ([2026-12-22] in two steps, OPEN_RETRY_MS first).
        // A wall-clock cap here
        // would be the wrong instrument: the only per-item clock available (resolveGraceStart) measures
        // time-since-the-item-became-current, so on a mid-track stall - which is exactly A1's shape,
        // opens=2+ bytes=1M+ - it is already minutes old and would pause instantly, making this inert.
        val isStreamStall = !isNetworkDown
            && (rootCause is SocketTimeoutException || rootCause is TimeoutCancellationException)
        if (isStreamStall) {
            Log.d(
                "GladixPlayback",
                "onPlayerError: stream stalled for ${mediaItem?.mediaId}, holding (no skip)"
            )
            // Told explicitly: this pause is OURS, not the user's, and the reason code cannot say so.
            crossfade()?.onStallHold()
            // The MESSAGE is chosen in ExceptionUtils.getTitle, not here: that function has a Context,
            // so it can read live connectivity and say "No Internet" when the network actually dropped
            // mid-socket (which surfaces as a timeout rather than a ConnectException). Emitting the raw
            // cause keeps that decision in one place for every caller instead of fabricating an
            // exception here to steer the string.
            scope.launch { throwableFlow.emit(PlayerException(mediaItem, rootCause)) }
            player.pause()
            return
        }

        // ⚠️ THE TYPE AND THE STRING ARE BOTH LOAD-BEARING - DO NOT COLLAPSE THIS TO EITHER HALF.
        // MediaUnavailableException added 2026-10-10, once the type moved to :common and Deezer could
        // name it (DeezerTrackClient.createStreamableForQuality and .loadStreamableMedia). It is what
        // lets recordSkip's skipFamilyOf file this as Unavailable instead of residual Error: the leaf
        // skipFamilyOf inspects is this rootCause, and a bare Exception carries no identity.
        // THE STRING MATCH STAYS for every extension that has not adopted the type - dropping it
        // would stop the SKIP itself, not merely its classification, for all of them.
        if (rootCause is TrackUnavailableException || rootCause is MediaUnavailableException ||
            rootCause.message?.contains("not available", ignoreCase = true) == true
        ) {
            recordSkip(rootCause, error, probeDetail())
            if (breakerTripped()) {
                reportAndResetConsecutiveSkips(mediaItem?.extensionId, "stop")
                player.stop()
                val isRetryExhausted = rootCause.message?.contains("not available after retries", ignoreCase = true) == true
                if (!isRetryExhausted) scope.launch { throwableFlow.emit(PlayerException(mediaItem, rootCause)) }
                return
            }
            val hasMore = player.hasNextMediaItem()
            if (!hasMore) {
                // [2026-12-02] A live stream (MediaItemUtils.isLiveStream) that fails with MediaUnavailableException shows
                // the extension's own message instead of the generic "Can't play this track": for a station the reason
                // (wrong or dead address) is something the user can act on. Only that type, because extensions throw it
                // with a message meant for the user; TrackUnavailableException and the string match can carry
                // app-made text ("No sources available for <id>"), so they keep the generic message. Same condition as
                // before (stopOnError: only if nothing played since the queue was set), messageFlow, no Crashlytics.
                // Songs and every other branch are unchanged.
                val liveReason = (rootCause as? MediaUnavailableException)?.message
                    ?.takeIf { mediaItem?.isLiveStream == true && it.isNotBlank() }
                stopOnError(text = liveReason)
                return
            }
            if (isAndroidAutoConnected()) {
                launchInvoluntarySkip {
                    player.pause()
                    delay(50)
                    skipInvoluntarily()
                    player.prepare()
                    if (wasPlaying) player.play()
                }
            } else {
                skipInvoluntarily()
                player.prepare()
                if (wasPlaying) player.play()
            }
            return
        }

        // isMissingFile is computed above the offline hold branch, which also reads it.
        val is401 = (rootCause is HttpDataSource.InvalidResponseCodeException
                && rootCause.responseCode in listOf(401, 403))
                || (rootCause is IllegalStateException
                && (rootCause.message?.contains("HTTP 401") == true
                    || rootCause.message?.contains("HTTP 403") == true))
        val isMalformedContent = rootCause is ParserException && rootCause.contentIsMalformed
        // ⚠️ TYPE-BASED, AND THAT IS WHY StuckPlayerException MISSES IT. media3's StuckPlayerDetector
        // surfaces through ExoPlayerImpl.onStuckPlayerDetected (:3652) as
        //   stopInternal(ExoPlaybackException.createForUnexpected(exception, ERROR_CODE_TIMEOUT))
        // so it CARRIES ERROR_CODE_TIMEOUT - but that is a PlaybackException CODE, not a Kotlin type, and
        // this check tests the rootCause's type. StuckPlayerException is neither of the two below, so it
        // falls past this branch, past the ExoTimeoutException release check, and into the generic tail.
        // Do not "fix" that by widening this line: matching a code here would pull genuine socket/parse
        // timeouts and the stuck detector into one bucket with one recovery, and they need different ones.
        //
        // WHAT THE GENERIC TAIL THEN DOES, measured on 1059 and contradicting the earlier scoping of a
        // StuckPlayerDetector threshold change: it does NOT consume the retry/skip budget on a first
        // occurrence. The tail emits the non-fatal, does last/currentRetries bookkeeping (currentRetries
        // resets to 0 because the root-cause class changed), falls past BOTH recordSkip gates, and takes
        // the else branch - replaceMediaItem(withRetry) then prepare() + play(). The budget is touched only
        // once the same class repeats to maxRetries, or the item's own retries reach maxSingleItemRetries.
        // It also DOES arm the watchdog: stopInternal drives STATE_IDLE (which cancels the watchdog and
        // abandons focus), and the tail's prepare() then drives STATE_BUFFERING - a real transition. The
        // 1059 timeline confirms it end to end: detector at 10:32:09, breaker trip at 10:32:39, exactly
        // 3 x (5s retry + 5s skip) later.
        // The one caveat that DOES survive: at a lowered threshold it can fire on a genuinely slow cold
        // resolve, so it still needs reconciling with RESOLVE_GRACE_MS = 25_000 before the threshold moves.
        // ⚠⚠ [2026-10-03] NOW UNREACHABLE, AND KEPT ANYWAY - READ THIS BEFORE DELETING IT. The
        // isStreamStall hold branch above claims both of these types and returns, so `isTimeout` is false
        // on every input that used to make it true. It is NOT dead code to be tidied: it is the belt for
        // the case where a future branch above is reordered or narrowed, and the silent-skip family it
        // feeds is the correct FALLBACK behaviour if that ever happens. Leaving it costs one `is` check.
        // What it used to do, recorded because it is the defect being fixed: a 10s getContentLength
        // timeout reached the silent-skip family and skipped the track on the FIRST occurrence, with no
        // retry at our layer and - because RawDataSource rethrew the CancellationException untouched -
        // none at media3's either.
        val isTimeout = rootCause is TimeoutCancellationException || rootCause is SocketTimeoutException

        // Benign media3 datasource teardown race — suppressed, but counted. The player/cache is torn down
        // while a load is still closing (the stop()+prepare() churn from the watchdog and skip paths) and
        // one of media3's checkState() lifecycle assertions fires. The throwing frame MOVES around the
        // close() cascade — SimpleCache.commitFile inlined into CacheDataSink one report, TeeDataSource
        // .close the next — which is why this matches a family rather than a single class.
        //
        // ⚠️ MATCH ON RUNTIME NAMES, NEVER ON LITERAL SOURCE NAMES. This guard has been written three
        // times and twice shipped broken:
        //   3c438db6 (Jun 17)  className == SimpleCache::class.java.name   — correct but too narrow:
        //                      R8 INLINES SimpleCache.commitFile into CacheDataSink, so no SimpleCache
        //                      frame exists in the trace at all.
        //   f6464c00 (Jun 23)  className.contains("SimpleCache")           — BROKEN in release.
        //   3707e4c9 (Jul 1)   className.startsWith("androidx.media3.datasource.") — BROKEN in release,
        //                      then deleted as dead code by fe71e813 (Jul 3).
        // proguard-rules.pro has no media3 keep rules, so these classes ARE obfuscated: the frames read
        // xw / zs4 / zw / m04 / gm4 in a release build and no literal string can ever match them.
        // Comparing StackTraceElement.className against Class.getName() compares two RUNTIME names, so it
        // survives both renaming and horizontal merging (a merged class reports its host's name on both
        // sides). Only inlining defeats it, which is why the set spans the whole cascade.
        //
        // message == null is load-bearing twice over: media3's bare checkState(boolean) throws a
        // message-less ISE, and it keeps this disjoint from the is401 branch above, which matches an
        // IllegalStateException carrying "HTTP 401"/"HTTP 403" and must keep its retry.
        //
        // ⚠⚠ [CORRECTED 2026-10-15] GATED ON A TEARDOWN ACTUALLY BEING IN FLIGHT. Until
        // now the three conditions below were the WHOLE test, so ANY message-less ISE from this
        // cascade was swallowed - including one raised on a LIVE load, which is not a race and is not
        // benign. Measured (build 1127, retraced against its own mapping.txt): the user dragged the
        // seek bar mid-song, which left a cache hole (cachedBytes=4134653 of contentLength=7054105),
        // played to the end, and the final close() hit
        // SimpleCache.commitFile's `checkState(cachedContent.isFullyLocked(...))` (SimpleCache.java:411,
        // inlined into CacheDataSink.closeCurrentOutputStream:278, reached from
        // ProgressiveMediaPeriod.load's finally). This branch absorbed it, returned, and left the
        // player sitting in ERROR on "Can't play this track" with NO skip, NO retry and NO report -
        // only a MEMORY_ONLY count. The guard worked exactly as written; what was wrong is that it
        // never asked whether a teardown was happening.
        // ⚠️ THE THREE LEGITIMATE CASES, FROM THIS GUARD'S OWN HISTORY ABOVE, each with the
        // marker that now names it:
        //   1. SERVICE DESTROY - the player, session and SimpleCache are released while a load is
        //      still closing. This is the Jun 17 origin (3c438db6, "SimpleCache teardown race") and
        //      the scenario PlayerService.getCache's note describes, where spans outlive their files.
        //      Marker: isDestroying(), set at the TOP of PlayerService.onDestroy.
        //   2. WATCHDOG stop()+prepare() CHURN - the buffering watchdog re-prepares under a load.
        //      Marker: internalSeekInFlight, which already brackets exactly that re-prepare.
        //   3. ERROR-SKIP CHURN - an onPlayerError skip tears a load down mid-close.
        //      Marker: involuntarySkipInFlight, which already brackets exactly that skip.
        // Outside those three the ISE falls through to the generic tail below, which is the correct
        // destination and NOT a new mechanism: replaceMediaItem(withRetry) + prepare() + play().
        // ⚠️ AND THE FALL-THROUGH IS BOUNDED AND CLEARS THE ERROR, which are the two
        // things that make it safe to stop swallowing. prepare() clears the player error (the Aug 11
        // AA fix - a session left in STATE_ERROR is what a head unit gets stuck on), and the retry
        // cannot loop: withRetry increments `retries`, maxSingleItemRetries is 1, so the SECOND
        // arrival takes the `retries >= maxSingleItemRetries` arm - recordSkip, breaker check,
        // skipInvoluntarily - and maxConsecutiveUnavailableSkips (3) stops playback after three such
        // tracks. One retry per item, three items, then stop.
        // ⚠️ A RE-READ CAN GENUINELY SUCCEED HERE, which is why retrying is not merely
        // tidier than stalling: the fall-through re-resolves and re-reads, and a re-read over a holed
        // cache now fetches the hole from upstream rather than failing on it.
        // ⚠⚠ [CORRECTED 2026-12-09] THE LINE ABOVE WAS WRONG WHILE THE OVER-READ EXISTED, and the June
        // absorb (3c438db6, isSimpleCacheError) had hidden this error rather than fixed it. The likely cause of
        // the commitFile checkState above (SimpleCache.java:411, 1.11.1) is RawDataSource.read returning more than
        // its DataSpec's length: CacheDataSource opens a cache gap that ends at later cached data with exactly the
        // gap's length and moves on only when the source ends, so the uncapped Deezer stream ran past the gap's end
        // and the cache sink wrote outside its locked range. Inferred from media3 and our source, not yet seen in a
        // capture. Under that mechanism a re-read did NOT succeed: the failed piece is never committed and the data
        // after the gap stays cached, so the retry met the same gap end and failed the same way, then skipped.
        // LengthSizedCacheDataSink (2026-11-10) did not cause it; its smaller pieces make the overrun fail during a
        // write rather than at close (the 1127 shape above). RawDataSource.read is capped as of 2026-12-09; see it.
        val isTeardownInFlight =
            isDestroying() || internalSeekInFlight || involuntarySkipInFlight
        val isDataSourceTeardownRace = isTeardownInFlight
            && rootCause is IllegalStateException
            && rootCause.message == null
            && rootCause.stackTrace.any { it.className in dataSourceRuntimeClassNames }
        if (isDataSourceTeardownRace) {
            healthMonitor?.report(
                HealthMonitor.DataSourceTeardownRaceException(rootCause),
                HealthMonitor.Scope.MEMORY_ONLY, 10 * 60 * 1000L
            )
            return
        }

        if (is401) {
            val currentMediaId = mediaItem?.mediaId
            // [2026-12-17] Log text only: the code is the one actually received (is401 covers 401 and 403), and the
            // retry re-resolves through the song's own extension, which is a fresh TRACK_TOKEN only for Deezer.
            val authCode = (rootCause as? HttpDataSource.InvalidResponseCodeException)?.responseCode?.toString()
                ?: if (rootCause.message?.contains("HTTP 403") == true) "403" else "401"
            // [2026-12-18] Up to AUTH_RETRY_MAX (2) fresh links per song within AUTH_RETRY_WINDOW_MS (30 s), R4's URL refresh
            // budget (PlaybackRecoveryBudget). Was one per song, and shared with the buffering watchdog through
            // retriedMediaId, so a 403 after a watchdog retry skipped at once (1202: Bridge Over Troubled Water). The two
            // budgets are separate now in that direction only: a fresh-link retry still sets retriedMediaId, so it still
            // counts as the watchdog's one retry for the song, as before. Same resume at the saved position.
            val now = SystemClock.elapsedRealtime()
            if (authRetryMediaId != currentMediaId) {
                authRetryMediaId = currentMediaId
                authRetryTimes.clear()
            }
            authRetryTimes.removeAll { now - it > AUTH_RETRY_WINDOW_MS }
            if (authRetryTimes.size < AUTH_RETRY_MAX) {
                authRetryTimes.add(now)
                retriedMediaId = currentMediaId
                retriedWatchdogCount = 1
                Log.d("GladixPlayback", "onPlayerError: $authCode for $currentMediaId, retrying with stop/prepare (re-resolve)")
                val savedIndex = player.currentMediaItemIndex
                val savedPosition = player.currentPosition
                player.stop()
                internalSeek { retrySeek(savedIndex, savedPosition) }
                player.prepare()
                if (wasPlaying) {
                    player.play()
                    requestAudioFocus()
                }
                return
            }
            authRetryMediaId = null
            authRetryTimes.clear()
            retriedMediaId = null
            retriedWatchdogCount = 0
            Log.d("GladixPlayback", "onPlayerError: $authCode retry exhausted for $currentMediaId, skipping")
            // fall through to silent skip below
        }

        // ExtensionNotFoundException = the track's extension was UNINSTALLED (removed) while queued. Disabled
        // extensions stay in the music flow and getExtensionOrThrow returns them (they don't throw this), so
        // this is removed-only. It's a synchronous list.find miss — instant, no network, and no retry can
        // ever succeed — so it joins the silent-skip family but is EXEMPT from the consecutiveUnavailableSkips
        // circuit breaker: that cap throttles retry-loop storms (CDN/token), whereas skipping a dead-extension
        // track is free. Only the end-of-queue bound below applies, so we skip past e.g. 30 removed-Spotify
        // tracks straight to the live-extension track at 31.
        // ⚠⚠ GATED ON id != null, AND THAT GATE IS THE FIX FOR A SILENT TOTAL FAILURE.
        // The type carries two conditions (see its own note): a NON-NULL id is a CONFIG fact - the
        // user uninstalled an extension - where skipping is free and exempting the breaker is right.
        // A NULL id is a DATA fault: the item reached us carrying no extension stamp, which means
        // something in OUR pipeline destroyed it. Those must be COUNTED.
        // WHAT THE UNGATED VERSION COST, measured 2026-10-15 on build 1126: Cached's slim allowlist
        // had been dropping `extension_id` from every cached playlist track since d221f4c2, so a
        // 25-track Unified queue raised ExtensionNotFoundException(null) on every item and raced to
        // the end in under 0.5 s - with no recordSkip, no breaker trip and no Crashlytics report,
        // because this line took the exemption written for uninstalled extensions. A total playback
        // failure produced no evidence at all.
        val isExtensionRemoved = rootCause is ExtensionNotFoundException && rootCause.id != null
        if (isMissingFile || is401 || isMalformedContent || isTimeout || isExtensionRemoved) {
            if (!isExtensionRemoved) {
                recordSkip(rootCause, error, probeDetail())
                if (breakerTripped()) {
                    reportAndResetConsecutiveSkips(mediaItem?.extensionId, "stop")
                    player.stop()
                    return
                }
            }
            val hasMore = player.hasNextMediaItem()
            if (!hasMore) {
                // Queue exhausted. For a removed-extension run, surface ONE message iff NOTHING resolved to
                // READY since the queue was last set (resolvedSinceQueueReplace) — i.e. the whole queue was
                // unplayable — so a normal session that merely ends on a couple of removed tracks stays
                // silent. messageFlow = user snackbar, no Crashlytics (expected input, not a bug).
                // The other cases here take stopOnError's generic message under the same condition, so at
                // most one message shows.
                stopOnError(
                    if (isExtensionRemoved) R.string.removed_extension_playback_stopped
                    else R.string.playback_error_generic
                )
                return
            }
            if (isAndroidAutoConnected()) {
                launchInvoluntarySkip {
                    player.pause()
                    delay(50)
                    skipInvoluntarily()
                    player.prepare()
                    if (wasPlaying) player.play()
                }
            } else {
                skipInvoluntarily()
                player.prepare()
                if (wasPlaying) player.play()
            }
            return
        }

        // Media3's own RELEASE diagnostic, not a playback failure. ExoPlayerImpl.release() emits this
        // through EVENT_PLAYER_ERROR when a renderer misses the releaseTimeoutMs budget, then finishes
        // teardown unconditionally and sets playerReleased = true — so the player IS released, there is
        // no playback left to recover, and the report names nothing we can act on. It reached the
        // generic tail below and was recorded as a PlayerException (build 1036, Pixel 10).
        // Scoped to TIMEOUT_OPERATION_RELEASE ONLY: Media3 raises two other operations
        // (SET_FOREGROUND_MODE, DETACH_SURFACE) on a LIVE player, and those are genuine faults that
        // must keep reporting. Returning here also skips the retry bookkeeping below, which is correct
        // — nothing should be retried on a player that is being torn down.
        val releaseTimeout = generateSequence(cause) { it.cause }
            .filterIsInstance<ExoTimeoutException>()
            .firstOrNull()
            ?.timeoutOperation == ExoTimeoutException.TIMEOUT_OPERATION_RELEASE
        if (releaseTimeout) return

        // STALL DETAIL, ATTACHED HERE BECAUSE NOTHING ELSE ON THIS PATH CAN CARRY IT. A first
        // StuckPlayerException reaches neither recordSkip gate below (see the isTimeout note above: the
        // tail does not consume the retry budget on a first occurrence), so probeDetail() — which only
        // ever travels as recordSkip's `detail` — is structurally unreachable for it. The two reports on
        // 2026-09-05 arrived with nothing attached for exactly that reason.
        // Written BEFORE the emit: throwableFlow.emit is launched asynchronously, so the key must already
        // be set when App.kt's collector reaches recordException.
        val stuck = generateSequence(cause) { it.cause }
            .take(MAX_CAUSE_DEPTH)
            .filterIsInstance<StuckPlayerException>()
            .firstOrNull()
        if (stuck != null) CrashKeys.onStuckDetail(stuckDetail(stuck))

        scope.launch { throwableFlow.emit(PlayerException(mediaItem, cause)) }

        val old = last
        last = rootCause::class
        if (old != null && old == last) currentRetries++
        else currentRetries = 0

        if (mediaItem == null) return
        val retries = mediaItem.retries

        // [2026-12-21] Deezer's own 5xx text (serverFaultOf) lands here. The same two-songs rule as the 5xx branch.
        if (serverFault == "5xx" && (currentRetries >= maxRetries || retries >= maxSingleItemRetries) &&
            canHold && wasPlaying && serverFailsEverySong("5xx", mediaItem, error)
        ) {
            currentRetries = 0
            last = null
            holdForServerFault(mediaItem)
            return
        }

        if (currentRetries >= maxRetries) {
            currentRetries = 0
            last = null
            // Split from the old single "…, skipping" line: that fired BEFORE the breaker check below, so it
            // claimed a skip on the very run that stopped instead — which is why a trip was invisible in a
            // logcat capture. This line states only the fact (retries are done); the outcome is logged by
            // whichever branch actually runs (the breaker's own line inside reportAndResetConsecutiveSkips,
            // or the "skipping" line below).
            Log.d("GladixPlayback", "onPlayerError: maxRetries exhausted for ${mediaItem.mediaId}")
            recordSkip(rootCause, error, probeDetail())
            if (breakerTripped()) {
                reportAndResetConsecutiveSkips(mediaItem.extensionId, "stop")
                player.stop()
                return
            }
            val hasMore = player.hasNextMediaItem()
            if (!hasMore) {
                player.stop()
                return
            }
            Log.d("GladixPlayback", "onPlayerError: skipping ${mediaItem.mediaId}")
            if (isAndroidAutoConnected()) {
                launchInvoluntarySkip {
                    player.pause()
                    delay(50)
                    player.seekTo(player.currentMediaItemIndex, 0)
                    skipInvoluntarily()
                    player.prepare()
                    if (wasPlaying) player.play()
                }
            } else {
                player.seekTo(player.currentMediaItemIndex, 0)
                skipInvoluntarily()
                player.prepare()
                if (wasPlaying) player.play()
            }
            return
        }
        if (retries >= maxSingleItemRetries) {
            // Per-item retries are exhausted, so this IS a skip and must advance the breaker like every other
            // skip site — see recordSkip's contract above ("called at every skip site"), which this violated.
            // The omission is why a 3-strike breaker needed SIX tracks to trip: only the currentRetries >=
            // maxRetries path counted, and it zeroes currentRetries each time it fires, so the alternating
            // per-item skips were invisible to the breaker. Now 3 tracks, matching the documented intent.
            // Ordering mirrors every other counted site exactly (recordSkip -> breaker -> end-of-queue ->
            // skip). The breaker check belongs HERE rather than being left to the next site that happens to
            // check: incrementing without deciding is precisely the count/decision drift recordSkip guards
            // against, and it would defer the trip by an unbounded number of tracks.
            Log.d("GladixPlayback", "onPlayerError: item retries exhausted for ${mediaItem.mediaId}")
            recordSkip(rootCause, error, probeDetail())
            if (breakerTripped()) {
                reportAndResetConsecutiveSkips(mediaItem.extensionId, "stop")
                player.stop()
                return
            }
            val hasMore = player.hasNextMediaItem()
            if (!hasMore) {
                player.stop()
                return
            }
            skipInvoluntarily()
        } else {
            // ⚠️ [PARKED 2026-10-15] THIS RE-RESOLVES THE STREAM, NOT THE TRACK. withRetry
            // sets loaded=false so the whole StreamableLoader.load runs again, but its loadTrack goes
            // through Cached.loadMedia with preferCache = true and gets the SAME cached Track back. So a
            // stale cached Track - one built by an older extension version, for instance - cannot
            // self-heal here: it fails identically on every pass until maxSingleItemRetries above skips
            // it. Workaround for a user hitting it: Clear cache (the kache is in cacheDir).
            // THE PARKED FIX, ITS RISKS AND ITS BUILD TRIGGER ARE AT MediaItemUtils.withRetry. Do not
            // re-derive them here, and do not widen this branch's retry budget to compensate - more
            // passes of an identical resolve cannot help.
            retryCurrent(mediaItem)
        }
        player.prepare()
        if (wasPlaying) player.play()
    }
}

// ⚠️ THIS IS THE THIRD OF THREE ERROR CLASSIFIERS AND THE THREE ARE NOT INTERCHANGEABLE:
// ExceptionUtils.getTitle/getFinalTitle (phone snackbar, byte-for-byte frozen), ErrorCategory.classify()
// (AA head unit, enum {Network, LoginOrAuth, Generic}, kept in lockstep with getTitle by
// ErrorCategoryTest), and this raw predicate walk. This one exists BECAUSE classify()'s enum cannot
// express the distinctions its callers need - DNS/connection failures must hold and never skip while
// mid-stream socket resets retry once then skip, and PlayerRadio.throwBridge needs "parse-schema drift"
// where classify() can only say Generic.
// ⚠️ THAT IS AN ARGUMENT ABOUT AXIS AND COST, NOT ABOUT classify() BEING FROZEN - IT IS NOT.
// It was extended on 2026-08-19 (ConnectException / NoRouteToHostException, previously DNS-only), with
// getTitle changed in step and drift guards added to ErrorCategoryTest; that lockstep is the procedure for
// extending it. The reason not to extend it for these callers is that its enum is a USER-FACING
// presentation axis - Network / LoginOrAuth / Generic - and none of them want to tell the user anything
// different; they want a predicate at one call site. Promoting this walk to file level is consistent with
// that origin - one shared predicate walk, not a fourth classifier.
//
// ⚠⚠ THE ONE CHAIN WALKER. Used by onPlayerError's network classification above and by
// PlayerRadio's YTM throw-bridge. File-level and internal rather than private-to-the-class precisely so
// there is never a second copy: the whole point of the note at its former call site is that type-checking a
// WRAPPED exception against a non-chain-walking accessor silently never matches, and two walkers that could
// drift would reintroduce that risk by a different route.
internal fun Throwable.anyCause(predicate: (Throwable) -> Boolean): Boolean =
    generateSequence(this) { it.cause }.any(predicate)

// ⚠⚠ "DOES THIS SONG NEED THE NETWORK TO PLAY?" - THE NETWORK HOLD'S GATE. A song of the Offline
// extension (local MediaStore files) does not, and neither does a download: that is the SAME test
// StreamableLoader.loadServer uses to serve the file (`downloaded` non-empty and serverIndex ==
// servers.size, which PlayerService.selectServerIndex picks whenever downloads exist). Everything else
// does. A local song wrapped by another extension (Unified) reads as network here; onPlayerError's
// isMissingFile belt still keeps its file errors on today's skip.
internal fun MediaItem.needsNetwork(): Boolean {
    if (extensionId == OfflineExtension.metadata.id) return false
    val files = downloaded
    return files.isNullOrEmpty() || serverIndex != track.servers.size
}
