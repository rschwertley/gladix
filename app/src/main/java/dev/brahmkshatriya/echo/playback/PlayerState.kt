package dev.brahmkshatriya.echo.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.Tracks
import dev.brahmkshatriya.echo.common.helpers.Page
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.playback.MediaItemUtils.context
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import android.os.SystemClock
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class PlayerState(
    val current: MutableStateFlow<Current?> = MutableStateFlow(null),
    val radio: MutableStateFlow<Radio> = MutableStateFlow(Radio.Empty),
    val session: MutableStateFlow<Int> = MutableStateFlow(0)
) {

    /**
     * When the running sleep timer fires, in SystemClock.elapsedRealtime() ms, or null when none runs (2026-10-31).
     * Written ONLY by PlayerCallback.onSleepTimer and its job; read by the sleep-timer sheet (countdown, Turn off
     * timer) and the player ⋮ entry ("Sleep Timer · 14 min left"). Before this the timer existed only as a Job in
     * PlayerCallback, so nothing could show that one was running. Not persisted: the timer dies with the
     * process, and so does this.
     */
    val sleepTimerEndsAt = MutableStateFlow<Long?>(null)

    /**
     * [2026-11-13] The running sleep timer is "end of song" (PlayerCallback.onSleepTimer's Long.MAX_VALUE). Written with
     * [sleepTimerEndsAt], by the same code and cleared with it; read by CrossfadeController.armRefusal through PlayerService,
     * so no crossfade arms while it runs (the timer is timed to the end of the file, which the switch comes before).
     * [CORRECTED 2026-11-15] Not a timed delay any more: PlayerCallback.startEndOfSong pauses at the end of the current item
     * (Media3's pause at end of media items). The refusal still holds, for a new reason: a crossfade moves to the next item
     * before this one ends, so the pause would land at the end of the NEXT song. Written and cleared by startEndOfSong /
     * endEndOfSong and onSleepTimer.
     */
    @Volatile
    var sleepAtEndOfSong = false

    /**
     * ⚠⚠ BOUNDED SINCE 2026-11-11 ([RecentServers]). It was one entry per song prepared, never pruned off Cast, for the life of the
     * process: the "genuine slow leak over multi-hour sessions" recorded Aug 11 and found again in the 1166 OOM read.
     * ⚠⚠ AN EVICTED ENTRY IS NOT ALWAYS A FRESH RESOLVE. StreamableMediaSource.prepareSourceInternal always resolves and writes
     * again, so a song whose source is prepared again (Previous, a re-added item, a new queue) is unaffected. But
     * StreamableResolver reads this map on EVERY open, and a source that is still prepared reopens without re-preparing: a seek,
     * a retry after a network error, the crossfade sidecar's tail (CacheOnlyTailSource), the look-aheads, Cast (CastStreamStore,
     * LocalMediaServer). For those a missing entry is "Server not found", a playback error. So nothing in use may be evicted:
     * see [RecentServers] for how that is kept.
     */
    val servers: MutableMap<String, Result<Streamable.Media.Server>> =
        Collections.synchronizedMap(RecentServers())
    val serverChanged = MutableSharedFlow<Unit>(replay = 1)

    /**
     * [2026-12-18] The local player's tracks, STAMPED with the mediaId they belong to: the quality pill's and the quality sheet's
     * source while not casting (PlayerViewModel.serverAndTracks). Written on the main thread by PlayerService's listener on
     * the local player (onTracksChanged and onMediaItemTransition, id and tracks read in one expression), and seeded there.
     * Why not the controller's copy, as before: on build 1204 the pill was missing for a whole first song of a newly started
     * Deezer queue while the second showed it, the same first-song shape as early Sep, Oct 17 and Nov 4 ("Unknown quality"
     * then, which needed a matching stamp with empty tracks, so the controller's copy itself was empty). The controller's
     * Tracks can stay empty for a whole first song, and 1169's poll re-read that same copy, so it could not heal it. WHY the
     * controller's copy stays empty is NOT PROVEN: Media3 1.11.1 MediaControllerImplBase.onPlayerInfoChanged merges updates
     * that arrive during its own pending commands rather than dropping them (read), so that is not the explanation.
     */
    val tracks = MutableStateFlow<Pair<String?, Tracks?>>(null to null)

    /**
     * "Has this track's stream resolve already COMPLETED AND FAILED?" - not "is it unresolved".
     *
     * ⚠⚠ THREE STATES, AND COLLAPSING TWO OF THEM IS THE WHOLE RISK.
     * ABSENT means no resolve has finished yet (or is still running) and the answer is UNKNOWN -
     * false. A Result.failure means the loader returned a failure. A Result.success whose server
     * has no sources is the SAME verdict wearing success: StreamableMediaSource writes the entry
     * and then treats 0/null sources as an error (its "null/empty sources for <id>" line), so a
     * present-but-empty entry is as dead as a failure.
     * ⚠️ THE WRITE HAPPENS BEFORE ANY CONSUMER COULD CARE, MEASURED:
     * media3 prepares the next item's source well ahead of the transition, so on a 1147 AA capture
     * the "stream loaded: <id> server=false" + "null/empty sources" pair landed ~60 s before the
     * end of the outgoing track - against a crossfade arm lead of 25-30 s.
     * ⚠️ ONE SHAPE IS NOT COVERED AND IT CANNOT BE, TODAY: if
     * StreamableLoader.load THROWS rather than returning a failed Result, prepareSourceInternal's
     * `getOrElse { error = it; return@launch }` returns before writing [servers] at all - so that
     * failure is indistinguishable from "not resolved yet" from out here. Covering it would mean a
     * second marker written on that path; the captured shape is the returned-failure one.
     */
    fun resolveFailed(trackId: String): Boolean {
        val resolved = servers[trackId] ?: return false
        return resolved.isFailure || resolved.getOrNull()?.sources.isNullOrEmpty()
    }
    // Global: every StreamableMediaSource of both players. Still read by the restore gate (PlayerCallback) and
    // stuck_detail. [2026-12-04] The watchdog's arm one reads [resolvesFor] instead; see its note there.
    val activeLoadCount = AtomicInteger(0)

    /**
     * [2026-12-04] Per-song resolves in flight, keyed by mediaId (stable through buildLoaded/buildSource, which use
     * buildUpon). Bumped and dropped by StreamableMediaSource.prepareSourceInternal alongside [activeLoadCount]. Exists
     * because NextItemPreload resolves the NEXT song while the current one plays: with only the global count, the
     * next song's resolve would hold the watchdog's arm one open for the current song for up to RESOLVE_GRACE_MS.
     */
    private val resolvesInFlight = ConcurrentHashMap<String, Int>()
    fun resolveStarted(mediaId: String) {
        resolvesInFlight.merge(mediaId, 1) { a, b -> a + b }
    }
    fun resolveEnded(mediaId: String) {
        resolvesInFlight.computeIfPresent(mediaId) { _, n -> if (n <= 1) null else n - 1 }
    }
    fun resolvesFor(mediaId: String) = resolvesInFlight[mediaId] ?: 0

    /**
     * [2026-12-04] When each song's last successful resolve finished (SystemClock.elapsedRealtime, so time asleep
     * counts), for NextItemPreload's stale check. Bounded at [RESOLVED_AT_MAX] by dropping the oldest; a missing entry
     * reads as "unknown" and nothing acts on it.
     */
    private val resolvedAtMs = ConcurrentHashMap<String, Long>()
    fun markResolved(mediaId: String) {
        if (resolvedAtMs.size >= RESOLVED_AT_MAX)
            resolvedAtMs.entries.minByOrNull { it.value }?.let { resolvedAtMs.remove(it.key) }
        resolvedAtMs[mediaId] = SystemClock.elapsedRealtime()
    }
    fun resolvedAgeMs(mediaId: String) = resolvedAtMs[mediaId]?.let { SystemClock.elapsedRealtime() - it }

    /**
     * [2026-12-04] (current mediaId, has it reached STATE_READY since it became current). Written only by
     * NextItemPreload's listener on the MAIN player. A main-player StreamableMediaSource for a DIFFERENT song waits
     * on this before resolving ([awaitCurrentReady]), so a preload never competes with the current song's start.
     * Starts (null, true): nothing to wait for.
     */
    val currentReady = MutableStateFlow<Pair<String?, Boolean>>(null to true)

    /**
     * [2026-12-17] The mediaId of the song after the current one (NextItemPreload.nextItem), null when there is none.
     * Written by NextItemPreload.update on the main thread; read on the playback thread by
     * NextItemPreload.ResolveOnlyLoadControl, which buffers ahead only for this song.
     */
    @Volatile var preloadNextId: String? = null

    /**
     * [2026-12-18] The Deezer song NextItemPreload.ResolveOnlyLoadControl last let buffer ahead (a Raw source), written on
     * the playback thread before the preload's first open. Read on loader threads by the main player's
     * StreamableDataSource.Factory (boundsFirstRange), which opens that song's stream in two while it is not the current
     * song (RawDataSource's split open). Never cleared: once the song is current, the current-song check turns it off.
     */
    @Volatile var rawAheadId: String? = null

    /**
     * [2026-12-17] Whether the MAIN player is in STATE_READY right now. Unlike [currentReady]'s flag, it goes false again
     * on BUFFERING, IDLE (a retry's stop/prepare included) and ENDED. Written by NextItemPreload's listener on the main
     * thread; read on the playback thread by NextItemPreload.ResolveOnlyLoadControl, which buffers the next song ahead
     * only while this is true, so a preload never competes with a stalling or restarting current song.
     */
    @Volatile var mainReady: Boolean = false

    /**
     * [2026-12-17] mediaIds whose link answered 401, 403, 404 or 410 (StreamableDataSource.open or .read, through
     * StreamableMediaSource.Factory: main player and crossfade sidecar). Collected by NextItemPreload, which re-resolves
     * a refused NEXT song of the main player once in the background.
     */
    val refusedLinks = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Returns at once for the current song itself, so the current song never waits (Android Auto cold connects
     * included: the restored current item matches, or the queue's transition has not been seen yet and the old
     * value is READY or null). Capped at [READY_WAIT_CAP_MS], so a missed READY can delay a resolve but never strand
     * one: past the cap it resolves exactly as it did before this wait existed.
     */
    suspend fun awaitCurrentReady(mediaId: String) {
        withTimeoutOrNull(READY_WAIT_CAP_MS) {
            currentReady.first { (id, ready) -> ready || id == null || id == mediaId }
        }
    }

    // PROBE (2026-09-16) - epoch ms at which activeLoadCount last rose from 0, or 0 when nothing is
    // outstanding. Feeds stuck_detail's `loadAge`; see the field's note at
    // PlayerEventListener.stuckDetail for what a reading means. REMOVE WITH THAT FIELD.
    // ⚠️ IT DATES THE LOAD EPISODE, NOT AN INDIVIDUAL LOAD, and that distinction is the whole
    // reason it is written on the 0 -> 1 EDGE rather than on every increment. Concurrent loads exist
    // (a preload of the next item overlaps the current one), so a per-increment write would report the
    // YOUNGEST outstanding load and could hide an old one behind a new one - the exact failure the
    // field is built to expose. On the edge it answers "the player has had at least one load
    // outstanding CONTINUOUSLY for this long", which is the quantity a hang question turns on.
    // Residual, stated rather than hidden: across 1 -> 2 -> 1 the timestamp still dates the episode,
    // so it OVER-reports the age of the load actually outstanding. That direction is deliberate - it
    // can send someone looking for a defect that is not there, which is recoverable, where
    // under-reporting would dismiss one that is.
    val loadEpisodeStartMs = AtomicLong(0L)

    // TRACER (2026-10-03, relSkip) - REMOVE WITH THAT FIELD. Counts the times
    // StreamableMediaSource.prepareSourceInternal's posted prepareChildSource found `released` true and
    // returned without preparing a child source.
    // ⚠⚠ WHAT IT IS TESTING: that branch is the leading candidate for the "loaded=true loads=0
    // opens=0 bytes=0" stall (5 of ~30 Deezer consecutive-skip reports). Take it and the load job
    // completes, `error` stays NULL, and no child source is ever registered - so
    // maybeThrowSourceInfoRefreshError has nothing to throw and CompositeMediaSource:61-65 iterates an
    // empty map. The player polls a silent source forever (ExoPlayerImplInternal:1511 calls
    // maybeThrowPrepareError every doSomeWork while unprepared) and only our 5s watchdog notices.
    // ⚠️ A COUNT HERE, A BOOLEAN IN THE REPORT. PlayerEventListener diffs it per item and renders
    // relSkip=yes|no, because lastCauses feeds HealthMonitor.report's dedupe signature and a raw number
    // there would give every trip a unique signature. See the cardinality note in armBufferingWatchdog.
    val releasedPrepareSkips = AtomicInteger(0)

    // Single cold-start restore: the queue is read from disk ONCE at service creation
    // (PlayerService.onCreate) into this Deferred, and shared by every consumer — so no path runs its own
    // recoverPlaylist and races another. A null payload means the disk was empty.
    //
    // ⚠️ THE CONSUMERS, VERIFIED AT HEAD 2026-09-07 — THERE ARE EXACTLY THREE. Grep `restoreDeferred`
    // before trusting any other list, including this one:
    //   1. PlayerCallback.applyRestoreIfCold   — the app-open apply, at service create.
    //   2. PlayerCallback.onPlaybackResumption — a media button (isForPlayback = true).
    //   3. PlayerViewModel (getController)     — the UI's at-rest seed for `current` and the scrubber.
    // This comment previously read "applyRestoreIfCold, resume(), and onPlaybackResumption": it named a
    // `resume()` consumer that does not exist anywhere at HEAD, and OMITTED consumer 3 — which is the one
    // that turned out to bind the restore-snapshot release gate (see
    // PlayerService.scheduleRestoreSnapshotRelease), because it awaits AFTER the timeline is populated by
    // design. A stale list here is how a "four consumers" count went on being quoted; the count is three
    // and the names are above.
    var restoreDeferred: Deferred<RestoreData?>? = null

    // Cache of the last built restore, keyed on ResumptionUtils.queueGeneration. Survives PlayerService
    // death because this class is a Koin singleton, while the service (and its ExoPlayer) is not.
    //
    // WHY THIS EXISTS — it is NOT "restore once per process". Media3's MediaSessionService.onStartCommand
    // has a stale-start-intent branch ("Terminating service that was started by a stale start intent")
    // that STOPS an instance it has already created, and onCreate has fully run by then. So the service
    // can be created and destroyed in a tight loop, and every creation re-ran recoverPlaylist. On build
    // 1039 that was ~1050 creations in ~60s x 81 items = ~85,000 MediaItem builds, which took the heap
    // from ~20MB to 255MB and OOM'd the process — the loop caused the OOM, not the reverse.
    //
    // The APPLY still happens on every creation: a new service means a new ExoPlayer with an empty
    // timeline, so the queue must be re-applied or playback cannot resume. Only the disk read and the
    // item construction are skipped. That turns the loop from fatal into merely wasteful, which is the
    // failure mode we can observe (service_create_count + the first value in age_s_svc) instead of dying blind.
    //
    // Accepted staleness: build() bakes in download state, the show-background setting and the
    // quality-derived serverIndex. All three are user actions that cannot meaningfully occur inside a
    // sub-minute service-recreation storm, and any real queue write bumps the generation and evicts this.
    // NOTHING time-sensitive or credentialed is cached — stream URLs are resolved later, at playback.
    @Volatile
    var restoreCache: Pair<Long, RestoreData?>? = null

    // Set true SYNCHRONOUSLY when onPlaybackResumption is invoked (media-button / system resume) so the
    // app-open applyRestoreIfCold defers while the framework is about to apply the same queue — a second
    // setMediaItems tears the timeline down and re-prepares. Plain var, NOT AtomicBoolean: read and
    // written ONLY on the player's application looper — which is Main, because the player is built on Main
    // in PlayerService.onCreate (ExoPlayer.Builder defaults its looper to the current thread). It is set
    // in onPlaybackResumption's synchronous body (Media3 invokes that callback on that looper), read in
    // applyRestoreIfCold's withContext(Main), and cleared on Main by the timeline listener (success) and
    // a withContext(Main) in the non-return paths (failure). If the player is ever built off-Main this
    // invariant breaks and this must become atomic.
    // [2026-12-23] Also cleared in PlayerService.onDestroy, for a resume the service's death cut short.
    var resumptionApplying = false

    /**
     * [2026-12-25] The songs already played in this queue, then the queue (ShufflePlayer.playedThenQueue): a played song leaves the
     * timeline, and StationSongs needs a radio's first song too. Set by PlayerService.onCreate and emptied in onDestroy, so it never
     * holds a dead player. Call it on Main only.
     */
    @Volatile
    var playedThenQueue: () -> List<MediaItem> = { emptyList() }

    /**
     * Set true as the FIRST statement of PlayerService.onDestroy, before the player, the session or
     * the SimpleCache are released.
     *
     * ⚠⚠ IT EXISTS SO A LIFECYCLE-ASSERTION ISE CAN BE TOLD FROM A REAL SOURCE ERROR. The
     * two are INDISTINGUISHABLE BY STACK TRACE - both arrive as a message-less IllegalStateException
     * from media3's close() cascade - so PlayerEventListener's isDataSourceTeardownRace needs an
     * out-of-band "are we actually tearing down" signal. Read the note at that guard before changing
     * anything here.
     * ⚠️ @Volatile BECAUSE THE WRITER AND THE READER ARE ON DIFFERENT THREADS, unlike
     * [resumptionApplying] above: onDestroy runs on Main, while the assertion is raised on a media3
     * LOADER thread and reaches onPlayerError from there. Never relax this to a plain var on the
     * "everything is on the app looper" argument that applies to its neighbour - it does not apply
     * here.
     * [CORRECTED 2026-12-23] This said "never cleared", because a new PlayerService gets a fresh PlayerState from the DI
     * graph. It does not: PlayerState is a Koin single (DI.kt) and lives as long as the app process. So after one service
     * restart this stayed true, which stopped PlayerEventListener's freezeTick and let isDataSourceTeardownRace absorb real
     * errors. PlayerService.onCreate now sets it back to false; onDestroy is still the only place that sets it true.
     */
    @Volatile
    var destroying = false

    // Cold-start re-seek latch. Media3 loses the restored startPositionMs when prepare() resolves the
    // deferred StreamableMediaSource's placeholder->real timeline to the default position (0) — traced in
    // ExoPlayerImplInternal.resolvePositionForPlaylistChange. Armed at the restore-apply sites
    // (applyRestoreIfCold / onPlaybackResumption) with the restored current item's (mediaId, savedPositionMs),
    // consumed at the FIRST STATE_READY in PlayerEventListener, which re-seeks now that the real timeline
    // exists. mediaId-guarded so a track the user plays during the restore's buffering window can't be seeked
    // to the stale position. Main-only (same application-looper invariant as resumptionApplying above).
    // ⚠⚠ [FIXED 2026-09-12] EPOCH-KEYED. THE MECHANISM, WHICH IS A CLASS AND NOT AN INSTANCE:
    // ARMED AT COLD START, CONSUMED BY AN UNRELATED EVENT. There are three writes to this latch in the
    // whole tree - two arms (applyRestoreIfCold, onPlaybackResumption) and ONE clear, inside
    // consumeRestoreSeek. NOTHING clears it on a user action, a queue replacement, or a timeout. So if the
    // restored queue never reaches STATE_READY - a cold start where the user does not press play, which is
    // exactly the reproduction - the latch simply waits, and THE FIRST STATE_READY OF THE SESSION BELONGS
    // TO WHATEVER THE USER TAPS NEXT. Reported symptom: tapping a track in search results after a cold
    // start starts it mid-song; without a cold start the same tap correctly restarts.
    // ⚠⚠ AND BOTH EXISTING GUARDS ARE SATISFIED BY THE THING THEY WERE MEANT TO EXCLUDE - THE
    // GUARD'S SUCCESS CONDITION IS THE BUG'S PRECONDITION. The mediaId check was written so "a track the
    // user plays during the restore's buffering window can't be seeked to the stale position": it rejects a
    // DIFFERENT track and permits the SAME one. Tapping the already-restored track satisfies it BY BEING
    // IDENTICAL. The RESTORE_SEEK_BELT_MS belt passes too, because a freshly tapped track sits at 0 - the
    // belt was meant to detect "the user already seeked", and a fresh start looks exactly like "untouched".
    // Fourth marker this session whose check looks like a guard and answers a different question; see also
    // DeezerTrackClient's TRACK_TOKEN self-heal gate, which reads as availability and answers provenance.
    // ⚠️ THE EPOCH IS NULLABLE, AND null IS A REAL STATE - "THIS ARM COULD NOT CAPTURE A VALID
    // EPOCH", NOT "UNKNOWN". Read the note at each arming site before changing either. A nullable field
    // rather than a magic number precisely so nobody later reads a sentinel as a real epoch.
    // ⚠⚠ CLOSED 2026-09-12 ON THE OUTCOME, NOT ON THE CONDITION - AND THE DIFFERENCE IS THE
    // POINT. The fix shipped with a paired proof (`TRACKRADIO prepare pos=` / `READY pos=… restoreSeek=…`)
    // whose stated condition was a capture showing the verdict. THAT CAPTURE NEVER HAPPENED. The drop line
    // never fired; what settled it was the SYMPTOM GOING AWAY - cold start, tap a track from search, it
    // starts at the beginning. The user closed it on that and judged that proving WHICH mechanism removed
    // the symptom changes nothing they would do differently. A legitimate call, recorded as what it is.
    // ⚠️ PER THE ABSENCE RULE, WHAT WOULD HAVE MADE IT FIRE, SO A LATER READER IS NOT LEFT
    // READING SILENCE AS PROOF: a latch armed by a cold-start restore (applyRestoreIfCold, which requires
    // data.pos > 0, i.e. the app was killed MID-TRACK), left unconsumed because the restored queue never
    // reached STATE_READY (the user did not press play), and then consumed by a later user tap ON THE SAME
    // TRACK. All three conditions at once. Not pursued - deliberately, not by oversight.
    // SO THE MECHANISM BELOW IS STILL A HYPOTHESIS, WELL-SUPPORTED AND UNPROVEN. If the symptom ever
    // returns, that is the first thing to re-instrument, and the probe already existed once - see git
    // history rather than re-deriving it.
    data class RestoreSeek(val mediaId: String, val positionMs: Long, val epoch: Long?)

    var pendingRestoreSeek: RestoreSeek? = null

    // Route-state gate for the BT/car/AA "phantom PLAY" fix. True when there is NO external audio route
    // AND Android Auto is not connected — i.e. we are "post-disconnect". Written by PlayerService from
    // three signals (AudioDeviceCallback add/remove, the CarConnection observer, and an onCreate
    // getDevices probe that seeds it for the cold-open case after the service was killed), and read in
    // PlayerCallback.onMediaButtonEvent to swallow a phantom hardware KEYCODE_MEDIA_PLAY that a head unit
    // emits around disconnect. @Volatile: all reads/writes happen on the application looper today (the
    // AudioDeviceCallback is registered with a Main handler, the observer runs on Main, onMediaButtonEvent
    // is invoked on the app looper), so it is defensive insurance rather than strictly required.
    @Volatile
    var isPostDisconnect: Boolean = false

    data class Current(
        val index: Int,
        val mediaItem: MediaItem,
        val isLoaded: Boolean,
        val isPlaying: Boolean,
        val isPlaceholder: Boolean = false,
    ) {

        val context by lazy { mediaItem.context }
        val track by lazy { mediaItem.track }
        fun isPlaying(id: String?): Boolean {
            val same = mediaItem.mediaId == id
                    || context?.id == id
                    || track.album?.id == id
                    || track.artists.any { it.id == id }
            return isPlaying && same
        }

        companion object {
            fun Current?.isPlaying(id: String?): Boolean = this?.isPlaying(id) ?: false
        }
    }

    sealed class Radio {
        data object Empty : Radio()
        data object Loading : Radio()
        data class Loaded(
            val clientId: String,
            val context: EchoMediaItem,
            val cont: String?,
            // ⚠⚠ WHICH LIVE QUEUE THIS STATION WAS BUILT FOR - ShufflePlayer.queueEpoch at the
            // moment it was PUBLISHED. A Loaded whose epoch no longer matches belongs to a queue that has
            // since been replaced, and PlayerRadio treats it as Empty rather than continuing it.
            //
            // ⚠️ THE DEFECT THIS CLOSES, OBSERVED 2026-09-11: nothing reset this flow when a new
            // queue was set, so a Loaded from a previous station survived into the next queue and
            // startRadio extended THAT station - appending the previous extension's tracks. In composition
            // with a second silent defect it produced a station that stopped with a completely empty log.
            //
            // ⚠️ THE PATTERN IS ALREADY IN THIS FILE, WHICH IS WHY IT LIVES ON THE MODEL RATHER
            // THAN BESIDE IT: restoreCache is `Pair<Long, RestoreData?>` keyed on
            // ResumptionUtils.queueGeneration for exactly the same reason - "which queue generation was
            // this built for". Carrying the key WITH the value is what makes it impossible to desync; a
            // parallel var next to the flow would have to be kept in step by hand at four publication
            // sites, which is the class of pairing this codebase keeps getting bitten by.
            // ⚠️ THOSE TWO COUNTERS ARE NOT THE SAME AND MUST NOT BE UNIFIED - see the note at
            // ResumptionUtils.queueGeneration.
            //
            // ⚠️ DEFAULT -1L, NOT 0L, DELIBERATELY. queueEpoch starts at 0, so a 0L default would
            // make an UNSTAMPED Loaded match a never-replaced queue. -1L can never match, so anything that
            // reaches a consumer unstamped reads as stale and is regenerated - FAIL-SAFE BY CONSTRUCTION
            // rather than by argument. The asymmetry justifies it: a spurious regeneration costs one radio
            // request and is invisible (see below), a missed one is the defect above.
            //
            // ⚠⚠ THIS ONLY WORKS BECAUSE state.radio HAS NO UI CONSUMER. Checked 2026-09-11:
            // there is no collect() on it anywhere - the only references are PlayerCallback (which writes
            // it and hands it to PlayerRadio) and PlayerService's PlayerRadio construction. Its consumers
            // ask one question, "is this station still the one to continue", which is an IDENTITY question
            // and exactly what an epoch answers. Had anything been rendering station state, an epoch could
            // not have supplied it and this would have needed a real reset instead. That is why the answer
            // here differs from what it would be for PlayerState.current.
            val epoch: Long = -1L,
            val tracks: suspend (String?) -> Page<Track>?
        ) : Radio()
    }

    companion object {
        // [2026-12-04] See awaitCurrentReady. 15 s: past a normal start (a Deezer FLAC resolve is ~2-3 s), and short
        // enough that a missed READY costs a late preload, not a gap: the next song is otherwise prepared ~50 s
        // before the current one ends.
        const val READY_WAIT_CAP_MS = 15_000L
        // [2026-12-04] See markResolved. A queue's worth of recent songs; only the current and next are ever read.
        private const val RESOLVED_AT_MAX = 64
    }
}

// The shared cold-start restore snapshot (see PlayerState.restoreDeferred). One IO read fills it; the
// app-open apply uses items raw, onPlaybackResumption maps them through withUnloaded for the framework.
data class RestoreData(
    val items: List<MediaItem>,
    val index: Int,
    val pos: Long,
    val shuffle: Boolean,
    val repeat: Int,
    // The order [items] was shuffled FROM, as mediaIds; empty when the queue was saved un-shuffled or
    // by a build that did not write it. Both appliers hand it to
    // ShufflePlayer.notifyRestoredOriginalOrder before the queue is applied, so a toggle-OFF after a
    // restart restores the real order instead of the shuffled one.
    val originalIds: List<String> = emptyList(),
)
