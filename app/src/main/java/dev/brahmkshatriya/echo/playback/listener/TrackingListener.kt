package dev.brahmkshatriya.echo.playback.listener

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.clients.TrackerClient
import dev.brahmkshatriya.echo.common.clients.TrackerMarkClient
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.TrackDetails
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtension
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.runIf
import dev.brahmkshatriya.echo.history.HistoryRepository
import dev.brahmkshatriya.echo.playback.MediaItemUtils.context
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.playback.PlayerState
import dev.brahmkshatriya.echo.utils.PauseTimer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

@UnstableApi
class TrackingListener(
    private val player: Player,
    private val scope: CoroutineScope,
    extensions: ExtensionLoader,
    private val currentFlow: MutableStateFlow<PlayerState.Current?>,
    private val throwableFlow: MutableSharedFlow<Throwable>,
    private val historyRepository: HistoryRepository,
    // [2026-12-07] True only inside a seekToNextMediaItem that is really a song ending: the crossfade hand-off
    // (CrossfadeController.isHandoffInFlight) and cast's advance on a finished song (CastSessionController.isAdvancingAtEnd).
    // See onPositionDiscontinuity.
    private val isNaturalAdvance: () -> Boolean = { false },
    // [2026-12-21] Once per play, SONG_PLAYING_MS into a song that is still current and playing (here or on Cast). Not at the
    // start, so it cannot compete with the stream, and songs skipped past never get here. Used by Cached.refreshCover.
    private val onSongPlaying: (MediaItem) -> Unit = {},
    // [2026-12-26] The context a History row is saved with. PlayerService leaves the Library label out on TV.
    private val historyContext: (MediaItem) -> EchoMediaItem? = { it.context },
) : Player.Listener {

    private val musicList = extensions.music
    private val trackerList = extensions.tracker

    private var current: MediaItem? = null
    private var previousId: String? = null

    /**
     * ⚠⚠ THE PLAYER TO ASK "AM I PLAYING, AND WHERE" - THE LOCAL ONE UNLESS A CAST
     * SESSION IS LIVE. Null when not casting, and then every read below is the local player exactly
     * as before; CastSessionController sets it to the RemoteCastPlayer on session start and back to
     * null on session end.
     *
     * ⚠⚠ WHY THE INPUTS MOVE AND NOT THE LISTENER. This class is registered on the
     * LOCAL player and stays there, because its track IDENTITY comes from `currentFlow` - the local
     * queue - which is still correct while casting: nothing is transferred, the local queue still
     * advances, so onTrackChanged already fires for the right track with no cast code at all. The
     * only things that go stale are position/duration and isPlaying, because the local player is
     * parked. Feeding those two is strictly smaller than a second listener and, decisively, it keeps
     * ONE 30 s PauseTimer and ONE history record per track: two independent timers would have to
     * agree about who had already recorded a track across a mid-track swap, which is exactly the
     * double-count this avoids by construction.
     *
     * ⚠️ THE SWAP ITSELF PRODUCES NO TRACK CHANGE, in either direction, which is what
     * makes a mid-track swap safe: `currentFlow` does not emit, so the timer is neither reset nor
     * restarted and simply keeps accumulating against the same track.
     */
    @Volatile
    var castSource: Player? = null

    private val source: Player get() = castSource ?: player

    private suspend fun getDetails(): TrackDetails? {
        val item = current ?: return null
        val (pos, total) = withContext(Dispatchers.Main) {
            val from = source
            from.currentPosition to from.duration.takeIf { it != C.TIME_UNSET }
        }
        return TrackDetails(item.extensionId, item.track, item.context, pos, total)
    }

    private fun trackMedia(
        block: suspend TrackerClient.(extension: Extension<*>, details: TrackDetails?) -> Unit
    ) {
        scope.launch {
            val details = getDetails()
            val prevExtension = previousId?.takeIf { details?.extensionId != it }
                ?.let { musicList.getExtension(it) }
            val extension = musicList.getExtension(details?.extensionId)
            val trackers = trackerList.value.filter { it.isEnabled }
            prevExtension?.runIf<TrackerClient>(throwableFlow) { block(prevExtension, null) }
            extension?.runIf<TrackerClient>(throwableFlow) { block(extension, details) }
            trackers.forEach {
                launch { it.runIf<TrackerClient>(throwableFlow) { block(it, details) } }
            }
        }
    }

    private val mutex = Mutex()
    private val timers = mutableMapOf<String, PauseTimer>()
    private var historyTimer: PauseTimer? = null

    /**
     * [2026-12-07] Which onTrackChanged call is the latest. Taken BEFORE the launch, on the caller's thread, so the
     * order is the order of the calls; the launched coroutines can run in any order.
     * WHY: each call clears the timers in one locked section and sets the new ones in later ones, with an extension
     * call in between. Two changes close together (a skip run, onPlayerError's onTrackChanged(null)) could clear,
     * clear, set, set: the older set then overwrote a running timer nothing could pause, or set the live timer for a
     * song already skipped, which was written to History or marked played 30 s later. Now a call whose number is no
     * longer the latest clears nothing and sets nothing, and a set pauses whatever it replaces.
     */
    private val generation = AtomicLong(0)

    private fun onTrackChanged(mediaItem: MediaItem?) {
        previousId = current?.extensionId
        current = mediaItem
        val gen = generation.incrementAndGet()
        scope.launch {
            mutex.withLock {
                if (gen != generation.get()) return@withLock
                timers.forEach { (_, timer) -> timer.pause() }
                timers.clear()
                historyTimer?.pause()
                historyTimer = null
            }
            trackMedia { extension, details ->
                onTrackChanged(details)
                details ?: return@trackMedia
                val duration = (this as? TrackerMarkClient)?.getMarkAsPlayedDuration(details)
                    ?: return@trackMedia
                mutex.withLock {
                    if (gen != generation.get()) return@withLock
                    timers[extension.id]?.pause()
                    timers[extension.id] = PauseTimer(scope, duration) {
                        scope.launch {
                            extension.runIf<TrackerMarkClient>(throwableFlow) {
                                onMarkAsPlayed(details)
                            }
                        }
                    }
                }
            }
            if (mediaItem != null) {
                mutex.withLock {
                    if (gen != generation.get()) return@withLock
                    val play = HistoryPlay(gen, mediaItem)
                    historyPlays.addLast(play)
                    if (historyPlays.size > HISTORY_PLAYS_KEPT) historyPlays.removeFirst()
                    historyTimer?.pause()
                    historyTimer = PauseTimer(scope, 30_000L) {
                        scope.launch { recordOnce(play) }
                    }
                }
                delay(SONG_PLAYING_MS)
                if (gen != generation.get()) return@launch
                if (withContext(Dispatchers.Main) { source.isPlaying }) onSongPlaying(mediaItem)
            }
        }
    }

    /**
     * [2026-12-07] HISTORY RULE (user decision): a song goes into History after 30 s of listening OR when it plays to its
     * natural end, whichever comes first, and only once per play. A skipped song still needs the 30 s.
     * One HistoryPlay per armed history timer, so the timer and the natural end ([onPositionDiscontinuity]) record through
     * the same [recorded] flag. The last few are kept, not just the current one, because the next song's onTrackChanged
     * (driven by currentFlow, on another thread) can arm before the end is handled.
     * The extension's own mark-as-played timers ([timers]) are not touched by this.
     */
    private class HistoryPlay(val gen: Long, val item: MediaItem) {
        var recorded = false
    }

    private val historyPlays = ArrayDeque<HistoryPlay>()

    private suspend fun recordOnce(play: HistoryPlay) {
        val first = mutex.withLock {
            if (play.recorded) false else { play.recorded = true; true }
        }
        if (!first) return
        runCatching {
            historyRepository.recordTrack(play.item.extensionId, play.item.track, historyContext(play.item))
        }
    }

    // The newest play of [mediaId] armed at or before [endGen]. The gen bound is for repeat-one, where the ended play and
    // the new loop's play have the same id: endGen is read before the loop's onTrackChanged takes its number.
    private suspend fun recordEnded(mediaId: String, endGen: Long) {
        val play = mutex.withLock {
            historyPlays.lastOrNull { it.gen <= endGen && it.item.mediaId == mediaId }
        } ?: return
        recordOnce(play)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        scope.launch {
            playState.value = getDetails() to isPlaying
        }
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int
    ) {
        scope.launch {
            val isPlaying = withContext(Dispatchers.Main) { source.isPlaying }
            playState.value = getDetails() to isPlaying
        }
        // [2026-12-07] Natural end -> History (see HistoryPlay). AUTO_TRANSITION is a song playing out, to the next one or
        // into itself on repeat-one (Media3 sends this discontinuity for both, before onMediaItemTransition). A SEEK counts
        // only inside isNaturalAdvance: the crossfade hand-off, which cuts the old song a few seconds early, and cast's
        // advance when the receiver finishes. A user Next/Previous, a seek and an involuntary skip are SEEKs outside it.
        // Read here, BEFORE the repeat branch below calls onTrackChanged, so endGen does not include the new loop.
        if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION ||
            (reason == Player.DISCONTINUITY_REASON_SEEK && isNaturalAdvance())
        ) {
            val ended = oldPosition.mediaItem
            if (ended != null) {
                val endGen = generation.get()
                scope.launch { recordEnded(ended.mediaId, endGen) }
            }
        }
        if (reason == 2 || current == null) return
        val mediaItem = newPosition.mediaItem ?: return
        if (oldPosition.mediaItem != mediaItem) return
        if (newPosition.positionMs != 0L) return

        onTrackChanged(current)
    }

    // [2026-12-07] The last song of a queue playing out gives no AUTO_TRANSITION, only STATE_ENDED (locally) or
    // CastSessionController.advanceLocalQueue's end-of-queue branch (casting, where the local player is parked and never
    // ends). Both record the current song as a natural end. Main thread.
    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED) onQueueEndedNaturally()
    }

    fun onQueueEndedNaturally() {
        val ended = player.currentMediaItem ?: return
        val endGen = generation.get()
        scope.launch { recordEnded(ended.mediaId, endGen) }
    }

    override fun onPlayerError(error: PlaybackException) {
        // [2026-12-21] While casting, the parked phone's own copy failed: the TV's song goes on.
        if (castSource != null) return
        onTrackChanged(null)
    }

    private val playState = MutableStateFlow<Pair<TrackDetails?, Boolean>>(null to false)

    init {
        scope.launch {
            currentFlow.map { it?.let { curr -> curr.mediaItem.takeIf { curr.isLoaded } } }
                .distinctUntilChanged().collectLatest {
                    onTrackChanged(it)
                }
        }
        scope.launch {
            @OptIn(FlowPreview::class)
            playState.debounce(500).collectLatest { (_, isPlaying) ->
                mutex.withLock {
                    timers.forEach { (_, timer) ->
                        if (isPlaying) timer.resume()
                        else timer.pause()
                    }
                    if (isPlaying) historyTimer?.resume() else historyTimer?.pause()
                }
                trackMedia { _, details ->
                    onPlayingStateChanged(details, isPlaying)
                }
            }
        }
    }

    private companion object {
        const val HISTORY_PLAYS_KEPT = 3
        const val SONG_PLAYING_MS = 5_000L
    }
}