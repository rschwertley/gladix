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
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.extensions.ExtensionBackgroundPause
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLiveStream
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.listener.needsNetwork
import dev.brahmkshatriya.echo.playback.source.RawDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * [2026-12-04] Resolves the NEXT song while the current one plays (GitHub #5: a Combine song Deezer refuses used to make
 * the listener wait through the whole resolve at the transition), with Media3's PreloadConfiguration on the main player.
 * The preload prepares the next song's source (StreamableMediaSource.prepareSourceInternal: the extension's resolve,
 * Combine's search included) and creates its period. Media3's ordinary next-period enqueue
 * (MediaPeriodQueue.enqueueNextMediaPeriodHolder -> removePreloadedMediaPeriodHolder) and a Next tap's seek (whose
 * window sequence number MediaPeriodQueue.resolvePeriodUidToWindowSequenceNumber takes from the preload pool) both
 * reuse that holder, so its loader and cache writer carry on as the current song's.
 * WHAT IT LOADS IS [ResolveOnlyLoadControl]'s CALL, decided per song from the source it resolved to:
 *  - Raw (Deezer): resolve only. Every preload buffer is refused, so MaskingMediaPeriod.createPeriod never prepares the
 *    real period (it waits for a callback, media3 1.11.1 MaskingMediaPeriod.java:132-139). No stream is opened until
 *    Media3's ordinary enqueue (~50 s before the end, see the LoadControl note in PlayerService.createExoplayer).
 *    [CORRECTED 2026-12-18] Deezer's Raw songs BUFFER AHEAD now, like Http, with their stream opened in two: a first
 *    range of ~25 s of bytes for the format, then the rest when the load reaches it, after the tap (RawDataSource's split
 *    open, ResolveOnlyLoadControl.buffersAhead). The 1112-1114 dead-connection stalls no longer stand against it: since
 *    dbe877a9 OkHttp's own read timeout fires first and its ping drops the dead connection, on the open and on reads.
 *    Deezer CDN links last ~20 h (2026-08-03 record), so a preloaded link does not expire before the tap. Other Raw
 *    extensions (Spotify) stay resolve only.
 *  - [2026-12-17] Http (YouTube Music, a Combine song that resolved there, OpenGonic, downloads): BUFFERS AHEAD. Until
 *    this date it was resolve only too, which left the stream open for after the tap. Measured 2026-12-17 (phone,
 *    Wi-Fi, YouTube Music alone, Next ~20 s into each song): the resolve had finished 18-40 s before every tap, and
 *    tap -> READY was still 0.7-0.9 s on good links and 3.0-3.7 s on slow ones. R2, which buffers ahead, reached
 *    PLAYING ~30 ms after the tap. COST: a progressive load pauses only every continueLoadingCheckIntervalBytes
 *    (Media3's default 1 MB, kept), so the preload loads ~1 MB (~50 s of Opus 160, ~8 s of FLAC), then PARKS WITH
 *    ITS CONNECTION OPEN (ProgressiveMediaPeriod.ExtractingLoadable.load blocks on loadCondition with the DataSource
 *    open) until the song becomes the loading period.
 *    [CORRECTED 2026-12-18] The 1 MB is no longer kept: the interval is 64 KiB (CHECK_INTERVAL_BYTES, StreamableMediaSource)
 *    and the target 20 s, so the preload buffers ~20 s of audio plus at most 64 KiB, whatever the bitrate. If the link dropped meanwhile, the resumed read fails after
 *    DefaultHttpDataSource's 8 s read timeout and Media3 reopens at once, behind the buffered audio. A preload that
 *    fails (403, timeout) is silent until the tap: the reused period then throws it as a source error to
 *    PlayerEventListener.onPlayerError, the same path as a failed open at the tap.
 *    [CORRECTED 2026-12-17] "Silent" hid a cost: Media3 kept retrying a refused preload every ~5 s until the tap (7 opens
 *    in 16 s in the 1202 capture). A refusal (401, 403, 404, 410) is now fatal at once (RefusedLinkPolicy), and the song is
 *    re-resolved once in the background ([reresolveRefused]) so the tap finds a fresh link. A timeout still retries.
 *  - [2026-12-17] Buffering ahead waits while the current song is not READY (PlayerState.mainReady): the 1202 capture
 *    showed the next song opening alongside a current song restarting after a watchdog or 403 retry.
 *
 * HISTORY: scoped Aug 1-3 (PRELOAD-DEPTH-DIAG). The Aug 3 probe showed the next song resolved ahead (URL ready) with
 * ~0 buffered, and no harm was seen; it was reverted only as redundant, on a "whole queue resolves eagerly" claim that
 * was never observed (Media3 preloads the next window only: MediaPeriodQueue.invalidatePreloadPool).
 * [CORRECTED 2026-12-17] "~0 buffered" did not show that nothing buffered: that probe could not tell a working preload
 * from a dead one. It logged only inside shouldContinuePreloading, which Media3 calls only while the preloading period
 * is not loading, with 0 until the period is prepared, and never again once it is fully preloaded
 * (ExoPlayerImplInternal.maybeContinuePreloading, MediaPeriodHolder.isFullyPreloaded, media3 1.11.1; 1.10.1 the same).
 * A working progressive preload loads a whole 1 MB chunk, past a 10 s target, before it could be asked again, so it
 * printed only the ~0 lines too. R1 and R2 DO buffer ahead (a 20 s target set once at player build): measured on R2
 * 2026-12-17, PLAYING ~30 ms after the tap on every preloaded skip.
 *
 * WHY UPSTREAM TURNED PRELOADING OFF, AND WHY THE REPEAT-ONE GATES MUST STAY. Upstream's f83b1ee6 (2025-05-26, "fix
 * stutter and repeat", in this repo's history) set PreloadConfiguration(C.TIME_UNSET) and made the resolve async again.
 * Read from it and its neighbours: the 1 s STUTTER went with runBlocking on the playback thread (removed by 1297d4f3,
 * restored by 79981a1f "but 1s stutter is back now", removed again by f83b1ee6); ours is async
 * (StreamableMediaSource.prepareSourceInternal's loadJob), so preloading does not bring it back. The REPEAT-MODE
 * "loading issues" (79981a1f) appeared only with an async resolve AND preloading together; the commits do not say how.
 * What is read: under REPEAT_ONE Media3's next window is the current one
 * (MediaPeriodQueue.getDefaultPeriodPositionOfNextWindow uses repeatMode), so the preload asks the PLAYING song's
 * source for a second period. That never happens here: update() turns the preload off under repeat-one and when the
 * next index is the current one (REPEAT_ALL on one song), and ResolveOnlyLoadControl refuses a preload whose song is
 * the current one. Keep all three.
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
        state.mainReady = exoPlayer.playbackState == Player.STATE_READY
        scope.launch(Dispatchers.Main) { state.refusedLinks.collect { reresolveRefused(it) } }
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
        mediaItem?.let { refusedReresolved.remove(it.mediaId) }
        if (mediaItem != null && reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
            scope.launch(Dispatchers.Main) { reresolveCurrentIfStale(mediaItem.mediaId) }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        state.mainReady = playbackState == Player.STATE_READY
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
        state.preloadNextId = next?.mediaId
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

    // Background re-resolves per song by [reresolveRefused], capped at REFUSED_TRIES. An entry is dropped when its song
    // becomes current, so a song that comes round again (repeat all) gets its tries again; the size cap only bounds songs
    // that were never played.
    private val refusedReresolved = HashMap<String, Int>()

    /**
     * [2026-12-17] The next song's link was refused at open (PlayerState.refusedLinks): re-resolve it now, so the tap
     * opens a fresh link instead of throwing the stored 403 into PlayerEventListener's stop/prepare retry. The same
     * replace as [reresolveNext], with its guards (not while casting, not near the end, where a crossfade may be armed on
     * the next song). The current song's own refusal is PlayerEventListener.onPlayerError's.
     * [2026-12-18] Up to REFUSED_TRIES (2) background re-resolves per song, was 1. In the 1203 capture two songs had
     * their preload link refused, got one background fresh link, had that refused too, and the tap needed a third
     * (~2 s). A refusal after the second fresh link is left to the tap. A try is counted even when reresolveNext's
     * guards stop it.
     */
    private fun reresolveRefused(mediaId: String) {
        if (mediaId != state.preloadNextId || mediaId == exoPlayer.currentMediaItem?.mediaId) return
        val tries = refusedReresolved[mediaId] ?: 0
        if (tries >= REFUSED_TRIES) return
        if (tries == 0 && refusedReresolved.size >= REFUSED_MAX) refusedReresolved.clear()
        refusedReresolved[mediaId] = tries + 1
        reresolveNext()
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
        // [2026-12-21] The replace starts the song at 0:00 (see PlayerEventListener.retryCurrent). Usually it is there anyway; a song
        // opened part-way in is put back.
        val position = player.currentPosition
        player.replaceMediaItem(player.currentMediaItemIndex, MediaItemUtils.withReresolve(item))
        if (position > 0L) player.seekTo(position)
    }

    /**
     * The main player's LoadControl: the values of PlayerService.createExoplayer's Builder line exactly (generic setters
     * only, so build() mirrors them onto the local-playback fields; read from DefaultLoadControl.Builder.build(), media3
     * 1.11.1, and its constants), passed to the protected constructor (DefaultLoadControl.java:601) because the
     * Builder cannot make a subclass. Keep the two in step: a change to one is a change to both players.
     * The one difference is [shouldContinuePreloading]. [2026-12-17] The name is from when it refused every preload
     * buffer; it now allows one for an Http song (see [buffersAhead]) and refuses everything else.
     * [CORRECTED 2026-12-18] And for a Deezer Raw song (see [buffersAhead]).
     */
    class ResolveOnlyLoadControl(private val state: PlayerState) : DefaultLoadControl(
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
        // Playback thread only (ExoPlayerImplInternal.maybeContinuePreloading), so one scratch pair is safe.
        private val window = Timeline.Window()
        private val period = Timeline.Period()

        /**
         * [2026-12-17] true to load the preloaded period, false to leave it resolved only. NOT the stock rule
         * (DefaultLoadControl.java:832-840, false while any player is loading): with this player's 50/50 buffer the
         * current song loads nearly all the time, so the stock rule would almost never let the next song load. How
         * much loads is Media3's: it stops asking once the period is fully preloaded (TARGET_PRELOAD_US, rounded up
         * to the check interval, [2026-12-18] 64 KiB, was 1 MB). Asked on every doSomeWork tick while the preload is
         * not loading, so it only looks things up. The mediaId check is the third repeat-one gate (see the class note): currentReady is the
         * main player's current song, written by this class's listener and safe to read from this thread.
         */
        override fun shouldContinuePreloading(
            playerId: PlayerId,
            timeline: Timeline,
            mediaPeriodId: MediaSource.MediaPeriodId,
            bufferedDurationUs: Long,
        ): Boolean {
            val periodIndex = timeline.getIndexOfPeriod(mediaPeriodId.periodUid)
            if (periodIndex == C.INDEX_UNSET) return false
            val windowIndex = timeline.getPeriod(periodIndex, period).windowIndex
            val item = timeline.getWindow(windowIndex, window).mediaItem
            val mediaId = item.mediaId
            // [2026-12-17] Not while the current song is stalled or restarting: the preload would share its link's bandwidth.
            if (!state.mainReady) return false
            if (mediaId == state.currentReady.value.first) return false
            // One ahead only (Aug 1 decision: N+1 is the depth; 2026-12-04 preload: one item ahead): in the last ~50 s Media3 preloads N+2, which would hold an idle connection through all of N+1.
            if (mediaId != state.preloadNextId) return false
            return buffersAhead(mediaId, item, state.servers[mediaId]?.getOrNull())
        }

        /**
         * [2026-12-17] Whether a resolved next song may buffer ahead: only when every source it resolved to is a non-live
         * Http source. Decided by what actually resolved, not by extension, so a Combine song follows its provider. Raw
         * (Deezer, whose open is a ranged GET plus decryption in AudioStreamProvider) and an unresolved or failed song
         * stay resolve only; a mixed server is refused rather than guessed.
         * [2026-12-18] Raw now buffers ahead too, for the Deezer extension only (a Combine song that resolved to Deezer
         * stays resolve only): one non-live Raw source whose rank RawDataSource.deezerFirstRangeBytes knows. Its stream
         * opens in two (RawDataSource's split open), so a parked preload holds ~25 s of bytes, not the song. Other Raw
         * extensions stay resolve only: Spotify's provider does not check the response status before decrypting, so an
         * error body would be cached as audio. Records the song in PlayerState.rawAheadId before returning true.
         */
        private fun buffersAhead(mediaId: String, item: MediaItem, server: Streamable.Media.Server?): Boolean {
            val sources = server?.sources
            if (sources.isNullOrEmpty()) return false
            if (sources.all { it is Streamable.Source.Http && !it.isLive }) return true
            val raw = sources.singleOrNull() as? Streamable.Source.Raw ?: return false
            if (raw.isLive || RawDataSource.deezerFirstRangeBytes(raw.quality) == null || !isDeezer(mediaId, item))
                return false
            state.rawAheadId = mediaId
            return true
        }

        // [2026-12-18] The last song checked, so its state is decoded (MediaItemUtils.extensionId) once per song rather
        // than on every tick. Playback thread only, like window and period above.
        private var deezerCheckedId: String? = null
        private var deezerChecked = false
        private fun isDeezer(mediaId: String, item: MediaItem): Boolean {
            if (mediaId != deezerCheckedId) {
                deezerChecked = runCatching { item.extensionId }.getOrNull() == ExtensionLoader.DEEZER_ID
                deezerCheckedId = mediaId
            }
            return deezerChecked
        }
    }

    companion object {
        // Any value other than TIME_UNSET turns the preload on. [2026-12-17] For an Http song it is also the buffer
        // target: Media3 stops loading the preload once 5 s are buffered (MediaPeriodHolder.isFullyPreloaded), but a
        // progressive load only stops at a 1 MB boundary, so in practice it is the first 1 MB (~50 s of Opus 160, ~8 s
        // of FLAC). 5 s is above bufferForPlaybackMs (1 s), which is what lets playback start at the tap. A Raw song
        // buffers nothing whatever this says (ResolveOnlyLoadControl).
        // [CORRECTED 2026-12-18] 20 s (R1's and R2's value), and the interval is 64 KiB (CHECK_INTERVAL_BYTES), so it
        // stops at ~20 s plus at most 64 KiB, not at the first 1 MB. 20 s also covers bufferForPlaybackAfterRebufferMs
        // (2 s) many times over, so a slow link after the tap starts with a cushion, not 1 s.
        private const val TARGET_PRELOAD_US = 20_000_000L
        private const val NEAR_END_MS = 120_000L
        private const val STALE_CHECK_MS = 60_000L
        private const val REFUSED_MAX = 32
        private const val REFUSED_TRIES = 2
        /**
         * 30 min, PROPOSED, not measured. Nothing in source states how long a resolved stream URL lives, nor the
         * own-account 128 token of the Oct 27-30 work. A preload is what makes a result old before it is used (a 6-min
         * song holds its next song's result 6 min; a long mix, far longer). The check keeps the next song's result
         * under this age until it is near the end.
         */
        private const val STALE_MS = 30 * 60_000L
    }
}
