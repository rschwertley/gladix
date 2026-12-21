package dev.brahmkshatriya.echo.ui.player

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import android.os.Bundle
import android.util.Log
import androidx.annotation.OptIn
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.ThumbRating
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.session.MediaController
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.clients.LikeClient
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.cast.CastState
import dev.brahmkshatriya.echo.common.models.Message
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.MusicExtension
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.download.Downloader
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtension
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.isClient
import dev.brahmkshatriya.echo.extensions.MediaState
import dev.brahmkshatriya.echo.history.HistoryRepository
import dev.brahmkshatriya.echo.history.db.HistoryEntity
import dev.brahmkshatriya.echo.playback.MediaItemUtils
import dev.brahmkshatriya.echo.playback.MediaItemUtils.droppingUnplayable
import dev.brahmkshatriya.echo.ui.feed.QueueSample
import dev.brahmkshatriya.echo.ui.feed.QueueSampler
import dev.brahmkshatriya.echo.utils.CrashKeys
import dev.brahmkshatriya.echo.playback.MediaItemUtils.serverWithDownloads
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.serverIndex
import dev.brahmkshatriya.echo.playback.MediaItemUtils.sourceIndex
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.playback.PlayerCommands.addToNextCommand
import dev.brahmkshatriya.echo.playback.PlayerCommands.addToQueueCommand
import dev.brahmkshatriya.echo.playback.PlayerCommands.backfillCommand
import dev.brahmkshatriya.echo.playback.PlayerCommands.playCommand
import dev.brahmkshatriya.echo.playback.PlayerCommands.previousTrackCommand
import dev.brahmkshatriya.echo.playback.PlayerCommands.radioCommand
import dev.brahmkshatriya.echo.playback.PlayerCommands.seekToFullCommand
import dev.brahmkshatriya.echo.playback.PlayerCommands.sleepTimer
import dev.brahmkshatriya.echo.playback.PlayerCommands.syncShuffleFlagCommand
import dev.brahmkshatriya.echo.playback.PlayerCommands.tapShuffleCommand
import dev.brahmkshatriya.echo.playback.PlayerCommands.trackRadioCommand
import dev.brahmkshatriya.echo.playback.PlayerService.Companion.getController
import dev.brahmkshatriya.echo.playback.PlayerState
import dev.brahmkshatriya.echo.utils.ContextUtils.listenFuture
import dev.brahmkshatriya.echo.utils.Serializer.putSerialized
import kotlin.math.max
import kotlin.math.roundToInt
import com.google.android.material.snackbar.Snackbar
import dev.brahmkshatriya.echo.ui.common.SnackBarHandler
import dev.brahmkshatriya.echo.ui.common.SnackBarHandler.Companion.showFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
class PlayerViewModel(
    val app: App,
    val playerState: PlayerState,
    val settings: SharedPreferences,
    val cache: SimpleCache,
    val extensions: ExtensionLoader,
    val historyRepository: HistoryRepository,
    downloader: Downloader,
    fullQueueFlow: MutableStateFlow<List<MediaItem>>,
    private val snackBarHandler: SnackBarHandler,
) : ViewModel() {
    private val downloadFlow = downloader.flow

    val browser = MutableStateFlow<MediaController?>(null)

    var queue: List<MediaItem> = emptyList()

    // ⚠️ replay = 1 WAS TRIED HERE AND REVERTED (2026-08-28). Do not re-apply it without reading this.
    // It was added to fix the dropped-emission problem described below — a problem found while tracing
    // something else, never observed by the user, and cosmetic when it does occur. The build carrying it
    // hung on a cold start: restored queue, session state=NONE, position 0, spinner, nothing logged for
    // 19 minutes. It could not be cheaply ruled out as the cause, so it went rather than being carried.
    // Why it is not obviously safe, despite both consumers being pure UI: replay changes whether an
    // emission made BEFORE PlayerFragment subscribes is delivered at subscribe time. Whether one exists is
    // a RACE between this ViewModel's restore block emitting (below) and onViewCreated subscribing, so the
    // change is intermittent by construction and shows up exactly when cold-start disk I/O is slow — the
    // same timing window every cold-start bug in this project has lived in. An earlier analysis called it
    // "deterministic on cold start, therefore ruled out"; that was wrong.
    // To clear it you need either a cold-start reproduction on replay=0 (proving it wasn't the cause) or
    // enough clean launches to bound an unknown failure rate. Neither is cheap. The dropped emission is
    // not worth that; drive new work from the `current` collector instead.
    //
    // The problem it was addressing, which is real and still present:
    // This flow does not deliver while the screen is off: it is a
    // zero-buffer MutableSharedFlow, and BOTH its collectors go through ContextUtils.observe ->
    // flowWithLifecycle(lifecycle), whose default minActiveState is STARTED. A stopped Activity has NO
    // subscriber, and a MutableSharedFlow with no subscriber and no replay drops the emission outright —
    // gone for good, not deferred. Measured 2026-08-24 across eight consecutive screen-off auto-advances:
    // subscriptionCount was 0 at every emit and neither collector ran.
    //
    // The two collectors, and they are NOT equivalent:
    //   PlayerFragment.configurePlayerControls -> submit(), the full-screen ViewPager pages
    //   QueueFragment.onViewCreated             -> submit(), the Up Next list and scroll-to-current
    // Both are backed by a sibling `playerState.current` collector that rebuilds from `queue`, but by
    // different mechanisms, and the asymmetry is the whole point:
    //   QueueFragment's sibling (:120) is ALSO gated, so flowWithLifecycle re-subscribes at ON_START and
    //     `current` — a StateFlow — replays its latest value. It self-heals on every wake.
    //   PlayerFragment's sibling (:534) is a raw lifecycleScope.launch that subscribes ONCE for the life
    //     of the fragment. It never re-subscribes, so it never gets a replay. The ungated collector that
    //     rescues the album art is precisely the one with NO resume-time recovery.
    //
    // The case that made this real rather than theoretical: a queue mutation with a STATIONARY current —
    // a radio top-up while the screen is off. PlayerState.Current is a data class and StateFlow conflates
    // equal values, so `current` does not emit; only this flow does. Before replay=1 the appended tracks
    // were missing as ViewPager pages until the next track change, while QueueFragment showed them
    // correctly. That divergence is the signature of this bug if it ever returns.
    //
    // Why replay is safe HERE specifically: the flow carries Unit, so a replayed emission can never
    // deliver stale data — it only says "re-read", and submit() reads `queue` and `current` together at
    // call time. A flow carrying the queue itself would not have that property.
    //
    // `queue` itself IS kept current while stopped (the collector that writes it lives in viewModelScope
    // and is not lifecycle-gated), so the damage was always confined to the SIGNAL, not the data.
    val queueFlow = MutableSharedFlow<Unit>()

    init {
        // The cold-start current is seeded ONCE, in the getController callback below, from the shared
        // restore read (restoreDeferred) with a history fallback — NOT here. The old eager history
        // placeholder that used to live in this init was the one current source the wrong-track repair never
        // reconciled (history-latest = last COMPLETED track, not the restored CURRENT_ID), which is what made
        // the mini bar render a stale/consumed track while the queue-validated full player showed the real
        // one. See the seed block in getController for the single-writer replacement.
        viewModelScope.launch {
            fullQueueFlow.collect { items ->
                val showingPlaceholder = playerState.current.value?.isPlaceholder == true && items.isEmpty()
                if (items.isNotEmpty() || !showingPlaceholder) {
                    queue = items
                    queueFlow.emit(Unit)
                }
            }
        }
    }

    // ⚠⚠ EVERY SessionResult FROM HERE IS DISCARDED - AND THE FIX IS NOT HERE. `block` returns
    // Unit and the ListenableFuture that sendCustomCommand hands back is never awaited or inspected, so a
    // handler that fails is INVISIBLE BY CONSTRUCTION - not unreported by oversight, but unreportable
    // through this call shape. Eleven sendCustomCommand sites dispatch through this function.
    //
    // ⚠️ [CORRECTED 2026-09-10] THIS DID NOT CAUSE THE "a message, then nothing" REPORT, THOUGH
    // THIS NOTE ASSERTED THAT IT DID. The claim was: PlayerViewModel.radio emits its snackbar before
    // dispatching, so the user gets the optimistic half and never the failure half. Re-derived against
    // source: on the Frogmen station start() SUCCEEDED (asTrackRadio is local construction off fields the
    // Track already carries, and cannot fail), play() appended zero after DeezerRadioClient's TRACK filter
    // stripped both copies of the recording, and radio() returned RESULT_SUCCESS. NO return@future error
    // EVER RAN. The silence was an empty append treated as success plus play() no-opping on an emptied
    // queue, fixed by the seed routing at PlayerViewModel.radio.
    // Kept rather than deleted because of HOW it got believed: a plausible, real, but UNEXERCISED mechanism
    // sitting next to a real symptom was written down as the cause while the actual bug was still being
    // traced, and was then quoted back as established before anyone re-derived it.
    //
    // ⚠️ [RETARGETED 2026-09-10] THE FIX IS IN THE HANDLERS, NOT HERE. This note previously
    // proposed having block return the SessionResult and emitting on a non-success code. Wrong layer:
    //   - SessionResult carries an ERROR CODE AND NO MESSAGE, so the most this side could ever say is
    //     "something failed" - strictly less than the handler already knows.
    //   - The service and the UI SHARE A PROCESS, and app.messageFlow already crosses that boundary, so
    //     the SessionResult round trip is redundant as a channel, not merely lossy.
    //   - The precedent is already in PlayerCallback: playItem emits app.messageFlow / throwableFlow FROM
    //     INSIDE THE HANDLER (its list_is_empty guard), and trackRadio's catch does the same for its
    //     generation phase. Neither touches SessionResult.
    // So withBrowser SHOULD NOT CHANGE. The work is one emit per silent guard, inside PlayerCallback.
    // [CORRECTED 2026-11-14] withBrowser did change, for the CONNECTION, not for SessionResult (b1b80943, see reconnectIfDead):
    // an action now gives up when the controller's connection fails instead of waiting forever. Everything above about
    // SessionResult still holds.
    // ⚠️ SAME RULE, ONE SUBSYSTEM OVER: see CALLED vs LAUNCHED at App.exceptionHandler. THE CODE
    // THAT KNOWS ABOUT THE FAILURE REPORTS IT - there it is why a CALLED extension method is attributed and
    // a LAUNCHED coroutine is not; here it is why the handler reports and the dispatch helper cannot.
    // Cross-referenced deliberately, so it is a project-wide rule rather than the same judgement reinvented
    // at each site.
    //
    // ⚠⚠ DONE 2026-09-11, AS ONE PASS ACROSS EVERY HANDLER - not two of eight. It was parked on
    // 2026-09-10 with the reachability recorded (five theoretical guards, zero ever observed to fire) and
    // taken anyway, because "tap does nothing, no message, no log" is the worst failure shape in this app
    // and the guards being unreachable is a property of TODAY'S CALLERS, not of the code.
    // WHAT WAS DONE, at PlayerCallback - see the classification note above its bug()/notFound() helpers:
    //   13 PROGRAMMER-ERROR guards  -> throwableFlow, naming the command and the missing key, and
    //                                  carrying the deserialization CAUSE that ?.getOrNull() used to drop.
    //    8 USER-VISIBLE guards      -> messageFlow (4x no-extension, 2x empty list, backfill's rebuilt-
    //                                  empty, radio's no-station-possible half).
    //    2 inline dispatch branches -> an else on the silent `as? ShufflePlayer`, which was the cheapest
    //                                  dead tap in the app (a queue-row tap that does nothing).
    //    4 guards LEFT SILENT ON PURPOSE, with the reason at each: the three queue-epoch stale drops
    //                                  (explaining a decision the user just made) and trackRadio's
    //                                  missing-extension case (the seed is already playing - degraded
    //                                  success, not a dead tap). All four log under GladixQueue.
    //    7 guards were ALREADY correct and were not touched.
    // ⚠️ THE PART THAT IS NOT FIXED: the lifecycle gate. app.messageFlow's only subscriber is
    // SnackBarHandler's flowWithLifecycle(STARTED) observe(), and the flow has replay = 0, so a message
    // emitted while the Activity is stopped is DROPPED. Every notFound() site is PRE-SUSPEND and fires
    // microseconds after the tap, so those are reliable; the four POST-NETWORK user-visible guards can
    // land backgrounded and additionally Log.d for exactly that reason. That closes the "no log" half
    // without pretending the gap is gone, and it is a second independent motivation for the parked
    // held-state item.
    // ⚠️ withBrowser ITSELF STILL DOES NOT CHANGE, and must not: SessionResult carries a code with
    // no message, and the service and UI share a process, so the handler can always say more than this
    // side could learn. If a new command handler is added, give its guards a classification HERE-style
    // rather than returning a bare error - a partially-reporting command surface is harder to reason
    // about than a uniformly silent one, because "no message" stops being evidence of anything.
    // [CORRECTED 2026-11-14] It changed for the connection only (b1b80943): it may start one reconnect, and drops the
    // action with [linkLostMessage] when the connection has failed. SessionResult handling is as described above.
    private fun withBrowser(block: suspend (MediaController) -> Unit) {
        viewModelScope.launch {
            reconnectIfDead()
            combine(browser, linkFailed) { controller, failed -> controller != null || failed }.first { it }
            val browser = browser.value ?: return@launch app.messageFlow.emit(linkLostMessage)
            block(browser)
        }
    }

    private val context = app.context

    /**
     * [2026-11-14] RECOVERY FROM A FAILED CONTROLLER CONNECTION (Crashlytics b1b80943: Android refused bindService at cold start,
     * so Media3 rejected the connection inside buildAsync and nothing ever set [browser]). Before this, every [withBrowser]
     * action then waited forever and the player's controls did nothing until the Activity was recreated.
     * Now: [linkFailed] is true once an attempt has failed. While it is false and [browser] is null, an attempt is in flight
     * and actions wait for it, as before. When it is true, the next user action ([withBrowser]) or return to the app
     * (MainActivity.onStart) starts ONE new attempt, and actions waiting on an attempt that fails are DROPPED with
     * [linkLostMessage], never replayed later by a connection that succeeds. All of this runs on the main thread
     * (viewModelScope, MainActivity.onStart, and listenFuture's main executor), so the flags need no locking.
     * THE CAP OF 3 IS A HARD LIMIT, NOT A TUNING VALUE: each attempt is a bindService with BIND_AUTO_CREATE, the build-1039
     * service-creation storm (about 1,050 creations in a minute, OOM) was never explained, and on all six of those OOMs
     * ctrl_conn was about equal to svc_create with last_controller_pkg our own package, so our own controllers are not ruled
     * out as its driver (the user's history, 2026-11-14). No timer and no loop: an attempt starts only from a user action or
     * an onStart, never from a failure. A user whose first connection succeeds never reaches a retry, since [browser] is set.
     */
    private val linkFailed = MutableStateFlow(false)
    private var retriesLeft = 3

    // [2026-11-14] ONE instance, not one per drop: setupSnackBar.createSnackBar refuses a message already up by IDENTITY,
    // and SnackBarHandler.enqueue refuses one already queued by text, so repeated taps cannot stack copies of it.
    private val linkLostMessage by lazy { Message(context.getString(R.string.player_unreachable)) }
    private var controllerFutureRelease = connect(app.throwFlow)

    fun reconnectIfDead() {
        if (browser.value != null || !linkFailed.value || retriesLeft == 0) return
        retriesLeft--
        controllerFutureRelease()
        linkFailed.value = false
        controllerFutureRelease = connect(app.silentThrowFlow)
    }

    private fun connect(reportTo: MutableSharedFlow<Throwable>): () -> Unit = getController(
        app, reportTo, onFailure = { linkFailed.value = true },
    ) { player ->
        browser.value = player
        player.addListener(PlayerUiListener(player, this))
        // At-rest position seed (display half of the cold-start position fix). The controller reports
        // currentPosition=0 before play — the queue isn't applied yet and the masked position is never
        // surfaced to the controller (proven by GladixProgress). Seed progress from the in-memory
        // RestoreData.pos (shared PlayerState.restoreDeferred, not disk) so the scrubber shows the saved
        // position at rest; updateProgress holds it until a real tick or a user seek. Skipped if playback has
        // already started (currentPosition > 0). Independent of the service re-seek: that fixes PLAYBACK,
        // this fixes the at-rest DISPLAY, and they share no state.
        viewModelScope.launch {
            val data = playerState.restoreDeferred?.await()
            // SOLE initial-current writer (reuses the ONE restore read above — no second recoverPlaylist).
            // A restorable queue seeds the CURRENT_ID-aligned current: data.items[data.index] is the SAME
            // element applyRestoreIfCold applies and updateCurrentFlow later reflects, so the mini bar and the
            // full player cannot show different tracks. No restorable queue falls back to the last-played
            // history track (there is no CURRENT_ID to align to, and no queue to diverge from). The
            // current == null guard yields to updateCurrentFlow if the service already applied the queue;
            // both orders are correct. current is only ever REPLACED here, never nulled, so the bar cannot
            // flicker hidden — and updateCurrentFlow's later replacement carries the same mediaId.
            if (playerState.current.value == null) {
                if (data != null) {
                    val item = data.items.getOrNull(data.index) ?: data.items.firstOrNull()
                    if (item != null) {
                        playerState.current.value = PlayerState.Current(
                            index = data.index,
                            mediaItem = item,
                            isLoaded = false,
                            isPlaying = false,
                            isPlaceholder = true
                        )
                        queue = data.items
                        queueFlow.emit(Unit)
                    }
                } else {
                    val entity = historyRepository.getLatest().first()
                    val track = entity?.track
                    if (track != null) {
                        val mediaItem = MediaItemUtils.build(
                            app,
                            downloadFlow.value,
                            MediaState.Unloaded(entity.extensionId, track),
                            null
                        )
                        playerState.current.value = PlayerState.Current(
                            index = 0,
                            mediaItem = mediaItem,
                            isLoaded = false,
                            isPlaying = false,
                            isPlaceholder = true
                        )
                        queue = listOf(mediaItem)
                        queueFlow.emit(Unit)
                    }
                }
            }
            // At-rest position seed (display half of the cold-start position fix): only meaningful with a
            // restore, so it stays gated on data != null.
            if (data != null && data.pos > 0 && player.currentPosition <= 0L) {
                restoreSeedMs = data.pos
                progress.value = data.pos to 0L
            }
        }
        // No cold-start resume() here: PlayerService.onCreate is the sole app-open restorer. Sending
        // resumeCommand on connect raced onCreate's in-flight recoverPlaylist — both compareAndSet
        // userQueueSet, but onCreate only AFTER its slow disk read, so resume() could claim first and run
        // a second restore (two recoverPlaylist calls), or claim-then-bail on activeLoadCount leaving
        // nobody to restore (the bar-flash). KEEP_QUEUE is now honored inside onCreate. (resumeCommand is
        // still used by the widget/notification resume actions, which are explicit user intents.)
    }

    override fun onCleared() {
        super.onCleared()
        controllerFutureRelease()
    }

    // `position` is a FULL-queue index (the tap indexes fullQueueFlow). Seek by full index via a
    // custom command handled service-side by ShufflePlayer.seekToFullIndex, which seeks the real
    // player directly — bypassing the controller seekTo() whose range check crashed on
    // taps outside the serialized window. Do NOT reconstruct a windowed index here (that desync-prone
    // math was the crash source); the service owns the window.
    // [CORRECTED 2026-10-30] THERE IS NO SERIALIZED WINDOW ANY MORE. b2e30cab (2026-07-06, "remove
    // ineffective queue windowing") removed it; the controller sees the FULL queue. seekToFullCommand is
    // still the right route (ShufflePlayer.jumpForwardTo does the forward-jump trim and the stale-index
    // no-op), but do not reason about a window from this note.
    fun play(position: Int) {
        cancelPendingQueueLoad()
        withBrowser {
            it.sendCustomCommand(seekToFullCommand, Bundle().apply {
                putInt("index", position)
                putBoolean("play", true)
            })
        }
    }

    fun seek(position: Int) {
        withBrowser {
            it.sendCustomCommand(seekToFullCommand, Bundle().apply {
                putInt("index", position)
                putBoolean("play", false)
            })
        }
    }

    fun removeQueueItem(position: Int) {
        withBrowser { it.removeMediaItem(position) }
    }

    // ⚠️ THE QUEUE SWIPE REMOVES BY mediaId IN THE LIVE TIMELINE, NOT BY ADAPTER POSITION (2026-10-30).
    // The queue list trails the player by the 50ms debounce in PlayerEventListener.emitFullQueue, which feeds
    // fullQueueFlow (deliberate: it fixed the June 11 torn-queue rendering - see the note in PlayerFragment),
    // so right after an auto-advance trim every adapter position is one off and a positional
    // remove took the WRONG song (or nothing, via ShufflePlayer.removeMediaItem's range guard) while the
    // swiped row stayed blank. This reads the controller's timeline at dispatch; a duplicated id takes the
    // occurrence nearest `position`. `onMissing` runs (on main) only when the id is not in the queue at
    // all, so the caller can release the row. The queue's close button uses this too (with a no-op onMissing).
    fun removeQueueItem(position: Int, mediaId: String, onMissing: () -> Unit) {
        withBrowser { controller ->
            val index = (0 until controller.mediaItemCount)
                .filter { controller.getMediaItemAt(it).mediaId == mediaId }
                .minByOrNull { kotlin.math.abs(it - position) }
            if (index == null) onMissing() else controller.removeMediaItem(index)
        }
    }

    fun moveQueueItems(fromPos: Int, toPos: Int) {
        withBrowser { it.moveMediaItem(fromPos, toPos) }
    }

    fun seekTo(pos: Long) {
        withBrowser { it.seekTo(pos) }
    }

    fun seekToAdd(position: Int) {
        withBrowser { it.seekTo(max(0, it.currentPosition + position)) }
    }

    // [2026-12-21] Until this time (elapsedRealtime) a tap on the phone player's Play button is ignored. Set by MainActivity when
    // the app opens from the lock screen or a notification; read by PlayerFragment. Main thread only.
    var ignorePlayTapUntil = 0L

    fun setPlaying(isPlaying: Boolean) {
        withBrowser {
            Log.d("GladixAudio", "setPlaying: isPlaying=$isPlaying playbackState=${it.playbackState} playWhenReady=${it.playWhenReady}")
            it.playWhenReady = isPlaying
        }
    }

    fun next() {
        withBrowser { it.seekToNextMediaItem() }
    }

    fun previous() {
        withBrowser { it.seekToPrevious() }
    }

    // Backward edge swipe only. Deliberately NOT previous(): that one restarts the current track past
    // 3s, which is right for a button and wrong for a navigation gesture. See
    // ShufflePlayer.handlePrevious. A no-op service-side when the back-stack is empty.
    fun previousTrack() {
        withBrowser { it.sendCustomCommand(previousTrackCommand, Bundle.EMPTY) }
    }

    fun setShuffle(isShuffled: Boolean, changeCurrent: Boolean = false) {
        withBrowser {
            it.shuffleModeEnabled = isShuffled
            if (changeCurrent) it.seekTo(0, 0)
        }
    }

    fun setRepeat(repeatMode: Int) {
        withBrowser { it.repeatMode = repeatMode }
    }

    // Icon of the PLAYING extension, for the full-screen player's top-right slot. Takes an explicit id
    // (from the current MediaItem) rather than reading extensionLoader.current, which is the BROWSING
    // extension and would change while a track from a different extension kept playing.
    // Null when the id is unknown or the extension ships no icon; the view keeps its ic_extension_32dp.
    // [2026-11-07] The extension a playing item plays from, for the player's top-bar icon and its settings tap (was
    // getExtensionIcon, which took the item's own id): a Unified item's stamped sub-extension (UnifiedExtension
    // .EXTENSION_ID), else the item's own extension. Null when it is not installed.
    suspend fun getPlayingExtension(extensionId: String?, track: Track): MusicExtension? = withContext(Dispatchers.IO) {
        val id = if (extensionId == UnifiedExtension.UNIFIED_ID)
            track.extras[UnifiedExtension.EXTENSION_ID] ?: extensionId
        else extensionId
        id ?: return@withContext null
        extensions.music.getExtension(id)
    }

    suspend fun isLikeClient(extensionId: String): Boolean = withContext(Dispatchers.IO) {
        extensions.music.getExtension(extensionId)?.isClient<LikeClient>() ?: false
    }

    private fun createException(throwable: Throwable) {
        viewModelScope.launch { app.throwFlow.emit(throwable) }
    }

    fun likeCurrent(isLiked: Boolean) = withBrowser { controller ->
        val future = controller.setRating(ThumbRating(isLiked))
        app.context.listenFuture(future) { sessionResult ->
            sessionResult.getOrElse { createException(it) }
        }
    }

    // mediaId-scoped like, for the player's overflow sheet. Same transport as likeCurrent above, but it
    // targets a NAMED track and surfaces the result CODE, because RESULT_ERROR_BAD_VALUE ("that id is not
    // in the timeline") is the caller's signal to fall back to the extension-only path. See the note on
    // PlayerCallback.onSetRating(mediaId) for why that code is unambiguous.
    fun likeById(mediaId: String, isLiked: Boolean, onResult: (Int) -> Unit) = withBrowser { controller ->
        val future = controller.setRating(mediaId, ThumbRating(isLiked))
        app.context.listenFuture(future) { sessionResult ->
            onResult(
                sessionResult.getOrElse {
                    createException(it)
                    SessionResult(SessionError.ERROR_UNKNOWN)
                }.resultCode
            )
        }
    }

    fun setSleepTimer(timer: Long) {
        withBrowser { it.sendCustomCommand(sleepTimer, Bundle().apply { putLong("ms", timer) }) }
    }

    // [2026-12-18] The sheet's track chips show the LOCAL player's groups when not casting (serverAndTracks, PlayerState.tracks),
    // but the override must carry the CONTROLLER's group. The controller sends parameters as a bundle, which drops Format
    // metadata and customData, while DefaultTrackSelector finds an override by TrackGroup equality (formats included), so a
    // local group with metadata (HLS sets it) would miss and the tap would do nothing. MediaSessionStub restores the
    // original group only for an id it issued, "<prefix>-<local id>" (generateUniqueTrackGroupId, media3 1.11.1). So the
    // tapped group is matched to the controller's: the same group (casting, where the sheet already shows the controller's),
    // or the one whose id is "<prefix>-" + the tapped id, with the same type and length. No match: no override is sent.
    fun changeTrackSelection(trackGroup: TrackGroup, index: Int) {
        withBrowser {
            val controllerGroup = it.currentTracks.groups.map { group -> group.mediaTrackGroup }.firstOrNull { group ->
                group == trackGroup || (group.type == trackGroup.type && group.length == trackGroup.length &&
                    group.id.substringAfter('-', "") == trackGroup.id)
            } ?: return@withBrowser
            it.trackSelectionParameters = it.trackSelectionParameters
                .buildUpon()
                .clearOverride(controllerGroup)
                .addOverride(TrackSelectionOverride(controllerGroup, index))
                .build()
        }
    }

    private fun changeCurrent(newItem: MediaItem) {
        withBrowser { player ->
            // Resolve the current item's index by mediaId rather than reading currentMediaItemIndex off
            // the MediaController, so we replace the actual current track.
            // ⚠️ [CORRECTED 2026-10-16] THIS USED TO SAY "its currentMediaItemIndex is
            // windowed ... in queues > 50". THERE IS NO WINDOW ANY MORE: b2e30cab (2026-07-06,
            // "remove ineffective queue windowing") deleted it, and ShufflePlayer overrides neither
            // getCurrentMediaItemIndex nor getCurrentTimeline today. The mediaId resolution is KEPT
            // because it is still the right thing — a controller index can lag the session's inner
            // timeline across an in-flight edit — but do not reason about a 50-item boundary, and do
            // not cite this comment as evidence that one exists.
            val fullIndex =
                queue.indexOfFirst { it.mediaId == playerState.current.value?.mediaItem?.mediaId }
            // ⚠️ A SILENT RETURN THAT LOSES THE USER'S PICK, RECORDED RATHER THAN
            // FIXED. If the current item is not in the controller's queue the chosen server is
            // dropped with no snackbar, no retry and no log - the sheet closes and nothing changes,
            // which reads as "the quality setting does not work". Left as-is because the 2026-10-16
            // capture never saw fullIndex < 0 on a real pick, so there is no evidence it fires; if a
            // report of a dead quality sheet ever arrives with no resolve in the log, THIS LINE IS
            // THE FIRST SUSPECT.
            if (fullIndex < 0) return@withBrowser
            val oldPosition = player.currentPosition
            player.replaceMediaItem(fullIndex, newItem)
            player.prepare()
            player.seekTo(oldPosition)
        }
    }

    fun changeServer(server: Streamable) {
        val item = playerState.current.value?.mediaItem ?: return
        val index = item.serverWithDownloads(app.context).indexOf(server).takeIf { it != -1 }
            ?: return
        val newItem = MediaItemUtils.buildServer(item, index)
        changeCurrent(newItem)
    }

    fun changeBackground(background: Streamable?) {
        val item = playerState.current.value?.mediaItem ?: return
        val index = item.track.backgrounds.indexOf(background)
        changeCurrent(MediaItemUtils.buildBackground(item, index))
    }

    fun changeSubtitle(subtitle: Streamable?) {
        val item = playerState.current.value?.mediaItem ?: return
        val index = item.track.subtitles.indexOf(subtitle)
        changeCurrent(MediaItemUtils.buildSubtitle(item, index))
    }

    fun changeCurrentSource(index: Int) {
        val item = playerState.current.value?.mediaItem ?: return
        changeCurrent(MediaItemUtils.buildSource(item, index))
    }

    // ⚠⚠ THE STRONGEST FINDING, AND IT REFRAMES EVERY OTHER LINE BELOW: NO prepare() EVER
    // EXECUTED ON THE SERVICE-SIDE PLAYER. Not "three prepares that failed to act" - NONE RAN.
    // PROOF, read from media3 1.11.0: ExoPlayerImpl.prepare() early-returns ONLY if the state is not
    // IDLE (:589 - ours WAS idle, so it did not), then MASKS TO STATE_BUFFERING SYNCHRONOUSLY (:596)
    // and calls updatePlaybackInfo (:603), which flushes listeners and REPUBLISHES THE SESSION STATE.
    // The two dumpsys captures were BYTE-IDENTICAL including `updated=`, so no such republish happened.
    // Whatever went wrong is UPSTREAM of ExoPlayerImpl.prepare() - not inside it, and not in the source
    // layer beneath it.
    //
    // ⚠⚠ OPEN UNEXPLAINED SYMPTOM - TAPPED A PLAYLIST, IT SPUN FOREVER AND NEVER STARTED.
    // A capture of ONE occurrence is enough to decide this. READ THE TABLE FIRST; the analysis below it is
    // only there to say why the other explanations are gone.
    //
    // ⚠⚠ WHAT TO CAPTURE NEXT TIME - `adb logcat -s GladixPlayback:D GladixQueue:D` - AND WHAT
    // EACH OUTCOME MEANS. The deciding lines already exist in StreamableMediaSource; nothing needs adding.
    //   NO `prepareSourceInternal:` LINE AT ALL
    //       -> ⚠⚠ [CORRECTED] THIS IS THE EXPECTED RESULT, NOT EVIDENCE OF ANYTHING. It was
    //          written as "the highest-value branch - the first hard evidence the fault is below our
    //          layer". WRONG: prepare() never executed at all (see the lead), so the source layer was
    //          never going to be reached. And a STALLED DEFERRED SOURCE WOULD SHOW STATE_BUFFERING,
    //          NOT STATE_IDLE - so the deferred-source line is closed twice over. This branch tells
    //          you nothing; the three below still discriminate if prepare() ever does run.
    //   `prepareSourceInternal:` then "handler.post: released, skipping prepareChildSource"
    //       -> the May-2026 released-flag mechanism, back by some route the reset does not cover.
    //   `prepareSourceInternal:` then "prepareChildSource threw" + stack
    //       -> Mechanism C, FIRST EVER OBSERVATION. Left instrumented in May and never seen since.
    //   `prepareSourceInternal:` then "prepareChildSource firing" and nothing after
    //       -> the child source accepted preparation and stalled. Below us again, different place.
    //
    // ⚠⚠ RECOVERY - PAUSE, THEN PLAY. IT CLEARS INSTANTLY. Twenty minutes of waiting did
    // nothing; one pause/play cycle started playback immediately.
    // ⚠⚠ ORDER MATTERS: TAKE THE DUMP FIRST, RECOVER SECOND. The wedge is the only state that
    // cannot be recreated, and pause/play PRESERVES THE PROCESS - so a future occurrence yields both the
    // capture and a working app. Do not kill the app to clear it.
    //
    // ⚠⚠ DO NOT CHASE AUDIO FOCUS. THIS IS THE SENTENCE THAT SAVES THE SESSION:
    // PAUSE/PLAY DOES TWO UNRELATED THINGS AT ONCE, AND ONE OF THEM IS IRRELEVANT TO THIS SYMPTOM.
    // It re-requests audio focus (AudioFocusListener.onPlayWhenReadyChanged requests on the
    // playWhenReady->true edge), AND it supplies a playWhenReady EDGE. Only the second matters here.
    // ⚠️ FOCUS CANNOT PRODUCE THIS STATE, BY CONSTRUCTION: focus acts on PLAY INTENT - it drives
    // playWhenReady=false or a playbackSuppressionReason - and NEVER touches playbackState. STATE_IDLE is a
    // PREPARATION state, reachable only from never-prepared, stop(), release(), or a fatal error; the dump
    // had error=null and a full 297-item timeline. So the shared recovery action is COINCIDENCE, and a
    // reader who starts from the recovery will spend a session in the wrong subsystem.
    // (Two focus items exist in the project record - a June "Audio Focus 26-Minute Stall" whose fix IS
    // intact, see ShufflePlayer's setAudioAttributes override forcing handleAudioFocus=false; and a May
    // note about "10 call sites missing requestFocus() after recovery". ⚠️ THAT COUNT IS
    // UNVERIFIED AND MAY DESCRIBE A DESIGN THAT NO LONGER EXISTS: requestFocus() is `internal` with EXACTLY
    // ONE caller today, AudioFocusListener:154, i.e. focus is re-acquired BY THE playWhenReady EDGE rather
    // than by recovery paths remembering to ask. Whether sites of that shape still exist is a SEPARATE
    // INVESTIGATION, and question 3 above has disconnected it from this wedge entirely.)
    //
    // ⚠⚠ [CORRECTED] THE "EDGE" DEDUCTION BELOW IS FALSE. KEPT BECAUSE IT IS PLAUSIBLE AND
    // WILL BE RE-DERIVED. It argued that once playWhenReady was true every play-intent call was INERT
    // via ExoPlayerImpl.setPlayWhenReady's unchanged-value early return, leaving prepare() the only
    // lever - so the recovery worked by supplying an EDGE. THE EARLY RETURN NEVER BLINDS US, because
    // our override fires the prepare BEFORE delegating to it:
    //     override fun setPlayWhenReady(playWhenReady: Boolean) {
    //         if (playWhenReady && player.playbackState == STATE_IDLE) player.prepare()  // runs first
    //         super.setPlayWhenReady(playWhenReady)                                      // early return
    //     }
    // So a no-op setPlayWhenReady(true) STILL FIRES A PREPARE. The recovery supplied a prepare, not an
    // edge.
    // ⚠️ AND THAT PREPARE CAME FROM ShufflePlayer:457, NOT FROM BasePlayer. An external analysis
    // quoted BasePlayer.play() as `if (getPlaybackState() == STATE_IDLE) { prepare(); }
    // setPlayWhenReady(true);`. THAT IS NOT IN MEDIA3 1.11.0, where BasePlayer:112 reads
    // `public final void play() { setPlayWhenReady(true); }` and nothing else. It reached the right
    // conclusion from a quote that does not exist - check quotes against the PINNED version rather
    // than accept a plausible one.
    //
    // THE SUPERSEDED REASONING FOLLOWS. The first
    // attempt was short of NEITHER prepares NOR play intent. Exclusion 5 proves playWhenReady was ALREADY
    // TRUE, and prepare() was called at least twice (setQueue's explicit call, plus setPlayWhenReady's
    // auto-prepare).
    // ⚠️ THE NON-OBVIOUS PART IS AN EARLY RETURN: ExoPlayerImpl.setPlayWhenReady compares against
    // the current value and RETURNS WITHOUT POSTING ANYTHING if unchanged, and play() routes through it. So
    // once playWhenReady was true, EVERY LATER PLAY-INTENT CALL WAS INERT and prepare() was the only live
    // lever - the one that was observed doing nothing. The pause broke that by forcing the flag to a
    // different value, so the following play() was a REAL TRANSITION that posted real work.
    // SO THE NARROWED CLAIM IS: a player at STATE_IDLE, with a full timeline, and playWhenReady ALREADY
    // TRUE, where prepare() alone does not start it and a playWhenReady EDGE does. That is sharper than
    // "prepare was ignored" and it is consistent with all six exclusions rather than competing with them.
    // Why prepare() is inert in that state remains below our layer - which is what the table's first branch
    // is for.
    //
    // WHAT WAS SEEN (build 1103, once, not reproducible): tapped a 297-track Deezer playlist; the UI spun
    // indefinitely and playback never began. Two `dumpsys media_session` captures MINUTES APART were
    // byte-identical, including `updated=` - published once, never touched again. state=NONE(0),
    // error=null, queue size 297, metadata correct for the TAPPED track (not a leftover), active=true,
    // 4 controllers. A thread dump showed the process COMPLETELY AT REST: main drawing frames,
    // ExoPlayer:Playback parked in nativePollOnce with an empty queue, every DefaultDispatcher worker
    // TimedWaiting, OkHttp threads idle. Not a hang mid-work - NO WORK AT ALL.
    //
    // ⚠️ WHY THE RUN-UP WAS UNRECOVERABLE, as a fact and not an instruction: logcat's default
    // ring is 256 KB per buffer and it had already wrapped. Enlarging it is NOT recommended - `logcat -G`
    // resets on reboot and this occurs about monthly, so it would mean re-running a command after every
    // restart against a small chance.
    //
    // EXCLUSIONS - A RECURRENCE STARTS FROM THESE:
    //   1. THE BLOCK CANNOT HALF-RUN. After the controller is acquired there is NO SUSPENSION POINT in
    //      withBrowser's body - setMediaItems / prepare / sendCustomCommand are all ordinary calls
    //      (`upcoming.first()` is List.first, not Flow.first). Kotlin cancellation is cooperative, so it
    //      cannot interleave them. Once started, the block runs to completion.
    //   2. viewModelScope IS ACTIVITY-SCOPED (18 activityViewModel sites, zero fragment-scoped), so it
    //      survives config changes and fragment destruction - and the UI was alive showing a spinner.
    //   3. THE CALLS CANNOT BE REORDERED OR LOST IN TRANSPORT. setMediaItems demonstrably arrived (the
    //      queue and metadata are the tapped playlist's). A later call on the same live connection
    //      cannot overtake it or vanish while the session stays active.
    //      ⚠️ [NARROWED] THAT RULES OUT TRANSPORT LOSS, NOT COMMAND MASKING - a different
    //      mechanism at a different layer: MediaController checks isCommandAvailable and RETURNS
    //      BEFORE SENDING, so nothing is ever in transit to be ordered. Binder reasoning says nothing
    //      about it.
    //      ⚠⚠ MASKING IS NEVERTHELESS CLOSED, CHECKED 2026-09-13, FOUR WAYS SO NOBODY RE-OPENS
    //      IT: (a) PlayerCallback:197 grants ConnectionResult.DEFAULT_PLAYER_COMMANDS EXPLICITLY, which
    //      contains COMMAND_PREPARE; (b) nothing narrows commands per-controller or per-trust-state -
    //      that grep returns only the one call; (c) NOTHING calls setAvailableCommands post-connect
    //      (only setCustomLayout, which is layout buttons, not player commands); (d) THE CONNECT-RACE
    //      WINDOW DOES NOT EXIST - browser.value is assigned inside listenFuture(playerFuture) in
    //      PlayerService.getController:928-936, i.e. ONLY after MediaController.Builder.buildAsync()'s
    //      future completes, and that future does not complete until the handshake has applied the
    //      ConnectionResult. A NON-NULL browser ALREADY IMPLIES commands are set.
    //      ⚠️ SO "make withBrowser await the command set rather than non-nullness" IS
    //      UNNECESSARY - non-nullness already means that. Do not build it.
    //   4. NOTHING OF OURS SWALLOWS A prepare(). ShufflePlayer does NOT override it - it passes through
    //      ForwardingPlayer to the inner player. Its three prepare() calls are all ADDITIVE. The four
    //      PlayerEventListener prepare guards are on error/retry paths, and error=null means none armed.
    //   5. state=NONE(0) PROVES THE FAKE STATE_READY DID NOT APPLY (getPlaybackState fakes READY on
    //      IDLE + items + !playWhenReady, which would have published PAUSED(2)). So playWhenReady was
    //      ALREADY TRUE - play intent existed.
    //   6. THREE INDEPENDENT PREPARES WERE ISSUED: setQueue's explicit prepare(), setPlayWhenReady's
    //      auto-prepare (which fires even when the value is UNCHANGED - see the correction above), and
    //      play()'s. ⚠⚠ [REFRAMED] NONE OF THEM EXECUTED - see the lead. The question is not
    //      why three prepares failed to act, but why none reached ExoPlayerImpl.prepare(), given that
    //      the block cannot half-run (1), the scope was alive (2), transport cannot lose them (3),
    //      masking is closed (3d), and nothing of ours swallows one (4).
    //      ⚠️ DISCRIMINATOR FOR A FUTURE OCCURRENCE, AND IT IS MEDIA3'S OWN, NOT OURS:
    //      MediaControllerImplBase logs a warning when it drops a command the controller lacks. An
    //      UNFILTERED logcat around the tap carries it with no instrumentation of ours - so if masking
    //      somehow is the mechanism despite (a)-(d), that line says so.
    //
    // ⚠️ FAMILY, NOT CAUSE - RECOGNISING THE SHAPE IS THE POINT. The May 2026 "mid-song resume
    // hang" was the same shape: a prepare() ACCEPTED THAT DID NOTHING, because StreamableMediaSource's
    // `released` meant "have I ever been released?" and was never reset, so every later handler.post
    // silently exited. THAT SPECIFIC ROUTE IS CLOSED at HEAD - prepareSourceInternal's first statement is
    // `released = false`, and setMediaItems MINTS FRESH source instances (only replaceMediaItem(s) can
    // reuse one via canUpdateMediaItem), so no instance crosses a queue replace. Kept because a future
    // reader meeting "prepare accepted, nothing happened" should recognise it immediately rather than
    // re-derive it.
    fun setQueue(
        id: String, list: List<Track>, index: Int, context: EchoMediaItem?,
        respectShuffle: Boolean = false,
        /**
         * ⚠️ WHOLE-LIST SHUFFLE, AND IT DELIBERATELY IGNORES [index].
         * A header Shuffle has no tapped track, so there is nothing to slice from: the full list goes
         * across and the service picks the first song. Slicing instead (`subList(random, size)`)
         * would give a random start AND throw away everything before it.
         */
        shuffleList: Boolean = false,
        /**
         * [2026-11-12] The MediaItems for [list], already built off the main thread by [buildQueueItems] (playTracksOnTap). Used
         * only when the queue starts at the list's first song, which is how that caller sets it; otherwise built here as before.
         */
        prebuilt: List<MediaItem>? = null,
    ) {
        // [2026-11-12] User-approved: the queue size and the heap used, on the report of an OOM that follows. Its own key
        // (CrashKeys.onQueueSet), so the restore keys keep meaning a restore.
        CrashKeys.onQueueSet(if (shuffleList) list.size else (list.size - index.coerceAtLeast(0)).coerceIn(0, list.size))
        cancelPendingQueueLoad()
        withBrowser { controller ->
            if (list.isEmpty()) return@withBrowser
            // P2 — current+upcoming: start at the tapped track (index 0) and drop the tracks before it,
            // so it lands at index 0 with nothing stranded above and a zero persisted index — matching
            // playItem and freshContextUpcoming. `index` locates the tapped track within `list`.
            val start = if (shuffleList) 0 else index.coerceIn(0, list.size - 1)
            val upcoming = list.subList(start, list.size)
            val mediaItems = prebuilt?.takeIf { start == 0 && it.size == upcoming.size }
                ?: buildQueueItems(id, upcoming, context)
            // ⚠⚠ respectShuffle = "HONOUR WHATEVER SHUFFLE STATE THE PLAYER IS IN",
            // AND THE DECISION IS NOT MADE HERE. This side cannot make it: viewModel.shuffleMode is a
            // mirror seeded only when PlayerUiListener attaches, so a tap before that reads a default
            // `false`; and the old client sequence (sync-off here, setShuffle(true) at the caller) put a
            // false OFF on the wire between two dispatches, which a second quick tap could read. So the
            // flag is primed BEFORE the queue and read service-side on the player thread, inside the
            // same statement that applies it - see ShufflePlayer.notifyTapRespectShuffle.
            // ⚠️ SENT BEFORE setMediaItems, AND THAT ORDER IS LOAD-BEARING: the
            // latch is consumed by the NEXT 3-arg setMediaItems, which is the line below. Sent first
            // and, as a custom command, not queued (see the sync note below), so it is always armed
            // before the queued setMediaItems applies; same mechanism the AA shuffle tile has used
            // since July.
            if (respectShuffle || shuffleList) controller.sendCustomCommand(
                tapShuffleCommand, Bundle().apply {
                    putBoolean("respect", respectShuffle)
                    putBoolean("freshList", shuffleList)
                }
            )
            controller.setMediaItems(mediaItems, 0, upcoming.first().playedDuration ?: 0)
            controller.prepare()
            // In-order queue set with no shuffle opinion (History's single-track seed, the feed header's
            // Play) — sync the shuffle flag/icon OFF on the service player WITHOUT changeQueue (pure
            // primitive), so the icon can't stay stale-ON from prior playback. Cosmetic-only: the inner
            // shuffleOrder is identity, so this cannot reorder.
            // ⚠⚠ [CORRECTED 2026-10-27] THIS WAS DESCRIBED AS "FIFO AFTER setMediaItems". IT IS NOT,
            // AND IT USUALLY ARRIVES FIRST. Media3 runs a custom command the moment it reaches the main
            // thread (media3-session 1.11.1, MediaSessionStub.java:451-469), while setMediaItems and
            // prepare wait in the per-controller command queue (MediaSessionStub.java:370-371) behind
            // onSetMediaItems' future, which completes off-main (ConnectedControllersManager.java:396-403).
            // So this normally lands on the OUTGOING queue. It is safe only because a 3-arg
            // setMediaItems with no latch armed leaves the flag alone - the order then cannot matter.
            // ⚠️ SKIPPED WHENEVER A LATCH IS ARMED (respectShuffle or shuffleList): the service decides
            // the flag at the apply (ShufflePlayer.setMediaItems, including the one-track Shuffle case),
            // and a sync(false) racing that apply would be overwritten if it landed first and would undo
            // the shuffle if it landed second. Shuffle no longer calls setShuffle after this - see
            // FeedClickListener.onPlayClicked.
            if (!respectShuffle && !shuffleList) controller.sendCustomCommand(
                syncShuffleFlagCommand, Bundle().apply { putBoolean("enabled", false) }
            )
        }
    }

    // [2026-11-08] fallback: the saved song, played alone if the context rebuilds to nothing (PlayerCallback.backfillQueue).
    fun backfillQueue(
        extensionId: String, item: EchoMediaItem, loaded: Boolean, startTrackId: String,
        respectShuffle: Boolean = false, fallback: Track? = null,
    ) = viewModelScope.launch {
        withBrowser {
            it.sendCustomCommand(backfillCommand, Bundle().apply {
                putString("extId", extensionId)
                putSerialized("item", item)
                putBoolean("loaded", loaded)
                putString("startTrackId", startTrackId)
                putBoolean("respect", respectShuffle)
                if (fallback != null) putSerialized<Track>("fallback", fallback)
            })
        }
    }

    // ⚠⚠ TRACKS DO NOT GO THROUGH radioCommand. THE SPLIT IS BY ITEM TYPE AND IT IS LOAD-BEARING.
    // A Track IS a radio seed by nature, so a track station must be SEED-FIRST: the tapped track queued at
    // index 0 and played, then the generated mix appended behind it. Everything else (Album, Artist,
    // Playlist, Radio) has no seed to preserve - PlayerCallback.radio clears the queue and plays the mix,
    // which is CORRECT for those and only for those.
    //
    // ⚠️ WHAT THIS FIXES, MEASURED ON DEVICE 2026-09-10. Long-press -> Radio on a search result reached
    // PlayerCallback.radio, whose clearMediaItems() runs with no seed queued. THREE SYMPTOMS, ONE CAUSE:
    //   1. "Worst That Could Happen" (The Brooklyn Bridge) - ~100 tracks queued, playback started on the
    //      wrong one, because the tapped track was never at index 0 and DeezerRadioClient's TRACK branch
    //      had stripped it from the mix (see the coupling note there).
    //   2. "Underwater" (The Frogmen) - Deezer serves that recording under two album ids, the TRACK branch
    //      stripped BOTH, the append was empty, and play() ran on an emptied queue. Total silence.
    //   3. The endless-queue fallback never fired: PlayerRadio.play reads its seed from
    //      player.currentMediaItem, which is null once the queue is cleared and nothing is appended.
    //      Confirmed by an EMPTY `adb logcat -s GladixRadio` across both attempts - RadioFallback logs on
    //      every outcome, so zero lines means it never ran.
    //
    // ⚠️ DO NOT "FIX" THIS BY QUEUEING THE SEED HERE AND THEN CALLING radioCommand. ATOMIC PACKAGING IS
    // WHY trackRadio EXISTS: as two separate async commands the append can read a STALE currentMediaItem
    // between them. trackRadio does both halves inside one command, on one thread, in order.
    //
    // THE CHOICE LIVES HERE, AT THE CALLER, DELIBERATELY. Both UI entry points - MediaMoreBottomSheet's
    // radio button and MediaHeaderAdapter's onRadioClicked - funnel through this one function, so one
    // branch covers both and PlayerCallback.radio stays untouched and correct for its remaining callers.
    // Branching INSIDE PlayerCallback.radio was rejected: it would make the service handler mean two
    // different things depending on payload type, and the service is the harder place to see it from.
    //
    // ⚠⚠ THIS REROUTE POINTS THE MENU AT A HANDLER BUILT FOR TILE TAPS, AND THAT EXACT SHAPE
    // HAS REGRESSED BEFORE. A previous reroute of the single-track branch was believed TV-only, was relayed
    // as "phone unchanged" when the truth was "phone reaches the same result through DIFFERENT CODE", and
    // phone single-track tiles and search results then played NOTHING. Different code is different failure
    // modes. So the inputs were compared rather than assumed - checked 2026-09-10:
    //   extId        - tile tap passes the feed item's extensionId, the menu passes the sheet's. Both
    //                  non-null String; trackRadio only needs it to stamp MediaState.Unloaded.
    //   item         - both go through putSerialized<EchoMediaItem>(...) on THIS function, so the
    //                  polymorphic discriminator trackRadio's getSerialized<EchoMediaItem> needs is written
    //                  by construction. (Serialising as the concrete Track omits it - that is the
    //                  "tapping does nothing" regression recorded at playTrackRadio.)
    //   context      - NOT a difference: trackRadio builds its own "<title> Radio" Radio from the seed and
    //                  ignores whatever the caller had. SearchFragment's override passes null for exactly
    //                  this reason; the menu never supplied one at all.
    //   loaded       - THE ONE REAL DIFFERENCE. Tile taps pass an UNLOADED feed track; the menu passes a
    //                  LOADED one. trackRadio wraps either in MediaState.Unloaded and lets the normal
    //                  pipeline resolve it, so both work - the loaded track just carries more extras
    //                  through the Binder. The old menu path called loadItem() first; dropping that is not
    //                  a loss, because the menu already passed loaded=true so it was a no-op there.
    // ⚠️ ONE BEHAVIOUR DIFFERENCE AT THE EXTENSION, VERIFIED FOR DEEZER AND ONLY DEEZER. The old
    // path called RadioClient.radio(item, null); trackRadio calls it with the Radio it just built. In
    // DeezerRadioClient the Track branch sends BOTH to the same place - `null -> item.asTrackRadio()` and
    // `is Radio -> RadioKind.TRACK -> item.asTrackRadio()` - so the generated station is IDENTICAL. That
    // equivalence is NOT guaranteed for other extensions: any RadioClient that treats a non-null Radio
    // context differently from null will now see a context where it used to see null. If a non-Deezer
    // track radio behaves oddly after this change, that is the first place to look.
    //
    // NOTE ON `loaded`: intentionally unused on the Track path. trackRadio builds the seed as
    // MediaState.Unloaded and lets the normal resolution pipeline load it, which is what the already-shipped
    // tile path (FeedClickListener -> playTrackRadio) does with unloaded feed tracks.
    fun radio(id: String, item: EchoMediaItem, loaded: Boolean) = viewModelScope.launch {
        cancelPendingQueueLoad()
        if (item is Track) {
            // No snackbar on this path: the seed starts playing immediately, so "Loading radio for X"
            // followed by instant audio reads as a stutter. The message below exists because the non-seed
            // path genuinely has nothing to show until the whole mix resolves.
            playTrackRadio(id, item)
            return@launch
        }
        app.messageFlow.emit(
            Message(app.context.getString(R.string.loading_radio_for_x, item.title))
        )
        withBrowser {
            it.sendCustomCommand(radioCommand, Bundle().apply {
                putString("extId", id)
                putSerialized("item", item)
                putBoolean("loaded", loaded)
            })
        }
    }

    // Single-track "radio" tiles (Home "Mixes inspired by", search): play the seed first, then append the
    // generated radio — service-side (PlayerCallback.trackRadio) so it works on TV without relying on
    // auto-radio. No loading snackbar (the seed plays immediately), matching the old setQueue path.
    fun playTrackRadio(id: String, track: Track) = viewModelScope.launch {
        cancelPendingQueueLoad()
        withBrowser {
            it.sendCustomCommand(trackRadioCommand, Bundle().apply {
                putString("extId", id)
                // Serialize as EchoMediaItem (not Track) so the polymorphic "mediaItemType" discriminator is
                // written and the handler's getSerialized<EchoMediaItem> can round-trip it. Serializing as
                // the concrete Track omits the discriminator, decoding fails, and the seed guard silently
                // bails before any playback — the "tapping does nothing" regression.
                putSerialized<EchoMediaItem>("item", track)
            })
        }
    }

    fun play(id: String, item: EchoMediaItem, loaded: Boolean, startTrackId: String? = null) = viewModelScope.launch {
        cancelPendingQueueLoad()
        if (item !is Track) app.messageFlow.emit(
            Message(app.context.getString(R.string.playing_x, item.title))
        )
        withBrowser {
            it.sendCustomCommand(playCommand, Bundle().apply {
                putString("extId", id)
                putSerialized("item", item)
                putBoolean("loaded", loaded)
                putBoolean("shuffle", false)
                if (startTrackId != null) putString("startTrackId", startTrackId)
            })
        }
    }

    fun shuffle(id: String, item: EchoMediaItem, loaded: Boolean) = viewModelScope.launch {
        cancelPendingQueueLoad()
        if (item !is Track) app.messageFlow.emit(
            Message(app.context.getString(R.string.shuffling_x, item.title))
        )
        withBrowser {
            it.sendCustomCommand(playCommand, Bundle().apply {
                putString("extId", id)
                putSerialized("item", item)
                putBoolean("loaded", loaded)
                putBoolean("shuffle", true)
            })
        }
    }


    // [2026-11-08] `tracks`: the list to add, already resolved by the caller, so the service does not ask the extension for
    // `item`'s tracks (PlayerCallback.listTracks). Only FolderMoreBottomSheet passes it, with the folder's "Playing from"
    // label as `item`. Null everywhere else, which is the old path unchanged.
    fun addToQueue(
        id: String, item: EchoMediaItem, loaded: Boolean, tracks: List<Track>? = null,
    ) = viewModelScope.launch {
        cancelPendingQueueLoad()
        if (item !is Track) app.messageFlow.emit(
            Message(app.context.getString(R.string.adding_x_to_queue, item.title))
        )
        withBrowser {
            it.sendCustomCommand(addToQueueCommand, Bundle().apply {
                putString("extId", id)
                putSerialized("item", item)
                putBoolean("loaded", loaded)
                if (tracks != null) putSerialized("tracks", tracks)
            })
        }
    }

    // `undo` (the track-row swipe only): the service sends the message itself, AFTER the insert and with
    // an Undo action - see PlayerCallback.addToNext. The long-press menu keeps this immediate message.
    // `tracks`: as for addToQueue.
    fun addToNext(
        id: String, item: EchoMediaItem, loaded: Boolean, undo: Boolean = false, tracks: List<Track>? = null,
    ) = viewModelScope.launch {
        cancelPendingQueueLoad()
        if (!undo &&!(browser.value?.mediaItemCount == 0 && item is Track)) app.messageFlow.emit(
            Message(app.context.getString(R.string.adding_x_to_next, item.title))
        )
        withBrowser {
            it.sendCustomCommand(addToNextCommand, Bundle().apply {
                putString("extId", id)
                putSerialized("item", item)
                putBoolean("loaded", loaded)
                putBoolean("undo", undo)
                if (tracks != null) putSerialized("tracks", tracks)
            })
        }
    }

    /**
     * ⚠⚠ ONE PENDING QUEUE LOAD, AND ANY NEW PLAY OR QUEUE ACTION CANCELS IT (2026-11-11). A load that queues its result when it
     * lands (FolderMoreBottomSheet, a tracks-on-tap folder page's Play and Shuffle) used to land whenever it finished, so a slow
     * folder could replace a queue the user had chosen since. Now [loadThenQueue] cancels the previous one, and every play or
     * queue action here (setQueue, both play, shuffle, radio, playTrackRadio, addToQueue, addToNext) calls
     * [cancelPendingQueueLoad] first. Queue edits (remove, move) do not: they keep the queue the user chose.
     * ⚠️ NOT COVERED: actions that do not go through this ViewModel (Android Auto, the notification, a widget).
     * Main thread only: every caller is, and the load resumes here before [onLoaded] runs, so the clear and the queue action
     * cannot interleave with another tap. [onLoaded]'s own queue action finds nothing pending, as the job clears itself first.
     */
    private var pendingQueueLoad: Job? = null

    // [2026-11-12] The pending load's "Loading…" message, so a cancel takes it down at once. The load's own finally also
    // dismisses it, but only when the load stops, and a load blocked in I/O can take a while to notice its cancellation.
    private var pendingLoadingMessage: Message? = null

    fun cancelPendingQueueLoad() {
        pendingQueueLoad?.cancel()
        pendingQueueLoad = null
        pendingLoadingMessage?.let { snackBarHandler.dismiss(it) }
        pendingLoadingMessage = null
    }

    // After LOADING_NOTICE_MS a "Loading <title>…" message with Cancel shows, and is taken down when the load ends either way.
    // A load error goes to throwFlow, as any feed load error does.
    /**
     * [2026-11-12] The MediaItems setQueue would build for [tracks], on any thread: MediaItemUtils.build reads only its arguments,
     * downloadFlow's value and a preference. Moved here unchanged from setQueue, which now calls it too.
     */
    fun buildQueueItems(id: String, tracks: List<Track>, context: EchoMediaItem?): List<MediaItem> {
        val downloads = downloadFlow.value
        return tracks.map { MediaItemUtils.build(app, downloads, MediaState.Unloaded(id, it), context) }
    }

    /**
     * [2026-11-12] PLAY OR SHUFFLE A LOAD-ON-TAP LIST (a tracks-on-tap folder page, or the long-press folder menu). The load,
     * the unplayable filter, the cap ([capped]: TracksOnTap.QueueSampler) and the MediaItem build all run off the main thread
     * inside [loadThenQueue]'s load; the main thread only hands the built queue over. Building in setQueue instead would block
     * the main thread for the whole list, and moving setQueue's own build off it would let the caller's setShuffle and
     * setPlaying reach the player before the queue does. The full list is not referenced once sampled, so it can be collected
     * before the build. A sampled list says so ("Shuffling 2,000 of 14,212 songs").
     * [2026-11-12] ONE MESSAGE PER PLAY (the user's decision): a sampled list shows only the sample message. [unsampledMessage],
     * when given, is shown instead for a list that was not sampled: the caller's usual "Shuffling <title>", which it then does
     * not show at the tap, since only the load knows whether the list will be sampled.
     * [2026-11-13] [load] HANDS OVER PAGES, and a capped list is sampled while it is read (TracksOnTap.QueueSampler), so the
     * whole list is never held (Crashlytics 63ec9068, an OOM loading a whole OpenGonic tree before the sample ran; the user's
     * decision). [load] calls its argument with each page and stops reading when it returns false. "The full list is not
     * referenced once sampled" above is now "never referenced as a whole" for a capped list; an uncapped one (a folder's own
     * songs) is still collected whole, as before. Play now stops at 2,000 and says "Playing the first 2,000 songs".
     * [CORRECTED 2026-11-13] Neither "says so" above holds now: the cap is silent (the user's decision); see the note in the body.
     */
    fun playTracksOnTap(
        title: String, extensionId: String, label: EchoMediaItem?, shuffle: Boolean, capped: Boolean,
        unsampledMessage: String? = null,
        load: suspend (onPage: suspend (List<Track>) -> Boolean) -> Unit,
    ) {
        loadThenQueue(title, {
            val sample = if (capped) {
                val sampler = QueueSampler(shuffle)
                load { sampler.offer(it) }
                sampler.result()
            } else {
                val all = mutableListOf<Track>()
                load { all.addAll(it); true }
                all.droppingUnplayable().let { QueueSample(it, it.size) }
            }
            sample to buildQueueItems(extensionId, sample.tracks, label)
        }) { (sample, items) ->
            if (sample.tracks.isEmpty()) {
                app.messageFlow.emit(Message(app.context.getString(R.string.list_is_empty)))
                return@loadThenQueue
            }
            setQueue(extensionId, sample.tracks, 0, label, shuffleList = shuffle, prebuilt = items)
            if (!shuffle) setShuffle(false, true)
            setPlaying(true)
            // [CORRECTED 2026-11-13] No sample message any more ("Shuffling 2,000 of N songs", "Playing the first 2,000
            // songs"): the cap is silent, as Spotify's, Apple Music's and Roon's are (the user's decision). The caller's usual
            // message, when it gives one, now shows whether or not the list was sampled.
            if (unsampledMessage != null) app.messageFlow.emit(Message(unsampledMessage))
        }
    }

    // [2026-11-12] Each load has its own Message object and every dismissal is of that object (SnackBarHandler matches by
    // identity), so an earlier load ending can never take down a later load's message.
    // [2026-11-12] Generic in what the load returns, so playTracksOnTap can build the queue inside the load.
    fun <T : Any> loadThenQueue(title: String, load: suspend () -> T, onLoaded: suspend (T) -> Unit) {
        cancelPendingQueueLoad()
        lateinit var job: Job
        val loading = Message(
            app.context.getString(R.string.loading_songs_x, title),
            Message.Action(app.context.getString(R.string.cancel)) {
                if (pendingQueueLoad === job) cancelPendingQueueLoad()
            }
        ).showFor(Snackbar.LENGTH_INDEFINITE)
        job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val notice = launch {
                delay(LOADING_NOTICE_MS)
                app.messageFlow.emit(loading)
            }
            val tracks = try {
                withContext(Dispatchers.IO) { load() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.throwFlow.emit(e)
                null
            } finally {
                notice.cancel()
                snackBarHandler.dismiss(loading)
            }
            if (pendingQueueLoad !== job) return@launch
            pendingQueueLoad = null
            pendingLoadingMessage = null
            if (tracks != null) onLoaded(tracks)
        }
        pendingQueueLoad = job
        pendingLoadingMessage = loading
        job.start()
    }

    val progress = MutableStateFlow(0L to 0L)

    // At-rest position seed hold (display half of the cold-start position fix). Non-null = the saved restore
    // position is being shown while the controller still reports currentPosition=0. PlayerUiListener.updateProgress
    // emits it in place of 0 and releases it (nulls) on the first real tick; a user seek nulls it too. Main-only.
    var restoreSeedMs: Long? = null
    val discontinuity = MutableStateFlow(0L)
    val totalDuration = MutableStateFlow<Long?>(null)

    val buffering = MutableStateFlow(false)
    val isPlaying = MutableStateFlow(false)
    val playWhenReady = MutableStateFlow(false)
    val nextEnabled = MutableStateFlow(false)
    val previousEnabled = MutableStateFlow(false)
    val repeatMode = MutableStateFlow(0)
    val shuffleMode = MutableStateFlow(false)

    /**
     * ⚠⚠ SYSTEM MEDIA VOLUME (STREAM_MUSIC). THIS IS NOT player.volume AND MUST
     * NEVER BECOME IT. media3 draws the line itself - Player.getDeviceVolume's javadoc says
     * "this method returns the volume of the device. To check the current stream volume, use
     * getVolume()" - and C.STREAM_TYPE_DEFAULT is STREAM_TYPE_MUSIC (C.java:411, 1.11.0), so
     * deviceVolume is the system media stream. player.volume is a per-player gain whose SOLE
     * writer is AudioFocusListener (ducking); a second writer there would fight it silently.
     * ⚠️ WE REGISTER NOTHING FOR LIVE UPDATES, AND DO NOT NEED TO. media3's
     * StreamVolumeManager already listens for "android.media.VOLUME_CHANGED_ACTION" itself
     * (StreamVolumeManager.java:51-52, its own comment: "Copied from
     * AudioManager#VOLUME_CHANGED_ACTION") and re-reads the stream, so hardware key presses
     * arrive as Player.Listener.onDeviceVolumeChanged. Do not add a ContentObserver or the
     * hidden broadcast - it would be a second source of the same truth.
     * ⚠️ NO SESSION CHANGE WAS NEEDED: PlayerCallback.onConnect already passes
     * MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS, which is
     * Player.Commands.Builder().addAllCommands() (MediaSession.java:2452), so
     * COMMAND_GET_DEVICE_VOLUME and COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS are already
     * available to this controller. Android Auto's command surface is untouched.
     */
    val deviceVolume = MutableStateFlow(DeviceVolume())

    /**
     * [available] is false until the controller reports a usable range - a Slider with
     * valueFrom == valueTo throws, so every consumer must gate on it rather than on the
     * volume value.
     */
    data class DeviceVolume(
        val volume: Int = 0,
        val min: Int = 0,
        val max: Int = 0,
        val muted: Boolean = false,
    ) {
        val available get() = max > min
        fun percentFor(value: Int) =
            if (!available) 0 else ((value - min) * 100f / (max - min)).roundToInt()
        val percent get() = percentFor(volume)
    }

    /**
     * ⚠⚠ WRITES STRAIGHT TO AudioManager, NOT THROUGH THE MediaController, AND THE
     * READ STILL COMES THROUGH media3. The asymmetry is deliberate and it is the fix for
     * "reading works, dragging does nothing" (reported 2026-10-17, build with
     * deviceVolumeControlEnabled on).
     *
     * IT IS THE SAME SYSTEM CALL, NOT A WORKAROUND AROUND ONE. The media3 write ends at
     * StreamVolumeManager.setVolume -> `audioManager.setStreamVolume(state.streamType, volume,
     * flags)` (1.11.0, StreamVolumeManager.java:170), and state.streamType is STREAM_MUSIC for
     * our musicAudioAttributes - so this is that exact call with four process hops, a command
     * negotiation and two thread assertions removed from in front of it.
     *
     * ⚠⚠ WHY BYPASS RATHER THAN FIX: THE WRITE PATH HAS THREE SILENT FAILURE MODES
     * AND READING THE SOURCE COULD NOT SEPARATE THEM. Every link was traced at 1.11.0 and every
     * one checks out - which is the finding, not a clean bill of health:
     *   - the touch listener does fire, with the snapped value (BaseSlider.java:3416-3434,
     *     Material 1.14.0: ACTION_UP calls onStopTrackingTouch whenever a thumb is active);
     *   - the command IS granted - PlayerCallback.onConnect passes
     *     ConnectionResult.DEFAULT_PLAYER_COMMANDS, which is
     *     `Builder().addAllCommands()` (MediaSession.java:2452-2453);
     *   - the player DOES report it - ExoPlayerImpl.java:362 adds
     *     COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS under the same deviceVolumeControlEnabled flag as
     *     COMMAND_GET_DEVICE_VOLUME on :360, and GET demonstrably works since the slider reads
     *     the real level and tracks the hardware keys;
     *   - ShufflePlayer is a plain ForwardingPlayer and overrides neither the commands nor any
     *     device-volume member;
     *   - StreamVolumeManager.java:167 skips the call only when the volume ALREADY matches, and
     *     it compares against the real background state, not the optimistic placeholder
     *     (BackgroundThreadStateHandler.java:120 applies the background lambda to
     *     `backgroundState`, while :129 updates `foregroundState` separately).
     * So the defect sits somewhere in that chain that source reading cannot reach. Rather than
     * spend a fourth derivation on it, the write now skips the whole span that contains all three
     * unverifiable failures.
     *
     * ⚠️ THE THREE SILENCES, RECORDED BECAUSE THE OLD CODE COULD NOT TELL THEM APART
     * AND THE NEXT READER WILL WANT TO KNOW WHY ONE runCatching WAS NOT ENOUGH:
     *   1. a missing command is a SILENT `return`, not a throw -
     *      MediaControllerImplBase.java:1797-1800 - so runCatching never saw anything;
     *   2. an off-looper call throws IllegalStateException from MediaController's
     *      verifyApplicationThread, which the same runCatching then discarded;
     *   3. SecurityException from setStreamVolume under a Do Not Disturb policy (we hold no
     *      ACCESS_NOTIFICATION_POLICY), also discarded.
     * Only (3) survives here, and it is now shown to the USER instead of dropped - a volume drag
     * that DND is blocking should say so rather than look broken.
     * ⚠️ messageFlow, NOT throwFlow, AND THE DIFFERENCE IS A CRASHLYTICS RECORD.
     * throwFlow reaches App.kt's recordException, so routing this there would file a non-fatal
     * for every user who nudges the volume with Do Not Disturb on - a policy refusal we can
     * neither fix nor act on, arriving as a bug report. messageFlow is the snackbar surface and
     * records nothing.
     *
     * ⚠⚠ THIS MUST GO BACK THROUGH THE PLAYER WHEN CAST SHIPS. STREAM_MUSIC is the
     * right target only while playback is LOCAL. Once a RemoteCastPlayer can be the session
     * player, the volume the user means is the RECEIVER's, and that one only moves through the
     * player/controller - so this becomes a local-playback-only branch, not the whole function.
     * Flags are 0 deliberately: no system volume UI, no beep - the sheet already shows the value,
     * and a system panel over a bottom sheet is two volume UIs at once.
     */
    fun setDeviceVolume(volume: Int) {
        // ⚠⚠ WHILE CASTING THE SLIDER MOVES THE RECEIVER, AND THE CONTROLLER IS THE ONLY
        // ROUTE TO IT. This is the one case where the media3 path is not optional: STREAM_MUSIC is
        // the phone's own output and moving it would do nothing audible while the TV plays. It is
        // also the case where the command is known to be present rather than assumed -
        // RemoteCastPlayer declares COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS in its
        // PERMANENT_AVAILABLE_COMMANDS (media3-cast 1.11.0, RemoteCastPlayer.java:296-300) and maps
        // it onto CastSession.setVolume, so the silent-no-op arm of
        // MediaControllerImplBase.setDeviceVolume (:1797-1800) cannot be taken here.
        // ⚠️ THE READ IS ALREADY CORRECT WITH NO CHANGE: PlayerUiListener reads
        // player.deviceVolume off the controller, the session player is CastSwitchPlayer while
        // casting, and its device-volume getters come from the cast leg - so the slider shows the
        // TV's level and its range the moment the session starts.
        if (CastState.isCasting) {
            withBrowser { controller -> runCatching { controller.setDeviceVolume(volume, 0) } }
            return
        }
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return
        runCatching { audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0) }
            .onFailure {
                viewModelScope.launch {
                    app.messageFlow.emit(
                        Message(app.context.getString(R.string.volume_change_blocked))
                    )
                }
            }
    }

    // Tracks STAMPED with the mediaId they belong to. Written only by PlayerUiListener, which reads both
    // halves in one expression. The stamp turns "are these tracks for the item on screen?" from a timing
    // assumption into a checkable one, which is the point: the previous shape emitted the PREVIOUS track's
    // formats for the whole gap between an item transition and its onTracksChanged, because `current`
    // emits immediately while tracksFlow still holds the old value. On an all-320 queue that is invisible;
    // the moment quality varies it silently mislabels the new track for 2.4-3.8s (measured resolve window).
    // [2026-12-18] Now the casting path only. Not casting, the pill and the sheet read the local player's tracks
    // (PlayerState.tracks, written by PlayerService), because the controller's copy can stay empty for a whole first song
    // (see the note there; the reason is not proven). Casting, session.player is CastSwitchPlayer and the local player's
    // tracks are not what plays, so this controller copy is used, as before. The stamp and the selected-group check below
    // apply to both.
    val tracksFlow = MutableStateFlow<Pair<String?, Tracks?>>(null to null)
    private val pillTracks = combine(playerState.tracks, tracksFlow, CastState.castingFlow) { local, controller, casting ->
        if (casting) controller else local
    }
    val serverAndTracks = pillTracks.combine(playerState.serverChanged) { stamped, _ -> stamped }
        .combine(playerState.current) { (stampedId, tracks), current ->
            val currentId = current?.mediaItem?.mediaId
            val server = playerState.servers[currentId]?.getOrNull()
            val index = current?.mediaItem?.sourceIndex
            // null unless the stamp matches. Consumers already null-guard `tracks`, so a mismatch renders
            // as "not known yet" rather than as the wrong track's format. `server` and `index` are NOT
            // gated: they come from `current` itself and are always about the right item, which is what
            // keeps the quality sheet's source chips populated during the gap.
            //
            // FAILURE MODE, AND HOW TO RECOGNISE IT. If a stamp never matches - a transition race, or a
            // reconnect that re-seeds with an id the UI has moved off - the pill hides PERMANENTLY rather
            // than showing something wrong. That is the safe direction, but it is silent, so know the
            // signature: a track that genuinely has no readable format hides the pill for THAT TRACK ONLY,
            // while a stamp mismatch hides it for EVERY track. The quality sheet is the discriminator -
            // its source chips come from `server`, which is never gated, so "chips present, details line
            // absent, on every track" means the stamp is not matching and this gate is the place to look.
            // "Chips present, details absent, on one track" is the legitimate case.
            // [CORRECTED 2026-11-04] The stamp alone did not give "not known yet": a new queue reports Tracks.EMPTY
            // (ExoPlayerImpl masks a changed period, media3 1.11.1) stamped with the new id, which is not null, so it reached
            // FormatUtils.formatDetails and printed "Unknown Quality". Empty or nothing selected now means not known.
            val usable = tracks?.takeIf { t -> t.groups.any { g -> g.isSelected } }
            Triple(if (stampedId != null && stampedId == currentId) usable else null, server, index)
        }.stateIn(viewModelScope, SharingStarted.Lazily, Triple(null, null, null))

    /**
     * [2026-11-27] The extension the playing stream really comes from, for the quality pill (FormatUtils.getPillDetails), or null.
     * Only for a song played through Unified; every other extension IS its own source, so the pill stays as it was.
     * Unified stamps every stream with its sub-extension's id (UnifiedExtension's Track.withExtensionId), and
     * UnifiedExtension.loadStreamableMedia plays through exactly that extension: extensions().get(stamp), no fallback (read
     * 2026-11-27). So the stamp is the service playing.
     * A stamp naming Combine is not a source (Unified over Combine), and nor is one naming Unified: songs in playlists made inside
     * Unified (Cached songs among them) are stamped "unified" on purpose (the user's note: since Nov 14-19). Both keep today's pill.
     * [CORRECTED 2026-11-27] COMBINE HAS NO NAME, by the user's decision, and this first read Combine's `stream_ext_id`. That tag
     * names the provider Combine FIRST picked, not the one playing: upstream CombineExtension.loadStreamableMedia (dutixlf main,
     * d8de78e) retries later providers inside its own call when that one fails, and returns their media unmodified. Gladix cannot
     * tell either way: Streamable.Media.Server and its Sources carry no extras, Combine logs and records nothing, and the first
     * failure never leaves Combine's call. Only standard Combine counts (the user's Nov 14 decision), so no fork-specific check.
     * Revisit only if Combine marks the media it returns with the provider that served it.
     * No stamp, a download (serverIndex past the list, as in StreamableLoader.loadServer), or an extension not installed: null.
     * Read from `current` when serverAndTracks emits, and serverAndTracks re-emits on every `current` change, so a stale read is
     * corrected by the next emission.
     */
    fun pillSourceName(): String? {
        val item = playerState.current.value?.mediaItem ?: return null
        if (item.extensionId != UnifiedExtension.UNIFIED_ID) return null
        val stream = item.track.servers.getOrNull(item.serverIndex) ?: return null
        val id = stream.extras[UnifiedExtension.EXTENSION_ID]
            ?.takeIf { it != COMBINE_ID && it != UnifiedExtension.UNIFIED_ID } ?: return null
        return extensions.music.value.find { it.id == id }?.let { it.metadata.name }
    }

    companion object {
        // Third-party Combine's extension id (CombineExtension.COMBINE_ID, upstream dutixlf). Not ours to rename; see pillSourceName.
        private const val COMBINE_ID = "echo_combine"
        const val KEEP_QUEUE = "keep_queue"

        // How long a queue load runs before its "Loading…" message shows (loadThenQueue).
        private const val LOADING_NOTICE_MS = 1_000L
    }
}