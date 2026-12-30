package dev.brahmkshatriya.echo.playback

import android.content.ContentResolver
import android.content.Context
import android.content.res.Resources
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.CallSuper
import androidx.annotation.OptIn
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.MusicExtension
import dev.brahmkshatriya.echo.common.clients.AlbumClient
import dev.brahmkshatriya.echo.common.clients.ArtistClient
import dev.brahmkshatriya.echo.common.clients.ExtensionClient
import dev.brahmkshatriya.echo.common.clients.HomeFeedClient
import dev.brahmkshatriya.echo.common.clients.LibraryFeedClient
import dev.brahmkshatriya.echo.common.clients.PlaylistClient
import dev.brahmkshatriya.echo.common.clients.RadioClient
import dev.brahmkshatriya.echo.common.clients.SearchFeedClient
import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.ImageHolder
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Tab
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.secondLine
import dev.brahmkshatriya.echo.ui.feed.QueueSampler
import dev.brahmkshatriya.echo.ui.feed.folderUpcoming
import dev.brahmkshatriya.echo.ui.feed.isFolderCard
import dev.brahmkshatriya.echo.ui.feed.loadTracksOnTap
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.download.Downloader
import dev.brahmkshatriya.echo.history.HistoryRepository
import dev.brahmkshatriya.echo.extension.clients.DeezerPlaylistClient.Companion.FROM_CAR_EXTRA
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.isClient
import dev.brahmkshatriya.echo.playback.MediaItemUtils.droppingUnplayable
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isReplayableContext
import dev.brahmkshatriya.echo.history.db.toSlimKeepingRoutingKeys
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLikedList
import dev.brahmkshatriya.echo.playback.MediaItemUtils.likedShelfId
import dev.brahmkshatriya.echo.extensions.MediaState
import dev.brahmkshatriya.echo.extensions.builtin.offline.OfflineExtension
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension
import dev.brahmkshatriya.echo.extensions.exceptions.AppException.Companion.toAppException
import dev.brahmkshatriya.echo.utils.CrashKeys
import dev.brahmkshatriya.echo.utils.BoundedLoadAll.loadAllBounded
import dev.brahmkshatriya.echo.utils.CacheUtils.getFromCache
import dev.brahmkshatriya.echo.utils.CacheUtils.saveToCache
import dev.brahmkshatriya.echo.utils.CoroutineUtils.await
import dev.brahmkshatriya.echo.utils.CoroutineUtils.future
import dev.brahmkshatriya.echo.utils.CoroutineUtils.futureCatching
import dev.brahmkshatriya.echo.playback.ResumptionUtils.recoverCurrentId
import dev.brahmkshatriya.echo.playback.ResumptionUtils.recoverIndex
import dev.brahmkshatriya.echo.playback.ResumptionUtils.recoverRecentRoot
import dev.brahmkshatriya.echo.playback.ResumptionUtils.recoverTracks
import dev.brahmkshatriya.echo.playback.ResumptionUtils.resolveCurrentIndex
import dev.brahmkshatriya.echo.playback.StationSongs.asRadioPlays
import dev.brahmkshatriya.echo.playback.StationSongs.withCoversLater
import dev.brahmkshatriya.echo.utils.image.FinishedCover
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import java.io.ByteArrayOutputStream
import androidx.appcompat.content.res.AppCompatResources
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import dev.brahmkshatriya.echo.common.models.Message
import dev.brahmkshatriya.echo.utils.PodcastShow.rowLine
import dev.brahmkshatriya.echo.utils.Serializer.toData
import dev.brahmkshatriya.echo.utils.Serializer.toJson
import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

// ── Android Auto self-describing browse id (P4) ──────────────────────────────────────────────────
// A browsed track's play id round-trips through Android Auto as its mediaId. Legacy form is
// "auto/<trackId>" (extension + context live ONLY in the durable "auto/" file cache). The new form
// embeds the extension id + optional context (type/id/title) as base64url(JSON) after "auto/", so a
// cache miss can still re-resolve the item instead of silently dropping it. parseAutoId reads both.
@Serializable
private data class AutoId(
    val t: String,          // track id — also the durable "auto/" cache key
    val e: String? = null,  // extension id
    val ct: String? = null, // context type: album | playlist | radio | artist
    val ci: String? = null, // context id
    val cn: String? = null, // context title (labels the header without a re-fetch)
    val cst: String? = null, // album subtype (Album.Type name) — album-only; preserves Show/Book so a
                             // type-aware extension's loadAlbum branches correctly on a thin cache-miss item.
                             // New optional field; ignoreUnknownKeys makes it safe for old builds to drop.
    val l: String? = null,  // DECLARED-LIST key: the feed said "these tracks are one list"
                            // (Feed.Buttons.customTrackList) and the list itself is cached under this key
                            // — see saveDeclaredList. Present only for tracks browsed through a feed
                            // that declared one; a tap then queues the whole list from the tapped track
                            // instead of starting a radio, matching the phone (GitHub issue #4).
                            // Optional and additive, like cst above: an id written by an older build has
                            // no `l` and decodes to null, which is exactly today's behaviour, and an
                            // older build reading a new id drops the key via ignoreUnknownKeys.
)

@OptIn(ExperimentalEncodingApi::class)
private fun encodeAutoId(
    trackId: String, extId: String, con: EchoMediaItem?, listKey: String? = null
): String {
    val payload = AutoId(
        t = trackId, e = extId, ct = con?.autoContextType(), ci = con?.id, cn = con?.title,
        cst = (con as? Album)?.type?.name, l = listKey,
    )
    return "auto/" + Base64.UrlSafe.encode(payload.toJson().encodeToByteArray())
}

@OptIn(ExperimentalEncodingApi::class)
private fun parseAutoId(mediaId: String): AutoId? {
    if (!mediaId.startsWith("auto/")) return null
    val payload = mediaId.substringAfter("auto/")
    // New form: base64url(JSON). Legacy "auto/<trackId>": the payload IS the raw track id.
    return runCatching {
        Base64.UrlSafe.decode(payload).decodeToString().toData<AutoId>().getOrThrow()
    }.getOrNull() ?: AutoId(t = payload)
}

private fun EchoMediaItem.autoContextType(): String? = when (this) {
    is Album -> "album"
    is Playlist -> "playlist"
    is Radio -> "radio"
    is Artist -> "artist"
    else -> null // Track / others: no re-fetchable collection context
}

// Thin context rebuilt from a mediaId on a cache miss — enough for listTracks/loadAlbum to re-fetch
// fresh (with valid tokens), so #4 recovery matches the History fresh-resolve path.
private fun AutoId.toThinContext(): EchoMediaItem? {
    val id = ci ?: return null
    val title = cn.orEmpty()
    return when (ct) {
        // Carry the album subtype (Show/Book/…) back so a type-aware extension's loadAlbum branches
        // correctly — otherwise a podcast show is handed back as a plain album and re-fetched via the
        // album endpoint. Absent name (old-format id) or a future/unknown Type -> null, same as before.
        "album" -> Album(
            id = id, title = title,
            type = cst?.let { runCatching { Album.Type.valueOf(it) }.getOrNull() }
        )
        "playlist" -> Playlist(id = id, title = title, isEditable = false)
        "radio" -> Radio(id = id, title = title)
        "artist" -> Artist(id = id, name = title)
        else -> null
    }
}

// Thin track rebuilt from the mediaId + the metadata Android Auto round-trips, so a cache-miss item is
// KEPT in the queue (never silently dropped). It loads on play where loadTrack works by id, and error-
// skips visibly where the original token is required (e.g. Deezer) instead of vanishing.
private fun MediaItem.toThinTrack(id: String): Track {
    val md = mediaMetadata
    return Track(
        id = id,
        title = md.title?.toString() ?: id,
        artists = md.artist?.toString()?.let { listOf(Artist(id = "", name = it)) } ?: listOf(),
    )
}

@UnstableApi
abstract class AndroidAutoCallback(
    open val app: App,
    open val scope: CoroutineScope,
    open val extensionList: StateFlow<List<MusicExtension>>,
    open val downloadFlow: StateFlow<List<Downloader.Info>>
) : MediaLibrarySession.Callback {

    val context get() = app.context

    open val throwableFlow: MutableSharedFlow<Throwable>? get() = null

    /**
     * ⚠️ WHERE ANDROID AUTO BROWSE AND SEARCH FAILURES GO: App.silentThrowFlow (Crashlytics, never the phone's
     * screen), NOT [throwableFlow] (2026-10-30). The car browses on its own - at connect it builds the root from
     * EVERY enabled extension and fetches their tabs whether or not the user opens them - so a logged-out or
     * broken extension the user never opened in the car would otherwise pop a snackbar on the phone while
     * they drive. Seen on device: Subsonic and Spotify, installed, enabled, never logged in, on the first drive
     * with them. The car still shows the failure on its own tile (getList's SessionError text is unchanged).
     * ⚠️ A LOGGED-OUT EXTENSION LEAVES NO TRACE AT ALL ON THIS PATH: App's merged Crashlytics collector skips
     * LoginRequired for silentThrowFlow exactly as for throwFlow. Other failures are still recorded.
     * Nothing on this path tells the car's own fetching apart from the user navigating (onGetChildren gets
     * browser, parentId, page, pageSize, params), so it covers both.
     * PLAYBACK failures stay on [throwableFlow] and on the phone: onSetMediaItems, reportNotShufflePlayer.
     */
    protected val browseThrowFlow: MutableSharedFlow<Throwable> get() = app.silentThrowFlow
    open val historyRepository: HistoryRepository? = null

    // ⚠️ ONE OF FIVE QUEUE-REPLACEMENT MARKERS - the full inventory, what each answers, and why
    // none subsumes another is at ShufflePlayer.markQueueReplaced. Read it before adding a sixth.
    // THIS one is a ONE-WAY LATCH answering "has the user established a queue this session?", for
    // USER-vs-COLD-RESTORE arbitration only. It carries no queue identity and never goes back down, so it
    // cannot tell you whether the queue you started work against still exists - that is ShufflePlayer's
    // queueEpoch. It is also set at a DIFFERENT set of sites (radio/trackRadio/playItem/onSetMediaItems, but
    // not backfillQueue/addToQueue/addToNext), which is deliberate and documented there.
    internal val userQueueSet = AtomicBoolean(false)
    @Volatile private var lastSearchQuery = ""
    @Volatile protected var lastBrowsedExtId: String? = null
    private val searchResults = boundedMap<Pair<String, String>, List<MediaItem>>()
    private val searchJobs = boundedMap<String, Job>()
    private val searchMutex = Mutex()
    // ⚠️ THIS JOB'S LIFETIME IS THE WHOLE OF THE REMAINING PROTECTION AGAINST THE JUNE IPC LOOP.
    // START HERE if a notification loop ever reappears, rather than re-deriving it.
    //
    // The June loop ("extensionWatcherJob calling notifyChildrenChanged() to a System UI phantom binding
    // creates an unthrottled IPC loop") had TWO causes and got TWO fixes: this job is cancelled in
    // onDisconnected, AND isPlaybackOngoing() was rekeyed off bare playWhenReady — the latter mattered
    // because it made the 10-minute idle timeout a no-op, so the SERVICE NEVER WENT AWAY and the loop had
    // somewhere to live.
    // THE SECOND FIX IS GONE. The isPlaybackOngoing() override was removed when it became final in 1.10.1,
    // justified by onTaskRemoved() "already correctly handling equivalent behaviour: when CLOSE_PLAYER=false
    // the if block is skipped entirely, service stays alive when paused with a populated queue". That is
    // SERVICE LIFETIME ON TASK REMOVAL. It is a different property from idle-timeout-driven service teardown
    // and has nothing to do with phantom binding, so it does NOT carry the persistence half forward. Stated
    // as fact, not suspicion: the persistence half of the June protection no longer exists.
    //
    // WHAT ACTUALLY BOUNDS IT TODAY — watcher lifetime alone, in two places, both COUNTING watchers rather
    // than rate-limiting notifies:
    //   • `extensionWatcherJob?.cancel()` at the top of onGetLibraryRoot — a re-root REPLACES the watcher
    //     instead of accumulating one per root. This is the one that closes the feedback edge.
    //   • the cancel in onDisconnected — stops a watcher outliving its browser and firing into a dead binding.
    // The feedback edge is real and visible in the DHU capture of 2026-09-07: onGetLibraryRoot at 11:39:35.150
    // produced a notify at 11:39:35.151. One millisecond — that is the StateFlow replaying its current value
    // into the fresh collect. So EVERY RE-ROOT EMITS A NOTIFY IMMEDIATELY, and if a notify can induce a
    // re-bind and re-root through a phantom binding, the cycle closes.
    // With the two cancels the AMPLIFICATION FACTOR IS 1: each re-root yields one notify, never N. The
    // dangerous version was N surviving watchers multiplied by every emission. Bounded, NOT throttled — the
    // notify rate equals the extensionList emission rate, which is user-paced (install / enable / disable).
    private var extensionWatcherJob: Job? = null
    private var pendingSearchJob: Job? = null

    override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
        userQueueSet.set(false)
        lastBrowsedExtId = null
        pendingSearchJob?.cancel()
        // Load-bearing, not tidy-up: half of the June IPC-loop protection. See the note on the field — the
        // other half (isPlaybackOngoing keeping the service alive past the idle timeout) is GONE, so watcher
        // lifetime is now the entire bound. Note this fires per RENEGOTIATION, not per connection.
        extensionWatcherJob?.cancel()
        super.onDisconnected(session, controller)
    }

    @CallSuper
    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<MediaItem>> {
        if (params?.isRecent == true) {
            // ⚠⚠ [CORRECTED 2026-10-15] THIS USED TO BE `scope.futureCatching { context
            // .recoverTracks() ... }` WITH THE COMMENT "decode OFF the app looper - a large queue was a
            // synchronous ANR on connect". THAT FIX TRADED A SLOW ANR FOR A DEADLOCK ANR, and the old
            // comment is kept here because it reads as the solution and is the trap.
            // futureCatching launches on Dispatchers.IO and returns an INCOMPLETE SettableFuture, and
            // the legacy bridge cannot survive one: MediaLibraryServiceLegacyStub.onGetRoot runs on
            // MAIN, posts getRootOnHandler to the application handler - also main, so it runs INLINE -
            // then blocks main on `haveRoot.block()` (:98, the NO-TIMEOUT overload,
            // ConditionVariable:83-88). haveRoot.open() fires from the future's FutureCallback, whose
            // executor is `this::postOrRunOnApplicationHandler` (:182) - so completing on IO POSTS the
            // open() back to the thread already blocked waiting for it. The post can never run.
            // Crashlytics build 1122, Motorola Edge 70 / Android 16, caller
            // com.motorola.systemui.desk, aa_connected=false: main / ConditionVariable.block /
            // onGetRoot(:98).
            // ⚠️ SO THE DURATION OF THE WORK WAS NEVER THE PROBLEM - this deadlocks with a
            // one-item queue. Both "decode on main" (the original slow ANR) and "decode off main"
            // (this) hang; the work has to leave this path entirely, which is what the snapshot does.
            // ⚠⚠ onGetLibraryRoot MUST RETURN AN ALREADY-COMPLETED FUTURE. Nothing here may
            // await, launch, or read the queue. The gearhead branch below is safe only because
            // Futures.immediateFuture is already done, so addCallback runs inline on main BEFORE
            // block() is reached - that is the property to preserve, not an accident.
            // ⚠ The other three legacy bridge methods are NOT subject to this and must not be
            // "fixed" to match: onLoadChildren (:256), onLoadItem (:317) and onSearch (:349) all call
            // result.detach() instead of blocking, so an incomplete future is legitimate there.
            // onGetRoot is structurally forced to block because MediaBrowserServiceCompat.onGetRoot
            // has to RETURN a BrowserRoot and has no detach().
            // ⚠️ RARE BUT DETERMINISTIC, which is why one report is not reassuring. Android
            // System UI's own resumption does NOT come through here: per MediaSession.Callback
            // .onPlaybackResumption's KDoc (media3 1.11.0, MediaSession.java:2062-2070) - ours is
            // PlayerCallback.onPlaybackResumption, both isForPlayback arms - that is the
            // path for "a media button receiver or the System UI notification", including the
            // metadata-only query "immediately after reboot of the device for System UI to populate
            // its playback resumption notification". isRecent reaches us only from a legacy
            // MediaBrowserCompat client that puts BrowserRoot.EXTRA_RECENT in its root hints
            // (LegacyConversions:1310 is the only reader) - the pre-Media3 convention, still used by
            // some OEM shells. For those clients it hung every time.
            // ⚠️ THE isRecent CHECK PRECEDES THE PACKAGE CHECK, so this is not AA-only - any
            // legacy browser sending EXTRA_RECENT lands here. Do not reorder them.
            val track = context.recoverRecentRoot()
            return Futures.immediateFuture(
                LibraryResult.ofItem(
                    if (track != null)
                        browsableItem(
                            "recent",
                            track.title,
                            track.rowLine, // [2026-12-26] A podcast episode names its show (PodcastShow).
                            browsable = true,
                            artWorkUri = track.cover?.toUri(context)
                        )
                    else
                    // Same answer as "no saved queue" gave before: a non-browsable empty root. Reached
                    // on a fresh install, on the first launch after this change (no snapshot written
                    // yet - the next save creates it), and after clearQueue, whose directory wipe
                    // removes RECENT_ROOT along with everything else.
                        browsableItem("recent", "", browsable = false),
                    null
                )
            )
        }
        if (browser.packageName != "com.google.android.projection.gearhead")
            return Futures.immediateFuture(
                LibraryResult.ofItem(browsableItem(ROOT, "", browsable = false), null)
            )
        Log.d("GladixAuto", "onGetLibraryRoot: extensionList.value.size=${extensionList.value.size}, clearing caches, starting watcher")
        // Load-bearing: this replace-don't-accumulate cancel is what keeps the June loop's amplification
        // factor at 1, because the collect below replays the current StateFlow value immediately (measured:
        // root 11:39:35.150 -> notify 11:39:35.151). See the note on extensionWatcherJob.
        extensionWatcherJob?.cancel()
        extensionWatcherJob = scope.launch {
            cacheMutex.withLock {
                clearCaches()
                searchResults.clear()
                // Pairs with heap_used_mb_conn, which is sampled in PlayerCallback.onConnect — i.e.
                // BEFORE this clear, and before onGetLibraryRoot even runs. Without a post-clear sample
                // every conn number in the OOM investigation measures the graph the PREVIOUS session
                // left behind, not what the connect allocates. conn → root drop implicates these caches;
                // no drop moves suspicion to root-build allocation (which force-instantiates every
                // enabled extension via isClient<…>). One sampleHeap, same style as the six existing.
                CrashKeys.onAutoCachesCleared()
            }
            extensionList.collect { extensions ->
                Log.d("GladixAuto", "extensionWatcher: collected ${extensions.size} extensions: ${extensions.map { it.id }}")
                if (extensions.isNotEmpty()) {
                    // ⚠️ THE ROOT NOTIFY BELOW IS A PROVEN NO-OP. MEASURED, NOT SUSPECTED. It is kept
                    // deliberately — see "why keep it" at the end — but DO NOT BUILD ANYTHING ON IT, and do
                    // not "fix" it by swapping overloads: both were tried.
                    //
                    // DHU capture, build 1085, 2026-09-07, verbatim:
                    //   12:14:41.340  ROOT subscribers=0 pkgs=[] includesRootBrowser=false   <- at connect
                    //   12:14:41.340  calling notifyChildrenChanged ROOT count=6 (broadcast)
                    //   12:14:42.399  onGetChildren ROOT: size=6 enabled=4   <- Gearhead's own browse, 1s AFTER
                    //   12:15:16.798  ROOT subscribers=0 pkgs=[] includesRootBrowser=false   <- toggle off
                    //   12:15:22.972  ROOT subscribers=0 pkgs=[] includesRootBrowser=false   <- toggle on
                    //   (no onGetChildren ROOT after either toggle)
                    // An earlier run on the TARGETED overload was identical in outcome: control ROOT query at
                    // connect, silence after both toggles, and there too the notify PRECEDED the connect-time
                    // query (11:39:35.151 vs 11:39:36.193), so even that query was Gearhead's own initial
                    // browse rather than a response.
                    //
                    // BOTH CANDIDATE CAUSES ARE NOW CLOSED:
                    //   (a) NOTHING IS SUBSCRIBED TO ROOT — CONFIRMED. subscribers=0 holds AT CONNECT as well
                    //       as after each toggle, so it is not a late-subscription race: no subscription is
                    //       ever established. Not Gearhead, and pkgs=[] means not System UI either.
                    //   (b) WRONG ControllerInfo TARGETED (the defect "recent" had) — REFUTED. With zero
                    //       subscribers, no overload can deliver: broadcast applies the same isSubscribed
                    //       gate per controller (MediaLibrarySessionImpl.java:302).
                    // So this call has never been deliverable, by either overload, and on current evidence
                    // has done nothing since it was written. Gearhead queries ROOT exactly once per connect
                    // and takes no notifications for it.
                    //
                    // WHAT WOULD MAKE IT WORK: nothing on our side. Subscription is the CLIENT's choice — the
                    // session cannot subscribe on a controller's behalf. Only a client that calls subscribe()
                    // on ROOT can make this deliver. DHU is one client on one harness; a real head unit may
                    // differ, which is the whole reason the probe stays.
                    //
                    // BROADCAST OVERLOAD KEPT (was targeted at `browser`), for two reasons: the targeted form
                    // was aimed at the browser that ISSUES onGetLibraryRoot, and that browser is provably NOT
                    // a subscriber, so targeting it is wrong in principle and not merely ineffective; and the
                    // "recent" call on the next line is already broadcast, so one idiom across the pair stops
                    // the next reader from "correcting" one to match the other in the wrong direction. It is
                    // behaviourally identical today (zero subscribers => both are no-ops) and would reach a
                    // future subscriber that the targeted form would miss. pkgs=[] confirms the swap opened
                    // no System UI dispatch.
                    //
                    // PROBE KEPT, TRIMMED. It answers a question now answered, which is the argument for
                    // deleting it — but we are deliberately keeping a call that does nothing, and this line is
                    // the only thing that will say so. Without it the next reader sees a notify, assumes
                    // delivery, and re-derives this whole investigation; with it, one glance at logcat settles
                    // it. Cost is one map read per extensionList emission, and emissions are user-paced
                    // (install / enable / disable). includesRootBrowser was dropped: it only discriminated
                    // cause (b), which is closed.
                    val rootSubs = session.getSubscribedControllers(ROOT)
                    Log.d(
                        "GladixAuto",
                        "extensionWatcher: ROOT subscribers=${rootSubs.size} pkgs=${rootSubs.map { it.packageName }}"
                    )
                    Log.d("GladixAuto", "extensionWatcher: calling notifyChildrenChanged ROOT count=${extensions.size} (broadcast, no-op while subscribers=0)")
                    session.notifyChildrenChanged(ROOT, extensions.size, null)
                    // NOT known to be a no-op: "recent" has a separate subscription set, and the record has
                    // AA responding to it immediately with onGetChildren("recent"). Leave it alone.
                    session.notifyChildrenChanged("recent", 1, null)
                }
            }
        }
        return Futures.immediateFuture(
            LibraryResult.ofItem(
                browsableItem(ROOT, "", browsable = false),
                null
            )
        )
    }

    @OptIn(UnstableApi::class)
    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<Void>> = Futures.immediateFuture(LibraryResult.ofVoid()).also {
        val extras = params?.extras
        val effectiveQuery = listOfNotNull(
            extras?.getString(MediaStore.EXTRA_MEDIA_TITLE),
            extras?.getString(MediaStore.EXTRA_MEDIA_ARTIST),
            extras?.getString(MediaStore.EXTRA_MEDIA_ALBUM),
            query.takeIf { it.isNotEmpty() }
        ).firstOrNull() ?: query
        Log.d("GladixAuto", "onSearch: rawQuery='$query' effectiveQuery='$effectiveQuery'")
        lastSearchQuery = effectiveQuery
        val extId = getCurrentExtension()?.id ?: ""
        val cacheKey = query to extId
        val cached = searchResults[cacheKey]
        if (cached != null) {
            session.notifySearchResultChanged(browser, query, cached.size, params)
        }
        val existing = searchJobs[query]
        if (existing != null && existing.isActive) {
            Log.d("GladixAuto", "onSearch: joining existing in-flight search for query='$query'")
            scope.launch {
                runCatching {
                    existing.join()
                    val tracks = searchResults[cacheKey]
                    if (tracks != null) {
                        Log.d("GladixAuto", "onSearch: notifySearchResultChanged (joined) query='$query' count=${tracks.size}")
                        session.notifySearchResultChanged(browser, query, tracks.size, params)
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    browseThrowFlow.emit(it)
                    it.printStackTrace()
                }
            }
            return@also
        }
        pendingSearchJob?.cancel()
        pendingSearchJob = scope.launch {
            delay(300)
            searchJobs[query] = coroutineContext[Job]!!
            runCatching { performSearch(effectiveQuery) }
                .onSuccess { tracks ->
                    searchResults[cacheKey] = tracks
                    searchJobs.remove(query)
                    Log.d("GladixAuto", "onSearch: notifySearchResultChanged query='$query' count=${tracks.size}")
                    session.notifySearchResultChanged(browser, query, tracks.size, params)
                }
                .onFailure {
                    searchJobs.remove(query)
                    if (it is CancellationException) throw it
                    browseThrowFlow.emit(it)
                    it.printStackTrace()
                }
        }
    }

    @OptIn(UnstableApi::class)
    @CallSuper
    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.futureCatching {
        val extensions = if (parentId == ROOT) {
            // Raised from 10s, and no longer a hard cliff. Until the CombinedRepository sentinel fix
            // this predicate was satisfied within milliseconds by the built-ins, so the timeout never
            // realistically fired; it now genuinely waits for the ImportType.App package scan.
            // NOTE: degrading to a "built-ins only" list is NOT available here — during the scan
            // `music` is empty (ExtensionLoader.injected maps the null sentinel to emptyList), and the
            // built-ins live privately inside CombinedRepository rather than being published
            // separately. So the only safe degradations are to wait longer and to re-read the value
            // once on expiry (which catches the narrow race where it lands as the timeout fires).
            // The scan is one-time, bounded and off the main thread; the headroom exists for budget
            // eMMC hardware. Expiring still yields the explicit "timed out" tile rather than an empty
            // root, because an empty root reads to the user as "this app has nothing in it".
            withTimeoutOrNull(30_000L) { extensionList.first { it.isNotEmpty() } }
                ?: extensionList.value.takeIf { it.isNotEmpty() }
                ?: return@futureCatching LibraryResult.ofError(
                    SessionError(SessionError.ERROR_IO, context.getString(R.string.auto_timed_out))
                )
        } else extensionList.value
        if (parentId == ROOT) {
            val enabled = extensions.filter { it.isEnabled && it.id != UnifiedExtension.UNIFIED_ID }
            Log.d("GladixAuto", "onGetChildren ROOT: extensionList.first size=${extensions.size} enabled=${enabled.size}, ids=${enabled.map { it.id }}")
            // [2026-11-29] Android Auto's own browser only: a root built for System UI or any other controller starts no
            // checks (the Jun 1-5 battery-drain IPC loop: System UI's repeated binding plus notifyChildrenChanged). The same
            // package test as onGetLibraryRoot's.
            if (browser.packageName == "com.google.android.projection.gearhead") refreshLikedNodes(session, enabled)
            return@futureCatching LibraryResult.ofItemList(
                enabled.map { it.toMediaItem(context) },
                null
            )
        }
        if (parentId == "recent") {
            // Read from live player state first to avoid the race between saveQueue() (async
            // in onTimelineChanged) and notifyChildrenChanged("recent") (sync in
            // onMediaItemTransition) — recoverTracks() may still hold the previous extension's
            // queue when AA calls onGetChildren("recent") after a cross-extension switch.
            val liveItem = withContext(Dispatchers.Main) { session.player.currentMediaItem }
            val liveTrack = runCatching { liveItem?.track }.getOrNull()
            val liveExtId = runCatching { liveItem?.extensionId }.getOrNull()
            if (liveTrack != null && liveExtId != null) {
                return@futureCatching LibraryResult.ofItemList(
                    ImmutableList.of(liveTrack.toItem(context, liveExtId)),
                    null
                )
            }
            val tracks = context.recoverTracks()
            val rawIndex = context.recoverIndex() ?: 0
            val index = resolveCurrentIndex(tracks ?: emptyList(), rawIndex, context.recoverCurrentId()) {
                it.first.item.id
            }
            val (state, _) = tracks?.getOrNull(index) ?: tracks?.firstOrNull()
                ?: return@futureCatching LibraryResult.ofItemList(ImmutableList.of(), null)
            return@futureCatching LibraryResult.ofItemList(
                ImmutableList.of(state.item.toItem(context, state.extensionId)),
                null
            )
        }
        // ⚠⚠ [DECISION 2026-09-23] AA SHOWED DEEZER WITH NO ITEMS WHILE YOUTUBE MUSIC WORKED -
        // SEEN ONCE, NOT PURSUED. Play updated the app mid-drive (1107 -> 1109) with Android Auto
        // connected; a full reconnect fixed it. The examined hypothesis was a credential-hydration
        // race: a cold process, AA reconnects and browses before ExtensionLoader's currentUsersFlow
        // delivers setLoginUser, so Deezer's handleArlExpiration throws LoginRequired on empty
        // credentials. IT IS PROBABLY NOT THE CAUSE, and the reason is worth keeping: AA's root build
        // calls Injectable.value() for EVERY enabled extension (Extension<*>.toMediaItem, for the
        // browsable flag), and that same value() drains the queued setLoginUser - so hydration
        // completes during ROOT BUILD, before any deep node is ever requested. For the race to bite,
        // the Room emission would have to land after a root build that itself waits up to 30s for the
        // package scan.
        // NOT REPRODUCIBLE HERE: the installed app is Play-signed and local builds are debug-signed,
        // so `adb install -r` cannot mimic the update restart, and force-stop is not equivalent (it
        // sets the stopped state, and the manual launch needed to clear it warms value() and destroys
        // the race). NOT PURSUING UNLESS IT RECURS.
        // ⚠️ IF IT RECURS, THE TILE TEXT IS THE DISCRIMINATOR AND IT COSTS NOTHING TO READ:
        //   "Failed to load content"                       auto_error_loading -> an extension
        //       threw; getList also prints a stack trace and emits to silentThrowFlow, so System.err will
        //       name it (ClientException$LoginRequired for the hydration story).
        //   "Content took too long to load, please try again"  auto_timed_out -> the
        //       withTimeoutOrNull(15_000) below expired. Throws nothing, prints nothing, reports
        //       nothing - silence on System.err is what distinguishes it.
        // There is NO log line anywhere in this per-node path, so deep-node silence is not evidence
        // that the browse did not run.
        //
        // ⚠️ KNOWN GAP, RECORDED 2026-09-07, DELIBERATELY NOT FIXED HERE. This per-node dispatch
        // resolves extId against the RAW list: `extensions` is extensionList.value verbatim (the else-branch
        // at the top of onGetChildren), while the ROOT branch just above filters
        // `isEnabled && id != UNIFIED_ID`. This branch filters NEITHER. So a parentId of "<root>/unified/..."
        // browses Unified inside Android Auto, and "<root>/<disabled-ext>/..." browses an extension the user
        // has turned off. The next line compounds it: lastBrowsedExtId is written from this same unfiltered
        // parse — see the gap note on getCurrentExtension below and its twin in PlayerCallback.
        //
        // LINE DRIFT, FOR ANYONE MATCHING THIS AGAINST THE OLDER RECORD: the earlier session that found this
        // cited AndroidAutoCallback:371/:375/:377. Same three statements, moved; they are :392/:393/:394 at
        // HEAD 2026-09-07 and they live in AndroidAutoCallback.onGetChildren. Navigate by the symbol.
        //
        // ⚠️ REACHABLE ON A CURRENT BUILD, WITH NO VERSION HISTORY INVOLVED. A head unit caches the
        // browse tree it was served; the user then disables that extension. The cached node is still on
        // screen and still routes here. Worth stating explicitly, because the ORIGINAL INCOMPLETE FIX (May:
        // the guard that filtered the root listing and getCurrentExtension) was reasoned about purely in
        // terms of OLD builds' stale trees, which made the residue look like it would age out. It does not
        // age out. Disable-while-cached regenerates it on demand, on the newest build there is.
        //   ⚠️ AND THERE IS NO PARTIAL MITIGATION. An earlier revision of this note claimed the ROOT
        //   watcher softened this — that a disable re-emitting the flow while connected would invalidate the
        //   ROOT tile, leaving only deep nodes exposed. MEASURED AND REFUTED on DHU 2026-09-07: nothing is
        //   subscribed to ROOT, so that notify delivers to no one (see the proven-no-op record at the
        //   extension watcher in onGetLibraryRoot). NOTHING INVALIDATES ANYTHING.
        //   The gap is therefore WIDER than first recorded, and confirmed rather than inferred: Gearhead
        //   queries ROOT exactly once per connect, so a disabled extension's TILE STAYS ON THE ROOT SCREEN
        //   for the whole session and browsing into it works. No deep-node-retention assumption is needed.
        //   The one thing that does clear it is the NEXT CONNECT, when onGetLibraryRoot runs and Gearhead
        //   re-queries ROOT (measured: root 12:14:41.340 -> ROOT query 12:14:42.399). So the stale state is
        //   session-scoped, not permanent — and per the onDisconnected note, renegotiations are frequent
        //   mid-drive, which shortens it further.
        //
        // ⚠️ WHY THIS KEEPS RECURRING — THE FREQUENCY-DROP TRAP. THIS IS THE THIRD APPEARANCE OF
        // THE SHAPE. The May guard cut the crash rate far enough that Crashlytics AUTO-RESOLVED the issue,
        // the auto-resolution was read as a completed fix, and this dispatch was never touched. Both gaps
        // recorded now are QUIETER STILL, because neither one crashes at all: this line serves a perfectly
        // working browse of the wrong extension, and getCurrentExtension tier 1 serves a perfectly working
        // search against a disabled one. THERE IS NOTHING FOR CRASHLYTICS TO COUNT. Absence of reports is
        // therefore not evidence of absence here, and a falling graph must never be read as a fix landing.
        //
        // ⚠️ AND WHY A PRODUCER-SIDE FILTER NEEDS EVERY CONSUMER CHECKED. Both patterns are live
        // in this codebase and only one is safe by construction:
        //   SAFE     — UnifiedExtension.extensions() is filtered ONCE at its producer (setMusicExtensions,
        //              `id != UNIFIED_ID && metadata.isEnabled`). All ~25 `extensions().get(id)` consumers
        //              inherit that and CANNOT opt out; a new consumer is safe without knowing the rule.
        //   NOT SAFE — extensionList.value is the unfiltered flow, filtered at SOME call sites (the ROOT
        //              branch, aaEligible) and not at others (here). Every new consumer is a fresh chance to
        //              forget, and forgetting is silent.
        // A filter applied at a call site is a convention, not a guarantee. Enumerate the consumers.
        //
        // ⚠️ THE PREDICATE FIX IS NOT SHIPPED, AND AS OF 2026-09-07 IT IS NOT RECOMMENDED. The reasoning
        // is below; it changed when the refresh companion was refuted and when the tier-1 fix (change 2,
        // shipped) removed the sharp edge. Read the whole block before reviving it — "just add the predicate"
        // is the conclusion this note exists to argue against.
        //
        // WHY NOT: the harm that actually bit was the VOICE-SEARCH TARGET — lastBrowsedExtId written from
        // this unfiltered parse, then used unfiltered by getCurrentExtension. THAT IS ALREADY CLOSED, by
        // aaEligible on tier 1 in both getCurrentExtension implementations. What remains here is browse
        // COHERENCE: during the session in which the user disabled an extension, its cached tile still works.
        // Rejecting converts "works when it arguably should not" into "fails, with no way to clear it in
        // session" — a visible regression the user's own action caused, traded for coherence. Bad trade.
        // The Unified half of the predicate is available separately and nearly worthless: ROOT has filtered
        // Unified since May, so a "<root>/unified/…" node can only come from a pre-May cached tree, which
        // genuinely does age out. Costs nothing, gains nothing. Take it only for closure on that axis.
        // WHAT WOULD CHANGE THE ANSWER: a non-zero subscriber count at the probe, which would make the
        // failure self-clearing again. That is the only open one.
        // ⚠️ THE MEMORY ARGUMENT IS CLOSED, NOT OPEN — AND IT CLOSES AGAINST CHANGE 1. An earlier version
        // of this note wondered whether browsing a stale tile force-instantiates an extension the user
        // disabled, which would have been a real cost worth the error tile. IT DOES NOT. The pinning happens
        // at ROOT BUILD time, in Extension.toMediaItem, for every ENABLED extension — before the user taps
        // anything. A DISABLED extension is filtered out of that set and is therefore NOT instantiated by the
        // root build; and every enabled extension is already pinned regardless of what any tile does. So
        // browsing a stale tile costs no instantiation that has not already happened, and the disabled case
        // costs none at all. Do not reopen this as a reason for the predicate.
        // The force-instantiation is a REAL and separate problem with its own lever — see the note at
        // Extension.toMediaItem. It is parked there, not here.
        //
        // ── THE ROOT-REFRESH COMPANION: BUILT, TESTED, REFUTED, DELETED 2026-09-07 ──
        // Rejecting here returns auto_error_loading for a tile the head unit is STILL DISPLAYING, and the
        // tile does not go away by itself within the session. So a companion was scoped that would fire a
        // ROOT refresh on rejection to make the failure self-clearing — a one-shot flag, a captured
        // rootBrowser field with a ControllerInfo equality guard, a per-renegotiation ceiling.
        // ALL OF IT RESTED ON AN INVALIDATION THAT CANNOT ARRIVE, and the DHU capture below killed it. The
        // mechanism is deleted rather than parked: it is not "not yet built", it is refuted. Do not rebuild
        // it without first re-running the subscriber probe and getting a NON-ZERO answer.
        // Falling back to the ROOT LISTING instead was separately considered and rejected, and that still
        // stands on its own reasoning: returning ROOT children under a "<root>/<extId>/…" parentId leaves the
        // breadcrumb naming the dead extension while the list shows every other one, and the back stack then
        // holds a node whose contents contradict its title.
        //
        // THE SOURCE FINDINGS SURVIVE THE REFUTATION AND ARE WORTH KEEPING — they are what a future reader
        // would otherwise re-derive backwards from the "recent" precedent (media3-session 1.11.0):
        //   • A TARGETED NOTIFY TO AN UNSUBSCRIBED CONTROLLER IS A SILENT NO-OP.
        //     notifyChildrenChangedOnHandler ends in `if (!isSubscribed(callback, parentId)) return;`
        //     (MediaLibrarySessionImpl.java:302). No error, no log, nothing.
        //   • SUBSCRIPTIONS ARE KEYED BY ControllerCb, NOT BY PACKAGE OR ControllerInfo.equals.
        //     onSubscribeOnHandler stores `checkNotNull(browser.getControllerCb())` into
        //     controllerToSubscribedParentIds, and isSubscribed does containsEntry on it
        //     (MediaLibrarySessionImpl.java:224-227, :258-260). The controller that ISSUES a browse and the
        //     one that SUBSCRIBES are free to be different objects — which is exactly how the "recent" bug
        //     worked, and why "we targeted the browser we were handed" is not a safety argument.
        //   • BROADCAST IS THE OVERLOAD THAT CAN REACH SYSTEM UI; TARGETED CANNOT. The 3-arg form loops
        //     getConnectedControllers (MediaLibrarySessionImpl.java:271-281) and each delivery passes through
        //     the media-notification -> getSystemUiControllerInfo redirect at :293-298 before the same
        //     isSubscribed gate. So broadcast is NOT "spray at everyone" — but it is the one with a System UI
        //     path. The "recent" fix switched TO broadcast; that lesson INVERTS if the concern is System UI.
        //   • MediaLibrarySession.getSubscribedControllers(mediaId) is PUBLIC (MediaLibraryService.java:828)
        //     and reads parentIdToSubscribedControllers. Subscription state can be READ; never again infer it
        //     from silence, which is what cost this investigation two DHU runs.
        val extId = parentId.substringAfter("$ROOT/").substringBefore("/")
        // The isNotEmpty() condition is DELIBERATE, NOT INCIDENTAL: lastBrowsedExtId updates only on DEEPER
        // paths ("<root>/<extId>/home") and deliberately IGNORES tab-level clicks ("<root>/<extId>"). Reason
        // on record: the tab-level calls arrive as a BURST OF ALL-EXTENSION PREFETCHES, and letting them
        // write would corrupt the value to whichever prefetch landed last. Simplifying this to an
        // unconditional assignment reintroduces that corruption, and it would do so silently — the symptom
        // is a voice search running against an extension the user never browsed into.
        if (parentId.substringAfter("$ROOT/$extId").isNotEmpty()) lastBrowsedExtId = extId
        val extension = extensions.firstOrNull { it.id == extId }
            ?: return@futureCatching LibraryResult.ofError(
                SessionError(SessionError.ERROR_IO, context.getString(R.string.auto_error_loading))
            )
        // [2026-11-29] For folderName: the last-resort name of a folder its extension sent without a title.
        extensionNames[extId] = extension.name
        val type = parentId.substringAfter("$extId/").substringBefore("/")
        val nodeRequested = System.nanoTime()
        cacheMutex.withLock {
        // [2026-12-05] AA-NODE timing (approved): see logNode. Reset here, under cacheMutex, so one node's numbers are its own.
        val nodeStart = System.nanoTime()
        nodeCache = "none"
        rowNanos.set(0)
        withTimeoutOrNull(15_000L) { when (type) {
            ALBUM -> extension.getList<AlbumClient>(context, browseThrowFlow) {
                val id = parentId.substringAfter("$ALBUM/").substringBefore("/")
                // Soft-fail the node (empty) on a cache miss (eviction) or a wrong-typed item mis-filed under
                // this mediaId, rather than NPE/CCE the browse future. Deliberately NOT a thin re-fetch: that
                // would route a mismatched id back into loadAlbum — the mistyped-item bug this guards against.
                val unloaded = itemMap[id] as? Album ?: return@getList emptyList()
                val tracks = getTracks(context, id, extId, page) {
                    val album = loadAlbum(unloaded)
                    album to loadTracks(album)
                }
                if (page == 0) listOf(shuffleItem(id, extId, context)) + tracks else tracks
            }

            PLAYLIST -> extension.getList<PlaylistClient>(context, browseThrowFlow) {
                val id = parentId.substringAfter("$PLAYLIST/").substringBefore("/")
                val unloaded = itemMap[id] as? Playlist ?: return@getList emptyList()
                val tracks = getTracks(context, id, extId, page) {
                    val playlist = loadPlaylist(unloaded)
                    // [2026-12-29] A Made for You mix Deezer refuses fails at once: its retries would hold cacheMutex, and every folder.
                    playlist to loadTracks(playlist.copy(extras = playlist.extras + (FROM_CAR_EXTRA to "1")))
                }
                if (page == 0) listOf(shuffleItem(id, extId, context)) + tracks else tracks
            }

            RADIO -> extension.getList<RadioClient>(context, browseThrowFlow) {
                val id = parentId.substringAfter("$RADIO/").substringBefore("/")
                val radio = itemMap[id] as? Radio ?: return@getList emptyList()
                getTracks(context, id, extId, page) {
                    // [2026-12-27] Without the versions radio skips, as its page (StationSongs.asRadioPlays).
                    // [2026-12-30] And the song it started from, sung by others, further down (RadioCovers).
                    radio to loadTracks(radio).asRadioPlays().withCoversLater(StationSongs.knownSeed(extId, radio))
                }
            }

            USER -> extension.getList<ArtistClient>(context, browseThrowFlow) {
                val id = parentId.substringAfter("$USER/").substringBefore("/")
                val unloaded = itemMap[id] as? Artist ?: return@getList emptyList()
                val artist = loadArtist(unloaded)
                loadFeed(artist).toMediaItems(id, context, extId, page)
            }

            LIST -> extension.getList<ExtensionClient>(context, browseThrowFlow) {
                val id = parentId.substringAfter("$LIST/").substringBefore("/")
                getListsItems(context, id, extId)
            }

            SHELF -> extension.getList<ExtensionClient>(context, browseThrowFlow) {
                val id = parentId.substringAfter("$SHELF/").substringBefore("/")
                getShelfItems(context, id, extId, page)
            }

            HOME -> extension.getFeed<HomeFeedClient>(
                context, parentId, page, browseThrowFlow
            ) { loadHomeFeed() }

            LIBRARY -> extension.getFeed<LibraryFeedClient>(
                context, parentId, page, browseThrowFlow
            ) { loadLibraryFeed() }

            FEED -> extension.getList<ExtensionClient>(context, browseThrowFlow) {
                val id = parentId.substringAfter("$ROOT/$extId/$FEED/")
                val feed = feedMap[id] ?: return@getList emptyList()
                // [2026-12-06] shuffleRow: a folder's page gets a Shuffle row like an album's (getShelfItems).
                feed.toMediaItems(id, context, extId, page, shuffleRow = true)
            }

            SEARCH -> {
                // ⚠️ isUserInitiated = false, AND THIS IS THE BROWSE-REFRESH PATH, NOT THE VOICE PATH.
                // The query here is parsed back out of a parentId that a PREVIOUS search produced, so this
                // re-serves an existing result page whenever Android Auto re-requests the node. Recording it
                // would write the same query again on every refresh.
                // ⚠️ DO NOT "FIX" onGetSearchResult/performSearch FOR CONSISTENCY — IT IS DELIBERATELY LEFT
                // AS A USER SEARCH. The user asked for that one OUT LOUD; a spoken search is as much a
                // gesture as a typed one, and it belongs in their history. The distinction is
                // gesture-vs-not, NOT typed-vs-not.
                val query = parentId.substringAfter("$ROOT/$extId/$SEARCH/", "")
                extension.getFeed<SearchFeedClient>(
                    context, parentId, page, browseThrowFlow
                ) { loadSearchFeed(query, isUserInitiated = false) }
            }

            PLAYLISTS -> extension.getList<LibraryFeedClient>(context, browseThrowFlow) {
                val libFeed = loadLibraryFeed()
                val playlistTab = libFeed.notSortTabs.firstOrNull {
                    it.id.contains("playlist", ignoreCase = true) ||
                    it.title.contains("playlist", ignoreCase = true)
                } ?: libFeed.notSortTabs.firstOrNull()
                Feed(listOf()) { libFeed.getPagedData(playlistTab) }
                    .toMediaItems(parentId, context, extId, page)
            }

            // [2026-11-29] LIKED SONGS (see likedNodeShown). A marked tab pages through its OWN shelf entry ("<extId>_liked"),
            // never the Library folder's, so the two never share paging state. A marked shelf is found on the first page of
            // its tab, read when this node opens and not before; a shelf beyond that page shows an empty node.
            // [CORRECTED 2026-11-29] Such a node is now hidden by the background check (probeLikedList). One opened from an
            // older answer that no longer finds its shelf is empty this once, and the answer is saved so it hides after.
            LIKED -> extension.getList<LibraryFeedClient>(context, browseThrowFlow) {
                val feed = loadLibraryFeed()
                val tabs = feed.notSortTabs
                val likedTab = tabs.firstOrNull { it.isLikedList }
                if (likedTab != null) {
                    val key = "${extId}_liked"
                    if (page == 0 || shelvesMap[key] == null) shelvesMap[key] = PagedData.Suspend {
                        val data = feed.getPagedData(likedTab)
                        saveDeclaredList(context, key, data.buttons?.customTrackList)
                        data.pagedData
                    }
                    return@getList getShelfItems(context, key, extId, page)
                }
                val shelfTab = tabs.firstOrNull { it.likedShelfId != null }
                if (shelfTab == null || page > 0) return@getList emptyList()
                val (shelves, _) = feed.getPagedData(shelfTab).pagedData.loadPage(null)
                when (val shelf = shelves.firstOrNull { it.id == shelfTab.likedShelfId }) {
                    is Shelf.Lists<*> -> shelf.listItems(context, extId)
                    is Shelf.Category -> shelf.feed?.toMediaItems("$ROOT/$extId/$LIKED", context, extId, 0) ?: emptyList()
                    is Shelf.Item -> listOf(shelf.toMediaItem(context, extId))
                    null -> emptyList<MediaItem>().also { context.saveLikedNodeShown(extId, false) }
                }
            }

            HISTORY -> {
                val items = historyRepository?.getByExtension(extId) ?: emptyList()
                LibraryResult.ofItemList(
                    ImmutableList.copyOf(items.mapNotNull { entity ->
                        val con = if (entity.context is Radio) null else entity.context
                        entity.track?.toItem(context, extId, con)
                    }),
                    null
                )
            }

            else -> LibraryResult.ofItemList(
                listOfNotNull(
                    if (extension.isClient<HomeFeedClient>())
                        browsableItem("$ROOT/$extId/$HOME", "${extension.name} • ${context.getString(R.string.home)}")
                    else null,
                    if (extension.isClient<SearchFeedClient>())
                        browsableItem("$ROOT/$extId/$SEARCH", "${extension.name} • ${context.getString(R.string.aa_browse)}")
                    else null,
                    if (extension.isClient<LibraryFeedClient>())
                        browsableItem("$ROOT/$extId/$LIBRARY", "${extension.name} • ${context.getString(R.string.library)}")
                    else null,
                    if (extension.isClient<LibraryFeedClient>())
                        browsableItem("$ROOT/$extId/$PLAYLISTS", "${extension.name} • ${context.getString(R.string.playlists)}")
                    else null,
                    // [2026-11-29] Only when the extension marks a liked list, from its last answer (likedNodeShown).
                    if (context.likedNodeShown(extId))
                        browsableItem("$ROOT/$extId/$LIKED", "${extension.name} • ${context.getString(R.string.liked_songs)}")
                    else null,
                    if (historyRepository != null)
                        browsableItem("$ROOT/$extId/$HISTORY", "${extension.name} • ${context.getString(R.string.history)}")
                    else null,
                ),
                null
            )
        } }.also { result ->
            val nodeType = if (parentId.substringAfter("$ROOT/$extId").isEmpty()) "EXT" else type
            logNode(nodeType, extId, page, nodeRequested, nodeStart, result)
        } ?: LibraryResult.ofError(
            SessionError(SessionError.ERROR_IO, context.getString(R.string.auto_timed_out))
        ) }
    }

    @OptIn(UnstableApi::class)
    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String
    ): ListenableFuture<LibraryResult<MediaItem>> {
        return super.onGetItem(session, browser, mediaId)
    }

    // Load the given context's tracks FRESH (via the extension) and return the current+upcoming media
    // items — the tapped track (fresh, live token) first, then the tracks after it. Overridden by
    // PlayerCallback (which owns the track-loading); base default is empty. Used to play History taps
    // and browse-cache-miss taps WITHOUT replaying a stored track's stale resolution state.
    // [2026-11-08] reportErrors = false: a load failure is not sent to throwFlow, for callers that play a fallback instead
    // (the saved song alone), so the tap shows no error. Empty is still returned either way.
    protected open suspend fun freshContextUpcoming(
        extId: String, context: EchoMediaItem, tappedTrackId: String, reportErrors: Boolean = true,
    ): List<MediaItem> = emptyList()

    // [2026-11-29] Checks every enabled extension's liked list at once, in the background (see likedNodeShown). Not under
    // cacheMutex, so no browse waits on it.
    // [CORRECTED 2026-11-29] A root built while a run is still going starts nothing, rather than cancelling it: the start
    // time is saved when a check starts, so a cancelled check would have blocked its extension for 30 minutes.
    // [2026-11-29] THROTTLED (the user's request): an extension is checked at most once per [LIKED_CHECK_INTERVAL_MS], kept
    // on disk across sessions (likedCheckDue). The time is recorded when a check starts, so a failed one waits its 30
    // minutes too.
    // NO NOTIFY LOOP, read from this code: notifyChildrenChanged fires only when a check's answer differs from the saved one,
    // and the new answer is saved before it fires. The re-read it may cause lists the extension from the saved answer and
    // starts no check (only a gearhead ROOT build does), and a later root within 30 minutes checks nothing. So one change
    // gives at most one notify per extension per 30 minutes.
    private var likedRefreshJob: Job? = null
    private fun refreshLikedNodes(session: MediaLibrarySession, enabled: List<MusicExtension>) {
        if (likedRefreshJob?.isActive == true) return
        likedRefreshJob = scope.launch {
            enabled.forEach { ext ->
                if (!context.likedCheckDue(ext.id)) return@forEach
                launch {
                    val shown = ext.probeLikedList() ?: return@launch
                    if (shown == context.likedNodeShown(ext.id)) return@launch
                    context.saveLikedNodeShown(ext.id, shown)
                    // The count is not used by the car's (legacy) browser; 0 satisfies Media3's itemCount >= 0.
                    withContext(Dispatchers.Main) { session.notifyChildrenChanged("$ROOT/${ext.id}", 0, null) }
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    @CallSuper
    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        val extId = getCurrentExtension()?.id ?: ""
        val cacheKey = query to extId
        Log.d("GladixAuto", "onGetSearchResult: query='$query' page=$page pageSize=$pageSize lastSearchQuery='$lastSearchQuery' cachedResults=${searchResults[cacheKey]?.size ?: "none"}")
        return scope.future {
            val effectiveQuery = lastSearchQuery.ifEmpty { query }
            val allTracks = searchResults[cacheKey]
                ?: run { runCatching { searchJobs[query]?.join() }.getOrNull(); searchResults[cacheKey] }
                ?: searchMutex.withLock {
                    searchResults[cacheKey] ?: performSearch(effectiveQuery).also {
                        searchResults[cacheKey] = it
                    }
                }
            val from = page * pageSize
            Log.d("GladixAuto", "onGetSearchResult: returning ${allTracks.drop(from).take(pageSize).size} items (total=${allTracks.size}) for query='$query'")
            LibraryResult.ofItemList(allTracks.drop(from).take(pageSize), null)
        }
    }

    // TIER 1 WAS UNDER-FILTERED — FIXED 2026-09-07. It applied only `it != UNIFIED_ID` to the STRING, so a
    // DISABLED extension reached through a cached browse node became the voice-search target and STAYED it
    // (lastBrowsedExtId persists). Unified was caught; disabled was not. This base body was weaker still:
    // aaEligible itself omitted isEnabled, so NO tier checked it. Both are closed — aaEligible now carries
    // isEnabled and tier 1 runs the resolved extension through it, matching the live override
    // (PlayerCallback.getCurrentExtension, the only subclass). This body is the declared default and must
    // not drift from it again.
    // The id tier 1 reads is still written by AndroidAutoCallback.onGetChildren from an UNFILTERED parse of
    // parentId — THAT GAP IS STILL OPEN, see the note there. This fix closes the consumer, not the source.
    //
    // ⚠️ THE FIX DID NOT MAKE THIS FIELD TRUSTWORTHY — DO NOT READ IT AS MAKING getCurrentExtension
    // CORRECT. aaEligible closed the DISABLED/UNIFIED axis. TWO OTHER AXES SURVIVE IT, and they are
    // DIFFERENT PROBLEMS — keep them apart, because a fix for one does nothing for the other:
    //   (i)  RACINESS — "WHICH CONCURRENT WRITE WON". lastBrowsedExtId is @Volatile and shared across ALL
    //        in-flight browse futures, so under concurrent onGetChildren calls it is simply whichever future
    //        wrote last: which extension wins is NONDETERMINISTIC, disabled or not. An earlier session went
    //        looking for a per-request discriminator at this boundary and checked parentId,
    //        browser.packageName, params, page/pageSize, call ordering and time-since-connect; its conclusion
    //        was that NO RELIABLE DISCRIMINATOR EXISTS at the onGetChildren boundary. Needs a different
    //        mechanism, not a stronger predicate.
    //        [2026-11-29] DECIDED NOT TO PURSUE: a templated Android Auto (car-app CarAppService, MEDIA category,
    //        MediaPlaybackTemplate), the one mechanism scoped for this and for the stale root screen (onGetLibraryRoot's
    //        proven-no-op note). The user's decision: two AA paths to maintain and unknown support in the phone's AA app
    //        outweigh the gains. What the scope found, kept so it need not be redone:
    //        - Google's guide says templated media still needs this MediaLibraryService (for older hosts and for
    //          recommendations), so it adds a second path and retires nothing here.
    //        - It would fix the stale root (a screen can invalidate() itself) and this field's races and staleness for
    //          searches made from a screen (each screen knows its extension). A voice request with no screen open still has
    //          to pick an extension.
    //        - car-app 1.7.0 (the version pinned then, decoded) already has MediaPlaybackTemplate (@ExperimentalCarApi,
    //          only setHeader; the host draws playback from the session), SectionedItemTemplate, TabTemplate and
    //          SearchTemplate. Its MediaPlaybackManager.registerMediaPlaybackToken takes a legacy MediaSessionCompat.Token,
    //          which nothing here produces under Media3 1.11.1: the first thing to check if this is ever reopened.
    //          [2026-12-22] Now pinned at 1.8.0 (sources read): MediaPlaybackTemplate and MediaPlaybackManager are no longer
    //          @ExperimentalCarApi, there is a MEDIA_TEMPLATES permission, and the token is still the legacy type.
    //        - Per the guide: the screen stack is at most five deep, which today's extension -> Library -> tab -> playlist
    //          -> songs already fills; publishing is allowed only to internal and closed testing tracks for now (all
    //          Gladix uses); the minimum Android Auto app version is not stated.
    //        - Rough size: 3-5 weeks, a 2-3 day spike (service, token, Now Playing, extension tiles) first.
    //        Reopen if Google requires templates for media, or the phone's AA app is confirmed to show them.
    //   (ii) STALENESS — "THE VALUE WAS NEVER UPDATED AT ALL". lastBrowsedExtId is written ONLY on an AA
    //        browse-into, and NEVER on a phone-side extension switch. So if the user changes extension on the
    //        phone while AA is connected, this field still names the one they last browsed in the car — a
    //        STALE-BUT-ENABLED id, which sails through aaEligible untouched. Not a race: nothing competed,
    //        the write simply never happened.
    //
    // Neither state crashes: the search runs and returns real results, just from the wrong extension. See
    // the frequency-drop trap recorded at onGetChildren's per-node dispatch — there is nothing to count.
    // ⚠⚠ `aaEligible` IS AA-SPECIFIC AND MUST NOT BE FACTORED OUT AS A SHARED "which extension"
    // PREDICATE. It vets lastBrowsedExtId, an untrusted id; a caller that reads `extensions.current`
    // DIRECTLY has a different question and can get a WRONG answer from this one. Worked example,
    // 2026-09-13: applying it in `SearchViewModel.resolve` was proposed and REJECTED, because search
    // history is written per-extension by SearchFragment.feedData's UNGATED
    // `music.getExtension(argId) ?: current.value!!` -> `saveInHistory`, so gating only the read would
    // aim the read and the write at different SharedPreferences files. Unified is a LEGITIMATE answer
    // there and an ineligible one here. Full reasoning at that symbol.
    protected open fun getCurrentExtension(): MusicExtension? {
        val aaEligible = { ext: MusicExtension ->
            ext.isEnabled && ext.id != UnifiedExtension.UNIFIED_ID
        }
        return lastBrowsedExtId
            ?.let { id -> extensionList.value.firstOrNull { it.id == id } }
            ?.takeIf(aaEligible)
            ?: extensionList.value.firstOrNull(aaEligible)
    }

    private suspend fun performSearch(query: String): List<MediaItem> {
        val ext = getCurrentExtension()
        if (ext == null) {
            Log.d("GladixAuto", "performSearch: no extension available for query='$query'")
            return emptyList()
        }
        Log.d("GladixAuto", "performSearch: query='$query' ext=${ext.id}")
        return searchTracks(ext, query).take(25).map { track ->
            val item = track.toItem(context, ext.id)
            val artist = item.mediaMetadata.artist
            item.buildUpon().setMediaMetadata(
                item.mediaMetadata.buildUpon()
                    .setArtist(if (artist.isNullOrEmpty()) ext.name else "$artist • ${ext.name}")
                    .build()
            ).build()
        }
    }

    // [2026-11-29] The track search itself, moved out of performSearch unchanged (its log lines included, none added) so
    // the voice "play X" path (playVoiceRequest) searches exactly as a car search does. Empty on no results, a timeout or
    // an error; an error is reported as before.
    private suspend fun searchTracks(ext: MusicExtension, query: String): List<Track> {
        return runCatching {
            withTimeout(10_000) {
                val client = ext.instance.value().getOrNull() as? SearchFeedClient
                    ?: run {
                        Log.d("GladixAuto", "performSearch: ${ext.id} has no SearchFeedClient")
                        return@withTimeout emptyList<Track>()
                    }
                Log.d("GladixAuto", "performSearch: calling loadSearchFeed query='$query' ext=${ext.id}")
                val feed = client.loadSearchFeed(query)
                val tab = feed.notSortTabs.firstOrNull { it.id.equals("TRACK", ignoreCase = true) }
                val pagedData = feed.getPagedData(tab).pagedData
                val (shelves, _) = pagedData.loadPage(null)
                val tracks = shelves.toTracks()
                Log.d("GladixAuto", "performSearch: ${tracks.size} results for query='$query' ext=${ext.id}")
                tracks
            }
        }.getOrElse {
            when (it) {
                is TimeoutCancellationException -> {
                    Log.d("GladixAuto", "performSearch: timeout for query='$query' ext=${ext.id}")
                    emptyList()
                }
                is CancellationException -> throw it
                else -> {
                    // Wrap for ATTRIBUTION only: this path calls loadSearchFeed directly (:555-564) rather
                    // than through ExtensionUtils.get, so without this the throwable reaches App.throwFlow
                    // unwrapped and throwing_extension_id records "none" for every AA search failure.
                    // Emitting the wrapped form does not change what this function returns, nor the AA tile
                    // text. Safe re CancellationException: toAppException rethrows it (AppException.kt:65),
                    // but both cancellation cases are already handled above.
                    browseThrowFlow.emit(it.toAppException(ext))
                    Log.d("GladixAuto", "performSearch: error for query='$query' ext=${ext.id}: ${it::class.simpleName}: ${it.message}")
                    emptyList()
                }
            }
        }
    }

    /**
     * [2026-11-29] VOICE "PLAY X" (VC-1), from onSetMediaItems. Gemini or Assistant asks via the legacy session's
     * onPlayFromSearch, which media3-session 1.11.1 turns into ONE MediaItem with DEFAULT_MEDIA_ID, no URI and
     * requestMetadata.searchQuery set, extras carried through (MediaSessionLegacyStub.onPlayFromSearch and
     * createMediaItemForMediaRequest). Before this the localConfiguration filter in queueFuture dropped it and the
     * empty list CLEARED the queue.
     * - WHICH EXTENSION: getCurrentExtension, the same rules as a car search (onSearch). So it shares their known gaps,
     *   recorded at that function: the last extension browsed in the car, which can be stale or a race.
     * - WHAT IT SEARCHES: [voiceQueries], the structured extras first (title, album, playlist or genre, plus the artist),
     *   then the spoken query as said, each tried until one has results. searchTracks, as a car search does.
     * - WHAT PLAYS: the first playable result, then the rest of that result page behind it (playable only, at most
     *   [VOICE_QUEUE_MAX]), with no context, as a declared list does. Shuffle follows a car tap: off syncs the flag off,
     *   on keeps the first result first and shuffles the rest (primeTapShuffle).
     * - EMPTY QUERY ("play music"): a queue on the player plays where it is, not re-set; with none, the saved queue is
     *   restored (onPlaybackResumption, as a resume from the car's play button).
     * - NO RESULTS, NO EXTENSION, OR A FAILED SEARCH: declined (a failed future), so whatever was playing carries on
     *   untouched. Nothing is said or shown in the car; a spoken "couldn't find that" would need an error on the
     *   session's playback state and is not built.
     *   DECIDED NOT TO BUILD, 2026-11-29 (the assistant's recommendation, approved by the user): an error set on the
     *   session's playback state risks the stuck-error-over-live-playback class fixed on Aug 11. Do not re-raise it as pending.
     */
    private suspend fun playVoiceRequest(
        session: MediaSession, controller: MediaSession.ControllerInfo, query: String, extras: Bundle?,
    ): MediaSession.MediaItemsWithStartPosition {
        val queries = voiceQueries(query, extras)
        if (queries.isEmpty()) {
            // [CORRECTED 2026-11-29] The empty-queue check and onPlaybackResumption now run in ONE Main block. They were
            // split (the check on Main, the call from this IO future), which missed the guard the car's own resume relies
            // on: PlayerCallback.onPlaybackResumption sets state.resumptionApplying SYNCHRONOUSLY, on the application
            // looper, so the cold-start applyRestoreIfCold (also Main) sees it and defers. Called from IO, the claim landed
            // on the wrong thread, and a restore could apply between the check and the claim: two queue sets, the May 25
            // race. Now nothing on Main can run between them, which is also what Media3's own gate
            // (getCurrentMediaItem() == null before calling it) gives the car's resume. userQueueSet is not claimed, as
            // onPlaybackResumption does not claim it (its note: the marker and the mediaItemCount gate coordinate instead).
            val resumption = withContext(Dispatchers.Main) {
                val player = session.player
                if (player.mediaItemCount == 0) return@withContext onPlaybackResumption(session, controller, true)
                // prepare() is a no-op unless the player is idle. Called without checking, because ShufflePlayer reports
                // READY for an idle player with items that is not set to play (ShufflePlayer.getPlaybackState).
                player.prepare()
                if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
                player.play()
                null
            } ?: throw UnsupportedOperationException(VOICE_HANDLED)
            return resumption.await(context)
        }
        val ext = getCurrentExtension() ?: throw UnsupportedOperationException(VOICE_HANDLED)
        val tracks = queries.firstNotNullOfOrNull { q ->
            searchTracks(ext, q).droppingUnplayable().takeIf { it.isNotEmpty() }
        } ?: throw UnsupportedOperationException(VOICE_HANDLED)
        userQueueSet.set(true)
        val shuffled = withContext(Dispatchers.Main) {
            val shuffle = session.player.shufflePlayer
            if (shuffle == null) reportNotShufflePlayer("auto_voice")
            val on = shuffle?.shuffleModeEnabled == true
            if (!on) shuffle?.syncShuffleFlag(false)
            on
        }
        val items = tracks.take(VOICE_QUEUE_MAX).map {
            MediaItemUtils.build(app, downloadFlow.value, MediaState.Unloaded(ext.id, it), null)
        }
        session.primeTapShuffle(shuffled)
        return super.onSetMediaItems(session, controller, items.toMutableList(), 0, C.TIME_UNSET).await(context)
    }

    // [2026-11-29] The searches a voice request tries, in order: the structured extras (what, plus the artist), then the
    // spoken query. Empty for "play music" with no extras.
    private fun voiceQueries(query: String, extras: Bundle?): List<String> {
        fun extra(key: String) = extras?.getString(key)?.trim()?.takeIf { it.isNotEmpty() }
        val what = listOf(
            MediaStore.EXTRA_MEDIA_TITLE, MediaStore.EXTRA_MEDIA_ALBUM,
            EXTRA_MEDIA_PLAYLIST, MediaStore.EXTRA_MEDIA_GENRE,
        ).firstNotNullOfOrNull { extra(it) }
        val structured = listOfNotNull(what, extra(MediaStore.EXTRA_MEDIA_ARTIST)).joinToString(" ").takeIf { it.isNotEmpty() }
        return listOfNotNull(structured, query.trim().takeIf { it.isNotEmpty() }).distinct()
    }

    /**
     * Tell the player that the queue it is about to be handed must honour shuffle.
     *
     * ⚠️ CALLED IMMEDIATELY BEFORE THE RETURN, NEVER AT THE TOP OF THE BRANCH.
     * The latch is consumed by the NEXT 3-arg setMediaItems, and the resolution work above each
     * return site is suspending network I/O — arming before it would let an unrelated queue set
     * (a cold-start restore landing mid-fetch) consume it instead. Same placement rule the shuffle
     * tile's notifyShuffleTileOriginal states.
     * ⚠️ Main thread for the player READ as well as the write: session.player is
     * app-thread-only from Media3 1.11.0.
     */
    private suspend fun MediaSession.primeTapShuffle(tapShuffled: Boolean) {
        if (!tapShuffled) return
        withContext(Dispatchers.Main) {
            val shuffled = player.shufflePlayer
            if (shuffled == null) reportNotShufflePlayer("auto_tap_prime")
            else shuffled.notifyTapRespectShuffle(true)
        }
    }

    /**
     * Non-fatal for a session player that is neither a ShufflePlayer nor wrapping one - a real bug,
     * the same class PlayerCallback.bugAsync reports for the custom commands. A sibling rather than
     * bugAsync itself: that one is private to the subclass, and its "custom command" label would
     * misfile these sites, none of which is a custom command. Suspending, because every caller is
     * already inside a withContext(Main). See Player.shufflePlayer.
     * ⚠️ FALLS BACK TO app.throwFlow RATHER THAN `throwableFlow?.`, so a report cannot vanish.
     * [throwableFlow] is null by default here and non-null only because PlayerCallback (the sole
     * subclass) overrides it with the very same app.throwFlow that PlayerService hands it. A future
     * subclass that forgot the override would otherwise drop every one of these with no trace.
     */
    protected suspend fun reportNotShufflePlayer(site: String) {
        (throwableFlow ?: app.throwFlow).emit(
            IllegalStateException("$site: player is not a ShufflePlayer")
        )
    }

    @CallSuper
    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        // [2026-11-29] A voice "play X" goes its own way (playVoiceRequest). futureCatching, not future: declining is a
        // FAILED future, which the legacy session ignores, leaving the player as it was (MediaSessionLegacyStub.handleMediaRequest,
        // media3-session 1.11.1: its onFailure arm is "Do nothing, the session is free to ignore these requests"). A throw
        // inside `future` would never complete it.
        val voice = mediaItems.singleOrNull()?.takeIf {
            it.mediaId == MediaItem.DEFAULT_MEDIA_ID && it.localConfiguration == null && it.requestMetadata.searchQuery != null
        }
        if (voice != null) return scope.futureCatching {
            playVoiceRequest(mediaSession, controller, voice.requestMetadata.searchQuery!!, voice.requestMetadata.extras)
        }
        return queueFuture(mediaSession, controller, mediaItems, startIndex, startPositionMs)
    }

    private fun queueFuture(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ) = scope.future {
        userQueueSet.set(true)
        val shuffleItem = mediaItems.singleOrNull()
            ?.takeIf { it.mediaId.startsWith("$SHUFFLE_PREFIX/") }
        if (shuffleItem != null) {
            val rest = shuffleItem.mediaId.substringAfter("$SHUFFLE_PREFIX/")
            val extId = rest.substringBefore("/")
            val id = rest.substringAfter("/")
            // [2026-12-06] A FEED PAGE'S SHUFFLE (folderShuffleItem): the page's declared list, as saved by saveDeclaredList and read
            // here the way a song tap reads it (the "A DECLARED LIST WINS" block), up to AA_DECLARED_QUEUE_CAP, unplayable dropped,
            // no context (a declared list is not a collection the app can re-fetch, as at that tap). An evicted list gives an
            // empty queue, as a tracksMap miss does below.
            if (id.startsWith(DECLARED_SHUFFLE)) {
                val stored = context.getFromCache<List<Track>>(
                    id.removePrefix(DECLARED_SHUFFLE), AUTO_LIST_FOLDER, durable = true, maxBytes = AUTO_LIST_MAX_BYTES
                ).orEmpty()
                val unshuffled = stored.droppingUnplayable().take(AA_DECLARED_QUEUE_CAP).map {
                    MediaItemUtils.build(app, downloadFlow.value, MediaState.Unloaded(extId, it), null)
                }
                // Same order of work as the album path below: record the unshuffled order on Main, then apply it shuffled.
                if (unshuffled.isNotEmpty()) withContext(Dispatchers.Main) {
                    val shuffled = mediaSession.player.shufflePlayer
                    if (shuffled == null) reportNotShufflePlayer("auto_shuffle_tile")
                    else shuffled.notifyShuffleTileOriginal(unshuffled)
                }
                return@future super.onSetMediaItems(
                    mediaSession, controller, unshuffled.shuffled().toMutableList(), 0, startPositionMs
                ).await(context)
            }
            val (item, tracks) = tracksMap[id]
                ?: return@future super.onSetMediaItems(
                    mediaSession, controller, mutableListOf(), 0, startPositionMs
                ).await(context)
            // Build the UNSHUFFLED album order, then shuffle the LIST. Record the unshuffled order so the
            // ensuing setMediaItems keeps it as `original` and flips the shuffle flag ON (parity with the phone
            // Shuffle button: a later toggle-OFF restores album order). The flag flip is changeQueue-free — the
            // queue is applied already shuffled, so nothing re-shuffles.
            // ⚠⚠ FILTERED BEFORE THE SHUFFLE AND BEFORE notifyShuffleTileOriginal,
            // SO BOTH ORDERS AGREE. This tile plays a WHOLE collection, so it is a list path like the
            // phone Shuffle button - see MediaItemUtils.droppingUnplayable. Filtering after the
            // shuffle would be equivalent, but filtering after `unshuffled` is recorded would not:
            // `original` is what a later toggle-OFF restores, and a dropped track must not reappear
            // in album order. No keepFirst - a shuffle tile has no tapped head.
            // [2026-11-13] Bounded: see BoundedLoadAll.
            // [2026-11-27] A FOLDER CARD (TracksOnTap.isFolderCard) takes a folder row's Shuffle instead: loadTracksOnTap with
            // GLADIX_SHUFFLE, sampled to AA_DECLARED_QUEUE_CAP while reading (QueueSampler, unplayable dropped), so a folder of tens
            // of thousands of songs is never loaded whole or built into one MediaItem each - the album path below reads up to
            // BoundedLoadAll.ITEM_CEILING (50,000) and builds them all. A missing extension gives an empty queue, as an empty
            // album does here; a load that fails throws out of this future, as the album path's loadAllBounded does. Real albums:
            // unchanged.
            val listTracks = if (item.isFolderCard()) {
                val sampler = QueueSampler(shuffle = true, cap = AA_DECLARED_QUEUE_CAP)
                extensionList.value.find { it.id == extId }?.let { extension ->
                    loadTracksOnTap(extension, item.id, item.title, item.extras, shuffle = true) { sampler.offer(it) }
                }
                sampler.result().tracks
            } else tracks.loadAllBounded().droppingUnplayable()
            val unshuffled = listTracks.map {
                MediaItemUtils.build(app, downloadFlow.value, MediaState.Unloaded(extId, it), item)
            }
            val shuffled = unshuffled.shuffled()
            // Player access MUST be on the application/main thread — this future runs on a background
            // dispatcher (see CoroutineUtils.future default). notifyShuffleTileOriginal only sets a field,
            // but it's consumed on the main thread when Media3 applies the returned queue, so hop to Main
            // for ordering/visibility (and parity with the syncShuffleFlag fix below).
            if (unshuffled.isNotEmpty()) withContext(Dispatchers.Main) {
                val shuffled = mediaSession.player.shufflePlayer
                if (shuffled == null) reportNotShufflePlayer("auto_shuffle_tile")
                else shuffled.notifyShuffleTileOriginal(unshuffled)
            }
            return@future super.onSetMediaItems(
                mediaSession, controller, shuffled.toMutableList(), 0, startPositionMs
            ).await(context)
        }

        // Single-track tap from a playlist/album: expand to full queue at correct position
        if (mediaItems.size == 1 && mediaItems[0].mediaId.startsWith("auto/")) {
            // ⚠⚠ THE SHUFFLE STATE IS READ ONCE, HERE, AND ACTED ON AT THE APPLY.
            // A car tap now follows the same rule as a phone tap: shuffle ON keeps the tapped track
            // first and shuffles the rest behind it, and the flag stays ON. Shuffle OFF behaves exactly
            // as this branch always has.
            // ⚠️ THE OFF CASE IS THE ORIGINAL CODE, UNMOVED. In-order tap (all
            // branches below build current+upcoming): sync the shuffle flag/icon OFF WITHOUT changeQueue.
            // Done here (not after the framework applies the returned queue) because the ensuing
            // setMediaItems doesn't touch the flag, so this survives — and `original` becomes the
            // in-order queue. Main-thread hop: this future runs on a background dispatcher, but
            // syncShuffleFlag mutates the ExoPlayer (setShuffleModeEnabled), which asserts main-thread
            // access — the build-999 "wrong thread" crash. Reading mediaSession.player is itself
            // main-thread-only from Media3 1.11.0, which is the second reason it is inside the hop.
            // ⚠️ THE ON CASE SYNCS NOTHING AND REORDERS NOTHING YET: it only
            // remembers, and each return site below primes the player immediately before handing the
            // queue back (primeTapShuffle) — the same "latch consumed by the next setMediaItems"
            // mechanism the shuffle tile above has used since July, for the same race-free reason.
            val tapShuffled = withContext(Dispatchers.Main) {
                val shuffle = mediaSession.player.shufflePlayer
                if (shuffle == null) reportNotShufflePlayer("auto_tap")
                val on = shuffle?.shuffleModeEnabled == true
                if (!on) shuffle?.syncShuffleFlag(false)
                on
            }
            val auto = parseAutoId(mediaItems[0].mediaId)
            // ⚠⚠ A DECLARED LIST WINS, AND IT IS WHAT MAKES A LIKED TRACK QUEUE
            // THE LIKED LIST IN THE CAR. The feed said "these tracks are one list"
            // (Feed.Buttons.customTrackList) and the browse pass cached it — see saveDeclaredList. A
            // library Tracks tab has no Album/Playlist context, so without this the item falls through to
            // the generic rebuild, gets a trackRadioPlaceholder and plays a radio: the car half of
            // GitHub issue #4. Checked BEFORE the context branches, matching the phone's precedence in
            // FeedClickListener (in practice the two are mutually exclusive: a declared key is stamped
            // only where there is no collection context).
            // ⚠️ EVERY MISS FALLS THROUGH TO TODAY'S BEHAVIOUR, BY DESIGN: no key
            // (an id written by an older build), an evicted or over-gate file, or a track that is no
            // longer in the stored list all leave this block without returning.
            val declaredKey = auto?.l
            val declaredExt = auto?.e
            if (declaredKey != null && declaredExt != null) {
                val stored = context.getFromCache<List<Track>>(
                    declaredKey, AUTO_LIST_FOLDER, durable = true, maxBytes = AUTO_LIST_MAX_BYTES
                )
                val tappedIndex = stored?.indexOfFirst { it.id == auto.t } ?: -1
                if (stored != null && tappedIndex >= 0) {
                    // Current+upcoming from the tapped track, capped — see AA_DECLARED_QUEUE_CAP.
                    // Context stays null: a declared list is not a collection the app can re-fetch, and a
                    // trackRadioPlaceholder here would label a real queue as a radio. Same as the phone's
                    // declared branch, which passes null too.
                    // Marked tracks dropped before the cap, head kept - see
                    // MediaItemUtils.droppingUnplayable for why the car keeps a marked head where the
                    // phone refuses one. The stored entries carry the verdict on purpose
                    // (saveDeclaredList's keepPlayable), so this costs no request.
                    val upcoming = stored.subList(tappedIndex, stored.size)
                        .droppingUnplayable(keepFirst = true)
                        .take(AA_DECLARED_QUEUE_CAP)
                        .map {
                            MediaItemUtils.build(
                                app, downloadFlow.value, MediaState.Unloaded(declaredExt, it), null
                            )
                        }
                    mediaSession.primeTapShuffle(tapShuffled)
                    return@future super.onSetMediaItems(
                        mediaSession, controller, upcoming.toMutableList(), 0, startPositionMs
                    ).await(context)
                }
            }
            val cached = auto?.let {
                context.getFromCache<Triple<Track, String, EchoMediaItem?>>(it.t, "auto", durable = true)
            }
            if (cached != null) {
                val (track, extId, con) = cached
                if (con.isReplayableContext()) {
                    val tracksEntry = tracksMap.values.find { (item, _) ->
                        item is EchoMediaItem.Lists && item.id == con.id
                    }
                    if (tracksEntry != null) {
                        val (item, pagedData) = tracksEntry
                        // [2026-11-27] A folder card: from the tapped song, AA_DECLARED_QUEUE_CAP at most, read page by page
                        // (TracksOnTap.folderUpcoming), never the whole folder. Real albums and playlists take the path below.
                        if (item.isFolderCard()) {
                            val upcomingItems = pagedData.folderUpcoming(track.id, AA_DECLARED_QUEUE_CAP).map {
                                MediaItemUtils.build(app, downloadFlow.value, MediaState.Unloaded(extId, it), item)
                            }
                            mediaSession.primeTapShuffle(tapShuffled)
                            return@future super.onSetMediaItems(
                                mediaSession, controller, upcomingItems.toMutableList(), 0, startPositionMs
                            ).await(context)
                        }
                        // [2026-11-13] Bounded: see BoundedLoadAll.
                        val allTracks = pagedData.loadAllBounded()
                        // A miss here means the context no longer contains the tapped track — it was
                        // removed from the playlist since it was played. Starting at the top is the
                        // defensible fallback for that, but it must not be SILENT: an identical silent
                        // fallback (this one and freshContextUpcoming's `?: 0`) hid a radio-routing bug for
                        // two months by making the wrong track look like a deliberate default. Radio can no
                        // longer reach here (isReplayableContext above), so a miss now genuinely means
                        // "removed since".
                        val rawIndex = allTracks.indexOfFirst { it.id == track.id }
                        if (rawIndex < 0) Log.w(
                            "GladixContext",
                            "tapped track not in freshly loaded context: ctx=${con.id} — starting at 0"
                        )
                        val tappedIndex = rawIndex.coerceAtLeast(0)
                        // P2 — current+upcoming: drop the tracks before the tapped one so it lands at
                        // index 0 (matches phone playItem + freshContextUpcoming) — no stranded-above,
                        // zero persisted index.
                        // Same filter as the declared branch - see MediaItemUtils.droppingUnplayable.
                        val upcomingItems = allTracks.subList(tappedIndex, allTracks.size)
                            .droppingUnplayable(keepFirst = true)
                            .map {
                                MediaItemUtils.build(
                                    app, downloadFlow.value, MediaState.Unloaded(extId, it), item
                                )
                            }
                        mediaSession.primeTapShuffle(tapShuffled)
                        return@future super.onSetMediaItems(
                            mediaSession, controller, upcomingItems.toMutableList(), 0, startPositionMs
                        ).await(context)
                    } else {
                        // Context not in the browse cache — a HISTORY tap (its context was never browsed)
                        // or an evicted album. Load it FRESH and play current+upcoming from the tapped
                        // track, so the cached STALE track is never replayed. Fixes the History-tap skip;
                        // empty result (context load failed) falls through to the stored-track path below.
                        // [CORRECTED 2026-11-08] An empty result no longer falls through: the stored-track path labelled
                        // the song with the context that just failed, so the radio after it handed that context back to
                        // the extension. The saved song now plays alone under trackRadioPlaceholder, the same fallback as
                        // a History tap (PlayerCallback.backfillQueue), and the failure shows no error.
                        val upcoming = freshContextUpcoming(extId, con, track.id, reportErrors = false)
                            .ifEmpty {
                                listOf(MediaItemUtils.build(
                                    app, downloadFlow.value, MediaState.Unloaded(extId, track),
                                    MediaItemUtils.trackRadioPlaceholder(track)
                                ))
                            }
                        mediaSession.primeTapShuffle(tapShuffled)
                        return@future super.onSetMediaItems(
                            mediaSession, controller, upcoming.toMutableList(), 0, startPositionMs
                        ).await(context)
                    }
                }
            } else if (auto?.e != null) {
                // #4 — durable cache missed, but the mediaId is self-describing: rebuild a thin context
                // and re-resolve FRESH (loadAlbum/listTracks → valid tokens), exactly like a History tap.
                // Full current+upcoming recovery, extension-agnostic. If the context can't be rebuilt or
                // the load returns nothing, fall through to the generic branch's thin-keep (#3).
                val thinContext = auto.toThinContext()
                if (thinContext != null) {
                    // [2026-11-08] Empty: the tapped song alone under trackRadioPlaceholder, never the thin context that
                    // just failed, and no error shown (see the cached branch above).
                    val upcoming = freshContextUpcoming(auto.e, thinContext, auto.t, reportErrors = false)
                        .ifEmpty {
                            val thinTrack = mediaItems[0].toThinTrack(auto.t)
                            listOf(MediaItemUtils.build(
                                app, downloadFlow.value, MediaState.Unloaded(auto.e, thinTrack),
                                MediaItemUtils.trackRadioPlaceholder(thinTrack)
                            ))
                        }
                    mediaSession.primeTapShuffle(tapShuffled)
                    return@future super.onSetMediaItems(
                        mediaSession, controller, upcoming.toMutableList(), 0, startPositionMs
                    ).await(context)
                }
            }
        }

        // Generic rebuild. On a durable-cache HIT, rebuild from the full cached Triple (best: real
        // streamables/tokens). On a MISS, #3 keeps the item as a thin track (never silently drop) when
        // the mediaId carries an extId; only a legacy "auto/<id>" with no recoverable extId is dropped,
        // and #2 messages the user rather than silently shrinking the queue.
        var dropped = 0
        val new = mediaItems.mapNotNull {
            if (it.mediaId.startsWith("auto/")) {
                val auto = parseAutoId(it.mediaId)
                if (auto == null) { dropped++; return@mapNotNull null }
                val cached =
                    context.getFromCache<Triple<Track, String, EchoMediaItem?>>(auto.t, "auto", durable = true)
                when {
                    cached != null -> {
                        val (track, extId, con) = cached
                        // No context (bare-track / Radio-History seed): stamp a display-only "<track>
                        // Radio" label. Marked LABEL_ONLY_RADIO, so PlayerRadio still generates off a null
                        // context — radio generation is unchanged, this is only the label.
                        val seedContext = con ?: MediaItemUtils.trackRadioPlaceholder(track)
                        MediaItemUtils.build(
                            app, downloadFlow.value, MediaState.Unloaded(extId, track), seedContext
                        )
                    }

                    auto.e != null -> {
                        // #3 thin-keep: never silently drop. Rebuild a display track from the mediaId +
                        // the metadata AA round-trips; it loads on play where loadTrack works by id and
                        // error-skips visibly (e.g. Deezer, token-less) instead of vanishing.
                        val thinTrack = it.toThinTrack(auto.t)
                        val seedContext =
                            auto.toThinContext() ?: MediaItemUtils.trackRadioPlaceholder(thinTrack)
                        MediaItemUtils.build(
                            app, downloadFlow.value, MediaState.Unloaded(auto.e, thinTrack), seedContext
                        )
                    }

                    else -> {
                        // Legacy "auto/<id>" with no recoverable extId — genuinely unresolvable.
                        dropped++
                        null
                    }
                }
            } else it
        }
        if (dropped > 0) scope.launch {
            app.messageFlow.emit(Message(context.getString(R.string.some_tracks_couldnt_be_restored)))
        }
        // Enforce super's invariant: the base onAddMediaItems throws UnsupportedOperationException on any
        // item with localConfiguration == null (Media3 1.10.1). The auto/ items above are built with a URI
        // (localConfiguration set) and non-auto items that already carry a URI pass through; only genuinely
        // unresolvable ones — an AA voice "play X" query or a bare mediaId with no URI — are filtered out.
        // Silent by design (a phone snackbar wouldn't show in the car). An empty result hits super's safe
        // empty path (same as the shuffle branch above), clearing the queue rather than re-prepping a fine
        // track. Resolving the query to real results (+ a spoken "couldn't find that" on none) is a separate
        // feature, not this crash guard.
        // [CORRECTED 2026-11-29] A voice "play X" no longer reaches here: onSetMediaItems sends it to playVoiceRequest first.
        // The spoken "couldn't find that" is still not built.
        val playable = new.filter { it.localConfiguration != null }
        // Dropping items can leave startIndex past the end → IllegalSeekPositionException when Media3 applies
        // it. Clamp to the filtered list (0 when empty).
        val safeIndex = startIndex.coerceIn(0, (playable.size - 1).coerceAtLeast(0))
        val future = super.onSetMediaItems(
            mediaSession, controller, playable.toMutableList(), safeIndex, startPositionMs
        )
        future.await(context)
    }

    companion object {
        private const val ROOT = "root"
        private const val LIBRARY = "library"
        private const val PLAYLISTS = "playlists"
        private const val HOME = "home"
        private const val SEARCH = "search"
        private const val FEED = "feed"
        private const val SHELF = "shelf"
        private const val LIST = "list"

        private const val USER = "user"
        private const val ALBUM = "album"
        private const val PLAYLIST = "playlist"
        private const val RADIO = "radio"
        private const val HISTORY = "history"
        private const val LIKED = "liked"

        private const val SHUFFLE_PREFIX = "auto-shuffle"

        private const val MAX_MAP_SIZE = 500

        // ── Declared track lists (Feed.Buttons.customTrackList) ───────────────────────────
        // ⚠⚠ THIS IS THE LIST THE BROWSE LAYER USED TO THROW AWAY.
        // Feed<Shelf>.toMediaItems kept only `getPagedData(tab).pagedData` and dropped the Buttons
        // beside it, so Android Auto never learned that a library's Tracks tab IS a collection —
        // which is why a liked-track tap radioed while the phone (after issue #4) queues the list.
        // ⚠️ THE FILE IS THE CARRIER, NOT THIS MAP. A tap arrives as a fresh
        // onSetMediaItems, possibly in a later process, so the list is written to the same durable
        // 50 MB-LRU cache the per-track "auto" Triples use and read back by key at tap time. This
        // map only records WHICH keys have a list, so a mediaId does not advertise one that was
        // never written; it holds no tracks and so adds nothing to the Car/AA heap.
        // ⚠️ ITS OWN FOLDER, DELIBERATELY. The LRU is per folder and evicts
        // oldest-first on every save, so putting multi-MB lists next to the small per-track Triples
        // would let one list write evict thousands of them — and a missing Triple silently drops a
        // queue item (the #1 note at Track.toItem).
        private const val AUTO_LIST_FOLDER = "autolist"

        // Same figure, same reason, as FeedClickListener.DECLARED_QUEUE_CAP on the phone: it matches
        // ResumptionUtils' persisted-upcoming cap, so a queue cannot outlive its own restore. Keep the
        // three in step.
        // [2026-11-12] A 2,000-item queue on Android Auto is proven on device by the 1147 liked-list test (2026-10-25), not by
        // any note from Aug 11 (user record). The phone's load-on-tap folders queue the same 2,000 (TracksOnTap.QueueSampler).
        private const val AA_DECLARED_QUEUE_CAP = 2000
        // [2026-11-29] playVoiceRequest: the most search results it queues (one result page is usually far fewer), and the
        // message of the failed future that declines a request, which the legacy session ignores.
        private const val VOICE_QUEUE_MAX = 50
        private const val VOICE_HANDLED = "voice request left the player as it was"

        // MediaStore.EXTRA_MEDIA_PLAYLIST's value (android-37.0 android.jar). The constant is deprecated but voice
        // requests can still send the key, so voiceQueries keeps reading it by value.
        private const val EXTRA_MEDIA_PLAYLIST = "android.intent.extra.playlist"

        // ⚠⚠ SAME FIGURE AS ResumptionUtils.QUEUE_FILE_MAX_BYTES, AND THE SAME
        // ARITHMETIC BEHIND IT. The note at that constant measures a SLIM entry at ~0.74-1.2 KB, so
        // a full 2000-entry slim list tops out at ~2.4 MB — this leaves ~1.7x headroom, and the
        // read is a decodeFromStream, never a whole-file String.
        // ⚠️ IT IS A GATE ON A FILE WE CONTROL THE SIZE OF, WHICH IS WHY IT CAN
        // BE THIS TIGHT. The first version of this stored FULL tracks and gated at 8 MB: fat entries
        // are tens of KB (the same constant's note measures a fat History row at ~38 KB), so a large
        // library produced a file over ANY sane gate and the tap silently fell back to radio — the
        // failure mode being guarded against here, caused by the thing being guarded. Slim first,
        // gate second.
        private const val AUTO_LIST_MAX_BYTES = 4L * 1024 * 1024

        private val declaredListKeys = boundedMap<String, Boolean>()

        // Id-sequence fingerprint of what was last written under each key, so re-browsing a tab
        // (back and forward, or paging) does not rewrite an identical multi-MB file. Order-sensitive
        // on purpose: a re-sorted list IS a different queue.
        private val declaredListSigs = boundedMap<String, Int>()

        /**
         * Cache a feed's declared track list for a tap to queue from. Called wherever a feed's
         * Buttons are in hand; an absent or empty list REMOVES the key, so a tab that stops
         * declaring one stops stamping ids with it rather than pointing at a stale file.
         *
         * ⚠⚠ SLIM ENTRIES, FOR THE REASON THE QUEUE FILE IS SLIM. Full Tracks
         * carry streamables/extras/description and run to tens of KB each (ResumptionUtils'
         * QUEUE_FILE_MAX_BYTES note), which at 2000 entries is a file no gate can admit and a read
         * no heap should take — the 1008/1013 OOM shape exactly. toSlimKeepingRoutingKeys is the
         * queue's own rule (queueSlim is a thin alias on it), reused rather than restated, and it keeps
         * the Unified routing key and FALLBACK_ID that the plain slim drops.
         * ⚠⚠ BUT keepPlayable = true HERE, UNLIKE THE QUEUE AND HISTORY, AND
         * IT IS A RELAY-LOAD DECISION. These entries keep Track.isPlayable, so a liked track the
         * extension already marked unplayable throws out of StreamableLoader.loadServer on tap with
         * NO network at all. Without it the car re-resolves every dead track in full first - the whole
         * createStreamableForQuality ladder, up to ~22 Deezer calls each - and a pulled album is a run
         * of ADJACENT dead likes, so one drive can spend hundreds of refused requests against a daily
         * account ceiling. [CORRECTED 2026-11-07] That daily ceiling is unverified (no source, never measured); the relay is a
         * third-party service with unknown limits, which still makes the saved requests worth having.
         * The usual objection does not apply because THIS FILE IS REGENERATED from a
         * fresh availability pass on every browse, and isPlayable is in the signature below, so a
         * verdict cannot go stale here the way it could in the queue file. Full argument at
         * toSlimKeepingRoutingKeys' keepPlayable.
         * ⚠️ THE TAP RE-RESOLVES, SO NOTHING SLIM-DROPPED IS NEEDED: the items are
         * built as MediaState.Unloaded and loadTrack repopulates streamables by id, which is the
         * same contract a restored queue runs on every cold start (see Track.toSlim).
         * ⚠️ OFF THE MAIN THREAD, CONFIRMED AT THE ENTRY POINT: every caller
         * reaches here from onGetChildren, which is scope.futureCatching { } — CoroutineUtils'
         * default context is Dispatchers.IO.
         */
        private fun saveDeclaredList(context: Context, key: String, tracks: List<Track>?) {
            val capped = tracks?.takeIf { it.isNotEmpty() }?.take(AA_DECLARED_QUEUE_CAP)
            if (capped == null) {
                declaredListKeys.remove(key)
                declaredListSigs.remove(key)
                return
            }
            declaredListKeys[key] = true
            // ⚠️ isPlayable IS IN THE SIGNATURE, NOT JUST THE ID LIST, and it
            // has to be now that the entries carry the verdict: a list whose ids are unchanged but
            // whose availability MOVED (a track pulled, or restored) must rewrite the file. Keying on
            // ids alone would serve a stale verdict until the list itself changed - which for a liked
            // list is rarely. Playable's hashCode is stable within a process, which is all this map
            // ever is: it is in-memory and cleared with the other browse caches.
            val signature = capped.map { it.id to it.isPlayable }.hashCode()
            if (declaredListSigs[key] == signature) return
            context.saveToCache(
                key, capped.map { it.toSlimKeepingRoutingKeys(keepPlayable = true) },
                AUTO_LIST_FOLDER, durable = true
            )
            declaredListSigs[key] = signature
        }

        private fun <K, V> boundedMap(): MutableMap<K, V> =
            Collections.synchronizedMap(object : LinkedHashMap<K, V>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > MAX_MAP_SIZE
            })

        private val cacheMutex = Mutex()

        /**
         * [2026-12-05] AA-NODE (approved, for slow extension views in AA): one line per browse node opened under cacheMutex.
         * - waitMs: time waiting for cacheMutex (another node, or a clearCaches, holding it).
         * - callMs: everything else the node did except song rows: mostly the extension's own calls (loadLibraryFeed,
         *   getPagedData, loadPage) and folder rows, which are cheap.
         * - rowsMs: time inside Track.toItem, chiefly its per-row saveToCache into the "auto" folder.
         * - cache: hit = this exact paged list already served this page this session (pagesServed), so no extension page call;
         *   miss = it had not; none = the node reads no in-memory cache. A hit can still have called the extension before
         *   reaching the list: HOME, LIBRARY, SEARCH, PLAYLISTS, LIKED and USER call their load function on every open.
         * How to read: callMs above ~1000 on an OpenGonic node and under ~300 on Deezer's = the extension's own time (the
         * fix is caching above it); waitMs above the node's own callMs = cacheMutex queueing; rowsMs above ~200 on a 150-row
         * list = the per-row cache write.
         * rowNanos also counts the rare Track.toItem outside cacheMutex (the "recent" node, voice search) if one lands
         * during a node; it is not reset by those.
         */
        @Volatile private var nodeCache = "none"
        private val rowNanos = AtomicLong(0)
        private val pagesServed = boundedMap<Pair<String, Int>, Any>()

        private fun logNode(
            type: String, extId: String, page: Int, requested: Long, start: Long,
            result: LibraryResult<ImmutableList<MediaItem>>?,
        ) {
            val now = System.nanoTime()
            val rows = rowNanos.get()
            val count = when {
                result == null -> "timeout"
                result.value == null -> "error"
                else -> result.value!!.size.toString()
            }
            Log.d(
                "GladixAuto",
                "AA-NODE type=$type ext=$extId page=$page waitMs=${(start - requested) / 1_000_000} " +
                    "callMs=${(now - start - rows) / 1_000_000} rowsMs=${rows / 1_000_000} rows=$count cache=$nodeCache"
            )
        }

        private fun clearCaches() {
            // [2026-12-05] Approved: shows how often the in-memory browse caches are wiped (one onGetLibraryRoot from AA each).
            Log.d("GladixAuto", "AA-CLEAR in-memory browse caches cleared")
            pagesServed.clear()
            itemMap.clear()
            listsMap.clear()
            shelvesMap.clear()
            feedMap.clear()
            tracksMap.clear()
            continuations.clear()
            extensionIconCache.clear()
            declaredListKeys.clear()
            declaredListSigs.clear()
        }

        /**
         * [2026-11-29] WHETHER AN EXTENSION HAS A LIKED LIST, for the extension-level Liked songs node: a Library tab marked
         * GLADIX_LIKED, or a tab carrying GLADIX_LIKED_SHELF whose shelf is on that tab's first page (MediaItemUtils).
         * [CORRECTED 2026-11-29] It was checked when an extension's node was listed, under cacheMutex and so one extension
         * after another, each bounded at 1.5 s, which could hold back every list at connect. Now (the user's request, since
         * AA connect timing is sensitive: the Jul 26 first-song work, the May search timeout):
         * - The node is shown at once from the LAST ANSWER, kept per extension across sessions on disk ([LIKED_FOLDER]) and
         *   in memory. An extension never checked shows no node until its first check has answered.
         * - Every enabled extension is checked IN PARALLEL in the background when AA builds the root (refreshLikedNodes),
         *   outside cacheMutex, each bounded by [LIKED_PROBE_MS]. A failed or slow check keeps the last answer.
         * - A changed answer is saved, and the extension's node is notified (notifyChildrenChanged). Whether AA re-reads it
         *   then is not measured: onGetLibraryRoot's proven-no-op note found nothing subscribed to ROOT, and an extension
         *   node may be the same. If not, the change shows from the next connect.
         * THE LOAD: loadLibraryFeed for the tab list (Deezer's builds its tabs without loading any, read from
         * DeezerLibraryClient.loadLibraryFeed); for a shelf marker, also that tab's first page, to hide a node whose shelf is
         * not there rather than show it empty (the user's request). Background only, never on a list the car is waiting for.
         */
        private const val LIKED_FOLDER = "auto_liked"
        private const val LIKED_PROBE_MS = 10_000L
        private val likedShown = ConcurrentHashMap<String, Boolean>()

        private fun Context.likedNodeShown(extId: String): Boolean =
            likedShown[extId] ?: (getFromCache<Boolean>(extId, LIKED_FOLDER, durable = true) ?: false)
                .also { likedShown[extId] = it }

        // [2026-11-29] True, and the start time saved, when this extension's last check started more than
        // LIKED_CHECK_INTERVAL_MS ago or never. Wall-clock, so it holds across process restarts; a clock set backwards
        // counts as due rather than blocking checks. Long values (0L) keep their own cache folder, see saveToCache's folder trap.
        private const val LIKED_CHECK_INTERVAL_MS = 30 * 60 * 1000L
        private const val LIKED_CHECKED_FOLDER = "auto_liked_checked"
        private fun Context.likedCheckDue(extId: String): Boolean {
            val now = System.currentTimeMillis()
            val last = getFromCache<Long>(extId, LIKED_CHECKED_FOLDER, durable = true)
            if (last != null && now - last in 0L until LIKED_CHECK_INTERVAL_MS) return false
            saveToCache(extId, now, LIKED_CHECKED_FOLDER, durable = true)
            return true
        }

        private fun Context.saveLikedNodeShown(extId: String, shown: Boolean) {
            likedShown[extId] = shown
            saveToCache(extId, shown, LIKED_FOLDER, durable = true)
        }

        // Null when the check could not answer (no library, a timeout, an error): the last answer stands.
        private suspend fun Extension<*>.probeLikedList(): Boolean? = try {
            withTimeout(LIKED_PROBE_MS) {
                val client = instance.value().getOrNull() as? LibraryFeedClient ?: return@withTimeout null
                val feed = client.loadLibraryFeed()
                val tabs = feed.notSortTabs
                if (tabs.any { it.isLikedList }) return@withTimeout true
                val shelfTab = tabs.firstOrNull { it.likedShelfId != null } ?: return@withTimeout false
                val (shelves, _) = feed.getPagedData(shelfTab).pagedData.loadPage(null)
                shelves.any { it.id == shelfTab.likedShelfId }
            }
        } catch (e: TimeoutCancellationException) {
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }

        private fun shuffleItem(id: String, extId: String, context: Context) = MediaItem.Builder()
            .setMediaId("$SHUFFLE_PREFIX/$extId/$id")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .setTitle(context.getString(R.string.shuffle))
                    .setArtworkUri(context.resources.getUri(R.drawable.ic_shuffle))
                    .build()
            ).build()

        // [2026-12-06] The id part of a feed page's Shuffle row: this prefix and the page's declared-list key (queueFuture reads
        // the list by it). tracksMap keys are hashCode strings, so they never start with it.
        private const val DECLARED_SHUFFLE = "list:"

        /** [2026-12-06] A FEED page's Shuffle row: shuffleItem's look, playing the page's declared list (see queueFuture). */
        private fun folderShuffleItem(listKey: String, extId: String, context: Context) =
            shuffleItem("$DECLARED_SHUFFLE$listKey", extId, context)

        private fun Resources.getUri(int: Int): Uri {
            val scheme = ContentResolver.SCHEME_ANDROID_RESOURCE
            val pkg = getResourcePackageName(int)
            val type = getResourceTypeName(int)
            val name = getResourceEntryName(int)
            val uri = "$scheme://$pkg/$type/$name"
            return uri.toUri()
        }

        private fun ImageHolder.toUri(context: Context) = when (this) {
            is ImageHolder.ResourceUriImageHolder -> uri.toUri()
            is ImageHolder.NetworkRequestImageHolder -> request.url.toUri()
            is ImageHolder.ResourceIdImageHolder -> context.resources.getUri(resId)
            is ImageHolder.HexColorImageHolder -> "".toUri()
        }

        private suspend fun ImageHolder.loadBitmapBytes(context: Context, maxPx: Int): ByteArray? =
            withContext(Dispatchers.IO) {
                runCatching {
                    val src: Bitmap = when (this@loadBitmapBytes) {
                        is ImageHolder.ResourceIdImageHolder ->
                            BitmapFactory.decodeResource(context.resources, resId)
                        is ImageHolder.NetworkRequestImageHolder ->
                            (java.net.URL(request.url).openConnection() as java.net.HttpURLConnection)
                                .apply { connectTimeout = 3000; readTimeout = 3000 }
                                .inputStream.use { BitmapFactory.decodeStream(it) }
                        is ImageHolder.ResourceUriImageHolder ->
                            context.contentResolver.openInputStream(uri.toUri())
                                ?.use { BitmapFactory.decodeStream(it) }
                        is ImageHolder.HexColorImageHolder -> null
                    } ?: return@runCatching null
                    val scale = minOf(1f, maxPx.toFloat() / maxOf(src.width, src.height))
                    val scaled = if (scale < 1f) {
                        src.scale(
                            (src.width * scale).toInt().coerceAtLeast(1),
                            (src.height * scale).toInt().coerceAtLeast(1)
                        ).also { src.recycle() }
                    } else src
                    ByteArrayOutputStream().use { out ->
                        scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
                        scaled.recycle()
                        out.toByteArray()
                    }
                }.getOrNull()
            }

        private suspend fun getTabIconBytes(context: Context, resId: Int): ByteArray? =
            withContext(Dispatchers.IO) {
                runCatching {
                    val size = 96
                    val padding = 8
                    val bitmap = createBitmap(size, size)
                    val canvas = Canvas(bitmap)
                    val drawable = AppCompatResources.getDrawable(context, resId) ?: return@runCatching null
                    drawable.setBounds(padding, padding, size - padding, size - padding)
                    drawable.draw(canvas)
                    ByteArrayOutputStream().use { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                        bitmap.recycle()
                        out.toByteArray()
                    }
                }.getOrNull()
            }

        private fun browsableItem(
            id: String,
            title: String,
            subtitle: String? = null,
            browsable: Boolean = true,
            artWorkUri: Uri? = null,
            artworkData: ByteArray? = null,
            type: Int = MediaMetadata.MEDIA_TYPE_MIXED
        ) = MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setIsPlayable(false)
                    .setIsBrowsable(browsable)
                    .setMediaType(type)
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .apply {
                        if (artworkData != null)
                            setArtworkData(artworkData, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                        else
                            setArtworkUri(artWorkUri)
                    }
                    .build()
            )
            .build()

        private fun Track.toItem(
            context: Context, extensionId: String, con: EchoMediaItem? = null,
            listKey: String? = null
        ): MediaItem {
            // #1 durable = true → filesDir, so an OS cacheDir wipe can't evict it. #3/#4 encodeAutoId →
            // self-describing mediaId carrying extId + context for cache-miss re-resolution. listKey →
            // the declared-list key, when the feed this item came from declared one (see AutoId.l).
            // [2026-11-27] DECIDED: THIS SAVE STAYS A FULL SONG, NOT queueSlim. Considered while capping folder cards (TracksOnTap
            // .folderUpcoming) and declined by the user, not parked. Why: the "auto" folder is size-bounded like every cache folder
            // (CacheUtils.saveToCache drops the oldest files past CACHE_FOLDER_SIZE, 50 MB), and the tap paths in onSetMediaItems read
            // these entries back as the song to play (the cached Triple), so slimming them trades AA reliability for disk the cap
            // already bounds. The auto cache was kept out of scope for that reason on Nov 20 (the user's record, citing the Jul 7-8
            // and Oct 24-26 AA work). Declared lists, which are lists, are saved slim instead (saveDeclaredList). Reopen only on a
            // measured problem with this folder, not on the size of one entry.
            val rowStart = System.nanoTime()
            context.saveToCache(id, Triple(this, extensionId, con), "auto", durable = true)
            return MediaItem.Builder()
                .setMediaId(encodeAutoId(id, extensionId, con, listKey))
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setIsPlayable(true)
                        .setIsBrowsable(false)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                        .setTitle(title)
                        // [2026-12-26] A podcast episode names its show (PodcastShow).
                        .setArtist(rowLine)
                        .setAlbumTitle(album?.title)
                        // [2026-11-29] DECIDED (the user's decision): no placeholder for a song with no cover in browse lists; AA
                        // draws its own default. Unlike the session artwork (MediaItemUtils.toMetaData, art_music_session), a browse
                        // row cannot use an android.resource:// URI, which AA does not resolve (May 25), so it would go as bytes on
                        // every such row, a Binder-size risk on lists already capped at 150 rows (getTracks).
                        // [CORRECTED 2026-12-05] Rows CAN show an android.resource:// address: checked in the DHU, shuffleItem's
                        // by-name address for ic_shuffle (a vector, fixed colours) draws in browse rows. The May 25 finding (907ef825,
                        // with the May 27 follow-up 88ef9545) holds for the tab pills, which still go as bytes (getTabIconBytes,
                        // loadBitmapBytes). So a song with no cover now gets art_music_session (the Nov 29 light note on a dark tile,
                        // fixed colours) by the same by-name address: a short string per row, the same for every row, no bytes.
                        // Media3 never loads a browse row's address itself (MediaLibraryServiceLegacyStub.java:506-516, media3 1.11.1,
                        // decodes artworkData only); the car fetches it. The AA queue screen is not covered: its rows come from the
                        // session (MediaItemUtils.toMetaData). If this tile ever draws tinted or wrong, the fallback order is a PNG copy
                        // at the same kind of address, then a content:// provider.
                        .setArtworkUri(cover?.toUri(context) ?: context.resources.getUri(R.drawable.art_music_session))
                        .build()
                ).build().also { rowNanos.addAndGet(System.nanoTime() - rowStart) } // AA-NODE rowsMs (logNode)
        }

        private suspend fun Extension<*>.toMediaItem(context: Context): MediaItem {
            // ⚠️ PARKED WORK — THIS LINE FORCE-INSTANTIATES EVERY ENABLED EXTENSION, PERMANENTLY.
            // Verified at HEAD 2026-09-07. The project record cites this as AndroidAutoCallback:922; it is
            // this statement in Extension.toMediaItem. NAVIGATE BY THE SYMBOL — a replacement line number is
            // not recorded here on purpose: the first version of this note gave one and it was stale by the
            // end of the same edit, which is the drift the house rule exists to stop.
            //
            // The ROOT branch of onGetChildren does `enabled.map { it.toMediaItem(context) }`, so opening the
            // AA browse root runs instance.value() for EVERY enabled non-Unified extension — purely to set a
            // browsable/playable flag on a tile. Injectable.data is `lazy { runCatching { getter() } }`
            // (common/…/helpers/Injectable.kt) with NO release and NO WeakReference, so the resulting object
            // graphs are PINNED FOR THE PROCESS LIFETIME: one AA browse permanently retains Spotify + Tidal +
            // SoundCloud + Deezer at once. Belongs with the Car/AA heap work (the per-item payload note at
            // MediaItemUtils.toMetaData is its sibling), not with any browse-routing fix.
            // ⚠️ THE TIMING IS LOAD-BEARING ELSEWHERE: because this fires at ROOT BUILD for ENABLED
            // extensions only, browsing a stale tile costs no instantiation that has not already happened,
            // and a DISABLED extension is never instantiated here at all. That is what closes the memory
            // argument against the browse-filter fix in onGetChildren's per-node dispatch note. If this
            // line ever moves to a lazier trigger, THAT NOTE'S CONCLUSION CHANGES TOO — revisit both.
            //
            // CHEAPEST LEVER ON RECORD: read `instance.data.isInitialized()` instead — a Lazy state read that
            // instantiates nothing.
            // ⚠️ BUT IT IS NOT A DROP-IN, AND THE ONE-LINE FORM OF THIS ADVICE HIDES THAT. The two express
            // different things: `success` means "this extension LOADS", isInitialized() means "this extension
            // is ALREADY LOADED". A never-instantiated extension would report false and its tile would be
            // marked unbrowsable, which breaks browsing into any extension on a fresh connect — the exact
            // opposite of the intent. Taking the lever means DECIDING WHAT THE FLAG SHOULD SAY when load
            // state is unknown; the defensible answer is optimistic (mark it browsable, discover failure on
            // tap, where an error is already handled) but that is a behaviour change and needs its own pass.
            val success = instance.value().isSuccess
            val artworkData = if (extensionIconCache.containsKey(id)) {
                extensionIconCache[id]
            } else {
                val localResId = extensionIconResId[id]
                val bytes = if (localResId != null)
                    getTabIconBytes(context, localResId)
                else
                    metadata.icon?.loadBitmapBytes(context, 96)
                bytes.also { extensionIconCache[id] = it }
            }
            return browsableItem(
                "$ROOT/$id", name, context.getString(R.string.extension),
                success, artworkData = artworkData
            )
        }

        @OptIn(UnstableApi::class)
        val notSupported =
            LibraryResult.ofError<ImmutableList<MediaItem>>(SessionError.ERROR_NOT_SUPPORTED)

        @OptIn(UnstableApi::class)

        suspend inline fun <reified C> Extension<*>.getList(
            context: Context,
            throwableFlow: MutableSharedFlow<Throwable>? = null,
            block: C.() -> List<MediaItem>
        ): LibraryResult<ImmutableList<MediaItem>> = runCatching {
            val client = instance.value().getOrThrow() as? C ?: return@runCatching notSupported
            LibraryResult.ofItemList(
                client.block(),
                MediaLibraryService.LibraryParams.Builder()
                    .setOffline(client is OfflineExtension)
                    .build()
            )
        }.getOrElse {
            if (it is CancellationException) throw it
            // Wrap for ATTRIBUTION only: client.block() (:952) is a direct extension call, not routed
            // through ExtensionUtils.get, so unwrapped throwables make throwing_extension_id read "none"
            // for the whole AA browse path. Deliberately wraps ONLY the emit — the SessionError below
            // still reads the RAW `it.message`, so the AA tile text is byte-identical to before (the
            // wrapped form would differ for NotSupported/Other; that's a separate cosmetic call, not
            // this change). Safe re CancellationException: rethrown on the line above, before
            // toAppException's own rethrow (AppException.kt:65) could fire.
            throwableFlow?.emit(it.toAppException(this))
            it.printStackTrace()
            LibraryResult.ofError(
                SessionError(SessionError.ERROR_IO, it.message ?: context.getString(R.string.auto_error_loading))
            )
        }


        private val extensionIconResId = mapOf(
            "deezer" to R.drawable.ic_aa_deezer,
            "spotify" to R.drawable.ic_aa_spotify,
            "Youtube_music" to R.drawable.ic_aa_youtube_music,
            "GoogleDrive_extension" to R.drawable.ic_aa_google_drive,
            "jellyfin" to R.drawable.ic_aa_jellyfin,
            "saavn_music" to R.drawable.ic_aa_saavn,
            "Groove_music" to R.drawable.ic_aa_groove
        )
        private val extensionIconCache = boundedMap<String, ByteArray?>()
        private val itemMap = boundedMap<String, EchoMediaItem>()
        private fun EchoMediaItem.toMediaItem(
            context: Context, extId: String, listKey: String? = null
        ): MediaItem = when (this) {
            is Track -> toItem(context, extId, listKey = listKey)
            else -> {
                val id = hashCode().toString()
                itemMap[id] = this
                val (page, type) = when (this) {
                    is Artist -> USER to MediaMetadata.MEDIA_TYPE_MIXED
                    is Radio -> RADIO to MediaMetadata.MEDIA_TYPE_MIXED
                    is Album -> ALBUM to MediaMetadata.MEDIA_TYPE_ALBUM
                    is Playlist -> PLAYLIST to MediaMetadata.MEDIA_TYPE_PLAYLIST
                }
                browsableItem(
                    "$ROOT/$extId/$page/$id",
                    title,
                    // [2026-11-25] Same second line as the phone and TV rows: MediaViewHolder.secondLine.
                    secondLine(context),
                    true,
                    // [2026-12-21] A playlist's collage (CoverCollage) is not shown here: a tile takes one address, which the car
                    // loads itself, and a collage has none. It would need an exported content provider. The first cover it is.
                    // [2026-12-30] A finished cover (FinishedCover), while its address works.
                    FinishedCover.of(this)?.urlForCar?.toUri() ?: cover?.toUri(context),
                    type = type
                )
            }
        }

        /**
         * [2026-11-29] NO AA FOLDER IS EVER UNNAMED (the user's request). A shelf or tab sent with no title used to become a
         * folder with an empty name (1191: an extension's Home chips row, All songs / Liked songs / Folders, so its Liked songs
         * could not be found in the car). Now:
         * - a titleless row of up to [INLINE_MAX] items shows its items, and its "More", straight in the parent (getShelfItems);
         * - a longer one stays a folder, named by its subtitle, else its first item's title, else the extension's name;
         * - a titleless category or tab is named by its subtitle, else the extension's name (the user's choice over a fixed
         *   "Browse"). Tabs have no subtitle.
         * [INLINE_MAX] keeps an inlined row from growing the parent list by much: AA lists are capped (getTracks takes 150).
         */
        private val extensionNames = ConcurrentHashMap<String, String>()
        private const val INLINE_MAX = 20

        // [2026-12-06] Song rows per browse page: getTracks' 150 (May 25, 253832a9), named so getShelfItems uses the same figure.
        private const val AA_ROW_CAP = 150

        // [2026-12-06] The declared-list key of one row's songs (listItems). Its own form, so it cannot meet a feed's key (a
        // hashCode string) or a tab's ("<feed>_<tab>") in saveDeclaredList's folder. The songs' ids are in it because a row id
        // is not unique across pages: OpenGonic sends "top" on every artist and "similar" on every track (ArtistClientImpl,
        // TrackClientImpl), so an id-only key let the last row opened overwrite the list a tap on an earlier one reads.
        private fun rowListKey(extId: String, shelfId: String, songs: List<Track>) =
            "row_${extId}_${shelfId.hashCode()}_${songs.map { it.id }.hashCode()}"
        private fun folderName(title: String, subtitle: String?, extId: String): Pair<String, String?> =
            if (title.isNotBlank()) title to subtitle
            else (subtitle?.takeIf { it.isNotBlank() } ?: extensionNames[extId] ?: extId) to null

        private val listsMap = boundedMap<String, Shelf.Lists<*>>()
        private suspend fun getListsItems(
            context: Context, id: String, extId: String
        ): List<MediaItem> {
            nodeCache = if (listsMap.containsKey(id)) "hit" else "miss"
            return listsMap[id]?.listItems(context, extId) ?: emptyList()
        }

        /**
         * [2026-12-06] A row's items: a LIST node, an inlined titleless row (getShelfItems), or the LIKED node's liked shelf.
         * - AT MOST AA_ROW_CAP SONG ROWS, every other row kept: the same rule as getShelfItems. Deezer's Library All tab sends
         *   the whole liked list as one row (DeezerLibraryClient.allRow), and the Dec 5 work allowed for up to 10,000 likes.
         * - ensureActive per row, so the node's withTimeoutOrNull can stop a slow build (see getTracks).
         * - THE ROW'S SONGS ARE ITS DECLARED LIST: saved under rowListKey (saveDeclaredList, up to AA_DECLARED_QUEUE_CAP) and
         *   stamped on each song row, so a tap queues the row from the tapped song, as a tap on the Tracks tab queues the liked
         *   list. Before this, these rows carried no key and a tap fell through to the generic rebuild. All of the row's songs,
         *   not only the ones shown under the cap.
         */
        private suspend fun Shelf.Lists<*>.listItems(context: Context, extId: String): List<MediaItem> = this.let { shelf ->
            val rowSongs = when (shelf) {
                is Shelf.Lists.Tracks -> shelf.list
                is Shelf.Lists.Items -> shelf.list.filterIsInstance<Track>()
                is Shelf.Lists.Categories -> emptyList()
            }
            val listKey = if (rowSongs.isEmpty()) null else rowListKey(extId, shelf.id, rowSongs)
            listKey?.let { saveDeclaredList(context, it, rowSongs) }
            var songs = 0
            when (shelf) {
                is Shelf.Lists.Categories -> shelf.list.map {
                    currentCoroutineContext().ensureActive()
                    it.toMediaItem(context, extId)
                }
                is Shelf.Lists.Items -> shelf.list.filter { it !is Track || songs++ < AA_ROW_CAP }.map {
                    currentCoroutineContext().ensureActive()
                    it.toMediaItem(context, extId, listKey)
                }
                is Shelf.Lists.Tracks -> shelf.list.take(AA_ROW_CAP).map {
                    currentCoroutineContext().ensureActive()
                    it.toItem(context, extId, listKey = listKey)
                }
            } + listOfNotNull(
                shelf.more?.let { more ->
                    val moreId = shelf.id
                    feedMap[moreId] = more
                    browsableItem(
                        "$ROOT/$extId/$FEED/$moreId",
                        context.getString(R.string.more)
                    )
                }
            )
        }

        private fun Shelf.toMediaItem(
            context: Context, extId: String, listKey: String? = null
        ): MediaItem = when (this) {
            is Shelf.Category -> {
                val items = feed
                if (items != null) feedMap[id] = items
                val (name, sub) = folderName(title, subtitle, extId)
                browsableItem("$ROOT/$extId/$FEED/$id", name, sub, items != null)
            }

            is Shelf.Item -> media.toMediaItem(context, extId, listKey)
            is Shelf.Lists<*> -> {
                val id = "${id.hashCode()}"
                listsMap[id] = this
                // The first item's title only stands in for a missing title, never as a titled row's subtitle.
                val fallback = if (title.isNotBlank()) subtitle else subtitle?.takeIf { it.isNotBlank() } ?: when (this) {
                    is Shelf.Lists.Categories -> list.firstOrNull()?.title
                    is Shelf.Lists.Items -> list.firstOrNull()?.title
                    is Shelf.Lists.Tracks -> list.firstOrNull()?.title
                }?.takeIf { it.isNotBlank() }
                val (name, sub) = folderName(title, fallback, extId)
                browsableItem("$ROOT/$extId/$LIST/$id", name, sub)
            }
        }


        // THIS PROBABLY BREAKS GOING BACK TBH, NEED TO TEST
        private val shelvesMap = boundedMap<String, PagedData<Shelf>>()
        private val continuations = boundedMap<Pair<String, Int>, String?>()
        private suspend fun getShelfItems(
            context: Context, id: String, extId: String, page: Int, shuffleRow: Boolean = false,
        ): List<MediaItem> {
            val shelf = shelvesMap[id] ?: return emptyList<MediaItem>().also { nodeCache = "miss" }
            // AA-NODE's cache field (see logNode): the same PagedData object served this page before.
            nodeCache = if (pagesServed[id to page] === shelf) "hit" else "miss"
            pagesServed[id to page] = shelf
            val (list, next) = shelf.loadPage(continuations[id to page])
            continuations[id to page + 1] = next
            // Read AFTER loadPage: for a tab node the loader above is what captures the Buttons.
            val listKey = id.takeIf { declaredListKeys[it] == true }
            // [2026-12-06] AT MOST AA_ROW_CAP SONG ROWS, LIKE getTracks; FOLDERS AND EVERY OTHER ROW ALWAYS SHOW. Only a song row
            // (Shelf.Item holding a Track) counts, so the cap cannot cut a subfolder whatever order the extension sends (OpenGonic
            // happens to send folders first: FolderService.childShelves). An OpenGonic folder is one page with every song in it
            // (FolderService.folderFeed, PagedData.Single), and every song row is a Track.toItem; one folder took 105 s and timed
            // out (AA-NODE 2026-12-06). A tap on a song still queues from the declared list, which is saved from the feed's
            // Buttons (saveDeclaredList, up to AA_DECLARED_QUEUE_CAP), not from these rows.
            var songs = 0
            val shown = list.filter { !(it is Shelf.Item && it.media is Track) || songs++ < AA_ROW_CAP }
            // [2026-11-29] A short titleless row goes straight into this list (see folderName).
            val rows = shown.flatMap {
                // [2026-12-06] Per row, so the node's withTimeoutOrNull can stop the build and release cacheMutex (see Track.toItem).
                currentCoroutineContext().ensureActive()
                if (it is Shelf.Lists<*> && it.title.isBlank() && it.list.size <= INLINE_MAX) it.listItems(context, extId)
                else listOf(it.toMediaItem(context, extId, listKey))
            }
            // [2026-12-06] SHUFFLE ON A FEED PAGE (FEED nodes only: shuffleRow), at the top like ALBUM's and PLAYLIST's, on page 0,
            // and only when the page has songs and declared a list (listKey: saveDeclaredList wrote one). A folder-only page gets
            // none. It plays the whole declared list (up to AA_DECLARED_QUEUE_CAP), not just the rows shown under the cap.
            return if (shuffleRow && page == 0 && listKey != null && songs > 0) listOf(folderShuffleItem(listKey, extId, context)) + rows
            else rows
        }

        private val feedMap = boundedMap<String, Feed<Shelf>>()
        private suspend fun Feed<Shelf>.toMediaItems(
            id: String, context: Context, extId: String, page: Int, shuffleRow: Boolean = false,
        ): List<MediaItem> {
            val feedKey = id.hashCode().toString()
            if (notSortTabs.isNotEmpty()) {
                fun tabFolder(tab: Tab, shelfKey: String, title: String): MediaItem {
                    // The declared list is captured INSIDE the lazy loader, because that is the first
                    // point the tab's Feed.Data exists — this branch only builds browsable nodes.
                    // It therefore lands before getShelfItems reads declaredListKeys for the same key,
                    // which is the same call that drains this PagedData.
                    shelvesMap[shelfKey] = PagedData.Suspend {
                        val data = getPagedData(tab)
                        saveDeclaredList(context, shelfKey, data.buttons?.customTrackList)
                        data.pagedData
                    }
                    return browsableItem("$ROOT/$extId/$SHELF/$shelfKey", title)
                }
                // [2026-11-29] A titleless tab takes the extension's name (folderName).
                // [CORRECTED 2026-11-29] The Liked songs copy at the top of Library is gone (the user's change of plan): Liked
                // songs is an extension-level node next to Playlists now (onGetChildren's LIKED branch, likedNodeShown).
                return notSortTabs.map { tab ->
                    tabFolder(tab, "${feedKey}_${tab.id.hashCode()}", folderName(tab.title, null, extId).first)
                }
            }
            if (shelvesMap[feedKey] == null) {
                val data = getPagedData(null)
                saveDeclaredList(context, feedKey, data.buttons?.customTrackList)
                shelvesMap[feedKey] = data.pagedData
            }
            return getShelfItems(context, feedKey, extId, page, shuffleRow)
        }

        private suspend inline fun <reified T> Extension<*>.getFeed(
            context: Context,
            parentId: String,
            pageNumber: Int,
            throwableFlow: MutableSharedFlow<Throwable>? = null,
            getFeed: T.() -> Feed<Shelf>
        ): LibraryResult<ImmutableList<MediaItem>> = getList<T>(context, throwableFlow) {
            val extId = parentId.substringAfter("$ROOT/").substringBefore("/")
            getFeed().toMediaItems(parentId, context, extId, pageNumber)
        }

        private val tracksMap = boundedMap<String, Pair<EchoMediaItem, PagedData<Track>>>()
        private suspend fun getTracks(
            context: Context,
            id: String,
            extId: String,
            page: Int,
            getTracks: suspend () -> Pair<EchoMediaItem, Feed<Track>?>
        ): List<MediaItem> {
            val (item, tracks) = tracksMap[id] ?: run {
                val newPair = getTracks().run {
                    first to (second?.run { getPagedData(tabs.firstOrNull()) }?.pagedData
                        ?: PagedData.empty())
                }
                tracksMap[id] = newPair
                newPair
            }
            // AA-NODE's cache field (see logNode): the same track list served this page before.
            nodeCache = if (pagesServed[id to page] === tracks) "hit" else "miss"
            pagesServed[id to page] = tracks
            val (list, next) = tracks.loadPage(continuations[id to page])
            continuations[id to page + 1] = next
            // [2026-12-06] ensureActive per row: toItem's cache write blocks and has no suspension point, so without it the node's
            // withTimeoutOrNull(15 s) could not stop a slow build, and cacheMutex stayed held until every row was done (the AA-NODE
            // capture: rowsMs=105117 rows=timeout). Now the timeout returns at 15 s and other nodes stop waiting.
            return list.take(AA_ROW_CAP).map {
                currentCoroutineContext().ensureActive()
                it.toItem(context, extId, item)
            }
        }

        private suspend fun List<Shelf>.toTracks(): List<Track> = flatMap { shelf ->
            when (shelf) {
                is Shelf.Item -> listOfNotNull(shelf.media as? Track)
                is Shelf.Lists.Tracks -> shelf.list
                is Shelf.Lists.Items -> shelf.list.filterIsInstance<Track>()
                is Shelf.Category -> shelf.feed?.let { feed ->
                    val pagedData = feed.getPagedData(feed.notSortTabs.firstOrNull()).pagedData
                    val (innerShelves, _) = pagedData.loadPage(null)
                    innerShelves.flatMap { inner ->
                        when (inner) {
                            is Shelf.Item -> listOfNotNull(inner.media as? Track)
                            is Shelf.Lists.Tracks -> inner.list
                            is Shelf.Lists.Items -> inner.list.filterIsInstance<Track>()
                            else -> emptyList()
                        }
                    }
                } ?: emptyList()
                else -> emptyList()
            }
        }
    }

}