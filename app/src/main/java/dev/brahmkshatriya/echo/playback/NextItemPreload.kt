package dev.brahmkshatriya.echo.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultAllocator
import dev.brahmkshatriya.echo.cast.CastState
import dev.brahmkshatriya.echo.common.models.NetworkConnection
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.extensions.ExtensionBackgroundPause
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLiveStream
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.listener.needsNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * [2026-12-04] Resolves the NEXT song while the current one plays (GitHub #5: a Combine song Deezer refuses used to make
 * the listener wait through the whole resolve at the transition), with Media3's PreloadConfiguration on the main player.
 * RESOLVE ONLY: [ResolveOnlyLoadControl] refuses every preload buffer, so the preload prepares the next song's source
 * (StreamableMediaSource.prepareSourceInternal: the extension's resolve, Combine's search included) and creates its
 * period, and stops there: MaskingMediaPeriod.createPeriod prepares the real period only once a callback is set
 * (media3 1.11.1, MaskingMediaPeriod.java:132-139), which a preload with no loading allowed never sets. No stream
 * is opened and nothing is buffered until Media3's ordinary next-period enqueue (~50 s before the end, see the
 * LoadControl note in PlayerService.createExoplayer), which reuses the preloaded holder
 * (MediaPeriodQueue.enqueueNextMediaPeriodHolder -> removePreloadedMediaPeriodHolder).
 *
 * HISTORY: scoped Aug 1-3 (PRELOAD-DEPTH-DIAG). The Aug 3 probe showed the next song resolved ahead (URL ready) with
 * ~0 buffered, and no harm was seen; it was reverted only as redundant, on a "whole queue resolves eagerly" claim that
 * was never observed (Media3 preloads the next window only: MediaPeriodQueue.invalidatePreloadPool). R2 ships a 20 s
 * preload target on its main player; this one buffers nothing.
 *
 * WHAT IS GATED, AND WHY EACH: off (PreloadConfiguration.DEFAULT) while casting (the local player is not the one
 * playing), when the next song is live (GLADIX_LIVE; a live source is never resolved early), and under repeat-one (the
 * "next" song is the current one). ⚠️ Toggling the configuration releases the preload pool
 * (MediaPeriodQueue.invalidatePreloadPool with TIME_UNSET), so it is set only when the answer changes, never toggled
 * to sequence a resolve; the READY wait in PlayerState.awaitCurrentReady does that instead.
 * ⚠️ A RESTORED QUEUE HAS NO LIVE FLAG: HistoryEntity.toSlimKeepingRoutingKeys does not keep GLADIX_LIVE, so a live
 * song restored as the next item gets one resolve-only preload. No connection is opened (see above); not widened here
 * because toSlim's key list feeds the other live gates too.
 */
@OptIn(UnstableApi::class)
class NextItemPreload(
    private val app: App,
    private val scope: CoroutineScope,
    private val state: PlayerState,
    // The inner main player: owns the preload configuration, and its states are real (ShufflePlayer fakes READY).
    private val exoPlayer: ExoPlayer,
    // The ShufflePlayer: every queue edit goes through it so its `original` list stays in step (the same player
    // PlayerEventListener.reresolveNextIfFailed uses). Its indices are exoPlayer's: the shuffle is a physical reorder.
    private val player: Player,
    private val crossfade: () -> CrossfadeController?,
) : Player.Listener {

    fun start() {
        exoPlayer.addListener(this)
        update()
        scope.launch(Dispatchers.Main) { CastState.castingFlow.collect { update() } }
        // [2026-12-07] Re-evaluated when an extension's background pause starts (ExtensionBackgroundPause). A pause that
        // ends is picked up at the next transition or queue change, like every other input here.
        scope.launch(Dispatchers.Main) { ExtensionBackgroundPause.paused.collect { update() } }
        // Network type change (Wi-Fi <-> mobile): the quality is chosen at resolve time from app.isUnmetered
        // (PlayerService's select), so a next song resolved on the other network type holds the wrong quality. The
        // existing signal, no new receiver. NotConnected is skipped: a resolve that failed offline is
        // PlayerEventListener.reresolveNextIfFailed's.
        scope.launch(Dispatchers.Main) {
            var last: NetworkConnection? = null
            app.networkFlow.collect { now ->
                if (now == NetworkConnection.NotConnected) return@collect
                val before = last
                last = now
                if (before != null && before != now) reresolveNext()
            }
        }
    }

    // Stale results: see STALE_MS. Runs ONLY WHILE PLAYING: started and cancelled by onIsPlayingChanged, so a paused
    // player has no timer and nothing is re-resolved; after a long pause, reresolveCurrentIfStale covers the song that
    // becomes current. It runs on PlayerService's scope, which onDestroy cancels, so it also ends with the service
    // (Media3's 10-minute idle teardown included). A coroutine delay holds no wake lock and does not touch the session's
    // "user engaged" state, so it cannot keep the service alive.
    private var staleJob: Job? = null

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        staleJob?.cancel()
        staleJob = if (!isPlaying) null else scope.launch(Dispatchers.Main) {
            while (isActive) {
                delay(STALE_CHECK_MS)
                if (exoPlayer.isPlaying && nextStale()) reresolveNext()
            }
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        // Read the state now, not READY-later: on an auto advance to an already buffered song exoPlayer is READY at
        // this callback and no new READY may follow.
        state.currentReady.value =
            mediaItem?.mediaId to (exoPlayer.playbackState == Player.STATE_READY)
        update()
        if (mediaItem != null && reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
            scope.launch(Dispatchers.Main) { reresolveCurrentIfStale(mediaItem.mediaId) }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState != Player.STATE_READY) return
        val id = exoPlayer.currentMediaItem?.mediaId
        if (state.currentReady.value != (id to true)) state.currentReady.value = id to true
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) = update()
    override fun onRepeatModeChanged(repeatMode: Int) = update()
    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = update()

    private fun nextItem(): Pair<Int, MediaItem>? {
        val index = player.nextMediaItemIndex
        if (index == C.INDEX_UNSET || index == player.currentMediaItemIndex) return null
        return index to player.getMediaItemAt(index)
    }

    private fun update() {
        val next = nextItem()?.second
        val on = !CastState.isCasting && exoPlayer.repeatMode != Player.REPEAT_MODE_ONE &&
            next != null && !next.isLiveStream && !pausedExtension(next)
        val target = if (on) TARGET_PRELOAD_US else ExoPlayer.PreloadConfiguration.DEFAULT.targetPreloadDurationUs
        // PreloadConfiguration has no equals(), so compare the one field; setting it unchanged would still rebuild.
        if (exoPlayer.preloadConfiguration.targetPreloadDurationUs != target)
            exoPlayer.preloadConfiguration =
                if (on) ExoPlayer.PreloadConfiguration(TARGET_PRELOAD_US) else ExoPlayer.PreloadConfiguration.DEFAULT
    }

    // Near the end the next song may already be buffering from the preloaded result (Media3's ordinary enqueue) and a
    // crossfade may be armed on it, so it is left alone there.
    // [2026-12-07] The next song's extension is in a background pause (ExtensionBackgroundPause): no early resolve, so it
    // resolves at the transition as before the preload existed. The id costs a decode of the item's state
    // (MediaItemUtils.extensionId), so it is read only while some pause is running.
    private fun pausedExtension(item: MediaItem): Boolean {
        if (!ExtensionBackgroundPause.anyPaused()) return false
        return ExtensionBackgroundPause.isPaused(runCatching { item.extensionId }.getOrNull())
    }

    private fun nearEnd(): Boolean {
        val duration = exoPlayer.duration
        return duration != C.TIME_UNSET && duration - exoPlayer.currentPosition < NEAR_END_MS
    }

    private fun nextStale(): Boolean {
        val (_, item) = nextItem() ?: return false
        val age = state.resolvedAgeMs(item.mediaId) ?: return false
        return age > STALE_MS
    }

    /** The same replace as PlayerEventListener.reresolveNextIfFailed: withReresolve, so it is not a retry. */
    private fun reresolveNext() {
        if (CastState.isCasting || nearEnd()) return
        val (index, item) = nextItem() ?: return
        if (item.isLiveStream || !item.needsNetwork()) return
        if (pausedExtension(item)) return
        // Nothing resolved or resolving yet: it will resolve on the current network when its turn comes.
        if (state.resolvedAgeMs(item.mediaId) == null && state.resolvesFor(item.mediaId) == 0) return
        player.replaceMediaItem(index, MediaItemUtils.withReresolve(item))
    }

    /**
     * A song that became current on a result older than STALE_MS, with nothing buffered from it yet, is resolved again
     * before it opens. Not during a crossfade overlap (main's new song is the incoming leg), and not when bytes are
     * already in hand: those play, and a later open on the old result is the 401/403 retry's (see the report).
     */
    private fun reresolveCurrentIfStale(mediaId: String) {
        val item = player.currentMediaItem ?: return
        if (item.mediaId != mediaId || CastState.isCasting) return
        if (crossfade()?.isOverlapping == true) return
        if (item.isLiveStream || !item.needsNetwork()) return
        val age = state.resolvedAgeMs(mediaId) ?: return
        if (age <= STALE_MS) return
        if (exoPlayer.bufferedPosition - exoPlayer.currentPosition > 1_000) return
        player.replaceMediaItem(player.currentMediaItemIndex, MediaItemUtils.withReresolve(item))
    }

    /**
     * The main player's LoadControl: the values of PlayerService.createExoplayer's Builder line exactly (generic setters
     * only, so build() mirrors them onto the local-playback fields; read from DefaultLoadControl.Builder.build(), media3
     * 1.11.1, and its constants), passed to the protected constructor (DefaultLoadControl.java:601) because the
     * Builder cannot make a subclass. Keep the two in step: a change to one is a change to both players.
     * The one difference: [shouldContinuePreloading] is false, so a preloaded period is never loaded. The stock
     * method (DefaultLoadControl.java:832-840) returns false only while any player is loading.
     */
    class ResolveOnlyLoadControl : DefaultLoadControl(
        DefaultAllocator(/* trimOnReset= */ true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
        /* minBufferMs= */ 50_000,
        /* minBufferForLocalPlaybackMs= */ 50_000,
        /* maxBufferMs= */ 50_000,
        /* maxBufferForLocalPlaybackMs= */ 50_000,
        /* bufferForPlaybackMs= */ 1_000,
        /* bufferForPlaybackForLocalPlaybackMs= */ 1_000,
        /* bufferForPlaybackAfterRebufferMs= */ 2_000,
        /* bufferForPlaybackAfterRebufferForLocalPlaybackMs= */ 2_000,
        /* targetBufferBytes= */ DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES,
        /* prioritizeTimeOverSizeThresholds= */ false,
        /* prioritizeTimeOverSizeThresholdsForLocalPlayback= */ false,
        /* backBufferDurationMs= */ DefaultLoadControl.DEFAULT_BACK_BUFFER_DURATION_MS,
        /* retainBackBufferFromKeyframe= */ DefaultLoadControl.DEFAULT_RETAIN_BACK_BUFFER_FROM_KEYFRAME,
        // The Builder's map, as its constructor fills it.
        mapOf(PlayerId.PRELOAD.name to DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES_FOR_PRELOAD),
    ) {
        override fun shouldContinuePreloading(
            playerId: PlayerId,
            timeline: Timeline,
            mediaPeriodId: MediaSource.MediaPeriodId,
            bufferedDurationUs: Long,
        ) = false
    }

    companion object {
        // Any value other than TIME_UNSET turns the preload on; what it would buffer is refused above.
        private const val TARGET_PRELOAD_US = 5_000_000L
        private const val NEAR_END_MS = 120_000L
        private const val STALE_CHECK_MS = 60_000L
        /**
         * 30 min, PROPOSED, not measured. Nothing in source states how long a resolved stream URL lives, nor the
         * own-account 128 token of the Oct 27-30 work. A preload is what makes a result old before it is used (a 6-min
         * song holds its next song's result 6 min; a long mix, far longer). The check keeps the next song's result
         * under this age until it is near the end.
         */
        private const val STALE_MS = 30 * 60_000L
    }
}
