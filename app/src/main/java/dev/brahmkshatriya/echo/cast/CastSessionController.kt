package dev.brahmkshatriya.echo.cast

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.edit
import androidx.media3.cast.RemoteCastPlayer
import androidx.media3.cast.SessionAvailabilityListener
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import dev.brahmkshatriya.echo.common.models.ExtensionType
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.extensionPrefId
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.prefs
import androidx.media3.session.MediaSession
import androidx.mediarouter.media.MediaRouter
import androidx.mediarouter.media.SelectionInfo
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.SessionState
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionTransferCallback
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.Message
import androidx.core.content.ContextCompat
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.di.PermissionRequest
import dev.brahmkshatriya.echo.di.PermissionResult
import dev.brahmkshatriya.echo.playback.MediaItemUtils
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.serverIndex
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.playback.PlayerState
import dev.brahmkshatriya.echo.playback.listener.TrackingListener
import dev.brahmkshatriya.echo.playback.source.LocalMediaServer
import dev.brahmkshatriya.echo.ui.common.SnackBarHandler.Companion.showFor
import dev.brahmkshatriya.echo.utils.PermsUtils.openAppSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns a Cast session end to end: decides whether one may start, swaps the session player while it
 * lasts, keeps exactly one track loaded on the receiver, and puts everything back when it ends.
 *
 * ⚠⚠ THE QUEUE NEVER LEAVES THE PHONE. Nothing is transferred - no queue, no shuffle order, no
 * repeat mode. The receiver is handed ONE item at a time and the local player remains the only queue
 * there is: a cast-side end advances it, [CastSwitchPlayer] routes next/previous and every edit to it,
 * and the notification keeps showing its metadata. That is what makes the swap reversible at any
 * instant.
 *
 * ⚠⚠ MAIN THREAD FOR EVERYTHING THAT TOUCHES THE SESSION, BECAUSE setPlayer REQUIRES IT.
 * MediaSession.setPlayer asserts `player.getApplicationLooper() == Looper.myLooper()`
 * (MediaSession.java:988, 1.11.0) on top of requiring the new player to share the outgoing player's
 * looper. Cast's SessionManagerListener and RemoteMediaClient.Callback both arrive on the main thread
 * and the ExoPlayer was built there, so both hold - but materialisation runs on IO and posts back
 * before it loads anything.
 *
 * ⚠⚠ FAILURE DETECTION IS TWO MECHANISMS BECAUSE RemoteCastPlayer PROVIDES NEITHER, AND THE
 * FIRST BUILD SHIPPED WITH NO WORKING ONE. Its getPlayerError() returns unconditional null
 * (RemoteCastPlayer.java:623-627) and nothing in that file ever constructs a PlaybackException, so a
 * Player.Listener can never hear about a receiver failure; and its state mapping (:1840-1853) reads
 * only getPlayerState(), so an error-idle and a nothing-loaded idle are the same STATE_IDLE. So the
 * idleReason is read off [MediaStatus] through a [RemoteMediaClient.Callback], and a
 * [LOAD_TIMEOUT_MS] timer is armed per load. Without both, a load that never completes is silent
 * forever - an endless spinner with no message, which is exactly what was observed.
 *
 * ⚠️ WHAT HOLDS THE HEAP, given the 1032 aggregate-working-set history. CastContext and
 * RemoteCastPlayer both pin Play Services object graphs once touched. CastContext is reached only
 * through CastAvailability, which is lazy and user-triggered; the RemoteCastPlayer is built here on
 * session start and released on session end with [remote] nulled. [prepared] holds ids, tokens and one
 * MediaItem each; the materialised bytes live on disk, never in memory.
 */
@OptIn(UnstableApi::class)
class CastSessionController(
    private val app: App,
    private val scope: CoroutineScope,
    private val state: PlayerState,
    private val localServer: LocalMediaServer,
    private val store: CastStreamStore,
    private val localPlayer: Player,
    private val session: () -> MediaSession?,
    private val tracking: () -> TrackingListener?,
    private val isAndroidAutoConnected: () -> Boolean,
    private val abortCrossfade: () -> Unit,
    private val keepIdleNotification: (Boolean) -> Unit,
) {

    /**
     * ⚠⚠ TELLS THE DEEZER EXTENSION TO ASK FOR PLAIN FLAC WHILE CASTING,
     * BECAUSE IT CANNOT SEE CastState ITSELF. Google's Cast media documentation lists FLAC only
     * up to 96 kHz / 24-bit, and a Deezer HiFi master can be 192 kHz - so the receiver would be
     * handed something it is not documented to decode, AFTER we had materialised the whole file
     * (about 145 MB for a four-minute 24/192 track, against CastStreamStore's 256 MB cap).
     *
     * ⚠⚠ A SECOND KEY, NEVER THE USER'S. The switch lives at `flac_24` in the
     * extension's own prefs; this writes `flac_24_cast_off` beside it and DeezerMedia.hiFiWanted
     * ANDs the two. Writing the user's key instead would need a save/restore pair around every
     * session - and any crash in between would silently change a setting they chose.
     * ⚠️ WHY THE APP REACHES INTO AN EXTENSION'S PREFS AT ALL: the decision
     * needs app-side knowledge (a live Cast session) and the formats list is extension-side, and
     * there is no channel between them - the extension module has no Android Context and no
     * access to app classes. Streamable carries no per-request flag either. The precedent for
     * app-side Deezer knowledge is TvPairingFragment.getArl, which reads that extension's user
     * row by the same literal id.
     * [CORRECTED 2026-10-31] getArl no longer exists: pairing now validates through
     * TvPairingFragment.validatedArl (DeezerExtension.userForPairing), still keyed by the literal "deezer".
     * ⚠️ CLEARED AT CONSTRUCTION AS WELL AS AT SESSION END, so a process
     * death mid-session cannot latch it: the only cost of a stale true is plain FLAC on the
     * phone, but it would persist until the next cast session ended, which is worse than one
     * write at service create.
     * ⚠️ BEST-EFFORT. A prefs write cannot be allowed to fail a cast start, so
     * the failure mode is the status quo (HiFi requested) rather than no session.
     *
     * ⚠⚠ [TRIGGER FIRED 2026-10-25 - NOW HANDLED BY reresolveIfHighRes]
     * Pink Floyd, "Money", pill showing 96 kHz locally: STUTTERED on an Amazon Fire TV, where
     * plain-FLAC casts never have. So the exposure below is real, and the revisit condition at
     * the end of this note was too narrow - it asked for the FIRST CAST TRACK FAILING TO LOAD,
     * and the device instead played it badly. That is the worse outcome of the two: failAndStop
     * reports itself, a stutter does not.
     * ⚠️ AND THE TEST IS NOT "WAS IT FLAC_24" - that cannot be asked,
     * because nothing records the format the relay chose. It is the DECODED sample rate on the
     * local player, > 48 kHz. See [reresolveIfHighRes].
     * ⚠⚠ IT DOES NOT COVER THE TRACK THAT WAS ALREADY RESOLVED - EXPOSURE IS
     * THE FIRST TRACK OF A SESSION, AND THAT IS ACCEPTED RATHER THAN MISSED. [planFor] reads
     * state.servers[track.id], i.e. the stream the LOCAL resolve already produced, so a track
     * resolved before the session started keeps whatever format it was resolved at - this flag
     * only reaches resolves that happen after it. It is exactly one track: per the note at
     * [advanceLocalQueue], the next item is NOT resolved while the local player is parked, so
     * every later track in the session is resolved after this write and gets plain FLAC. And if
     * casting starts from a state where nothing is resolved yet, planFor returns null and the
     * resolution re-enters later - already after the write.
     * ⚠️ [DONE 2026-10-25] WHY NOT FORCE A RE-RESOLVE: dropping
     * state.servers[id] would not cause one - nothing re-prepares a parked player - so planFor
     * would find no plan and the session would stall. Making it real means replaceMediaItem on
     * the local player at cast start, which spends a fresh resolve (and a token) on every
     * session and touches the parked-player path at the moment CastSwitchPlayer is being
     * installed. THAT IS NOW BUILT - [reresolveIfHighRes], gated on the decoded sample rate so
     * it costs nothing for the 44.1/48 kHz streams that are almost every track. The analysis
     * above stands as written; only the verdict changed, and the two halves it names (drop the
     * entry AND force the resolve) are exactly what that function does.
     */
    /**
     * Throw away a high-res stream the phone already resolved, so the first cast track is
     * re-resolved under [setHiFiSuppressed] and the receiver is handed plain FLAC.
     *
     * ⚠⚠ THE TEST IS THE DECODED SAMPLE RATE, NOT "WAS IT FLAC_24",
     * BECAUSE NOTHING RECORDS THE FORMAT WE ASKED FOR. DeezerMedia sends
     * arrayOf("FLAC_24", "FLAC") and keeps only the URL the relay answers with; the resulting
     * Streamable is identical either way (quality 9, "FLAC"). What IS available is the format
     * the local decoder is actually using - the same value the quality pill prints via
     * FormatUtils.toAudioDetails - and that is the better test anyway: the receiver cares what
     * it is being handed, not what we requested, so this also covers any other extension that
     * ever serves high-res.
     * [CORRECTED 2026-11-06] The pill no longer goes through toAudioDetails (FormatUtils.getPillDetails), and it prints a sample rate
     * only for lossless. The value tested here is still the one the quality sheet prints via toAudioDetails.
     * ⚠️ > 48 kHz, WHICH IS "ABOVE WHAT EVERY CAST RECEIVER TAKES"
     * RATHER THAN A MEASURED CLIFF. 44.1 and 48 are the universal rates; 88.2/96/176.4/192 are
     * the HiFi tier and the one measured failure sits at 96. Format.NO_VALUE (-1) and an
     * un-started player both fall below it, so nothing happens when nothing is decoding - which
     * is correct: with no stream resolved there is nothing to throw away and the resolve that
     * follows is already after the suppression write.
     * ⚠⚠ BOTH HALVES ARE NEEDED AND NEITHER WORKS ALONE. Dropping
     * state.servers[id] alone leaves nothing to re-resolve - a parked player never re-prepares -
     * so planFor would find no plan and the session would stall, which is what the note at
     * [setHiFiSuppressed] predicted. replaceMediaItem alone races: the stale entry is still in
     * state.servers when loadCurrentOnCast runs, so the 24-bit plan goes out anyway. Dropping it
     * makes planFor return null, which is already defined as "not an error; its resolution
     * re-enters here", and the re-entry is the existing state.current observer.
     * ⚠️ withReresolve, NOT withRetry: the bump has to be a field
     * canUpdateMediaItem compares, and `retries` is an error budget PlayerEventListener spends
     * on skip decisions. See MediaItemUtils.withReresolve.
     * ⚠️ THE COST, STATED: one extra resolve and one extra Deezer token
     * per session, only when the current stream is high-res. If it fails, planFor keeps
     * returning null and the existing loadTimeout/failAndStop path handles it - the same handled
     * failure as a track that never resolves, not a new one.
     * ⚠️ BEFORE pause() AND BEFORE CastSwitchPlayer IS INSTALLED, so
     * the item is replaced on a player that is still prepared and still owns its own session.
     */
    private fun reresolveIfHighRes() {
        val item = localPlayer.currentMediaItem ?: return
        val index = localPlayer.currentMediaItemIndex
        val sampleRate = selectedAudioSampleRate()
        if (sampleRate <= HIGH_RES_SAMPLE_RATE_HZ) return
        state.servers.remove(item.track.id)
        // [2026-12-21] And back to its position: the replace starts the song at 0:00 on the phone (see
        // PlayerEventListener.retryCurrent). The first LOAD never noticed (castStartPositionMs), but a cast that failed before the TV
        // reported a position gave the phone back at 0:00.
        val position = localPlayer.currentPosition
        runCatching {
            localPlayer.replaceMediaItem(index, MediaItemUtils.withReresolve(item))
            if (position > 0L) localPlayer.seekTo(position)
        }
    }

    // The format the local decoder selected, or Format.NO_VALUE when nothing is decoding. Same
    // selection rule as FormatUtils' own (first selected track of the first audio group), spelled
    // out here rather than widening that file's private helper for one caller.
    private fun selectedAudioSampleRate(): Int = runCatching {
        localPlayer.currentTracks.groups
            .filter { it.type == C.TRACK_TYPE_AUDIO }
            .firstNotNullOfOrNull { group ->
                (0 until group.length).firstOrNull { group.isTrackSelected(it) }
                    ?.let { group.getTrackFormat(it).sampleRate }
            }
    }.getOrNull() ?: Format.NO_VALUE

    private fun setHiFiSuppressed(suppressed: Boolean) {
        runCatching {
            extensionPrefId(ExtensionType.MUSIC.name, DEEZER_EXTENSION_ID)
                .prefs(app.context)
                .edit { putBoolean(HIFI_CAST_OFF_KEY, suppressed) }
        }
    }

    init {
        setHiFiSuppressed(false)
    }

    /**
     * The phone's position at cast start, used by the FIRST LOAD of the session whenever it is
     * sent.
     *
     * ⚠⚠ WITHOUT THIS THE FIRST TRACK WOULD RESTART FROM ZERO ON THE TV
     * WHENEVER THE LOAD IS DEFERRED. The live position is read ONCE, at the
     * loadCurrentOnCast call in onCastStarted. If planFor finds no resolved server the LOAD does
     * not happen there; it happens on the next state.current emission, which arrives through
     * PlayerService with `positionMs = 0L` - correct for a track CHANGE and wrong for the one
     * track that was already playing.
     * ⚠️ THE RE-RESOLVE BELOW MAKES THAT THE NORMAL CASE, which is why
     * this is here. It was reachable before - casting while the current track had not resolved
     * yet - but harmless then, because an unresolved track is at position ~0 anyway.
     * ⚠️ CONSUMED IN [sendLoad], NOT WHERE IT IS READ, so every path to
     * the first LOAD gets it and the second LOAD cannot.
     */
    private var castStartPositionMs: Long? = null

    /**
     * [2026-12-21] Whether the TV should be playing, i.e. what playWhenReady is on the phone. Every LOAD starts playing or paused
     * by this alone, read in [sendLoad] because a LOAD can go out long after the press (a resolve, a file copy). The user's
     * rule: nothing starts on the TV unless Play is pressed, so Next and Previous while paused stay paused, and a cast started
     * from a paused phone loads paused. A song ending by itself leaves it true, so the next one plays.
     * Set at cast start ([startCastSession]), on a rejoin ([attachTo]), by every Play and Pause ([onPlayRequest]), and by the
     * TV's own remote (remoteListener's onPlayWhenReadyChanged).
     */
    private var wantPlaying = false

    /** [2026-12-21] Non-null while a resumed session is being looked at. See [onCastResumed]. */
    private var resumeCheck: Job? = null

    /** [2026-12-22] When the current resume began, and whether the phone was playing then. See [onCastResumed]. */
    private var resumingAtMs: Long? = null
    private var playingAtResume = false

    /** [2026-12-21] Stops the server when a suspended session does not come back. See [onCastSuspended]. */
    private var suspendedStop: Job? = null

    /**
     * [2026-12-21] What the TV was last given, kept on disk so a rejoin after Gladix was killed can tell its own song from
     * anything else. Direct plans only: every other URL dies with [localServer]. A hash, because the URL can be signed.
     * [CORRECTED 2026-12-21] Every plan now, plus the one before it: a rejoin that finds a song of ours on a dead server URL
     * must stop it, while media that is not ours is left alone ([isOurs]). Only a Direct one can be taken over ([songOnTv]).
     */
    private val lastLoad by lazy { app.context.getSharedPreferences("gladix_cast", Context.MODE_PRIVATE) }

    /** [2026-12-21] The cast position read before [stopReceiverMedia], which can reset it. Used by [onCastEnded]. */
    private var endingPositionMs: Long? = null

    /**
     * [2026-12-21] The last position the TV reported for the song it was given. The live position reads 0 once the TV's app has
     * closed or its song has failed, and [onCastEnded] then fell back to where the phone was when the cast STARTED.
     * Ignored until the current LOAD is ready ([loadTimeout] is null), so the previous song cannot write it.
     */
    private var lastCastPositionMs = 0L

    /**
     * [2026-12-21] True once [leaveSession] has started, so [stopReceiverMedia] leaves the TV's media alone. Reset when a session
     * starts or resumes, not when [leaveSession] returns, because onSessionEnding may arrive after that.
     */
    private var leavingTv = false
    private val progressListener = RemoteMediaClient.ProgressListener { progressMs, _ ->
        if (loadTimeout == null && progressMs > 0L) lastCastPositionMs = progressMs
    }

    private var remote: RemoteCastPlayer? = null
    private var wrapper: CastSwitchPlayer? = null
    private var mediaClient: RemoteMediaClient? = null

    private class PendingPermission(
        val sessionId: String?,
        val result: CompletableDeferred<PermissionResult>,
    )

    /**
     * ⚠⚠ THE LOCAL-NETWORK PROMPT THAT IS STILL ON SCREEN, HELD FOR TWO JOBS, AND
     * ONE OF THEM IS A RE-ENTRY GUARD. The wait can last [PERMISSION_TIMEOUT_MS] with the Cast
     * session connected and nothing of ours started, so:
     *   1. if the user disconnects or the receiver drops in that window, [onCastEnded] completes
     *      it with `sessionEnded` rather than leaving the coroutine parked until the timeout;
     *   2. non-null means "a prompt is already up", which is the ONLY thing standing between a
     *      second [onCastStarted] and a second dialog - see the guard there.
     * Main thread only, like every other field here.
     */
    private var pendingPermission: PendingPermission? = null

    /** What is on the receiver now, so the state.current observer cannot restart the same track. */
    private var castedMediaId: String? = null

    /**
     * ⚠⚠ THE mediaId OF A LOAD THAT HAS STARTED BUT NOT YET BEEN SENT, AND WITHOUT
     * IT A TRACK LOADS TWICE. [castedMediaId] is set in [sendLoad], which for a Materialise plan
     * is a file copy away - a window of a couple of hundred milliseconds in which PlayerService's
     * state.current observer calls [loadCurrentOnCast] again, finds castedMediaId still null and
     * starts the entire thing a second time.
     * ⚠️ MEASURED ON DEVICE 2026-10-18: two plans, two copies and two LOADs 150 ms
     * apart, and the SECOND won. It came from the observer, which passes pos=0, so the receiver
     * was told to start at the beginning of a track the phone was 63 s into - and the 63 s was
     * then also what onCastEnded could not restore. Claiming the id when the load STARTS closes
     * the window; it is cleared when that load lands, so a genuine retry is still possible.
     */
    private var pendingMediaId: String? = null

    /**
     * ⚠⚠ ORDERS LOADS THAT FINISH OUT OF ORDER, AND WITHOUT IT A STALE COPY CAN
     * OVERWRITE A NEWER ONE. A Materialise load completes a file copy some time after the event
     * that started it, so Next pressed mid-copy leaves TWO in flight - and nothing makes the
     * first one asked for the first one to finish, because they are different files of different
     * sizes on different threads. A callback whose generation is no longer the current one is
     * abandoned rather than sent.
     * ⚠️ [pendingMediaId] CANNOT DO THIS JOB. It answers "is this track already
     * being loaded", which is a different question from "is this load still the one we want" -
     * and the second is the one that decides whether a late callback may touch the receiver.
     * Bumped at both commit points: here, and in [sendLoad] for the synchronous path.
     */
    private var loadGeneration = 0

    /** A materialisation in flight, so a newer load can STOP it rather than race it. */
    private class Copy(
        val job: Job,
        val token: String,
        val mediaId: String,
        val generation: Int,
    )

    private var copy: Copy? = null

    /** Cancelled on the first STATE_READY after a load; fires if the receiver never gets there. */
    private var loadTimeout: Job? = null

    /** See [awaitStream]. The song it runs for is [awaitedMediaId]. */
    private var resolveLimit: Job? = null
    private var awaitedMediaId: String? = null

    /** See [armInboundWatch]. Cancelled by the next LOAD and by session end. */
    private var inboundWatch: Job? = null

    /**
     * ⚠️ THE TRANSIENT-ENDED GUARD, KEPT UNTIL DEVICE TESTING SAYS IT IS REDUNDANT.
     * RemoteCastPlayer reports STATE_ENDED between items - the previous one finished, the new one has
     * not started - so an unguarded "ENDED means advance" skips a track on every transition. The
     * idleReason path below is the precise signal (IDLE_REASON_FINISHED) and should make this
     * unnecessary, but both stay live until a drive confirms it.
     */
    private var lastLoadAtMs = 0L

    /**
     * mediaId -> what was prepared for it. Holds only what is on the receiver; see
     * [retainPrepared].
     */
    private val prepared = HashMap<String, Prepared>()

    private data class Prepared(
        val mediaId: String,
        val token: String,
        val plan: CastPlan,
        val item: MediaItem,
    )

    // ── Receiver signals ────────────────────────────────────────────────────────────────────────

    private val remoteListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            Log.d(TAG, "remote state=" + stateName(playbackState))
            when (playbackState) {
                Player.STATE_READY -> {
                    loadTimeout?.cancel()
                    loadTimeout = null
                    notePlayed()
                }

                Player.STATE_ENDED -> {
                    // [2026-12-22] Nothing given to the TV yet: see clientCallback.onStatusUpdated.
                    if (castedMediaId == null) return
                    val sinceLoad = System.currentTimeMillis() - lastLoadAtMs
                    if (sinceLoad >= TRANSIENT_ENDED_MS) advanceLocalQueue()
                    else Log.d(TAG, "ignoring transient ENDED " + sinceLoad + "ms after load")
                }

                else -> Unit
            }
        }

        // [2026-12-21] Play or pause pressed on the TV's own remote. The three checks keep out changes nobody made: a LOAD still
        // under way, the old song while the phone has already moved on, and a TV with no media, which RemoteCastPlayer
        // reports as playWhenReady = true (RemoteCastPlayer.java:1272, media3-cast 1.11.1).
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE || loadTimeout != null || !isTvOnCurrentSong()) return
            when (mediaClient?.playerState) {
                MediaStatus.PLAYER_STATE_PLAYING, MediaStatus.PLAYER_STATE_PAUSED,
                MediaStatus.PLAYER_STATE_BUFFERING -> wantPlaying = playWhenReady
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // One timer, one record: TrackingListener keeps its own 30 s PauseTimer and its
            // currentFlow-driven track identity. While casting the only thing it is missing is a
            // truthful "am I playing", because the local player it listens to is parked.
            tracking()?.onIsPlayingChanged(isPlaying)
        }
    }

    /**
     * ⚠⚠ THE ONLY PLACE A RECEIVER FAILURE IS VISIBLE. media3 drops idleReason entirely, so this
     * reads it off MediaStatus directly. IDLE_REASON_ERROR is a failed load or a decode the receiver
     * gave up on; IDLE_REASON_FINISHED is a clean end of item and advances the queue, which is the
     * exact signal the 3 s window above only approximates.
     */
    private val clientCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val status = mediaClient?.mediaStatus ?: return
            val playerState = status.playerState
            val idleReason = status.idleReason
            Log.d(TAG, "mediaStatus playerState=" + playerState + " idleReason=" + idleReason)
            notePlayed()
            if (playerState != MediaStatus.PLAYER_STATE_IDLE) return
            // [2026-12-22] Before our first LOAD of this cast, an idle TV is reporting about an older song. Acting on that would
            // skip a song on the phone or end the cast.
            if (castedMediaId == null) return
            when (idleReason) {
                MediaStatus.IDLE_REASON_ERROR -> {
                    Log.w(TAG, "receiver idle with ERROR - stopping")
                    failAndStop(R.string.cast_stopped)
                }

                MediaStatus.IDLE_REASON_FINISHED -> advanceLocalQueue()
                else -> Unit
            }
        }

        /**
         * ⚠⚠ THE RECEIVER'S OWN VERDICT ON OUR LOAD, AND THE ONLY PLACE IT ARRIVES.
         * The LOAD goes out through RemoteCastPlayer.setMediaItem, which issues
         * remoteMediaClient.load internally and consumes the PendingResult<MediaChannelResult>
         * itself - nothing in media3 1.11.0 surfaces that result, and its getPlayerError() is
         * unconditional null (RemoteCastPlayer.java:623-627). So the request's own status code and
         * message are NOT reachable without issuing the load ourselves, which would mean two load
         * paths for one item. This callback is the free half: whatever the receiver reports about
         * the media is delivered here, type and reason as strings plus the numeric
         * detailedErrorCode that distinguishes, for example, a fetch failure from a decode one.
         * Verified present in play-services-cast-framework 22.3.1 (RemoteMediaClient$Callback
         * .onMediaError) with the getters on MediaError in play-services-cast 22.3.1.
         *
         * ⚠️ LOG ONLY, DELIBERATELY. [onStatusUpdated] above already owns the failure
         * decision through IDLE_REASON_ERROR, and a second actor on the same event would race it
         * into a double stop. customData is also deliberately not logged: it is receiver-authored
         * and can echo the request, token and all.
         */
        override fun onMediaError(mediaError: MediaError) {
            Log.w(
                TAG, "receiver mediaError type=" + mediaError.type +
                    " reason=" + mediaError.reason +
                    " detailedCode=" + mediaError.detailedErrorCode +
                    " requestId=" + mediaError.requestId
            )
        }
    }

    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(castSession: CastSession, sessionId: String) {
            // [2026-12-22] This cast used the pick; a rejoin soon after must not count it again.
            CastSelection.clear()
            onCastStarted(sessionId)
        }

        // [2026-12-21] Not onCastStarted any more: a resume loads nothing. See [onCastResumed].
        // [CORRECTED 2026-12-22] A resume right after the user picked a device is a cast they started; that one does load. See
        // [onCastResumed].
        override fun onSessionResumed(castSession: CastSession, wasSuspended: Boolean) {
            leavingTv = false
            onCastResumed(castSession, wasSuspended)
        }

        override fun onSessionEnded(castSession: CastSession, error: Int) = onCastEnded()
        override fun onSessionSuspended(castSession: CastSession, reason: Int) = onCastSuspended()
        override fun onSessionStarting(castSession: CastSession) {
            leavingTv = false
            // [2026-12-22] A new cast: a check still running for an older, resumed one must not end it.
            resumeCheck?.cancel()
            resumeCheck = null
        }

        override fun onSessionEnding(castSession: CastSession) = stopReceiverMedia(castSession)
        override fun onSessionResuming(castSession: CastSession, sessionId: String) {
            resumingAtMs = SystemClock.elapsedRealtime()
            playingAtResume = isPhonePlaying()
        }
        override fun onSessionStartFailed(castSession: CastSession, error: Int) = onCastEnded()
        override fun onSessionResumeFailed(castSession: CastSession, error: Int) = onCastEnded()
    }

    /**
     * [2026-12-21] NOTHING OF OURS STAYS LOADED ON THE TV. Runs while the session is still connected, so a receiver that stays
     * open anyway has no song that Play services' own Cast control, a TV remote or another phone could start again. Needed as
     * well as CastOptionsProvider's stop option: RemoteCastPlayer.release calls endCurrentSession(false) (media3-cast 1.11.1).
     * Best effort: a session lost to the network cannot be told anything, and stop() is refused while a LOAD has no media
     * status yet. Closing the TV's app covers the second case, and LocalMediaServer.stop covers both for what we serve.
     */
    private fun stopReceiverMedia(castSession: CastSession) {
        if (leavingTv) return
        endingPositionMs = remote?.let { runCatching { it.currentPosition }.getOrNull() }
        runCatching { castSession.remoteMediaClient?.stop() }
    }

    // ── Remote to local (the system Output Switcher) ────────────────────────────────────────────

    /**
     * [2026-12-19] Moving a cast back to the phone from Android's Output Switcher (CastOptionsProvider's
     * setRemoteToLocalEnabled). Google's guide gives the order: onTransferring, onSessionEnding, onSessionEnded,
     * onTransferred. onSessionEnded runs [onCastEnded] as for any end, which parks the phone PAUSED at the cast position
     * and never resumes; only onTransferred below resumes, so the two cannot both start playback. A normal disconnect has
     * no transfer callbacks and stays paused.
     * Only the play state is read, from our own RemoteCastPlayer in onTransferring, before the session ends and the player
     * is released. The position is not: onCastEnded already seeks the phone to the cast position, and all of its work
     * (seek, pause, CastState.setCasting(false), session player swap) runs synchronously inside onSessionEnded, so it is
     * finished before onTransferred runs. SessionState's load data is not used: our receiver item is a proxy URL.
     */
    private var transferResume: Boolean? = null

    private val transferCallback = object : SessionTransferCallback() {
        override fun onTransferring(transferType: Int) {
            if (transferType != SessionTransferCallback.TRANSFER_TYPE_FROM_REMOTE_TO_LOCAL) return
            transferResume = remote?.let { runCatching { it.playWhenReady }.getOrDefault(false) }
        }

        override fun onTransferred(transferType: Int, sessionState: SessionState) {
            if (transferType != SessionTransferCallback.TRANSFER_TYPE_FROM_REMOTE_TO_LOCAL) return
            val playing = transferResume ?: return
            transferResume = null
            if (CastState.isCasting) return
            if (playing) runCatching { localPlayer.play() }
        }

        override fun onTransferFailed(transferType: Int, transferFailedReason: Int) {
            transferResume = null
        }
    }

    /**
     * [2026-12-22] A Cast device picked in Android's output switcher: from our device box, the media card, quick settings or the
     * lock screen, which all open the same one. SELECTION_SOURCE_SYSTEM only. SELECTION_SOURCE_APP is not counted: the Cast
     * framework's own rejoin has it too, and our picker records its own taps. PROVIDER and UNKNOWN are not a user.
     * Read (mediarouter 1.9.0-beta01, MediaRoute2Provider.TransferCallback): Android 15+ reports the system's own transfer
     * reason; before that it is any transfer this app did not ask for, and Android drops sessions nobody asked for
     * (AOSP MediaRouter2ServiceImpl.onSessionCreatedOnHandler). SessionTransferCallback cannot tell us: its only type is
     * remote to local.
     */
    private val routeCallback = object : MediaRouter.Callback() {
        override fun onRouteSelected(
            router: MediaRouter, selectedRoute: MediaRouter.RouteInfo, requestedRoute: MediaRouter.RouteInfo,
            selectionInfo: SelectionInfo
        ) {
            // The phone itself is reported here too when a cast is moved back to it.
            if (selectedRoute.isDefault || selectedRoute.isBluetooth) return
            if (selectionInfo.selectionSource == SelectionInfo.SELECTION_SOURCE_SYSTEM) CastSelection.record()
        }
    }

    // ── Registration ────────────────────────────────────────────────────────────────────────────

    /**
     * ⚠️ A NO-OP WHEN THE DEVICE CANNOT CAST, AND IT COSTS NO CastContext BEYOND THE CHECK.
     * CastAvailability returns null when Play Services is missing or stale, in which case no Cast code
     * runs again - requirement 7's "no crash, no button" in one branch.
     * [CORRECTED 2026-11-23] "Costs no CastContext beyond the check" is wrong: CastAvailability.castContext calls
     * CastContext.getSharedInstance once the check passes, so this starts the Cast framework, and PlayerService calls it on
     * every service creation. See the correction at CastAvailability.
     */
    fun register() {
        val context = CastAvailability.castContext(app.context) ?: return
        runCatching {
            context.sessionManager.addSessionManagerListener(sessionListener, CastSession::class.java)
        }
        runCatching { context.addSessionTransferCallback(transferCallback) }
        // [2026-12-22] No flags: it only listens and starts no device search.
        runCatching {
            context.mergedSelector?.let { MediaRouter.getInstance(app.context).addCallback(it, routeCallback) }
        }
        Log.d(TAG, "session listener registered")
        // [2026-12-21] The Cast framework rejoins by itself and can finish before this service exists, so onSessionResumed
        // would never reach us and the TV would be connected with nothing here controlling it.
        runCatching { context.sessionManager.currentCastSession }.getOrNull()
            ?.takeIf { runCatching { it.isConnected }.getOrDefault(false) }
            ?.let { onCastResumed(it, wasSuspended = false) }
    }

    fun unregister() {
        // [2026-12-21] First, while our listener is still attached: a service destroyed mid-cast (Gladix swiped away with "close
        // player" on) now ends the session as Stop casting does. It used to remove the listener and then only release the
        // player, so nothing told the TV to stop. An unanswered local-network prompt has a connected session too.
        // [2026-12-21] Also a session suspended or still being looked at after a resume: nothing would be left to finish it.
        // [2026-12-21] Still being looked at: what the TV last reported decides whether it is stopped or left alone.
        if (resumeCheck != null) endResumed(
            runCatching {
                CastAvailability.castContext(app.context)?.sessionManager?.currentCastSession?.remoteMediaClient?.mediaStatus
            }.getOrNull()
        )
        else if (CastState.isCasting || pendingPermission != null || remote != null) endSession()
        val context = CastAvailability.castContext(app.context) ?: return
        runCatching {
            context.sessionManager
                .removeSessionManagerListener(sessionListener, CastSession::class.java)
        }
        runCatching { context.removeSessionTransferCallback(transferCallback) }
        runCatching { MediaRouter.getInstance(app.context).removeCallback(routeCallback) }
        transferResume = null
    }

    // ── Session start ───────────────────────────────────────────────────────────────────────────

    /**
     * ⚠⚠ THE PERMISSION GATE, AND IT RUNS BEFORE THE SERVER BINDS RATHER THAN
     * BEFORE THE LOAD. On Android 17 (API 37) with targetSdk 37, the receiver cannot open a TCP
     * connection IN to [LocalMediaServer] without ACCESS_LOCAL_NETWORK, and a missing grant does
     * not error - the connection TIMES OUT. Build 1141 is exactly that shape: a registered plan, a
     * materialised 6.4 MB file, contentId=sameAsUrl on the wire, playerState=5 on the receiver,
     * NOT ONE "accept from" line, and our own 15 s load timeout. Metadata and artwork arrived
     * because neither comes from us - control goes through Play Services and the cover is a CDN
     * URL the receiver fetches itself.
     * ⚠️ ASKED HERE AND NOWHERE ELSE, WHICH IS THE PRODUCT DECISION: the user has
     * just picked a Cast device, so the prompt has a reason the user can see. At app start it
     * would be an unexplained network-permission dialog on every first launch, and most users
     * never cast. The cost is that the first cast of a fresh install shows a dialog mid-connect.
     * ⚠️ AND BEFORE [LocalMediaServer.start] SPECIFICALLY. Binding first would
     * leave a listening socket nothing can reach, and the purge it dispatches would run for a
     * session that is about to be refused.
     */
    // [2026-12-22] [playing]: true when the phone was playing as a resumed cast began, or null to read it when the cast starts.
    private fun onCastStarted(sessionId: String?, playing: Boolean? = null) {
        if (CastState.isCasting) return
        // AA and Cast are mutually exclusive. Refused here rather than by hiding the button, because
        // a session can be started from the TV or another phone - the button is not the only entry.
        if (isAndroidAutoConnected()) {
            Log.w(TAG, "refusing session: Android Auto connected")
            message(R.string.cast_refused_android_auto)
            endSession()
            return
        }
        // ⚠⚠ A PROMPT ALREADY UP MEANS DROP THIS CALL, BECAUSE isCasting IS FALSE
        // FOR THE WHOLE WAIT AND THE GUARD AT THE TOP OF THIS FUNCTION THEREFORE DOES NOT HOLD.
        // Two routes reach here twice for one connection: onSessionStarted and onSessionResumed
        // both call this, and a disconnect/reconnect inside the wait produces a second start. Two
        // prompts would be bad on its own; worse is that the second would OVERWRITE this field,
        // orphaning the first deferred - which nothing then completes, so it waits out the full
        // two minutes and ends with `timeout` -> endSession(), killing the session the SECOND
        // prompt had just been granted for.
        // ⚠️ THE DROPPED CALL IS NOT RE-QUEUED, AND THAT IS THE ACCEPTED TRADE.
        // If the pending prompt belongs to a session that has since been replaced, its own
        // stale-session guard below refuses to start and the user re-taps - one lost tap in a
        // double fault, against a guaranteed-correct state. `same=` in the line says which case
        // it was, so a capture can show if the same-session half ever actually happens.
        val inFlight = pendingPermission
        if (inFlight != null) {
            Log.w(
                TAG, "ignoring session start: local-network prompt in flight (same=" +
                    (inFlight.sessionId == sessionId) + ")"
            )
            return
        }
        if (localNetworkState() != LOCAL_NET_DENIED) return startCastSession(playing)
        // ⚠⚠ NO ACTIVITY MEANS NO PROMPT, AND subscriptionCount IS HOW WE KNOW
        // RATHER THAN GUESS. A session can start from the TV or the notification with our UI
        // backgrounded, and the broker is PermsUtils.setupPermissionRequests behind
        // ContextUtils.observe - lifecycle-gated to STARTED, so the emission would simply be
        // dropped (the same gap App.messageFlow's note describes). Waiting on a deferred nobody
        // will complete is the 15 s spinner again with two extra minutes on it, so the absence of
        // a collector is answered immediately. See App.permissionRequestFlow, where this check is
        // part of the contract rather than an optimisation.
        if (app.permissionRequestFlow.subscriptionCount.value == 0) {
            Log.w(TAG, "refusing session: localNetwork=noUi")
            failAndStop(R.string.cast_needs_local_network_foreground)
            return
        }
        val request = PermissionRequest(
            Manifest.permission.ACCESS_LOCAL_NETWORK, CompletableDeferred()
        )
        pendingPermission = PendingPermission(sessionId, request.result)
        Log.d(TAG, "requesting local-network permission")
        scope.launch {
            app.permissionRequestFlow.emit(request)
            // The broker completes this on every path, including a cancelled dialog, and
            // [onCastEnded] completes it if the session goes away - so the timeout is a backstop
            // for a collector that dies mid-dialog, not the normal exit.
            val result = withTimeoutOrNull(PERMISSION_TIMEOUT_MS) { request.result.await() }
            withContext(Dispatchers.Main) {
                if (pendingPermission?.result === request.result) pendingPermission = null
                val outcome = result?.outcome ?: "timeout"
                Log.d(TAG, "local-network permission -> " + outcome)
                if (outcome == PERMISSION_SESSION_ENDED) return@withContext
                if (result?.granted != true) {
                    // ⚠️ A PERMANENT DENIAL NEEDS A WAY OUT, because the system
                    // will not show the dialog again - the same answer checkAppPermissions gives a
                    // refusal, routed through the snackbar's action instead of a dialog.
                    // ⚠️ AND activityDestroyed IS NOT A REFUSAL. The prompt was
                    // torn down by a rotation or a theme change (see
                    // PermsUtils.setupPermissionRequests), so the user decided nothing and the
                    // honest message is "try again" rather than "you denied this".
                    when (outcome) {
                        "deniedPermanently" -> messageWithSettings()
                        "activityDestroyed" -> message(R.string.cast_needs_local_network_retry)
                        else -> message(R.string.cast_needs_local_network)
                    }
                    endSession()
                    return@withContext
                }
                // ⚠⚠ THE SESSION MAY HAVE ENDED WHILE THE DIALOG WAS UP, AND
                // STARTING ON A DEAD SESSION IS WORSE THAN NOT STARTING. Up to two minutes can
                // pass here with the receiver connected and nothing of ours attached, so the
                // grant is re-validated against the framework rather than assumed: the current
                // session must exist, be connected, and - when we were given an id - be the same
                // one. CastState.isCasting is checked too, for the disconnect/reconnect case where
                // a SECOND onCastStarted already got through on a later grant.
                val current = runCatching {
                    CastAvailability.castContext(app.context)?.sessionManager?.currentCastSession
                }.getOrNull()
                val connected = current != null &&
                    runCatching { current.isConnected }.getOrDefault(false) &&
                    (sessionId == null ||
                        runCatching { current.sessionId }.getOrNull() == sessionId)
                if (!connected || CastState.isCasting) {
                    Log.w(
                        TAG, "permission result for ended session (connected=" + connected +
                            " casting=" + CastState.isCasting + ")"
                    )
                    return@withContext
                }
                startCastSession(playing)
            }
        }
    }

    /** Everything the session needs once the local-network question is settled. */
    private fun startCastSession(playingAtStart: Boolean?) {
        // [2026-12-21] Before installCast, which parks the phone player. "Not playing" is Media3's own test for showing a Play
        // button: paused, stopped by an error, or at the end of the queue. After a local-network prompt this is the state
        // when the user has answered it, since the phone can still be paused or started while the prompt is up.
        val playing = playingAtStart ?: isPhonePlaying()
        if (!installCast()) return
        wantPlaying = playing
        loadCurrentOnCast(localPlayer.currentPosition, force = true)
    }

    private fun isPhonePlaying() = !Util.shouldShowPlayButton(localPlayer)

    private fun isTvOnCurrentSong() = castedMediaId != null && castedMediaId == localPlayer.currentMediaItem?.mediaId

    /**
     * [2026-12-21] Every Play and Pause made while casting; see [wantPlaying]. Returns whether to pass it on to the TV. A Play is
     * not passed on while the TV still holds another song: it would start the OLD song until the new one's LOAD arrives,
     * and that LOAD starts playing by itself.
     */
    private fun onPlayRequest(play: Boolean): Boolean {
        wantPlaying = play
        return !play || isTvOnCurrentSong()
    }

    /**
     * Server, cast player, flags and session player, for a new cast and, since 2026-12-21, for one taken over after a resume.
     * Sends nothing to the TV. [attach]: the song is already on the TV, so there is no first LOAD to prepare. False when it
     * could not be set up; the session has been ended by then.
     */
    private fun installCast(attach: Boolean = false): Boolean {
        suspendedStop?.cancel()
        suspendedStop = null
        // [2026-12-21] A server kept through a suspension can hold an address the phone no longer has; start() would keep it.
        if (localServer.isRunning && !localServer.hasCurrentAddress()) localServer.stop()
        // What was prepared before a suspension points at that server; the next song must not be sent with a dead URL.
        if (!localServer.isRunning) {
            prepared.clear()
            store.retain(emptySet())
        }
        if (!localServer.start()) {
            Log.w(TAG, "refusing session: no Wi-Fi address to bind")
            message(R.string.cast_needs_wifi)
            endSession()
            return false
        }
        // [2026-12-21] The one kept by [onCastSuspended], if any. Never released here: release() ends the session.
        val castPlayer = remote ?: runCatching { RemoteCastPlayer.Builder(app.context).build() }.getOrNull()
        if (castPlayer == null) {
            Log.w(TAG, "refusing session: RemoteCastPlayer could not be built")
            message(R.string.cast_stopped)
            endSession()
            return false
        }
        Log.d(TAG, "session starting localNetwork=" + localNetworkState())
        remote = castPlayer
        castPlayer.addListener(remoteListener)
        mediaClient = CastAvailability.castContext(app.context)
            ?.sessionManager?.currentCastSession?.remoteMediaClient
        runCatching { mediaClient?.registerCallback(clientCallback) }
        runCatching { mediaClient?.addProgressListener(progressListener, PROGRESS_PERIOD_MS) }

        // Flag first, so every gate - ShufflePlayer.play, the crossfade arm, the watchdog - is closed
        // before anything else moves.
        endingPositionMs = null
        CastState.setCasting(true)
        // BEFORE loadCurrentOnCast below, which is what resolves the stream: set after it, the
        // first cast track would already have been requested in HiFi. See [setHiFiSuppressed].
        setHiFiSuppressed(true)
        // Read BEFORE the re-resolve and before pause(), and used by whichever round of
        // loadCurrentOnCast ends up sending the first LOAD - see [castStartPositionMs].
        castStartPositionMs = if (attach) null else
            runCatching { localPlayer.currentPosition }.getOrNull()?.takeIf { it != C.TIME_UNSET }
        if (!attach) reresolveIfHighRes()
        abortCrossfade()
        runCatching { localPlayer.pause() }
        tracking()?.castSource = castPlayer

        val switch = CastSwitchPlayer(localPlayer, castPlayer, ::onPlayRequest)
        wrapper = switch
        val mediaSession = session()
        if (mediaSession == null) {
            Log.w(TAG, "no media session; unwinding")
            onCastEnded()
            return false
        }
        // [2026-12-21] Before the swap. The cast player is IDLE until its first LOAD, and under NEVER that removes the media
        // notification and ends the foreground; with Gladix in the background Android then refuses to start it again.
        // It can only KEEP a foreground that is still there: Media3 gives it up 10 minutes after a pause, and a cast started from
        // the lock screen later than that cannot get it back.
        keepIdleNotification(true)
        runCatching { mediaSession.player = switch }
        return true
    }

    // ── Session resume ──────────────────────────────────────────────────────────────────────────

    /**
     * [2026-12-21] A RESUME LOADS NOTHING AND STARTS NOTHING. The Cast framework rejoins by itself (after a lost connection, or
     * when Gladix is opened again), so the user may have asked for nothing. The TV's own status decides, read fresh:
     *  - still on the song Gladix gave it, and able to go on fetching it: [attachTo] takes over the controls and leaves the
     *    play state and position alone;
     *  - anything else (idle, failed, no answer in [RESUME_STATUS_MS], another song, a URL only a stopped server could serve,
     *    no saved queue): the session is ended, which stops the TV, and the phone stays paused.
     * Playing on the phone by now is the user's newer choice: the cast ends and the phone is left playing.
     * [CORRECTED 2026-12-21] Ending stops the TV only when it is on our song. Anything else on it, or no answer, and Gladix only
     * disconnects ([endResumed]). Android Auto and a denied local network are therefore checked after the TV has answered.
     * [2026-12-21] A TV still waiting for data is taken over only if it had already played this song in this cast ([hasPlayed]).
     * If not, the LOAD was still on its way when Gladix was killed, and taking over would let the song start by itself.
     * [CORRECTED 2026-12-22] "A RESUME LOADS NOTHING" IS TRUE ONLY WHEN THE USER PICKED NO DEVICE. After Gladix was killed during a
     * cast, picking a TV resumes that cut-off session instead of starting one (Google's SessionManager reference), so the
     * user's cast came here, was only disconnected, and left the TV's app open and empty (build 1210, every time after a
     * force-stop). Two kinds now:
     *  - the user picked a device just before ([CastSelection]): [onUserResumed] loads the current song, as a new cast does;
     *  - everything else, including any pick that could not be seen and every return after a lost connection ([wasSuspended]):
     *    all of the above, unchanged. Nothing is loaded, and music never moves from the phone to the TV.
     */
    private fun onCastResumed(castSession: CastSession, wasSuspended: Boolean) {
        val picked = CastSelection.take(resumingAtMs ?: SystemClock.elapsedRealtime()) && !wasSuspended
        val wasPlaying = playingAtResume
        resumingAtMs = null
        playingAtResume = false
        if (CastState.isCasting || pendingPermission != null || resumeCheck != null) return
        if (picked) return onUserResumed(castSession, wasPlaying)
        resumeCheck = scope.launch(Dispatchers.Main) {
            val status = freshStatus(castSession)
            val url = status?.let(::urlOnTv)
            val alive = when (status?.playerState) {
                MediaStatus.PLAYER_STATE_PLAYING, MediaStatus.PLAYER_STATE_PAUSED -> true
                MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.PLAYER_STATE_LOADING -> url != null && hasPlayed(url)
                else -> false
            }
            val mediaId = if (alive && url != null) songOnTv(url) else null
            // The saved queue is applied some time after the service starts. Never decide on an empty one.
            if (mediaId != null) awaitSavedQueue()
            resumeCheck = null
            if (status == null || mediaId == null || isAndroidAutoConnected() || localPlayer.playWhenReady ||
                localNetworkState() == LOCAL_NET_DENIED || localPlayer.currentMediaItem?.mediaId != mediaId
            ) endResumed(status) else attachTo(castSession, mediaId, status)
        }
    }

    /**
     * [2026-12-22] A cast the user started that Google delivered as a resume. As a new cast: the current song, playing or paused like
     * the phone, whatever is on the TV. [wasPlaying] is from when the resume began, because the phone was found paused by the
     * time it finished (build 1210, cause not found). With no queue to cast there is nothing to load, and the cast ends.
     */
    private fun onUserResumed(castSession: CastSession, wasPlaying: Boolean) {
        resumeCheck = scope.launch(Dispatchers.Main) {
            awaitSavedQueue()
            resumeCheck = null
            if (localPlayer.mediaItemCount == 0) endResumed(castSession.remoteMediaClient?.mediaStatus)
            else onCastStarted(runCatching { castSession.sessionId }.getOrNull(), true.takeIf { wasPlaying })
        }
    }

    private suspend fun awaitSavedQueue() {
        withTimeoutOrNull(RESUME_QUEUE_MS) {
            while (localPlayer.mediaItemCount == 0) delay(RESUME_POLL_MS)
        }
    }

    /**
     * [2026-12-21] Ends a resumed session that is not taken over. Our song on the TV: stop it, as Stop casting does. Anything else:
     * disconnect and leave the TV as it is (Google's sender checklist, "Sender stops cast" A). No answer, and an open app with
     * nothing loaded, count as anything else: there is no proof that it is ours.
     * ANOTHER CONNECTED PHONE CANNOT BE SEEN: the Cast SDK has no public sender count (play-services-cast and cast-framework,
     * read with javap). It shows here only by what it loads, which is then not ours.
     */
    private fun endResumed(status: MediaStatus?) {
        if (status != null && isOurs(status)) endSession() else leaveSession()
    }

    private fun urlOnTv(status: MediaStatus): String? = status.mediaInfo?.let { it.contentUrl ?: it.contentId }

    /** Whether the TV holds the last LOAD, or the one before it when the last never reached the TV. */
    private fun isOurs(status: MediaStatus): Boolean {
        val hash = urlOnTv(status)?.hashCode() ?: return false
        return listOf(LAST_LOAD_URL, LAST_LOAD_PREVIOUS_URL)
            .any { lastLoad.contains(it) && lastLoad.getInt(it, 0) == hash }
    }

    private fun hasPlayed(url: String): Boolean = lastLoad.getBoolean(LAST_LOAD_PLAYED, false) &&
        lastLoad.contains(LAST_LOAD_URL) && lastLoad.getInt(LAST_LOAD_URL, 0) == url.hashCode()

    /**
     * [2026-12-21] Saves that the TV has played the current LOAD, the first time it reports PLAYING for it. Ignored until the LOAD
     * is ready ([loadTimeout] is null), so a late report about the previous one cannot set it; STATE_READY asks again.
     */
    private fun notePlayed() {
        val status = mediaClient?.mediaStatus ?: return
        if (loadTimeout != null || status.playerState != MediaStatus.PLAYER_STATE_PLAYING) return
        if (lastLoad.getBoolean(LAST_LOAD_PLAYED, false) || !lastLoad.contains(LAST_LOAD_URL)) return
        if (urlOnTv(status)?.hashCode() != lastLoad.getInt(LAST_LOAD_URL, 0)) return
        lastLoad.edit { putBoolean(LAST_LOAD_PLAYED, true) }
    }

    /** Null when the TV did not answer, or answered that it has no media. */
    private suspend fun freshStatus(castSession: CastSession): MediaStatus? {
        val client = castSession.remoteMediaClient ?: return null
        val answered = CompletableDeferred<Boolean>()
        runCatching { client.requestStatus().setResultCallback { answered.complete(it.status.isSuccess) } }
            .onFailure { answered.complete(false) }
        if (withTimeoutOrNull(RESUME_STATUS_MS) { answered.await() } != true) return null
        return client.mediaStatus
    }

    /** The mediaId of the song Gladix loaded as [url], if the TV can still fetch it; null for anything else. */
    private fun songOnTv(url: String): String? {
        if (localServer.canServe(url))
            return prepared.values.firstOrNull { it.item.localConfiguration?.uri?.toString() == url }?.mediaId
        return lastLoad.getString(LAST_LOAD_ID, null)
            ?.takeIf { lastLoad.getBoolean(LAST_LOAD_DIRECT, false) && lastLoad.getInt(LAST_LOAD_URL, 0) == url.hashCode() }
    }

    private fun attachTo(castSession: CastSession, mediaId: String, status: MediaStatus) {
        // Before the cast flag goes up: PlayerService's state.current observer asks for a LOAD of any other song.
        castedMediaId = mediaId
        wantPlaying = status.playerState != MediaStatus.PLAYER_STATE_PAUSED
        if (!installCast(attach = true)) return
        lastCastPositionMs =
            runCatching { castSession.remoteMediaClient?.approximateStreamPosition }.getOrNull() ?: 0L
        when (status.playerState) {
            MediaStatus.PLAYER_STATE_PLAYING -> {
                notePlayed()
                tracking()?.onIsPlayingChanged(true)
            }
            MediaStatus.PLAYER_STATE_PAUSED -> Unit
            // Waiting for data in a song it had already played. As long as a new LOAD gets, then the cast stops with a message.
            else -> armLoadTimeout()
        }
    }

    /**
     * [2026-12-21] A lost connection to the TV, which the Cast framework tries to restore. The phone is parked paused at the cast
     * position and is usable at once, as before. New: the session is not ended, so a rejoin can happen. That means keeping
     * [remote] (its release() ends the session), what was loaded, and the server, since the TV may still be playing from it.
     * The server stops after [SUSPENDED_SERVER_MS]; a later rejoin then finds a song it cannot serve and ends.
     */
    private fun onCastSuspended() {
        if (!CastState.isCasting) {
            resumeCheck?.cancel()
            resumeCheck = null
            // An unanswered local-network prompt: nothing of ours has started, so there is nothing to keep.
            if (remote == null) onCastEnded()
            return
        }
        parkOnPhone()
        suspendedStop?.cancel()
        suspendedStop = scope.launch(Dispatchers.Main) {
            delay(SUSPENDED_SERVER_MS)
            if (!CastState.isCasting) localServer.stop()
        }
    }

    // ── One track at a time ─────────────────────────────────────────────────────────────────────

    /**
     * Called by PlayerService on every state.current emission while casting, and once at session
     * start with the live position.
     *
     * ⚠️ EVERY EMISSION IS PASSED IN, INCLUDING THE UNLOADED ONE, and [castedMediaId]
     * plus [pendingMediaId] decide - the first is what the receiver has, the second what it is
     * about to be given.
     * state.current emits at least twice per track - once unloaded, once after the stream resolves -
     * and it is the LOADED one that matters, because before it state.servers has no entry. Keying the
     * observer on mediaId alone would miss it; guarding here instead means an unresolved track simply
     * retries when its resolution lands.
     */
    fun loadCurrentOnCast(positionMs: Long, force: Boolean = false) {
        if (!CastState.isCasting) return
        val current = state.current.value?.mediaItem ?: return
        if (!force && (current.mediaId == castedMediaId || current.mediaId == pendingMediaId)) {
            cancelResolveLimit()
            return
        }

        // See [castStartPositionMs]: the session's first LOAD uses the position the phone was at
        // when casting started, whichever round of this function ends up sending it.
        val startPos = castStartPositionMs ?: positionMs
        prepared[current.mediaId]?.let { ready ->
            cancelResolveLimit()
            sendLoad(ready, startPos)
            return
        }
        val plan = planFor(current) ?: return awaitStream(current.mediaId)
        cancelResolveLimit()
        if (plan is CastPlan.Refused) {
            Log.w(TAG, "refusing track: " + plan.reason)
            message(
                when (plan.reason) {
                    CastPlan.Reason.DRM -> R.string.cast_unsupported_drm
                    CastPlan.Reason.MANIFEST_WITH_HEADERS,
                    CastPlan.Reason.UNKNOWN_SOURCE -> R.string.cast_unsupported_stream
                }
            )
            endSession()
            return
        }
        // Before anything is claimed: a newer load supersedes whatever copy is running, and
        // cancelCopy releases that copy's pendingMediaId - so it runs first and this load's own
        // claims cannot be cleared by it.
        cancelCopy("superseded")
        pendingMediaId = current.mediaId
        val generation = ++loadGeneration
        prepare(current, plan, generation) { ready ->
            // Cleared BEFORE the staleness check, and only when it still names this load: a
            // discarded load must not leave its own id parked in pendingMediaId, or the guard
            // above would refuse to ever load that track again.
            if (pendingMediaId == current.mediaId) pendingMediaId = null
            if (generation != loadGeneration) {
                Log.d(
                    TAG, "discarding stale load gen=" + generation + " now=" + loadGeneration +
                        " mediaId=" + hash(current.mediaId)
                )
                // The finished file is unreferenced the moment this load is abandoned - it was
                // never put in [prepared] - so retainPrepared is what deletes it. A copy still
                // running is untouched: CastStreamStore.retain only sees COMPLETED files.
                if (ready != null) retainPrepared()
                return@prepare
            }
            if (ready == null) failAndStop(R.string.cast_stopped)
            else sendLoad(ready, startPos)
        }
    }

    /**
     * [2026-12-21] The current song has no stream yet. Makes sure the phone's player is getting one, and ends the cast with the
     * usual message if it has none after [RESOLVE_LIMIT_MS].
     * Why: after Gladix is force-stopped and rejoins a cast, the restored queue is set but never prepared (PlayerCallback's restore),
     * and only a prepared player resolves. The next song then never got a stream: no LOAD, so no [armLoadTimeout] either, and
     * the cast sat there silently.
     * PREPARING NEVER PLAYS: the phone is paused first, prepare() does not touch playWhenReady, and ShufflePlayer refuses every play
     * while casting. A no-op on a player that is already prepared, the normal Next. Not after an error, which prepare() would
     * clear and repeat on every emission: PlayerEventListener.onPlayerError makes its one retry, then the limit decides.
     */
    private fun awaitStream(mediaId: String) {
        if (localPlayer.playerError == null) runCatching {
            localPlayer.pause()
            localPlayer.prepare()
        }
        // One limit per song: later emissions for the same song do not extend it.
        if (awaitedMediaId == mediaId && resolveLimit?.isActive == true) return
        resolveLimit?.cancel()
        awaitedMediaId = mediaId
        resolveLimit = scope.launch {
            delay(RESOLVE_LIMIT_MS)
            withContext(Dispatchers.Main) {
                if (!CastState.isCasting || awaitedMediaId != mediaId) return@withContext
                failAndStop(R.string.cast_stopped)
            }
        }
    }

    private fun cancelResolveLimit() {
        resolveLimit?.cancel()
        resolveLimit = null
        awaitedMediaId = null
    }

    /** Null when the item has no resolved server yet - not an error; its resolution re-enters here. See [awaitStream]. */
    private fun planFor(item: MediaItem): CastPlan? {
        val server = state.servers[item.track.id]?.getOrNull() ?: return null
        val source = server.sources.firstOrNull()
            ?: return CastPlan.Refused(CastPlan.Reason.UNKNOWN_SOURCE)
        // ⚠️ serverIndex CAN BE THE DOWNLOAD PSEUDO-INDEX, WHICH IS EXACTLY servers.size.
        // selectServerIndex returns it to mean "play the downloaded file", so indexing track.servers
        // with it yields null - and that is correct here rather than a bug to route around, because
        // the Streamable is only the MIME ladder's LAST-RESORT label and the route is already known
        // from the source itself (a file:// url). selectServerIndex is deliberately untouched.
        val streamable = item.track.servers.getOrNull(item.serverIndex)
        val key = CastMediaItemBuilder.keyFor(item.track, item.extensionId)
        return CastPlan.planFor(source, streamable, key)
    }

    /**
     * Registers the plan, materialises if the plan needs it, and hands back a [Prepared] on the main
     * thread. [onReady] gets null when anything failed, having logged why.
     */
    private fun prepare(
        item: MediaItem,
        plan: CastPlan,
        generation: Int,
        onReady: (Prepared?) -> Unit,
    ) {
        val url = if (plan is CastPlan.Direct) plan.url else localServer.urlForPlan(plan)
        if (url == null) {
            Log.w(TAG, "no url for plan=" + plan.javaClass.simpleName)
            onReady(null)
            return
        }
        // ⚠⚠ NOT THE LAST PATH SEGMENT - THAT IS NOW track.<ext>. The server owns the
        // shape and reads its own token back; deriving it here by hand is what would silently
        // materialise under "track.flac" and then 404 when the real token was served. Direct
        // plans carry a foreign URL, where this value is only a map key and a log hash.
        val token = LocalMediaServer.tokenOf(url)
        if (plan !is CastPlan.Materialise) {
            val built = CastMediaItemBuilder.build(item.track, plan, url)
            onReady(built?.let { Prepared(item.mediaId, token, plan, it) })
            return
        }
        val source = state.servers[item.track.id]?.getOrNull()?.sources?.firstOrNull()
        val job = scope.launch(Dispatchers.IO) {
            // ⚠️ THE COPY POLLS THIS ONCE PER BUFFER - see the cancellation point in
            // CastStreamStore.materialise. Cancelling a coroutine cannot interrupt a blocking
            // read, so handing the flag in is the only thing that makes a cancel stop a download.
            val file = store.materialise(token, plan.key) { !isActive }
            withContext(Dispatchers.Main) {
                // Finished, so no longer cancellable: release the slot unless a newer copy has
                // already taken it.
                if (copy?.generation == generation) copy = null
                if (file == null) {
                    onReady(null)
                    return@withContext
                }
                // Now that bytes exist the container can be sniffed, which is the only REAL mime
                // signal a Raw source has - it carries no uri, no type and no extension. This
                // replaces the label guess with a fact before the receiver is told anything.
                val header = store.headerBytes(file)
                val finalPlan =
                    if (source == null) plan
                    else plan.copy(mime = CastPlan.mimeFor(source, null, header))
                val built = CastMediaItemBuilder.build(item.track, finalPlan, url)
                onReady(built?.let { Prepared(item.mediaId, token, finalPlan, it) })
            }
        }
        // After launch, deliberately: the body cannot reach its Main section until this function
        // returns, because that section is queued on the looper this is running on.
        copy = Copy(job, token, item.mediaId, generation)
    }

    /**
     * [2026-12-22] THE FIRST CAST AFTER GLADIX STARTS HAS TO WAIT FOR THE CAST PLAYER'S LINK TO THE TV, or its LOAD is dropped on
     * the phone (1211: the TV app opened and stayed empty until [armLoadTimeout], on two TVs; later casts in the same process
     * worked). RemoteCastPlayer takes its session from media3's own Cast singleton, not from our CastContext. The first player
     * built in a process starts that singleton's setup, which finishes in a later main-thread message (Cast.java:209-214,
     * media3-cast 1.11.2), and until then setMediaItem returns without doing or reporting anything
     * (RemoteCastPlayer.java:1577).
     * Every load goes out through [sendLoad], so asking there covers a new cast, [onUserResumed] and a copy that finishes
     * early. Nothing is claimed yet ([castedMediaId], [castStartPositionMs] and [lastLoad] are untouched), so the load made
     * when the link arrives is an ordinary first one: the current song, the same position, and [wantPlaying] as it is then.
     * [armLoadTimeout] is the backstop, armed once per wait, so a second request during the wait does not extend it. It is
     * cancelled when the link arrives, because a song still being resolved or copied then has its own limits.
     */
    private fun awaitCastLink(castPlayer: RemoteCastPlayer) {
        if (loadTimeout?.isActive != true) armLoadTimeout()
        castPlayer.setSessionAvailabilityListener(object : SessionAvailabilityListener {
            override fun onCastSessionAvailable() {
                castPlayer.setSessionAvailabilityListener(null)
                // Posted: this is called from inside setCastSession, before the player has registered its own callbacks.
                scope.launch(Dispatchers.Main) {
                    if (!CastState.isCasting || remote !== castPlayer) return@launch
                    loadTimeout?.cancel()
                    loadTimeout = null
                    loadCurrentOnCast(localPlayer.currentPosition, force = true)
                }
            }

            override fun onCastSessionUnavailable() = Unit
        })
    }

    private fun sendLoad(ready: Prepared, positionMs: Long) {
        val castPlayer = remote ?: return
        if (!castPlayer.isCastSessionAvailable) {
            // Kept, so a finished copy is not made again.
            prepared[ready.mediaId] = ready
            return awaitCastLink(castPlayer)
        }
        val play = wantPlaying
        // The start-position override belongs to the FIRST load only - see [castStartPositionMs].
        castStartPositionMs = null
        // Every send opens a new generation, which is what makes a copy that was started before
        // this - including by the synchronous [prepared] path, which has no generation of its
        // own - stale when it lands. See [loadGeneration].
        loadGeneration++
        // Reached from the synchronous [prepared] path too, which starts no copy of its own and
        // would otherwise leave an older one running. A no-op when this send came FROM a copy:
        // that one cleared the slot before calling back.
        cancelCopy("load sent")
        castedMediaId = ready.mediaId
        prepared[ready.mediaId] = ready
        lastLoadAtMs = System.currentTimeMillis()
        lastCastPositionMs = 0L
        retainPrepared()
        // [2026-12-21] For a rejoin after Gladix was killed. See [lastLoad]. Written before the LOAD goes out and with commit, once
        // per song: a kill just after the LOAD would otherwise lose it, and our own song would look like someone else's.
        val url = (ready.plan as? CastPlan.Direct)?.url ?: ready.item.localConfiguration?.uri?.toString()
        lastLoad.edit(commit = true) {
            clear()
            if (lastLoad.contains(LAST_LOAD_URL)) putInt(LAST_LOAD_PREVIOUS_URL, lastLoad.getInt(LAST_LOAD_URL, 0))
            if (url != null) {
                putString(LAST_LOAD_ID, ready.mediaId)
                putInt(LAST_LOAD_URL, url.hashCode())
                putBoolean(LAST_LOAD_DIRECT, ready.plan is CastPlan.Direct)
            }
        }
        runCatching {
            // [2026-12-21] Before setMediaItem: the LOAD's autoplay is the cast player's playWhenReady at that moment, and a status
            // from a TV with no media turns that to true by itself (RemoteCastPlayer.java:1603 and :1272, media3-cast
            // 1.11.1). Set only afterwards, the song would start and then be paused.
            if (!play) castPlayer.playWhenReady = false
            castPlayer.setMediaItem(ready.item, positionMs.coerceAtLeast(0L))
            // [2026-12-22] After the call, and never reached without the link to the TV (see [awaitCastLink]). It used to be written
            // before it, so 1211's captures showed a LOAD that never left the phone. A load timeout with no LOAD line before it
            // now means nothing was sent.
            // ⚠️ THESE ARE THE FIELDS DefaultMediaItemConverter ACTUALLY READS, so the
            // line says what the RECEIVER is told rather than what we intended: contentUrl comes from
            // localConfiguration.uri (:171) and contentType from localConfiguration.mimeType (:180),
            // media3-cast 1.11.0. Read off the built item for that reason, not off the plan.
            val config = ready.item.localConfiguration
            Log.d(
                TAG, "LOAD plan=" + ready.plan.javaClass.simpleName +
                    " contentUrl=" + (config?.uri?.toString()?.let { loggableUrl(ready.plan, it) }
                        ?: "none") +
                    " contentType=" + (config?.mimeType ?: "none") +
                    " contentId=" + (
                        // What the converter will actually send, by the decoded branch quoted in
                        // CastMediaItemBuilder: the URL when the mediaId is the default. Printing the
                        // LOCAL id here (as this did until 2026-10-20) hid the whole defect - the line
                        // said contentId=<track> while the wire carried <track> for a different reason
                        // than anyone reading it assumed.
                        if (ready.item.mediaId == MediaItem.DEFAULT_MEDIA_ID) "sameAsUrl"
                        else hash(ready.item.mediaId)
                        ) + " localId=" + hash(ready.mediaId) +
                    " pos=" + positionMs + " play=" + play
            )
            castPlayer.prepare()
            if (play) castPlayer.playWhenReady = true
        }
        armLoadTimeout()
        armInboundWatch(ready.plan)
    }

    /**
     * ⚠⚠ MAKES A MISSING INBOUND CONNECTION SAY SO, WHICH IS THE ONE THING THE
     * 1141 CAPTURE COULD ONLY SHOW BY ITS ABSENCE. Reading that capture meant noticing that an
     * "accept from" line was NOT there - and an absence is indistinguishable from a log that was
     * filtered, a server that never started, or a build without the line at all. This states it
     * positively a few seconds after each LOAD, with the three facts needed to act on it: whether
     * the permission is held, where we told the receiver to connect, and which plan it was.
     * ⚠️ NOT ARMED FOR [CastPlan.Direct], which is not a failure: the receiver
     * fetches the origin itself and is SUPPOSED to make no connection to us. Arming it there
     * would print a warning on every healthy Direct cast, which is how a probe becomes noise.
     * ⚠️ A COUNTER, NOT A FLAG, because a session serves many requests - the
     * question is whether anything arrived SINCE THIS LOAD, so two readings are compared. See
     * LocalMediaServer.accepted for why it resets per server rather than per process.
     * ⚠️ SHORTER THAN [LOAD_TIMEOUT_MS] ON PURPOSE: the point is to have the
     * diagnosis in the log BEFORE the timeout fires, so the capture reads cause then symptom.
     */
    private fun armInboundWatch(plan: CastPlan) {
        inboundWatch?.cancel()
        inboundWatch = null
        if (plan is CastPlan.Direct) return
        val before = localServer.acceptedCount()
        inboundWatch = scope.launch {
            delay(INBOUND_WATCH_MS)
            withContext(Dispatchers.Main) {
                if (localServer.acceptedCount() != before) return@withContext
                Log.w(
                    TAG, "no inbound connection " + INBOUND_WATCH_MS + "ms after LOAD" +
                        " (localNetwork=" + localNetworkState() +
                        " base=" + (localServer.baseUrl() ?: "none") +
                        " plan=" + plan.javaClass.simpleName + ")"
                )
            }
        }
    }

    /**
     * ⚠⚠ THE ONLY THING THAT CATCHES A LOAD THAT NEVER COMPLETES. A receiver can sit in
     * LOADING/BUFFERING indefinitely - media3 maps both to STATE_BUFFERING and reports nothing more -
     * which on the first build was an endless spinner with no message and no way to recover but to
     * disconnect by hand. Cancelled on the first STATE_READY; anything else means it never got there.
     */
    private fun armLoadTimeout() {
        loadTimeout?.cancel()
        loadTimeout = scope.launch {
            delay(LOAD_TIMEOUT_MS)
            withContext(Dispatchers.Main) {
                if (!CastState.isCasting) return@withContext
                Log.w(TAG, "load timeout after " + LOAD_TIMEOUT_MS + "ms - stopping")
                failAndStop(R.string.cast_stopped)
            }
        }
    }

    /**
     * Keeps what is on the receiver and drops everything else, on disk and in the map. One track at
     * a time is the whole design, and with no prefetch (see [advanceLocalQueue]) there is never a
     * second entry worth keeping.
     */
    private fun retainPrepared() {
        val keep = castedMediaId
        prepared.keys.toList().forEach { if (it != keep) prepared.remove(it) }
        store.retain(prepared.values.map { it.token }.toSet())
    }

    /**
     * Moves the LOCAL queue on, which is what makes state.current emit the next item and brings
     * [loadCurrentOnCast] round again to send the next LOAD.
     *
     * ⚠⚠ THERE IS DELIBERATELY NO PREFETCH HERE, AND THE GAP BETWEEN TRACKS IS
     * ACCEPTED. One was built and removed on 2026-10-18, because it could not work where it stood:
     * the next item is NOT RESOLVED while the local player is parked - a parked player never
     * advances, so it never preloads - so state.servers has no entry for it and the prefetch found
     * nothing to do on every normal transition.
     * ⚠️ MAKING IT REAL MEANS RESOLVING AHEAD OF THE QUEUE, WHICH IS NOT A LOCAL
     * CHANGE. A resolve writes state.servers and emits PlayerState.serverChanged, and that flow
     * feeds PlayerViewModel's quality sheet and PlayerEventListener's server-change path - both of
     * which assume the emission is about the CURRENT item. Emitting for a non-current one is
     * cross-talk, not a detail.
     * [CORRECTED 2026-12-04] Read: neither consumer assumes that. PlayerViewModel.serverAndTracks uses the emission
     * only as a tick and reads state.servers[current mediaId]; PlayerEventListener has no serverChanged collector. And
     * Media3 already resolved the next song ~50 s before the end. The local player now resolves the next song early
     * (NextItemPreload, GitHub #5), but that is off while casting, so a parked player still leaves this nothing to read.
     * DECIDED: match the reference player (design reference only, nothing copied), which also
     * advances first and resolves after, and accept the gap. REVISIT ONLY IF THE GAP IS BAD ON
     * DEVICE - and then as a resolve-ahead design with the serverChanged question answered, not by
     * restoring the old call.
     */
    // [2026-12-07] True only inside advanceLocalQueue's seekToNextMediaItem. Its two callers are the receiver finishing a
    // song (STATE_ENDED past the transient guard, IDLE_REASON_FINISHED), so TrackingListener counts that SEEK as a natural
    // end for History. Main thread; the local player delivers the discontinuity inside the call (inferred, the same
    // synchronous delivery CrossfadeController.handoff relies on).
    private var advancingAtEnd = false
    val isAdvancingAtEnd: Boolean get() = advancingAtEnd

    private fun advanceLocalQueue() {
        loadTimeout?.cancel()
        loadTimeout = null
        runCatching {
            if (localPlayer.hasNextMediaItem()) {
                Log.d(TAG, "advancing local queue")
                advancingAtEnd = true
                try { localPlayer.seekToNextMediaItem() } finally { advancingAtEnd = false }
            } else {
                Log.d(TAG, "end of queue")
                remote?.playWhenReady = false
                tracking()?.onQueueEndedNaturally()
            }
        }
    }

    // ── Session end ─────────────────────────────────────────────────────────────────────────────

    /**
     * ⚠⚠ RETURNS TO LOCAL AT THE CAST POSITION, PAUSED, and the pause is the part worth stating.
     * Resuming on the phone the instant a TV session ends would start audio out of a device the user
     * has just stopped using, often in another room. So the position follows and the play state does
     * not.
     *
     * ⚠️ IDEMPOTENT, BECAUSE IT IS REACHED FROM SIX PLACES: session ended, suspended, start
     * failed, resume failed, our own failure paths, and unregister() at teardown.
     * [CORRECTED 2026-12-21] Not suspended any more: that is [onCastSuspended], which keeps what a rejoin needs.
     */
    private fun onCastEnded() {
        // ⚠⚠ BEFORE THE EARLY RETURN, DELIBERATELY, AND THAT ORDER IS THE WHOLE
        // FIX. While a local-network prompt is on screen nothing of ours has started - isCasting is
        // false and remote is null - so the guard below returns immediately and would leave the
        // waiting coroutine parked for its full timeout, ending a session that had already ended.
        // Completing the deferred here makes the wait exit at once; a second complete() on an
        // already-completed deferred is a no-op returning false, so racing the broker is safe.
        // [CORRECTED 2026-12-21] There is no early return any more: the rest runs either way and does nothing when there is
        // nothing to undo.
        pendingPermission?.result?.complete(PermissionResult(false, PERMISSION_SESSION_ENDED))
        pendingPermission = null
        resumeCheck?.cancel()
        resumeCheck = null
        suspendedStop?.cancel()
        suspendedStop = null
        // [2026-12-21] Not casting here means a suspended session that will not come back, or one that never got going. The phone
        // was already parked, and the user may be playing on it since: leave it alone.
        if (CastState.isCasting) parkOnPhone()
        // Cleared before release(), whose endCurrentSession can bring us back here.
        val castPlayer = remote
        remote = null
        castedMediaId = null
        lastCastPositionMs = 0L
        endingPositionMs = null
        lastLoad.edit { clear() }
        prepared.clear()
        store.retain(emptySet())
        runCatching { castPlayer?.release() }
        // Always: the server may also be up with no cast behind it, when installCast failed right after start().
        localServer.stop()
    }

    /**
     * Everything that gives playback back to the phone, paused at the cast position. Shared since 2026-12-21 by an ended session
     * ([onCastEnded]) and a suspended one ([onCastSuspended]). The cast player, what it was given and the server are
     * onCastEnded's to drop.
     */
    private fun parkOnPhone() {
        Log.d(TAG, "session ending")
        inboundWatch?.cancel()
        inboundWatch = null
        loadTimeout?.cancel()
        loadTimeout = null
        cancelResolveLimit()
        cancelCopy("session ended")
        val castPlayer = remote
        // [2026-12-21] Only for the song the phone is on. After a Next whose LOAD has not gone out yet, the TV's position still
        // belongs to the previous song.
        val sameSong = castedMediaId != null &&
            castedMediaId == runCatching { localPlayer.currentMediaItem?.mediaId }.getOrNull()
        val livePosition = castPlayer?.let { runCatching { it.currentPosition }.getOrNull() }
        val position = listOfNotNull(endingPositionMs, livePosition, lastCastPositionMs)
            .firstOrNull { sameSong && it > 0L } ?: C.TIME_UNSET
        endingPositionMs = null
        lastCastPositionMs = 0L

        CastState.setCasting(false)
        setHiFiSuppressed(false)
        tracking()?.castSource = null
        pendingMediaId = null

        runCatching { mediaClient?.unregisterCallback(clientCallback) }
        runCatching { mediaClient?.removeProgressListener(progressListener) }
        mediaClient = null

        runCatching { session()?.player = localPlayer }
        // [2026-12-21] Not at once: Media3's notification controller learns of the swap through posted updates, and NEVER
        // applied while it still sees the idle cast player would remove the notification (the same trap as
        // PlayerEventListener.keepIdleNotification). A cast started within the delay keeps it.
        scope.launch(Dispatchers.Main) {
            delay(IDLE_NOTIFICATION_RESTORE_MS)
            if (!CastState.isCasting) keepIdleNotification(false)
        }
        wrapper?.detach()
        wrapper = null

        runCatching { castPlayer?.removeListener(remoteListener) }

        // ⚠⚠ AN UNUSABLE CAST POSITION MEANS KEEP THE LOCAL ONE, NOT SEEK TO ZERO.
        // RemoteCastPlayer reports 0 for an item that never left LOADING, which is exactly the
        // failed-load case this path is most often reached from. Nothing in a cast session moves
        // the parked local player, so its own position is still the one the user reached - seeking
        // to a cast 0 would be the only thing that threw it away.
        // [CORRECTED 2026-12-21] One thing did move it: reresolveIfHighRes' replace put it at 0:00. It seeks back now.
        val localPosition = runCatching { localPlayer.currentPosition }.getOrDefault(C.TIME_UNSET)
        val resumeAt = if (position != C.TIME_UNSET && position > 0L) {
            runCatching { localPlayer.seekTo(position) }
            position
        } else localPosition
        // Explicitly NOT play(): see the note above. ShufflePlayer's refusal is already lifted by the
        // flag, so this is a choice rather than a consequence.
        runCatching { localPlayer.pause() }
        Log.d(
            TAG, "session ended, local paused at " + resumeAt +
                " (cast=" + position + " local=" + localPosition + ")"
        )
    }

    /**
     * The other half of the mutual exclusion. AA cannot be refused - the system decides when
     * projection connects - so the Cast session gives way, which is also right physically: the user
     * has just got into a car.
     */
    fun onAndroidAutoConnected() {
        if (!CastState.isCasting) {
            // [2026-12-21] A suspended session must not come back while Android Auto is connected.
            // One still being looked at refuses by itself once the TV has answered, and knows by then whether to stop the TV.
            if (resumeCheck == null && remote != null) endSession()
            return
        }
        Log.w(TAG, "Android Auto connected - stopping cast")
        message(R.string.cast_stopped_android_auto)
        endSession()
    }

    /**
     * [2026-12-22] The quality sheet, where casts are started, closes first: the message is a snackbar in the activity, which that
     * sheet covers (1211: still open when the timeout fired). 10 s, as the default 2.75 s is easily missed 15 s after picking a TV.
     */
    private fun failAndStop(resId: Int) {
        CastState.notifyCastFailed()
        message(resId, FAILURE_MESSAGE_MS)
        endSession()
    }

    private fun endSession() {
        val context = CastAvailability.castContext(app.context)
        runCatching { context?.sessionManager?.endCurrentSession(true) }
        // endCurrentSession may not call back when no session was fully established, so unwind
        // whatever was set up - the flag must never stay stuck on.
        onCastEnded()
    }

    /** [2026-12-21] Disconnects without touching the TV: its app and whatever it is playing go on. See [endResumed]. */
    private fun leaveSession() {
        leavingTv = true
        // CastOptionsProvider's stop option does not reach this: Google documents it for the Cast dialog's Stop casting only.
        val context = CastAvailability.castContext(app.context)
        runCatching { context?.sessionManager?.endCurrentSession(false) }
        onCastEnded()
    }

    private fun message(resId: Int, durationMs: Int? = null) {
        val message = Message(app.context.getString(resId))
        if (durationMs != null) message.showFor(durationMs)
        scope.launch { app.messageFlow.emit(message) }
    }

    /**
     * The denial message with a Settings action, for a permission the system will no longer
     * prompt for. Separate from [message] because a snackbar ACTION is not free: SnackBarHandler
     * dedupes by value and Message.action holds a lambda, which has no structural equality, so
     * every actionable message escapes the dedupe. One per refused session is the whole point
     * here, so that is acceptable - do not reach for this shape for anything repeating.
     */
    private fun messageWithSettings() {
        scope.launch {
            app.messageFlow.emit(
                Message(
                    app.context.getString(R.string.cast_needs_local_network),
                    Message.Action(app.context.getString(R.string.settings)) {
                        app.context.openAppSettings()
                    }
                )
            )
        }
    }

    /**
     * `notRequired` below Android 17, otherwise `granted` or `denied`. A string rather than a
     * Boolean because it is read straight into the "session starting" line, where "this device
     * never needed it" and "this device granted it" are different findings.
     *
     * ⚠️ THE CONSTANT AND THE GATE WERE BOTH VERIFIED AGAINST THE COMPILE SDK
     * (android-37.0): Manifest.permission.ACCESS_LOCAL_NETWORK is
     * "android.permission.ACCESS_LOCAL_NETWORK" and Build.VERSION_CODES.CINNAMON_BUN is 37, so
     * neither is a literal here.
     */
    private fun localNetworkState(): String = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN -> "notRequired"
        ContextCompat.checkSelfPermission(
            app.context, Manifest.permission.ACCESS_LOCAL_NETWORK
        ) == PackageManager.PERMISSION_GRANTED -> "granted"
        else -> LOCAL_NET_DENIED
    }

    /**
     * ⚠⚠ CANCELS A SUPERSEDED COPY, AND THE REASON IS CONCURRENCY RATHER THAN
     * TIDINESS. Abandoning the result is not enough: a copy is a full stream read, so three quick
     * Nexts would leave three complete downloads running at once - and Deezer's rate limiting and
     * its 403s under concurrent requests are an open concern here, not a theoretical one. The copy
     * deletes its own partial file on the way out and never reaches CastStreamStore's `ready`.
     *
     * ⚠️ IT ALSO RELEASES [pendingMediaId]. A cancelled job's callback never runs, so
     * the id parked there would otherwise stay and make that track unloadable for the rest of the
     * session.
     */
    private fun cancelCopy(reason: String) {
        val running = copy ?: return
        copy = null
        if (running.mediaId == pendingMediaId) pendingMediaId = null
        if (!running.job.isActive) return
        Log.d(TAG, "cancelling copy token=" + hash(running.token) + " (" + reason + ")")
        running.job.cancel()
    }

    private fun hash(value: String) = Integer.toHexString(value.hashCode())

    /**
     * The served URL as the receiver will see it, with the TOKEN replaced by its hash - the token
     * is the credential and is never printed. A [CastPlan.Direct] URL is an origin URL that can
     * carry a signature, so only its scheme and host survive.
     */
    private fun loggableUrl(plan: CastPlan, uri: String): String {
        if (plan is CastPlan.Direct) {
            val scheme = uri.substringBefore("://", "")
            val host = uri.substringAfter("://", "").substringBefore('/')
            val origin = if (scheme.isEmpty() || host.isEmpty()) "" else scheme + "://" + host
            return origin + "/#" + hash(uri)
        }
        val marker = "/stream/"
        val prefix = uri.substringBeforeLast(marker, "")
        if (prefix.isEmpty()) return "#" + hash(uri)
        val rest = uri.substringAfterLast(marker)
        val token = rest.substringBefore('/')
        return prefix + marker + "#" + hash(token) + rest.removePrefix(token)
    }

    private fun stateName(value: Int) = when (value) {
        Player.STATE_IDLE -> "idle"
        Player.STATE_BUFFERING -> "buffering"
        Player.STATE_READY -> "ready"
        Player.STATE_ENDED -> "ended"
        else -> "unknown(" + value + ")"
    }

    companion object {
        private const val TAG = CastAvailability.TAG

        /** The extension whose HiFi request is suppressed while casting. See setHiFiSuppressed. */
        private const val DEEZER_EXTENSION_ID = "deezer"

        /**
         * Above this, the stream is re-resolved before the first LOAD - see [reresolveIfHighRes].
         *
         * ⚠️ "ABOVE WHAT EVERY RECEIVER TAKES", NOT A MEASURED CLIFF. 44.1
         * and 48 kHz are universal; 88.2/96/176.4/192 are the HiFi tier, and the one measured
         * failure (Pink Floyd "Money", Amazon Fire TV, 2026-10-25) sits at 96. If a receiver ever
         * turns out to handle 96 cleanly this is the number to raise - do NOT make it per-device,
         * which would need a capability probe the Cast SDK does not offer.
         */
        private const val HIGH_RES_SAMPLE_RATE_HZ = 48_000

        /**
         * App-written key in that extension's own prefs, ANDed with the user's `flac_24` switch by
         * DeezerMedia.hiFiWanted. Deliberately NOT the user's key - see setHiFiSuppressed.
         */
        private const val HIFI_CAST_OFF_KEY = "flac_24_cast_off"

        /**
         * Matches CastStreamStore's stall window, so a stalled copy and a stalled receiver surface in
         * the same interval rather than one masking the other.
         */
        private const val LOAD_TIMEOUT_MS = 15_000L

        /** See [failAndStop]. */
        private const val FAILURE_MESSAGE_MS = 10_000

        /** [2026-12-21] See awaitStream. Longer than one stream resolve is allowed (StreamableLoader's 30 s). Chosen, not measured. */
        private const val RESOLVE_LIMIT_MS = 45_000L

        // [2026-12-21] See onCastResumed, onCastSuspended, progressListener and parkOnPhone. Chosen, not measured.
        private const val RESUME_STATUS_MS = 5_000L
        private const val RESUME_QUEUE_MS = 10_000L
        private const val SUSPENDED_SERVER_MS = 120_000L
        private const val RESUME_POLL_MS = 100L
        private const val PROGRESS_PERIOD_MS = 1_000L
        private const val IDLE_NOTIFICATION_RESTORE_MS = 1_000L

        /** Keys in [lastLoad]. */
        private const val LAST_LOAD_ID = "last_load_id"
        private const val LAST_LOAD_URL = "last_load_url_hash"
        private const val LAST_LOAD_PREVIOUS_URL = "last_load_previous_url_hash"
        private const val LAST_LOAD_DIRECT = "last_load_direct"
        private const val LAST_LOAD_PLAYED = "last_load_played"

        /**
         * How long after a LOAD we report that nothing dialled in - see [armInboundWatch]. Short
         * enough to land BEFORE [LOAD_TIMEOUT_MS] so the capture reads cause then symptom, long
         * enough that a receiver doing DNS, TLS to its own CDN and a first range request is not
         * reported as broken. The 1140/1141 captures show a healthy receiver connecting well inside
         * a second of the LOAD.
         */
        private const val INBOUND_WATCH_MS = 5_000L

        /**
         * ⚠⚠ GENEROUS BECAUSE NOTHING IS SPINNING YET, which is the opposite of
         * [LOAD_TIMEOUT_MS]'s problem. At this point no socket is bound and no LOAD has been sent;
         * the user is looking at a system permission dialog and may read it, switch apps, or check
         * their network. Cutting that short would refuse a session the user was in the middle of
         * allowing. The cases that would otherwise hang are handled by their own exits instead -
         * no collector (subscriptionCount), a cancelled dialog (the broker), and the session ending
         * ([onCastEnded]) - so this fires only if the collector dies mid-dialog.
         */
        private const val PERMISSION_TIMEOUT_MS = 120_000L

        /** [localNetworkState]'s refusing value, and the one the gate compares against. */
        private const val LOCAL_NET_DENIED = "denied"

        /**
         * The outcome [onCastEnded] completes a pending prompt with. Distinct from `denied` because
         * the user did not refuse anything - they disconnected - so it must NOT produce a message.
         */
        private const val PERMISSION_SESSION_ENDED = "sessionEnded"

        private const val TRANSIENT_ENDED_MS = 3_000L
    }
}
