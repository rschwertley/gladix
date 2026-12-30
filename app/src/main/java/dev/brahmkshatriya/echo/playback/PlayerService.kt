package dev.brahmkshatriya.echo.playback

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.car.app.connection.CarConnection
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.content.getSystemService
import androidx.lifecycle.Observer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.ThumbRating
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionToken
import androidx.mediarouter.media.MediaTransferReceiver
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ListenableFuture
import dev.brahmkshatriya.echo.MainActivity.Companion.getMainActivity
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.cast.CastSessionController
import dev.brahmkshatriya.echo.cast.CastStreamStore
import dev.brahmkshatriya.echo.cast.CastState
import dev.brahmkshatriya.echo.common.models.ExtensionType
import dev.brahmkshatriya.echo.common.models.NetworkConnection
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.download.Downloader
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.extensionPrefId
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtension
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.prefs
import dev.brahmkshatriya.echo.extensions.cache.Cached
import dev.brahmkshatriya.echo.history.HistoryRepository
import dev.brahmkshatriya.echo.playback.MediaItemUtils.context as playingFrom
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLibraryLabel
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLiked
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLoaded
import dev.brahmkshatriya.echo.playback.ResumptionUtils
import dev.brahmkshatriya.echo.playback.ResumptionUtils.recoverOriginalOrder
import dev.brahmkshatriya.echo.playback.ResumptionUtils.recoverPlaylist
import dev.brahmkshatriya.echo.playback.ResumptionUtils.recoverRepeat
import dev.brahmkshatriya.echo.playback.ResumptionUtils.recoverShuffle
import dev.brahmkshatriya.echo.playback.listener.AudioFocusListener
import dev.brahmkshatriya.echo.playback.listener.EffectsListener
import dev.brahmkshatriya.echo.playback.listener.EffectsListener.Companion.globalFx
import dev.brahmkshatriya.echo.playback.listener.MediaSessionServiceListener
import dev.brahmkshatriya.echo.playback.listener.PlayerEventListener
import dev.brahmkshatriya.echo.playback.listener.LateAppendResume
import dev.brahmkshatriya.echo.playback.listener.PlayerRadio
import dev.brahmkshatriya.echo.playback.listener.TrackingListener
import dev.brahmkshatriya.echo.playback.listener.needsNetwork
import dev.brahmkshatriya.echo.playback.renderer.AudioEffectsProcessor
import dev.brahmkshatriya.echo.playback.source.CacheOnlyTailSource
import dev.brahmkshatriya.echo.playback.renderer.PlayerBitmapLoader
import dev.brahmkshatriya.echo.playback.renderer.RenderersFactory
import dev.brahmkshatriya.echo.playback.source.LocalMediaServer
import dev.brahmkshatriya.echo.playback.source.StreamableDataSource
import dev.brahmkshatriya.echo.playback.source.StreamableMediaSource
import dev.brahmkshatriya.echo.ui.common.ErrorCategory
import dev.brahmkshatriya.echo.ui.common.classify
import dev.brahmkshatriya.echo.ui.player.PlayerViewModel.Companion.KEEP_QUEUE
import dev.brahmkshatriya.echo.utils.ContextUtils.listenFuture
import dev.brahmkshatriya.echo.utils.CrashKeys
import dev.brahmkshatriya.echo.utils.HealthMonitor
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

@OptIn(UnstableApi::class)
class PlayerService : MediaLibraryService() {

    private val musicAudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    private val extensionLoader by inject<ExtensionLoader>()
    private val extensions by lazy { extensionLoader }
    // ⚠️ KEEP THE EXPLICIT TYPE. With a start-timing probe's `.also { addAnalyticsListener(...) }` here, inferring it recursed
    // (release build, 2026-11-02), and removing that listener without the type is what broke 1165. The probe is gone (2026-11-07).
    private val exoPlayer: ExoPlayer by lazy {
        createExoplayer(this.audioEffectsProcessor, resolveOnlyPreload = true)
    }

    private var mediaSession: MediaLibrarySession? = null
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = mediaSession

    // Media3's onStartCommand() always returns START_STICKY, which causes the OS to restart the
    // service after memory pressure kills it — even with no user intent to play. This produces a
    // blank "Gladix" notification on cold restart with no track loaded. START_NOT_STICKY means
    // the service only restarts when something explicitly starts it (ButtonReceiver on BT PLAY,
    // or the app binding via PlayerViewModel). super.onStartCommand() must still be called: it
    // dispatches the media button intent to MediaSessionImpl.handleMediaButtonEvent() via Handler,
    // which is load-bearing for BT AVRCP PLAY triggering onPlaybackResumption().
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startedByCommand = true
        // ⚠️ A START AFTER THE IDLE PLACEHOLDER WAS REMOVED PUTS IT BACK (2026-10-30). removeIdlePlaceholder
        // may already have demoted a bind-started service by the time a media button's
        // startForegroundService arrives, and that start still owes Android a startForeground within 5
        // seconds. Re-posting here meets it whichever of the two came first; no ordering is assumed.
        if (placeholderRemoved) {
            placeholderRemoved = false
            startForegroundCompat()
        }
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY
    }

    // Main thread only: written by onStartCommand and removeIdlePlaceholder.
    private var startedByCommand = false
    private var placeholderRemoved = false

    /**
     * Drops startForegroundCompat's placeholder when the cold start found NOTHING to show (2026-10-30).
     *
     * ⚠⚠ THE "Gladix"-ONLY NOTIFICATION THAT COULD NOT BE SWIPED AWAY. Device report (Android 11, fresh
     * GitHub install, never played): the placeholder stayed until the first song. Read from media3-session
     * 1.11.1 MediaNotificationManager: only updateNotification -> removeNotification ever stops the
     * foreground, and an update is triggered by onConnected ONLY when shouldShowNotification is true (false
     * for an empty timeline) or by onEvents for a state / playWhenReady / metadata / timeline change - none
     * of which an empty, never-played player produces. A saved queue escapes it: the restore's
     * setMediaItems is a timeline change and the real notification replaces the placeholder.
     * ⚠️ ONLY FOR A BIND-STARTED SERVICE. A startForegroundService start (a media button with the app
     * closed) is about to play, and demoting it could make Media3's later promotion a background start
     * (ForegroundServiceStartNotAllowedException, API 31+). If such a start arrives AFTER this ran,
     * onStartCommand re-posts the placeholder - see there.
     * Same call Media3's own removeNotification makes. Called after applyRestoreIfCold returns.
     */
    private fun removeIdlePlaceholder(player: Player) {
        if (startedByCommand || player.mediaItemCount != 0) return
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        placeholderRemoved = true
    }

    private lateinit var audioFocusListener: AudioFocusListener

    // Held, not anonymous, because the session callback's onTransportIntent, AudioFocusListener and
    // the networkFlow collector all talk to its network hold.
    private lateinit var eventListener: PlayerEventListener

    // ⚠⚠ NULL IS THE OFF STATE, AND IT IS THE FIRST OF THE THREE INERTNESS GUARDS. With the
    // slider at 0 this is null, so no sidecar exists, no PlayerMessage is ever scheduled, and every
    // hook in PlayerEventListener is a null-check against this field. The other two guards are the
    // create/teardown in syncCrossfade below and CrossfadeController.schedule's own fadeSeconds==0
    // return - see the class note there for why one guard is not enough.
    private var crossfade: CrossfadeController? = null
    private var crossfadeSessionPlayer: Player? = null

    // Reads the slider and creates or tears down the controller to match. Called once after the
    // session player exists, and again from the prefs listener. Idempotent.
    // ⚠️ TEARDOWN RELEASES THE SIDECAR, WHICH IS NOT THE SAME AS THE PER-CROSSFADE REUSE RULE:
    // the sidecar is reused across transitions and released only here (slider to 0) and in onDestroy.
    @OptIn(UnstableApi::class)
    private fun syncCrossfade() {
        val seconds = app.settings.getInt(TRUE_CROSSFADE_SECONDS, 0)
            .coerceIn(CrossfadeController.FADE_SECONDS_MIN, CrossfadeController.FADE_SECONDS_MAX)
        val existing = crossfade
        if (seconds == 0) {
            crossfade = null
            existing?.release()
            return
        }
        if (existing != null) {
            existing.fadeSeconds = seconds
            return
        }
        val sessionPlayer = crossfadeSessionPlayer ?: return
        // Own processor: the ramp counters and the EQ state are per-player mutable state,
        // so sharing one instance across two players would cross-talk.
        // ⚠⚠ HELD IN A LOCAL AND HANDED TO THE CONTROLLER, NOT DISCARDED. Build 1
        // constructed it inline and kept no reference, which was fine while nothing ramped; Build 2
        // drives the tail's fade-out through it, so the controller needs both processors. It lives
        // exactly as long as the sidecar does - both are created here and released together.
        val sidecarProcessor = AudioEffectsProcessor()
        // ⚠️ SEEDED WITH THE CURRENT BASS BOOST, because a sidecar created
        // mid-session (the slider moving off 0) misses every settings change that came before it,
        // and EffectsListener only announces CHANGES. Re-read at every arm as well - see
        // [currentBassBoost] and CrossfadeController.arm, which is what keeps a per-track value
        // from following the wrong track.
        runCatching { sidecarProcessor.setBassBoost(currentBassBoost()) }
        val sidecar = createExoplayer(
            sidecarProcessor,
            handleAudioBecomingNoisy = false,
            stuckBufferingTimeoutMs = null,
            // No second StreamVolumeManager and no second VOLUME_CHANGED_ACTION receiver for a
            // player whose device volume nothing reads - see the signature's note.
            deviceVolumeControl = false,
        )
        // ⚠⚠ THE SIDECAR TAKES THE MAIN PLAYER'S SESSION ID, NEVER THE REVERSE. A
        // system or third-party equalizer attached through EffectsListener.broadcastAudioSession
        // applies to every AudioTrack on a session, so sharing is what stops the tail sounding
        // different from the head. Setting the MAIN player's id instead would re-announce the
        // session mid-playback on every crossfade.
        // ⚠⚠ [NARROWED 2026-10-21] THIS USED TO SAY "EffectsListener's Equalizer +
        // LoudnessEnhancer" AND THOSE ARE GONE. Bass boost moved into AudioEffectsProcessor as a
        // low shelf, so nothing of OURS is on the session any more - which means sharing it now
        // matters only for an EXTERNAL equalizer. Our own EQ reaches the tail through
        // CrossfadeController.onBassBoostChanged instead, and cannot be got wrong by a session id.
        // ⚠⚠ [FIXED 2026-10-21] THIS LINE USED TO BE UNGUARDED AND WAS THEREFORE A
        // COMPLETE NO-OP, WHICH IS WHY THE SIDECAR RAN ON ITS OWN SESSION. ExoPlayerImpl generates
        // its session id on the PLAYBACK thread from its constructor and publishes it back to the
        // application thread asynchronously (1.11.0, :427-443), so during onCreate - which is where
        // this runs - exoPlayer.audioSessionId is still AUDIO_SESSION_ID_UNSET. And UNSET is not
        // "inherit": setAudioSessionId early-returns when the target already holds the same value
        // (:1634-1637), and a fresh player also holds UNSET, so the call did nothing and the
        // sidecar's own constructor-generated id won. Measured on 1141: main 25513, sidecar 25521,
        // with the effect chain on 25513 only.
        // ⚠️ AND UNSET WOULD NOT HAVE WORKED EVEN PAST THAT GUARD: the background
        // update is `id != UNSET ? id : generateAudioSessionId()` (:1639-1646), and
        // DefaultAudioSink.setAudioSessionId sets `externalAudioSessionIdProvided = id != UNSET`
        // (:1431-1441). Two independent places treat UNSET as "make your own".
        // ⚠️ THE LISTENER BELOW IS THE REAL FIX; THIS STAYS AS THE FAST PATH for a
        // sidecar created later (a slider change mid-session), when the id is already known.
        // EffectsListener survived the same hazard only because it LISTENS - see its
        // onAudioSessionIdChanged, which releases and rebuilds its effects on the real id.
        // [CORRECTED 2026-11-18] EffectsListener has had no effects to rebuild since 2026-10-21: its
        // onAudioSessionIdChanged only re-announces the session to external equalizers.
        val mainSession = exoPlayer.audioSessionId
        if (mainSession != C.AUDIO_SESSION_ID_UNSET)
            runCatching { sidecar.setAudioSessionId(mainSession) }
        crossfade = CrossfadeController(
            exoPlayer = exoPlayer,
            sessionPlayer = sessionPlayer,
            sidecar = sidecar,
            resolveFailed = state::resolveFailed,
            tail = CacheOnlyTailSource(app.context, cache, state.servers),
            mainProcessor = audioEffectsProcessor,
            sidecarProcessor = sidecarProcessor,
            isRestoring = { state.resumptionApplying },
            skipFadeOnAlbums = { app.settings.getBoolean(SKIP_FADE_ON_ALBUMS, true) },
            // Not the reason code: see the note at CrossfadeController.onUserPause.
            isPausedForFocus = { audioFocusListener.pausedForFocus },
            currentBassBoost = { currentBassBoost() },
            sleepAtEndOfSong = { state.sleepAtEndOfSong },
        ).also { it.fadeSeconds = seconds }
    }
    /**
     * The bass-boost value in force for the track playing NOW, resolved exactly as
     * EffectsListener resolves it: the current item's own FX prefs when it has them, otherwise the
     * global file. One function because two callers need the same answer - the sidecar's seed at
     * creation and CrossfadeController's re-seed at every arm - and two copies of this resolution
     * would drift the moment the per-track rule changed.
     */
    // [CORRECTED 2026-10-31] There is no per-track file any more (EffectsListener.dropPerSongFx): the value is the
    // global one, which is still exactly how EffectsListener resolves it.
    private fun currentBassBoost(): Int = runCatching {
        app.context.globalFx().getInt(EffectsListener.BASS_BOOST, 0)
    }.getOrDefault(0)

    private lateinit var carConnection: CarConnection
    private var isAndroidAutoConnected = false
    private val carConnectionObserver = Observer<Int> { connectionType ->
        val isConnected = connectionType == CarConnection.CONNECTION_TYPE_PROJECTION
            || connectionType == CarConnection.CONNECTION_TYPE_NATIVE
        val wasConnected = isAndroidAutoConnected
        isAndroidAutoConnected = isConnected
        CrashKeys.onAndroidAutoState(isConnected)   // per AA route change (not hot)
        // AA is the authoritative connect/disconnect signal for the phantom-PLAY route-state, because AA
        // projection does NOT reliably present as an audio-output device to AudioDeviceCallback — so an
        // AA disconnect may never fire onAudioDevicesRemoved. Recompute on every AA transition (connect
        // clears the flag so a head-unit resume-on-connect passes through; disconnect sets it when no
        // other external route remains). recompute reads isAndroidAutoConnected, updated just above.
        recomputeRouteState()
        // ⚠️ NOTHING HERE TOUCHES THE CROSSFADE ANY MORE. An AA connect used to abort an
        // overlap in flight (product decision 7); crossfade on AA was made permanent on 2026-10-17
        // after the drive recorded at CrossfadeController.activate, so the abort and the arm refusal
        // both went.
        // ⚠️ IT DOES STILL END A CAST SESSION, AND AA IS THE SIDE THAT WINS. Casting and
        // AA are mutually exclusive; AA cannot be refused, because the system decides when
        // projection connects, and the user has just got into a car - so the TV gives way, with a
        // message from CastSessionController. Edge-triggered on the CONNECT edge only;
        // `wasConnected` also serves the disconnect-edge pause just below.
        if (!wasConnected && isConnected) castController?.onAndroidAutoConnected()
        if (wasConnected && !isConnected) {
            mediaSession?.player?.let { if (it.playWhenReady) it.pause() }
        }
    }

    // Phantom-PLAY route tracking (see PlayerState.isPostDisconnect). AudioDeviceCallback covers the
    // BT-A2DP / wired / USB-audio disconnect; the CarConnection observer covers AA/Automotive; the
    // onCreate seed covers cold-open after the service was killed during a long disconnect.
    private val audioManager by lazy { getSystemService<AudioManager>()!! }
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = recomputeRouteState()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            LateAppendResume.clear()
            recomputeRouteState()
        }
    }

    // True if any current OUTPUT device is not a built-in speaker/earpiece — i.e. a real external audio
    // route (BT/wired/USB/dock/etc.) is present. getDevices(GET_DEVICES_OUTPUTS) is never empty (the
    // built-in speaker is always listed), so we test for a NON-built-in type rather than an empty list.
    private fun hasExternalAudioOutput(): Boolean =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
            when (device.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> false
                else -> !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    && device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE)
            }
        }

    // We are "post-disconnect" only when there is neither an external audio route NOR an AA connection.
    // Composing both inputs here (rather than writing the flag separately per signal) prevents the
    // AudioDeviceCallback from falsely flagging post-disconnect while AA is connected but presenting no
    // audio-output device. Runs on the application looper (all three callers do).
    private fun recomputeRouteState() {
        state.isPostDisconnect = !(isAndroidAutoConnected || hasExternalAudioOutput())
    }

    private val app by inject<App>()
    private val healthMonitor by inject<HealthMonitor>()
    private val state by inject<PlayerState>()
    private val fullQueueFlow by inject<MutableStateFlow<List<MediaItem>>>()
    // Safety net for UNCAUGHT exceptions on this scope — the same pattern App.scope and
    // ExtensionLoader.scope already carry, missing here until now. This is the reason an
    // off-application-thread session.player read was FATAL rather than a reported non-fatal: an uncaught
    // throw in a scope.launch child reaches the default uncaught handler and crashes the process, because
    // SupervisorJob only stops siblings being cancelled — it does not absorb the exception.
    // Routes to app.throwFlow so it degrades to the same non-fatal path as every other reported error
    // (printStackTrace + Crashlytics recordException, plus the snackbar collector).
    // CancellationException is never delivered to a CoroutineExceptionHandler (normal cancellation) — the
    // guard is defensive so it can never be reported. runCatching so a failure to record cannot re-crash
    // or loop; SupervisorJob keeps the scope alive after a child fails, so the launch is safe.
    // The `: CoroutineExceptionHandler` annotation is LOAD-BEARING, not style. Without it the property's
    // type must be inferred from the initializer, whose lambda body references `scope`, whose type is
    // inferred from an expression containing this handler — a cycle the compiler reports as "Type checking
    // has run into a recursive problem". Declaring the type lets it resolve `scope` without analysing this
    // body first. App.exceptionHandler and ExtensionLoader.exceptionHandler carry it for the same reason.
    private val exceptionHandler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        runCatching { scope.launch { app.throwFlow.emit(throwable) } }
    }
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineName("PlayerService") + exceptionHandler
    )

    // [2026-11-11] Loudness normalization and its forced-off migration (normalization_force_disabled_v1) are removed; see
    // the removal note in AudioEffectsProcessor. The two stored keys stay in existing users' prefs, unread.
    private val audioEffectsProcessor by lazy { AudioEffectsProcessor() }

    @OptIn(UnstableApi::class)
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        when (key) {
            SKIP_SILENCE -> prefs.getBoolean(key, true).let {
                exoPlayer.skipSilenceEnabled = effectiveSkipSilence()
                // Mirrored so the tail trims silence the same way the head does.
                crossfade?.onSkipSilenceChanged(it)
            }
            TRUE_CROSSFADE_SECONDS -> {
                syncCrossfade()
                exoPlayer.skipSilenceEnabled = effectiveSkipSilence()
            }
        }
    }
    private val effects by lazy {
        EffectsListener(
            exoPlayer = exoPlayer,
            context = this,
            audioSessionFlow = state.session,
            audioEffectsProcessor = audioEffectsProcessor,
            scope = scope,
            // ⚠⚠ BOTH PROCESSORS, AND THIS IS THE ONLY PLACE THAT CAN SEE BOTH.
            // EffectsListener holds the main player's processor; the crossfade tail has its own,
            // created in [syncCrossfade]. A shelf on one leg only would change the tone halfway
            // through every overlap. Null-safe on the controller: with the slider at 0 there is
            // no sidecar, and [syncCrossfade] seeds whichever one it creates next.
            applyBassBoost = { strength: Int ->
                audioEffectsProcessor.setBassBoost(strength)
                crossfade?.onBassBoostChanged(strength)
            },
        )
    }

    private val historyRepository by inject<HistoryRepository>()
    private val downloader by inject<Downloader>()
    private val downloadFlow by lazy { downloader.flow }

    @Volatile private var foregroundStartSuppressed = false

    // Lever B: turn the raw player error into a friendly, categorized PlaybackException for the media
    // session (Android Auto). Category comes from the shared classify() chain-walk so the AA message
    // and the phone snackbar (ExceptionUtils) never disagree; the message/code are AA-tailored with a
    // "check your phone" recovery cue. Never returns null (the null case is handled upstream in
    // ShufflePlayer.getPlayerError before this is called).
    // ⚠️ THE NETWORK HOLD'S "OFFLINE": the app's own state, OR a live read for the callback's lag -
    // a resolve that fails on DNS can reach onPlayerError before onLost has flipped networkFlow.
    // No default network only: Wi-Fi without internet or a captive portal reads ONLINE and keeps
    // today's routing.
    private fun isOffline(): Boolean =
        app.networkFlow.value == NetworkConnection.NotConnected ||
            runCatching { getSystemService(ConnectivityManager::class.java)?.activeNetwork == null }
                .getOrDefault(false)

    @OptIn(UnstableApi::class)
    private fun mapAaError(raw: PlaybackException): PlaybackException {
        // Offline, a song that needs the network is held, not dead - so the head unit says "No
        // connection" rather than the Generic "Can't play this track" a bare MediaUnavailableException
        // classifies as. getPlayerError runs on the app thread, so the exoPlayer read is safe.
        val category =
            if (isOffline() && exoPlayer.currentMediaItem?.needsNetwork() == true) ErrorCategory.Network
            else classify(raw)
        // [2026-12-21] "No connection" only when the phone has none; connected, it is the server that cannot be reached.
        val (code, message) = when (category) {
            ErrorCategory.Network -> PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED to
                getString(if (isOffline()) R.string.playback_error_no_connection else R.string.server_unreachable)
            ErrorCategory.LoginOrAuth -> PlaybackException.ERROR_CODE_AUTHENTICATION_EXPIRED to
                getString(R.string.playback_error_login_required)
            ErrorCategory.Generic -> PlaybackException.ERROR_CODE_UNSPECIFIED to
                getString(R.string.playback_error_generic)
        }
        return PlaybackException(message, raw, code)
    }

    // [2026-12-21] One object for every server hold, so the session sees one unchanged error (ShufflePlayer.getPlayerError).
    @OptIn(UnstableApi::class)
    private val serverHoldError by lazy {
        PlaybackException(
            getString(R.string.server_unreachable_retrying), null,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        )
    }

    /**
     * One-time migration (2026-11-03), same pattern as normalization_force_disabled_v1: app Wi-Fi stored as
     * "off" (Auto) with app Mobile resolving to "lowest" streams 128 on Wi-Fi, so it is rewritten to "medium".
     * ⚠️ A STORED "off" IS NOT A CHOICE. From d0ad6b93 (2026-09-24) the settings screen persisted "off" as its
     * displayed default on first attach - see the corrected note at SettingsPlayerFragment's Wi-Fi row. The
     * condition therefore keys on the RESULT (128 on Wi-Fi) rather than on how the value was written. It only
     * overrides someone who deliberately chose Wi-Fi Auto with Mobile Lowest. An absent Wi-Fi key needs no
     * write: it reads as "medium" now. Runs before anything in this service selects a stream.
     */
    private fun migrateWifiQualityDefault() {
        val settings = app.settings
        if (settings.getBoolean("wifi_quality_default_v1", false)) return
        val wifi = settings.getString(UNMETERED_STREAM_QUALITY, null)
        val mobile = settings.getString(STREAM_QUALITY, streamQualities[2])
        settings.edit {
            if (wifi == "off" && mobile == streamQualities[2])
                putString(UNMETERED_STREAM_QUALITY, streamQualities[1])
            putBoolean("wifi_quality_default_v1", true)
        }
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        // [2026-12-23] The last service in this process left it true. First, before the player and its listener exist.
        state.destroying = false
        runCatching { migrateWifiQualityDefault() }
        // age_s_svc + service_create_count + heap sample. service_create_count > 1 means this process has
        // destroyed and recreated the service — the kill/rebind loop that makes heap_used_mb_svc a LATE sample.
        CrashKeys.onServiceCreate()
        startForegroundCompat()
        setListener(serviceListener)

        // ⚠⚠ HEAP TICKER, SERVICE HALF. The Activity has its own; this one covers the sessions
        // the Activity ticker cannot see - a restore OOM inside the service, and the background/AA OOM
        // loop - where nothing is in the foreground and no checkpoint may fire for minutes.
        // ⚠️ NO WAKEUPS: delay() suspends a coroutine, it does not schedule an alarm and cannot
        // wake the device. The ticker lives exactly as long as `scope`, i.e. until onDestroy, so it
        // cannot outlive the service or hold it alive.
        // ⚠️ SAFE ALONGSIDE THE ACTIVITY TICKER: both call CrashKeys.onHeapTick, whose running
        // max is an AtomicInteger getAndUpdate - see the note there.
        scope.launch {
            while (true) {
                CrashKeys.onHeapTick()
                delay(60_000)
            }
        }

        val player = ShufflePlayer(exoPlayer, ::mapAaError) {
            // Offline keeps the raw error, which mapAaError words as "No connection".
            serverHoldError.takeIf {
                ::eventListener.isInitialized && eventListener.isServerHeld && !isOffline()
            }
        }
        state.playedThenQueue = { player.playedThenQueue }
        scope.launch(Dispatchers.Main) {
            mediaChangeFlow.collect { (o, n) -> player.onMediaItemChanged(o, n) }
        }

        val callback = PlayerCallback(
            app, scope, app.throwFlow, extensions, state, downloadFlow, historyRepository,
            // See the parameter's note: the session callback is the only place user transport
            // intent is distinguishable from our own pauses.
            // The user taking over also cancels a network hold's resume. releaseFocus = false: the
            // focus listener's own posted check decides, once the command's outcome is known.
            onTransportIntent = {
                audioFocusListener.onTransportIntent()
                eventListener.clearNetworkHold(releaseFocus = false)
            },
            onTransportPress = { eventListener.onTransportPress() },
            // [2026-11-15] For the end-of-track sleep timer (PlayerCallback.startEndOfSong).
            localPlayer = exoPlayer,
        )

        val session = MediaLibrarySession.Builder(this, player, callback)
            .setBitmapLoader(PlayerBitmapLoader(this, scope))
            .setSessionActivity(getPendingIntent(this))
            // Disable Media3's ~1/sec periodic PlaybackState position pushes: recent Android Auto
            // versions reset the browse/queue scroll on every playback-state change, so the periodic
            // updates make the AA queue jump to the top every few seconds during playback (androidx/
            // media #2192, b/400923507). Discrete PlaybackState updates (play/pause/seek/track change)
            // still fire, and all standard controllers (AA, notification, lockscreen) extrapolate
            // position between them, so the seek bar is unaffected. Our own UI reads player position
            // directly on a 500ms ticker (PlayerUiListener), so it's independent of this flag.
            .setPeriodicPositionUpdateEnabled(false)
            // Behaviourally a no-op — NON_FATAL is already Media3's default (MediaLibraryService:465).
            // Stated explicitly because the default is load-bearing and its loss would be SILENT: under
            // FATAL, a library error replicated from ANY onGetChildren node takes the isFatal branch in
            // MediaSessionLegacyStub.createPlaybackStateCompat (:1843-1861) and publishes STATE_ERROR with
            // setActions(0) — over live playback of a DIFFERENT extension, since the platform session is
            // shared. That is the stuck-error-over-playback class we spent Aug 9-11 diagnosing. NON_FATAL
            // instead attaches only setErrorMessage + extras and leaves state/position/actions intact.
            // No compile error and no test would catch a change here, so do not "simplify" this line away.
            .setLibraryErrorReplicationMode(
                MediaLibrarySession.LIBRARY_ERROR_REPLICATION_MODE_NON_FATAL
            )
            .build()

        eventListener =
            PlayerEventListener(this, scope, session, state.current, extensions, app.throwFlow,
                fullQueueFlow = fullQueueFlow,
                isAndroidAutoConnected = { isAndroidAutoConnected },
                requestAudioFocus = { audioFocusListener.requestFocus() },
                activeLoadCount = { state.activeLoadCount.get() },
                // [2026-12-04] One song's resolves; arm one of the watchdog. See PlayerState.resolvesFor.
                resolvesFor = state::resolvesFor,
                // Epoch ms of the current load episode's start, 0 when idle - stuck_detail's loadAge.
                loadEpisodeStartMs = { state.loadEpisodeStartMs.get() },
                // >0 while a DataSource open() is blocked (the Deezer HEAD, a ranged GET, an HTTP
                // connect). The watchdog's second suppression arm - see OPEN_GRACE_MS. Static rather than
                // PlayerState because the counter lives where the opens happen.
                // True once onDestroy has begun - gates isDataSourceTeardownRace, so a lifecycle
                // assertion is absorbed only during a real teardown. See PlayerState.destroying.
                isDestroying = { state.destroying },
                // [2026-12-17] Per song (the current song's mediaId), so a buffering preload's open never counts
                // for the current song. See StreamableDataSource.SongCounts.
                openInFlight = { StreamableDataSource.openInFlightFor(it) },
                // Epoch ms the last open() finished - covers media3's inter-retry gaps, where
                // openInFlight is legitimately 0. See OPEN_IDLE_SLACK_MS.
                lastOpenEndMs = { StreamableDataSource.lastOpenEndMsFor(it) },
                // TRACER - relSkip. Diffed per item; see PlayerState.releasedPrepareSkips.
                releasedPrepareSkips = { state.releasedPrepareSkips.get() },
                // Clears the resumption marker once the queue lands (timeline non-empty) — the success
                // clear for onPlaybackResumption; on Main, since Player.Listener fires on the app looper.
                onQueueApplied = { state.resumptionApplying = false },
                // Returns-and-clears the cold-start re-seek latch (Main; Player.Listener fires on the app looper).
                consumeRestoreSeek = { state.pendingRestoreSeek.also { state.pendingRestoreSeek = null } },
                // Non-consuming peek at the same latch — gates the saveCurrentPos 0-write without clearing it
                // (Main; Player.Listener fires on the app looper).
                isRestoreSeekArmed = { state.pendingRestoreSeek != null },
                healthMonitor = healthMonitor,
                // A getter, not a value: the controller is created and destroyed as the slider moves.
                crossfade = { crossfade },
                // The network hold - see PlayerEventListener.holdForNetwork.
                isOffline = ::isOffline,
                resolveFailed = state::resolveFailed,
                // ALWAYS only for a hold episode, NEVER otherwise - see the note at
                // PlayerEventListener.keepIdleNotification for why ALWAYS and not AFTER_STOP_OR_ERROR.
                onKeepIdleNotification = { keep ->
                    holdKeepsIdleNotification = keep
                    applyIdleNotificationMode()
                },
                focusAllowsResume = { audioFocusListener.resumeAfterNetworkHold() },
                onNetworkHoldEnded = { audioFocusListener.onNetworkHoldEnded() },
                sleepTimerRunning = { state.sleepTimerEndsAt.value != null },
            )
        player.addListener(eventListener)
        // [2026-12-18] The pill's tracks, from the local player (see PlayerState.tracks). Registered on the same player as
        // eventListener, which stays the local one while casting (CastSessionController parks it with pause(), so its
        // tracks are kept, and it still follows the queue). Id and tracks are read in one expression, as PlayerUiListener did.
        state.tracks.value = player.currentMediaItem?.mediaId to player.currentTracks
        player.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                state.tracks.value = player.currentMediaItem?.mediaId to tracks
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                state.tracks.value = player.currentMediaItem?.mediaId to player.currentTracks
            }
        })
        // [2026-12-04] See NextItemPreload. On the inner main player; the sidecar never gets one.
        NextItemPreload(app, scope, state, exoPlayer, player, crossfade = { crossfade }).start()
        player.addListener(
            PlayerRadio(
                app, scope, player, app.throwFlow, state.radio, extensions.music, downloadFlow
            )
        )
        // Held, not anonymous, because CastSessionController feeds its isPlaying and position while
        // casting - see TrackingListener.castSource for why the inputs move and the listener does not.
        val tracking = TrackingListener(
            player, scope, extensions, state.current, app.throwFlow, historyRepository,
            isNaturalAdvance = { crossfade?.isHandoffInFlight == true || castController?.isAdvancingAtEnd == true },
            // [2026-12-21] On app.scope (background), so a song change does not cancel an ask already sent.
            onSongPlaying = { item ->
                app.scope.launch {
                    val extension = extensions.music.getExtension(item.extensionId) ?: return@launch
                    Cached.refreshCover(app, extension, item.mediaId)
                }
            },
            // [2026-12-26] TV: no Library label on a History row, so a row plays as it did before TV had the label. See
            // MediaItemUtils.libraryTabLabel.
            historyContext = { item ->
                item.playingFrom.takeUnless { it.isLibraryLabel() && app.context.isTv() }
            },
        )
        trackingListener = tracking
        player.addListener(tracking)
        player.addListener(effects)
        audioFocusListener = AudioFocusListener(
            this, player,
            isNetworkHeld = { eventListener.isNetworkHeld },
            onFocusLostWhileHeld = { eventListener.clearNetworkHold(releaseFocus = false) },
        )
        // [2026-12-03] Not on a TV, which never runs Android Auto. CarConnection's observeForever registers a broadcast
        // receiver on the main thread, and on a TV at boot that system call was slow enough to be an ANR one second after
        // start (Crashlytics 12cfcd78, build 1191, Google TV Streamer). On TV isAndroidAutoConnected stays false, which
        // is all its readers need (recomputeRouteState, PlayerEventListener's AA skips, CastSessionController), and
        // onDestroy's isInitialized check already skips removeObserver. aa_connected is still set, to false, as the
        // observer's first emission did, so TV reports keep the key.
        if (isTv()) CrashKeys.onAndroidAutoState(false)
        else {
            carConnection = CarConnection(this)
            carConnection.type.observeForever(carConnectionObserver)
        }
        // Phantom-PLAY route tracking: observe live BT/wired/USB audio-route changes, and SEED the flag
        // now from the current output set. The seed is the cold-open fix — after a long disconnect the
        // service is killed (START_NOT_STICKY) and this in-memory flag resets, so on recreation we must
        // re-derive it: no external output present => start post-disconnect, which is exactly the state
        // after a BT/car/AA disconnect. The CarConnection observer's initial emission recomputes again
        // once AA state is known.
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, Handler(Looper.getMainLooper()))
        recomputeRouteState()
        player.addListener(audioFocusListener)
        // The network hold's resume trigger. Only a NotConnected -> connected transition counts
        // (PlayerEventListener.onConnectivity); Wi-Fi <-> mobile does nothing.
        // [CORRECTED 2026-12-21] True of this flow and of an offline hold only. For a server hold, a default network that
        // becomes validated is a try: the collector below this one. networkFlow starts at
        // NotConnected (App's _networkFlow) until the first callback, so an online failure in that
        // first instant holds briefly and the first onAvailable reloads it into normal routing - one
        // extra resolve. Devices whose callback registration failed sit at Metered and never resume.
        scope.launch(Dispatchers.Main) {
            app.networkFlow.collect {
                eventListener.onConnectivity(it != NetworkConnection.NotConnected)
            }
        }
        scope.launch(Dispatchers.Main) {
            app.defaultNetworkChanges.collect { eventListener.onDefaultNetworkChanged() }
        }
        // ⚠️ AFTER the listener set, and the sidecar gets NONE of them. Attaching
        // PlayerEventListener / PlayerRadio / TrackingListener / effects / focus to a second player
        // would double-fire history, radio top-up and the skip breakers.
        crossfadeSessionPlayer = player

        // ⚠⚠ BUILT HERE BECAUSE THIS IS WHERE THE SESSION PLAYER EXISTS, AND REGISTERED
        // IMMEDIATELY BECAUSE A SESSION CAN START FROM THE TV. register() is a no-op when Play
        // Services is missing or stale (CastAvailability returns null), so this costs nothing on a
        // device that cannot cast - and it does NOT touch CastContext beyond that check, so the
        // framework's discovery is still only started by the quality sheet.
        // [CORRECTED 2026-11-23] It does touch CastContext: once the Play Services check passes, register() ->
        // CastAvailability.castContext -> CastContext.getSharedInstance, so the Cast framework starts here, on every service
        // creation, not only from the quality sheet. Moved here by 85577220 (2026-10-17), against the Oct 16-17 design (1133):
        // "Cast starts only when the quality sheet opens, never at launch" (the user). See the correction at CastAvailability.
        // [2026-12-19] NO CAST ON A TV (the user's decision): no controller, so nothing calls CastContext.getSharedInstance on
        // the main thread at service start (register()) or at teardown (onDestroy's unregister()). Crashlytics 8a2f712e (1201,
        // Google TV Streamer, Android 14, service start) was an ANR inside it: getSharedInstance -> MediaRouter ->
        // IAudioService.isVolumeFixed, a slow system call at TV boot like the Dec 3 CarConnection skip above (12cfcd78). The
        // async getSharedInstance(Context, Executor) would not help: it still runs MediaRouter.getInstance on the main thread
        // (play-services-cast-framework 23.0.0).
        // [CORRECTED 2026-12-22] "Would not help" is true of 8a2f712e only, which was inside MediaRouter. Crashlytics ad494bc1 (also
        // 1201, same TV model) was in DynamiteModule.load, which the async call does move off the main thread. See the note at
        // CastAvailability.castContext for that change on phones, not built.
        // Nothing on record shows a cast from Gladix on a TV. Every castController use
        // is `?.`, and QualitySelectionBottomSheet skips its Cast button on TV too, so no session can start without a listener.
        // Phones are unchanged. castStore and localServer stay as they are: lazy, and localServer is also the
        // PLAY_THROUGH_LOCAL_SERVER path.
        val controller = if (isTv()) null else CastSessionController(
            app = app,
            scope = scope,
            state = state,
            localServer = localServer,
            store = castStore,
            localPlayer = player,
            session = { mediaSession },
            tracking = { trackingListener },
            isAndroidAutoConnected = { isAndroidAutoConnected },
            // Before the swap, while the local player is still the session player - see the note on
            // CrossfadeController.onCastingStarted.
            // [2026-12-21] Starting a cast is also the user taking over: a resume still owed to the phone (after a call, or when
            // the network returns) is dropped, as any transport press does (onTransportIntent above). Otherwise it could
            // start the phone after the cast has ended.
            abortCrossfade = {
                crossfade?.onCastingStarted()
                audioFocusListener.onTransportIntent()
                eventListener.clearNetworkHold(releaseFocus = false)
            },
            keepIdleNotification = { keep ->
                castKeepsIdleNotification = keep
                applyIdleNotificationMode()
            },
        )
        castController = controller
        controller?.register()
        // [2026-12-19] TV keeps Cast out of Android's Output Switcher too: with no controller, a cast started there would
        // have nothing of ours to run it. The manifest declares MediaTransferReceiver for phones; this disables it here,
        // before the media session exists. A disabled component is not "declared": MediaTransferReceiver.isDeclared and
        // the Cast SDK both query receivers with flags 0 (mediarouter 1.9.0-beta01; cast-framework 23.0.0 zzbx). The
        // setting persists, so after the first run this is one read. See the receiver's note in AndroidManifest.xml for
        // why it is not done with a resource.
        if (isTv()) runCatching {
            val receiver = ComponentName(this, MediaTransferReceiver::class.java)
            if (packageManager.getComponentEnabledSetting(receiver) !=
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            ) packageManager.setComponentEnabledSetting(
                receiver, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP
            )
        }

        // ⚠⚠ THE ONE DRIVER THAT KEEPS THE RECEIVER ON THE QUEUE'S CURRENT TRACK.
        // Nothing is transferred to the receiver, so this is how it follows: the local queue changes
        // current item - by a user Next, by a queue edit, or by the cast leg ending and
        // CastSessionController advancing it - and the new item is loaded there. Every emission is
        // passed on, including the UNLOADED one, because the controller's own guard decides what is
        // already playing; see castedMediaId for why that split is necessary.
        // [2026-12-19] Not on a TV, which has no controller (see above).
        // [2026-12-21] Says nothing about playing: it used to pass play = true, so Next on a paused TV started the next song.
        // CastSessionController.wantPlaying decides.
        if (controller != null) scope.launch {
            state.current.collect {
                if (CastState.isCasting) withContext(Dispatchers.Main) {
                    controller.loadCurrentOnCast(positionMs = 0L)
                }
            }
        }
        syncCrossfade()
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                app.crashPlayerState = playbackState
            }

            /**
             * ⚠⚠ THE ONLY RELIABLE MOMENT TO HAND THE SIDECAR MAIN'S SESSION,
             * AND THE REASON THE ONE-SHOT COPY IN [syncCrossfade] WAS NOT ENOUGH. The id is
             * generated on the playback thread from ExoPlayerImpl's constructor and published
             * back to this thread asynchronously (1.11.0, :427-443), which is AFTER onCreate
             * has run - so the copy read UNSET. This fires with the real id the moment it
             * exists (ExoPlayerImpl.onAudioSessionIdChanged:3239-3244 sends
             * EVENT_AUDIO_SESSION_ID, including that first generation) and again on any later
             * change. It is the same mechanism EffectsListener already depends on, which is
             * why ITS effects were on the right session and the sidecar's audio was not.
             */
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                crossfade?.onMainSessionIdChanged(audioSessionId)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                app.crashIsPlaying = isPlaying
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                app.crashExtensionId = mediaItem?.extensionId ?: "none"
                // Reuse the already-decoded id (no second state round-trip); once per track transition.
                CrashKeys.onPlayingExtension(app.crashExtensionId)
            }
        })
        app.settings.registerOnSharedPreferenceChangeListener(listener)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(clearQueueReceiver, IntentFilter(ACTION_CLEAR_QUEUE),
                RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(clearQueueReceiver, IntentFilter(ACTION_CLEAR_QUEUE))
        }

        val notificationProvider = DefaultMediaNotificationProvider.Builder(this)
            .setChannelName(R.string.app_name)
            .build()
        notificationProvider.setSmallIcon(R.drawable.ic_gladix_mono)
        setMediaNotificationProvider(SafeNotificationProvider(notificationProvider))
        // Suppress the notification entirely when the timeline is empty (no track loaded).
        // NEVER mode causes MediaNotificationManager.shouldShowNotification() to return false
        // and call removeNotification() instead of our provider when the player is idle.
        // startForegroundCompat()'s initial placeholder remains visible until the first real
        // track notification replaces it — this is acceptable and avoids the "Loading…" flash.
        // [CORRECTED 2026-10-30] It is NOT always replaced: an empty queue (fresh install, Keep queue off,
        // a cleared queue) produces no first track and no player event, so the "Gladix"-only placeholder
        // stayed, un-swipeable, until something played. removeIdlePlaceholder now drops it after the cold
        // restore finds nothing; NEVER mode itself is unchanged.
        setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER)

        mediaSession = session
        // [2026-12-05] Deezer songs liked or unliked elsewhere: fix the hearts of those already in the queue (see
        // ExtensionLoader.deezerLikedChanges). Main: session.player is app-thread only.
        scope.launch(Dispatchers.Main) {
            extensions.deezerLikedChanges.collect { (added, removed) ->
                syncLikedInQueue(session.player, added, removed)
            }
        }
        // Belt-and-suspenders: ensure ExoPlayer's internal AudioFocusManager has
        // handleAudioFocus=false after all Media3 session initialization completes.
        // Session init calls player.setAudioAttributes(DEFAULT, true) through ShufflePlayer
        // (caught by the override), but calling directly on exoPlayer guarantees the
        // AudioFocusManager's internal state is locked off regardless of any timing race.
        exoPlayer.setAudioAttributes(musicAudioAttributes, false)

        // Producer: read the saved queue from disk ONCE into the shared Deferred (see PlayerState). Every
        // consumer awaits THIS — no path runs its own recoverPlaylist, so the cold-start double-restore
        // race is gone at the root. with(this@PlayerService) supplies the Context receiver the recover*
        // extensions need inside the coroutine.
        state.restoreDeferred = scope.async(Dispatchers.IO) {
            // Reuse the previous service instance's built items when the queue on disk has not changed
            // (see PlayerState.restoreCache for why this is a generation cache and not "once per
            // process"). The apply below is unaffected — only the disk read and the MediaItem
            // construction are skipped, so a recreated service still gets its queue.
            val generation = ResumptionUtils.queueGeneration
            state.restoreCache?.takeIf { it.first == generation }?.let {
                Log.d("GladixPlayback", "restore read: reused cache gen=$generation")
                return@async it.second
            }
            with(this@PlayerService) {
                val (items, index, pos) = recoverPlaylist(app, downloadFlow.value, healthMonitor)
                Log.d("GladixPlayback", "restore read: items=${items.size}")
                val data = if (items.isEmpty()) null
                else RestoreData(
                    items, index, pos,
                    recoverShuffle() ?: false,
                    recoverRepeat() ?: Player.REPEAT_MODE_OFF,
                    recoverOriginalOrder()
                )
                // Key on the generation captured BEFORE the read: a write that lands mid-read bumps it,
                // so the next instance misses this entry and re-reads rather than serving a torn build.
                state.restoreCache = generation to data
                data
            }
        }
        // App-open apply: the sole restorer for a controller-driven cold start. Main-atomic, gated on an
        // empty player + the resumption marker; KEEP_QUEUE is honored inside applyRestoreIfCold. It does
        // NOT prepare() — same lazy-STATE_READY reason as before; prepare() waits for play().
        scope.launch {
            callback.applyRestoreIfCold(player)
            // Nothing restored and nothing playing: see removeIdlePlaceholder.
            withContext(Dispatchers.Main) { removeIdlePlaceholder(player) }
        }
        scheduleRestoreSnapshotRelease(player)
    }

    /**
     * Frees the cold-start restore snapshot once it can no longer be needed.
     *
     * ⚠️ WHY: PlayerState.restoreCache and restoreDeferred were set once and NEVER cleared — a grep for
     * assignments in the whole tree returned only the two writes. Both hold the SAME RestoreData, whose
     * `items` is the full list of built MediaItems, and PlayerState is a Koin singleton. Measured on the
     * 2026-09-07 OOM reports: heap_used_mb_build is 45-63 MB at restore_build_count = 2001, i.e. ~20-30 KB
     * per MediaItem, so the snapshot retained 40-60 MB for the whole session — held TWICE, beside a live
     * timeline of 5,432 items that is a separate copy of the same class of data, on a device whose growth
     * limit is 384 MB.
     *
     * ⚠️ WHY A TTL AND NOT A SIZE CAP. The cache exists for the build-1039 service-creation storm: ~1050
     * creations in 42-73 s, each of which re-read the queue and rebuilt every MediaItem (~85,000 builds in
     * a minute, 20 MB -> 255 MB, fatal). That storm is bounded in TIME and unbounded in QUEUE SIZE, and
     * the cache's BENEFIT scales with queue size exactly as its cost does — a storm over 2,001 items is
     * 25x worse than the 81-item queue it was justified against. Capping what the cache retains would
     * therefore disable it precisely where it matters most. Time is the correct knob; size is not.
     *
     * ⚠️ EXPIRY COSTS A DISK READ, NOT CORRECTNESS. A service re-created after release simply re-reads and
     * rebuilds — the pre-cache behaviour, which PlayerState.restoreCache's own note describes as "merely
     * wasteful" rather than fatal. The failure mode of releasing too early is the state the cache was
     * added to improve, never the state it was added to prevent.
     *
     * ⚠️ THE RELEASE CONDITION IS THE PART THAT COULD BREAK RESTORE, so it is a conjunction, not a timer.
     *
     * THERE ARE THREE AWAITERS OF restoreDeferred AT HEAD, not two — grep it before changing this gate:
     *   1. PlayerCallback.applyRestoreIfCold  — service create. Done once the timeline is non-empty; its
     *      own gate is `mediaItemCount != 0 || resumptionApplying` anyway, the same layer we release on.
     *   2. PlayerCallback.onPlaybackResumption — media button. Media3 invokes it ONLY when
     *      getCurrentMediaItem() == null, so a non-empty timeline means it cannot be called again.
     *   3. ⚠️ PlayerViewModel:164 — THE BINDING CONSTRAINT, and the reason the timeline alone is not a
     *      sufficient gate. It awaits inside getController { … }, i.e. when the UI's MediaController
     *      connects, which happens AFTER the service has applied the queue BY DESIGN — and again on every
     *      later Activity creation. Releasing on a non-empty timeline alone would null the Deferred out
     *      from under a UI that opens minutes later (e.g. after a Bluetooth resume).
     *
     * (An older record counts FOUR consumers. That predates this cache: PlayerViewModel is listed among
     * the files the restoreCache change itself touched, so consumer 3 was added or reworked in the same
     * commit and the older count describes a different set — the same drift as its cited PlayerService.kt
     * :293, which is :391 here. THREE is the count at HEAD. Other disk-restore paths — AndroidAutoCallback
     * x2, the widget's ControllerHelper, PlayerCallback:235 and onPlaybackResumption's isForPlayback=false
     * branch — call recoverTracks() DIRECTLY and never touch the Deferred, so this release cannot affect
     * them.)
     *
     * SO THE GATE IS `mediaItemCount != 0 && current.value != null`. A non-null `current` means either the
     * service's own listener or consumer 3's seed has already run, which is exactly the write consumer 3
     * would otherwise be making — so nothing is still owed the snapshot.
     *
     * ⚠️ BOTH TERMS ARE LOAD-BEARING. NEITHER SUBSUMES THE OTHER. DO NOT DELETE EITHER.
     * There is a recorded claim that "playerState.current is safe to observe — it only goes null when
     * mediaItemCount == 0", and reading it as "current != null implies mediaItemCount != 0" makes term 1
     * look redundant. IT IS NOT: that claim is about when current goes NULL, and the converse is false.
     * PlayerEventListener.updateCurrentFlow has a third branch —
     *     } else if (player.mediaItemCount == 0 && currentFlow.value?.isPlaceholder == true) {
     *         // Keep the placeholder until we have real items or decide to clear
     * — and consumer 3 writes exactly such a placeholder (PlayerState.Current(..., isPlaceholder = true)).
     * So `current != null` WITH `mediaItemCount == 0` is a real, deliberately-preserved state: the UI has
     * seeded from this snapshot and the service has not applied the queue yet. Releasing there would
     * destroy THE ONLY COPY of data the UI is still displaying from.
     * The two terms do NOT cover symmetric halves, and term 1's scope is the narrower one:
     *   current != null      is the ROUTINE guard — queue applied, consumer 3 not yet seeded.
     *   mediaItemCount != 0  covers the states where the queue is NEVER APPLIED, so a placeholder is all
     *                        there is. Transiently that is a millisecond race on any cold start (both
     *                        awaiters resume from the same Deferred onto Main in unspecified order), which
     *                        would never survive to a 90s deadline. DURABLY it is at least two real
     *                        configurations: the BT-reconnect-cold-start-before-restore path, and
     *                        KEEP_QUEUE disabled — applyRestoreIfCold returns on its first line when that
     *                        setting is off, while consumer 3 has no such gate and seeds anyway, leaving a
     *                        placeholder against an empty timeline for the whole session.
     * VERIFIED 2026-09-07, not inferred: isPlaceholder is written in exactly two places, both consumer 3
     * (PlayerViewModel:182 restore branch, :202 history fallback). updateCurrentFlow never sets it — it
     * constructs Current(index, item, isLoaded, isPlaying, false) positionally.
     * And there is no flicker to worry about in the other direction: updateCurrentFlow nulls `current`
     * only when currentMediaItem is null AND that placeholder branch does not apply, i.e. when the player
     * genuinely holds nothing — so a track playing at the deadline always satisfies term 2.
     *
     * ⚠️ AND YES, THIS GATE DOES OPEN ON AN AT-REST COLD RESTORE — the case this whole change exists for,
     * where the queue is restored and nothing is ever played. Recorded as a MECHANISM so it is not
     * re-derived: `current` is PlayerState.current (PlayerService passes state.current into
     * PlayerEventListener as currentFlow), written by updateCurrentFlow, which onEvents calls on
     * EVENT_TIMELINE_CHANGED / EVENT_MEDIA_ITEM_TRANSITION (among others). setMediaItems fires BOTH of
     * those on its own, and updateCurrentFlow then reads a non-null player.currentMediaItem and writes
     * Current. NO prepare() IS INVOLVED. An earlier observation of `current` appearing after a restore
     * that did setMediaItems AND prepare is consistent with this but does not make prepare necessary — it
     * was incidental to that path. applyRestoreIfCold deliberately does not prepare(), and the gate opens
     * anyway. (Belt: consumer 3 also writes `current` itself while consuming the snapshot, so even absent
     * the service listener the gate would open precisely when consumer 3 is finished with the data.)
     *
     * ⚠️ WHAT A LOOSENED GATE LOOKS LIKE, since the failure is silent and does NOT resemble a crash: the
     * QUEUE STAYS INTACT and only the UI degrades. Consumer 3 is the sole initial writer of `current`; with
     * a null snapshot it falls to the last-played history track, which is the documented path for "no
     * restorable queue". So a restorable queue looks UNRESTORABLE TO THE UI ONLY — the mini-bar seeds from
     * the wrong track, AND the scrubber loses its position, because history tracks always start from the
     * beginning and there is no equivalent of RestoreData.pos in that fallback. Two wrong things, both
     * silent, neither of which points at this release.
     *
     * ⚠️ THIS GATE READS current.value; IT NEVER WRITES IT. That distinction is deliberate. The position/
     * current area has form — an earlier session found three independent writers racing (current.value,
     * viewModel.queue, adapter.currentList) and fixed it by REMOVING a writer, so adding one here would be
     * the exact shape that went wrong. A read introduces one ordering dependency and only one: this
     * release must not run before whoever sets `current` first, which the gate enforces by construction —
     * if it is still null we return and, being a one-shot delay, never retry.
     *
     * If the player is STILL EMPTY at the deadline we keep the snapshot: that is the case where a later
     * media button genuinely still needs it, and it is also the case where the snapshot is the ONLY copy
     * rather than a duplicate, so holding it costs nothing this change was meant to save. Same for a null
     * `current`. Because the delay is one-shot, either miss keeps the snapshot for the SESSION — accepted
     * for the same reason: in both states it is not the duplicate this change exists to remove.
     */
    private fun scheduleRestoreSnapshotRelease(player: Player) {
        scope.launch {
            delay(RESTORE_SNAPSHOT_TTL_MS)
            withContext(Dispatchers.Main) {
                if (player.mediaItemCount == 0 || state.current.value == null) return@withContext
                state.restoreCache = null
                state.restoreDeferred = null
                Log.d("GladixPlayback", "restore snapshot released after ${RESTORE_SNAPSHOT_TTL_MS}ms")
            }
        }
    }

    /**
     * [2026-12-05] Sets the heart of every Deezer song in the queue whose id is in [added] (liked) or [removed] (unliked), with the
     * same rebuild PlayerCallback.applyRating uses for a heart tap (the rating on the item's metadata, then replaceMediaItem). Every
     * index, not just the current one, so a song reached later by Next or Previous is right too (1195: the restored song stayed empty
     * through Next and Previous, as the same queue item is not resolved again). Main thread only (session.player).
     * Items already showing the right heart are left alone.
     * ONLY RESOLVED ITEMS (isLoaded). An unresolved one is skipped: its resolve reads the cache ExtensionLoader rewrote before
     * emitting, so it comes out right on its own. Rebuilding it would cost a resolve and drop NextItemPreload's work, because
     * StreamableMediaSource.canUpdateMediaItem is false until its actualSource exists, so Media3's replaceMediaItems
     * (ExoPlayerImpl.java:790, media3 1.11.1) builds a new source and releases the old one, cancelling its resolve. A resolved
     * item's timeline copy carries actualSource's uri (MediaItemUtils.buildForSource), so a progressive source accepts it
     * (ProgressiveMediaSource.java:387) and the update is in place: no new resolve, the preloaded result is kept. Same in-place
     * path a heart tap takes in PlayerCallback.applyRating.
     * The id check runs first and isLoaded before extensionId (which deserializes the state), so a long queue costs one
     * getMediaItemAt and one set lookup per item.
     * Known gap: a resolve that read the cache before that rewrite and finishes after this would bring the old heart back. Cache reads
     * are a file read, so the window is short.
     */
    private fun syncLikedInQueue(player: Player, added: Set<String>, removed: Set<String>) {
        if (added.isEmpty() && removed.isEmpty()) return
        for (index in 0 until player.mediaItemCount) {
            val item = player.getMediaItemAt(index)
            val liked = when (item.mediaId) {
                in added -> true
                in removed -> false
                else -> continue
            }
            if (!item.isLoaded) continue
            if (item.extensionId != ExtensionLoader.DEEZER_ID || item.isLiked == liked) continue
            val newItem = item.buildUpon().setMediaMetadata(
                item.mediaMetadata.buildUpon().setUserRating(ThumbRating(liked)).build()
            ).build()
            player.replaceMediaItem(index, newItem)
        }
    }

    // Called at the very top of onCreate() to satisfy Android's 5-second startForeground()
    // requirement before any heavyweight initialization (ExoPlayer, MediaLibrarySession, etc.).
    // Uses DefaultMediaNotificationProvider's channel/notification IDs so that Media3's own
    // startForeground() call (which fires once the session has an active player state) cleanly
    // replaces this placeholder notification with real media controls.
    @OptIn(UnstableApi::class)
    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService<NotificationManager>()!!
            if (nm.getNotificationChannel(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID,
                        getString(R.string.app_name),
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
        val notification = NotificationCompat.Builder(
            this, DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
        )
            .setSmallIcon(R.drawable.ic_gladix_mono)
            .setContentTitle(getString(R.string.app_name))
            .setContentIntent(getPendingIntent(this))
            .setSilent(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException (API 31+): service was started via
            // bindService() from a background caller (e.g. widget MediaController connection)
            // rather than startForegroundService(), so mAllowStartForeground=false and
            // startForeground() is rejected. No 5-second obligation exists for bind-started
            // services; the service runs as bound until startForegroundService() elevates it.
            // foregroundStartSuppressed is set so onUpdateNotification() can retry once Media3
            // posts a real notification and the AA binding chain has had time to allow it.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e.javaClass.name == "android.app.ForegroundServiceStartNotAllowedException"
            ) {
                foregroundStartSuppressed = true
                return
            }
            throw e
        }
    }

    // Media3's MediaNotificationManager.startForeground() (called when album art loads
    // asynchronously and the notification is rebuilt) throws ForegroundServiceStartNotAllowedException
    // on API 31+ when the service was started via bindService() rather than startForegroundService().
    // We can't patch Media3's internal code, but onUpdateNotification() is the last public override
    // point before execution enters MediaNotificationManager, so we catch the exception here.
    //
    // If the initial startForegroundCompat() was suppressed (foregroundStartSuppressed == true),
    // we attempt to promote to foreground here before delegating to Media3, closing the vulnerable
    // window between the AA bind and the first real media notification.
    @OptIn(UnstableApi::class)
    override fun onUpdateNotificationAsync(
        session: MediaSession, startInForegroundRequired: Boolean
    ): ListenableFuture<Void?> {
        // [2026-12-21] The future succeeds only when Media3 updated its own notification, and fails on a refused foreground
        // start, so this is where the fallback notification is no longer needed. See MediaSessionServiceListener.
        val update = super.onUpdateNotificationAsync(session, startInForegroundRequired)
        update.addListener({
            if (runCatching { update.get() }.isSuccess) serviceListener.cancelFallback()
        }, ContextCompat.getMainExecutor(this))
        return update
    }

    @OptIn(UnstableApi::class)
    private val serviceListener by lazy { MediaSessionServiceListener(this, getPendingIntent(this)) }

    // [2026-12-21] Two owners of one Media3 setting: PlayerEventListener's network hold and a cast. NEVER comes back only when
    // neither wants the notification kept, so ending one cannot undo the other. Main thread only.
    private var holdKeepsIdleNotification = false
    private var castKeepsIdleNotification = false

    @OptIn(UnstableApi::class)
    private fun applyIdleNotificationMode() = setShowNotificationForIdlePlayer(
        if (holdKeepsIdleNotification || castKeepsIdleNotification) SHOW_NOTIFICATION_FOR_IDLE_PLAYER_ALWAYS
        else SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER
    )

    @OptIn(UnstableApi::class)
    override fun onUpdateNotification(session: MediaSession, startInForeground: Boolean) {
        // Playback resumed — swap back to the media controls notification
        if (foregroundStartSuppressed) {
            try {
                val placeholder = NotificationCompat.Builder(
                    this, DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
                )
                    .setSmallIcon(R.drawable.ic_gladix_mono)
                    .setSilent(true)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
                        placeholder,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                } else {
                    startForeground(
                        DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
                        placeholder
                    )
                }
                foregroundStartSuppressed = false
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    e.javaClass.name != "android.app.ForegroundServiceStartNotAllowedException"
                ) throw e
                // Still not allowed — remain suppressed, try again on the next update
            }
        }
        try {
            super.onUpdateNotification(session, startInForeground)
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e.javaClass.name == "android.app.ForegroundServiceStartNotAllowedException"
            ) return
            throw e
        }
    }

    // Wraps DefaultMediaNotificationProvider to catch ForegroundServiceStartNotAllowedException
    // thrown from the async bitmap callback (OnBitmapLoadedFutureCallback.onSuccess). That path
    // fires after onUpdateNotification() has already returned, so the catch in onUpdateNotification()
    // cannot intercept it. Wrapping the Provider.Callback here catches it at the last public point
    // before the exception propagates to an uncaught crash.
    @OptIn(UnstableApi::class)
    private class SafeNotificationProvider(
        private val delegate: DefaultMediaNotificationProvider
    ) : MediaNotification.Provider {
        override fun createNotification(
            session: MediaSession,
            customLayout: ImmutableList<CommandButton>,
            actionFactory: MediaNotification.ActionFactory,
            callback: MediaNotification.Provider.Callback
        ): MediaNotification {
            val safeCallback = MediaNotification.Provider.Callback { notification ->
                try {
                    callback.onNotificationChanged(notification)
                } catch (e: Exception) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                        e.javaClass.name != "android.app.ForegroundServiceStartNotAllowedException"
                    ) throw e
                    // Service was demoted while album art was loading — safe to swallow
                }
            }
            return delegate.createNotification(session, customLayout, actionFactory, safeCallback)
        }

        override fun handleCustomCommand(
            session: MediaSession, action: String, extras: Bundle
        ): Boolean = delegate.handleCustomCommand(session, action, extras)

        override fun getNotificationChannelInfo() = delegate.notificationChannelInfo
    }

    override fun onDestroy() {
        // ⚠⚠ FIRST, BEFORE ANY RELEASE. From here on, a message-less IllegalStateException
        // out of media3's close() cascade is a genuine teardown race and PlayerEventListener's
        // isDataSourceTeardownRace may absorb it. Set before the player, the session and the
        // SimpleCache go away, because the race it licenses is POST-release - moving this line down,
        // below any release() below, reopens exactly the window it exists to cover.
        state.destroying = true
        state.playedThenQueue = { emptyList() }
        // [2026-12-21] Lets go of the server hold's wake lock and timer.
        if (::eventListener.isInitialized) eventListener.clearNetworkHold(releaseFocus = false)
        if (::carConnection.isInitialized) carConnection.type.removeObserver(carConnectionObserver)
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        unregisterReceiver(clearQueueReceiver)
        // Before the player's release below: stop() closes the accept socket and shuts the workers
        // down, so no request can open a DataSource against a cache that is about to be released.
        // Safe when never started - stop() on an unstarted server is a no-op, and touching the lazy
        // here only constructs the object.
        // ⚠⚠ [WIDENED 2026-10-17] NO FLAG IN THIS CONDITION ANY MORE. The note here
        // said to widen it once a Cast session could start the server, and one can: unregister()
        // ends any live session, which stops the server through the normal path, and the
        // unconditional stop below catches a server started by the debug flag or left up by a
        // session that never reported its end. stop() on an unstarted server is a no-op.
        castController?.unregister()
        castController = null
        trackingListener = null
        localServer.stop()
        mediaSession?.run {
            // Flush the debounced queue save synchronously BEFORE releasing the player and cancelling
            // the scope (which would drop a pending scheduleSaveQueue). Must run before player.release()
            // — a released player reports an empty timeline, which saveQueueBlocking no-ops on.
            ResumptionUtils.saveQueueBlocking(applicationContext, player)
            audioFocusListener.release()
            // Before the main player's release: two synchronous releases now share the 500ms
            // setReleaseTimeoutMs budget this file's note sizes against an onDestroy ANR.
            crossfade?.release()
            crossfade = null
            // Synchronous final effect-session CLOSE. MUST precede scope.cancel() below: the runtime CLOSE
            // (broadcastAudioSessionCloseDeferred) posts to this scope, which cancel() would drop — so the
            // teardown close is done synchronously here, while the session is still live and before the
            // scope dies. effects is always initialized (addListener in onCreate); teardown isn't a
            // contended cold-start, so a synchronous sendBroadcast is fine.
            effects.releaseBlocking()
            release()                  // mediaSession first — Media3 requirement
            player.release()           // player second — main thread, synchronous
            mediaSession = null
        }
        scope.cancel()
        // [2026-12-23] A resume cut short here never clears this itself: onPlaybackResumption's own resets need a live scope.
        // PlayerState outlives the service (a Koin single), so left true it made the next service skip the queue restore.
        state.resumptionApplying = false
        super.onDestroy()
    }

    private val cache by inject<SimpleCache>()

    /**
     * The Cast serving layer. Lazy, so constructing it costs nothing until something asks - and
     * with LocalMediaServer.PLAY_THROUGH_LOCAL_SERVER off, nothing ever does.
     *
     * ⚠⚠ NOTHING HERE BINDS A SOCKET. ONE REQUEST FOR A STREAM URL DOES.
     * There is no start() call at app launch, at service creation, or anywhere on the launch
     * path: LocalMediaServer.urlFor binds on first use, so a normal run opens no listening
     * socket, and neither does a test build in which nothing is ever played. The `lazy` here is
     * the second half of that - with the flag off, the object itself is never even constructed,
     * because R8 removes the only two branches that touch it.
     * ⚠️ AND THE ONLY STOP SITE IS onDestroy, WHICH IS LESS THAN WAS ASKED FOR.
     * An earlier release point was wanted ("stop it when no longer needed") and there is no safe
     * one in this stage: a MediaSource created while the server was up holds a tokenised URL, and
     * LocalMediaServer.stop clears the token registry - so stopping while that source is still in
     * the timeline turns its next seek into a 404 and kills playback. Pausing, going idle and
     * clearing the queue all leave such a source reachable. The release point that IS safe is the
     * one stage 3 needs - a Cast session ending, where the whole remote player is torn down
     * anyway - so the mechanism is here and the trigger lands with it.
     * ⚠️ SHARES state.servers WITH THE PLAYER'S OWN CHAIN, which is what makes the
     * cache keys match - see the class note. It can only serve a track whose server is already
     * resolved; StreamableResolver puts it there, and nothing here resolves.
     */
    /**
     * ⚠⚠ DECLARED BEFORE [localServer] BECAUSE THE SERVER READS FROM IT. A
     * CastPlan.Materialise token is served from the file this store produced, so the server needs
     * the reference; nothing else does. Both are lazy, so a device that never casts constructs
     * neither.
     */
    private val castStore by lazy { CastStreamStore(app.context, cache, state.servers) }

    private val localServer by lazy {
        LocalMediaServer(app.context, cache, state.servers, castStore)
    }

    private var trackingListener: TrackingListener? = null
    private var castController: CastSessionController? = null

    private val mediaChangeFlow = MutableSharedFlow<Pair<MediaItem, MediaItem>>()

    @OptIn(UnstableApi::class)
    private fun offloadPreferences() =
        TrackSelectionParameters.AudioOffloadPreferences.Builder()
            // Offload is disabled unconditionally. The Pixel 10 (Tensor G5) gapless-offload
            // HAL drops audio silently across a natural track boundary; forcing ExoPlayer to
            // decode on the CPU gives device-agnostic software gapless.
            .setAudioOffloadMode(AUDIO_OFFLOAD_MODE_DISABLED)
            .setIsGaplessSupportRequired(true)
            .setIsSpeedChangeSupportRequired(true)
            .build()

    // ⚠⚠ deviceVolumeControl EXISTS BECAUSE THE QUALITY SHEET'S VOLUME SLIDER READ 0%
    // AND DID NOTHING, AND THE CAUSE IS A MEDIA3 DEFAULT. ExoPlayer.Builder's
    // deviceVolumeControlEnabled field is declared uninitialised (ExoPlayer.java:282, 1.11.0) so it
    // DEFAULTS TO false, and two things follow from that in ExoPlayerImpl:
    //   :360-364  all five device-volume commands are addIf(COMMAND_*, deviceVolumeControlEnabled),
    //             so COMMAND_GET/SET_DEVICE_VOLUME were simply not available - which is why
    //             MediaController.setDeviceVolume was dropped and the slider did nothing;
    //   :462-473  streamVolumeManager is only CONSTRUCTED when the flag is true, else null, and
    //             :1983-1990 getDeviceVolume() returns 0 when it is null - hence 0%.
    // ⚠⚠ AND IT CHANGES NOTHING FOR ANDROID AUTO OR THE NOTIFICATION. The question is
    // whether the legacy session flips to REMOTE volume handling now that the commands exist, and
    // it cannot: MediaSessionLegacyStub.createVolumeProviderCompat (:2076-2079) returns null when
    // `player.getDeviceInfo().playbackType == DeviceInfo.PLAYBACK_TYPE_LOCAL` - BEFORE it looks at
    // any command - and onDeviceInfoChanged then calls setPlaybackToLocal. Our ExoPlayer is always
    // LOCAL, so no VolumeProviderCompat is installed and the car's and the notification's volume
    // behaviour is byte-identical. The only observable change is that controllers see the five
    // commands and getDeviceVolume returns the real STREAM_MUSIC value.
    // ⚠️ THE SIDECAR PASSES false, FOR THE SAME REASON IT OPTS OUT OF THE STUCK
    // BACKSTOP. Enabling it builds a second StreamVolumeManager, which registers its own
    // VOLUME_CHANGED_ACTION receiver (StreamVolumeManager.java:51-52) - two receivers and two
    // managers reporting the same system stream, on a player nothing reads the volume of.
    // The stream is the one the audio attributes name: StreamVolumeManager is constructed with
    // audioAttributes.getVolumeControlStream(), which for musicAudioAttributes is STREAM_MUSIC -
    // a second route to the same conclusion as C.STREAM_TYPE_DEFAULT in PlayerViewModel's note.
    // ⚠️ stuckBufferingTimeoutMs IS NULLABLE SO THE SIDECAR CAN OPT OUT. Our 60s backstop
    // raises StuckPlayerException into onPlayerError, and the sidecar has NO listeners - so on the
    // sidecar that error would have no owner. The main player's call site is unchanged by the default.
    @OptIn(UnstableApi::class)
    private fun createExoplayer(
        audioEffectsProcessor: AudioEffectsProcessor,
        handleAudioBecomingNoisy: Boolean = true,
        stuckBufferingTimeoutMs: Int? = 60_000,
        deviceVolumeControl: Boolean = true,
        // [2026-12-04] True for the main player only: NextItemPreload's resolve-only LoadControl, and its sources wait
        // for the current song's first READY before resolving another song. False keeps today's player exactly.
        resolveOnlyPreload: Boolean = false,
    ) = run {
        val audioOffloadPreferences = offloadPreferences()

        val factory = StreamableMediaSource.Factory(
            app, scope, state, extensions, cache, downloadFlow, mediaChangeFlow,
            waitForCurrentReady = resolveOnlyPreload,
            deleteDownload = { downloader.deleteDownload(it, deleteFiles = false) },
            // Resolved per media source, not captured once: the server may not have been up when
            // this player was built, and urlFor returning null is the "use the normal chain" answer.
            proxyUrl = if (LocalMediaServer.PLAY_THROUGH_LOCAL_SERVER) {
                { key -> localServer.urlFor(key) }
            } else null
        )

        // ⚠⚠ EXPLICIT LoadControl BECAUSE MEDIA3 CLASSIFIES EVERY GLADIX TRACK AS LOCAL
        // PLAYBACK, AND IT IS WRONG ABOUT ALL OF THEM. DefaultLoadControl.isLocalPlayback reads the
        // TIMELINE WINDOW's MediaItem uri and returns true when the scheme is EMPTY or in
        // LOCAL_PLAYBACK_SCHEMES. Our uri is MediaItemUtils.buildForSource's
        // Base64.encode(Key(trackId, sourceIndex, extensionId)) - and the Base64 alphabet contains no
        // colon, so that uri can NEVER carry a scheme. The outer item
        // (MediaItemUtils.build's setUri(state.item.id), a bare extension-authored track id) is scheme-less
        // too, so the reading does not fork: Deezer, Spotify and Combine streams were all being
        // buffered as if they were files on disk.
        //
        // WHEN IT STARTED: Media3 1.9.0 introduced isLocalPlayback and the separate
        // *_FOR_LOCAL_PLAYBACK defaults (verified against DefaultLoadControl.java at tags 1.8.0,
        // which has none of them, and 1.9.0, which has all six). We went 1.8.0 -> 1.10.1 in
        // 464d4d3f (2026-06-06, build 868, bumped for the Android 16 ANRs), SKIPPING 1.9.0 - so the
        // behaviour arrived as an unremarked side effect of that bump. THIS RESTORES THE PRE-JUNE
        // BEHAVIOUR EXACTLY: the four values below are 1.11.0's own STREAMING defaults
        // (DEFAULT_MIN_BUFFER_MS / DEFAULT_MAX_BUFFER_MS / DEFAULT_BUFFER_FOR_PLAYBACK_MS /
        // DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS), applied to both classifications.
        // ⚠️ THE START/REBUFFER PAIR IS 1_000 / 2_000 AND THAT REALLY IS STOCK - IT IS
        // NOT 2_500 / 5_000, WHICH IS THE OBVIOUS OBJECTION AND IS WRONG. Checked at both ends:
        // DefaultLoadControl.java:90 and :102 in the PINNED 1.11.0 sources jar declare 1000 and
        // 2000, and the same two constants at tag 1.8.0 - the version we actually shipped before
        // 2026-06-06 - declare 1000 and 2000 as well. 2500 / 5000 are the pre-2.12 ExoPlayer2
        // values; they have not been media3's defaults at any version this app has ever used, so
        // setting them here would be a behaviour CHANGE dressed as a restore. Do not "correct"
        // these upward on the strength of a remembered number - re-read the two lines instead.
        // (Only the LOCAL afterRebuffer value differs from stock streaming: 1000 at :109 versus
        // 2000 at :102. That one-second difference is the only part of this pair the
        // misclassification was changing.)
        //
        // ⚠⚠ GENERIC SETTERS ONLY, AND THAT IS THE MECHANISM RATHER THAN A STYLE CHOICE.
        // setBufferDurationsMs and setPrioritizeTimeOverSizeThresholds write the local fields as well
        // and leave Builder.onlyGenericConfigurationMethodsCalled true; build() then mirrors every
        // generic value onto its local counterpart, under its own comment saying so. The
        // classification therefore stops mattering - it is still computed, it just can no longer
        // select a different number.
        // ⚠️ SO DO NOT ADD A *ForLocalPlayback OR *ForStreaming SETTER HERE WITHOUT
        // READING THIS NOTE. Any one of them sets that flag FALSE, the mirroring in build() stops,
        // and every streaming track silently goes back to the 1 s floor below. If local tuning is
        // ever genuinely wanted, note that downloads and the Offline extension are the ONLY items
        // classified local CORRECTLY (their uri really is file://), and they are already off this
        // path - StreamableMediaSource.getFactory sends them to the non-cache factories and
        // StreamableLoader.loadServer short-circuits downloads to Uri.fromFile before any extension
        // call. A 50 s fill of a local file is one disk read of a few MB.
        // [CORRECTED 2026-12-30] "getFactory sends them to the non-cache factories" was false when written: it split on isLive alone,
        // so local files were read through the cache factories and copied into the cache. True since this date
        // (StreamableDataSource.isLocalFile), except for a local file sent as a Raw source. Nothing about the buffer changes.
        //
        // WHY min == max, WHICH IS THE WHOLE FIX. In shouldContinueLoading the local defaults give
        // min 1 s / max 50 s, and the band between them is STICKY - the method's own trailing
        // comment is "Else don't change the loading state". So the loader stopped at 50 s and did not
        // resume until the buffer had drained BELOW ONE SECOND, a ~49 s hysteresis. Two things follow,
        // both measured: loading averaged 1.00x bitrate (1.16x / 0.97x / 0.99x on three tracks -
        // a drain-to-empty gate produces exactly 1x by construction, which no server-side trickle
        // would), and load completion scattered across dur-10 s to dur-31 s instead of landing at
        // dur-50 s. With min == max the band is DEGENERATE and that `else` is unreachable: the loader
        // stops at 50 s and resumes on the next evaluation below it. Any equal pair has this
        // property; 50 s is the one with four months of field history behind it.
        // WHAT THE HYSTERESIS COST, beyond a thin buffer: ProgressiveMediaPeriod's loadable calls
        // dataSource.open() ONCE, outside its read loop, and parks on loadCondition.block() inside it
        // - the close is in the OUTER finally. So the HTTP connection was held OPEN AND IDLE for the
        // whole 50 s -> 1 s drain, with no client-side timer running (RawDataSource.read is not
        // in flight, so okhttp's readTimeout is not counting). A CDN or NAT dropping that idle socket
        // surfaces on resume as an IOException, which recovers - at the price of a full Deezer
        // re-open (HEAD getContentLength + ranged GET + Blowfish prime) inside the buffering path,
        // with the buffer at one second. See the cost note at CacheOnlyTailSource's class comment.
        //
        // WHY targetBufferBytes IS LEFT ALONE AND prioritizeTimeOverSizeThresholds IS FALSE. The byte
        // cap must stay BINDING, which is the lesson of the August OOM run (builds 1008/1013 queue
        // OOMs, 1032's unexplained ~200 MB). The local default flips prioritizeTime to TRUE, which
        // licenses the loader to exceed the byte cap to reach minBuffer; at a 1 s floor that almost
        // never fired, at a 50 s floor it would become a live licence. False keeps the cap in charge.
        // The cap itself is DEFAULT_AUDIO_BUFFER_SIZE = 200 * C.DEFAULT_BUFFER_SEGMENT_SIZE, and
        // C.DEFAULT_BUFFER_SEGMENT_SIZE is 64 * 1024 - so 13_107_200 bytes, i.e. 12.5 MiB or ~13.1 MB
        // decimal. (It is NOT "12.8 MB": that figure comes from reading 200 x 64 = 12800 KiB and then
        // dividing by 1000 instead of 1024. Stated because the wrong number was in this note until
        // 2026-10-15 and the conclusions below turn on it.) Audio is NOT split by classification -
        // only video is (getDefaultBufferSize) - so this is the cap on either side of the fix.
        // WHERE IT BINDS, at 13.1 MB, computed rather than estimated:
        //   320 kbps  (40 kB/s)   50 s = 2.0 MB    cap at 328 s  - never binds on a single track
        //   FLAC 16/44 (125 kB/s) 50 s = 6.25 MB   cap at 105 s  - never binds AT 50 s
        //   hi-res FLAC (288 kB/s) 50 s = 14.4 MB  cap at  46 s  - DOES bind, just under 50 s
        // So at maxBuffer = 50 s the cap is slack for everything Deezer actually serves, and the one
        // format that reaches it (hi-res, which this app does not currently request) lands in a
        // BENIGN regime: binding BELOW minBuffer puts shouldContinueLoading in its first branch,
        // which recomputes isLoading from !targetBufferSizeReached on every call with no stickiness
        // at all. The cap only becomes a hazard when maxBuffer is raised far enough that a normal
        // track reaches it ABOVE minBuffer - which is the next note.
        // ⚠️ AND THAT IS WHY maxBufferMs IS NOT SET TO A WHOLE-TRACK LENGTH. "Buffer the
        // entire track in one pass, so there is no paused loader to drop a socket" is a real strategy
        // and it works only if the BYTE cap also exceeds the file. It does at 320 kbps (a 3.5 min
        // track is ~10.5 MB, inside the 13.1 MB cap) and it cannot at FLAC 16/44 (~26 MB) inside any
        // memory budget worth defending - so FLAC would stop on the byte cap at 105 s with minBuffer
        // far below it, which is the same sticky band wearing different numbers. Rejected for that
        // reason, not on memory grounds alone.
        //
        // ⚠️ ONE INSTANCE PER PLAYER, NEVER SHARED. Built inside this function, so the main
        // player and the crossfade sidecar each get their own (setLoadControl stores it as
        // `() -> loadControl`, and ExoPlayer's own default is the supplier DefaultLoadControl::new,
        // i.e. per-player too - so this preserves rather than changes that). Sharing one instance
        // would share its DefaultAllocator, and DefaultLoadControl.updateAllocator SUMS the target
        // across registered players - so during a crossfade the sidecar's fill would compete with the
        // main player's for one budget, at precisely the moment both legs are live.
        // The sidecar needs the same values even though it reads cache-only: it is misclassified too
        // (CrossfadeController.maybePrepareSidecar hands tail.sourceFor the main player's current
        // MediaItem, Base64 uri and all), and it is the one player whose STATE_IDLE is an abort
        // condition with no listener to report it.
        //
        // EXPECTED ON THE NEXT CAPTURE, STATED BEFORE THE BUILD: load completion clustered tightly at
        // dur-50 s instead of dur-10..-31 s, and the crossfade gate satisfiable BEFORE arming begins
        // (arm is dur-35 s at fade 10). If completion still scatters, the LoadControl was not the
        // pacer and the next suspect is the extension's own delivery.
        // ⚠️ WHAT THIS DOES NOT FIX, SO IT IS NOT READ AS A CURE: the May 10-14 stalls
        // predate the misclassification entirely (we were on 1.8.0 until 2026-06-06, which has no
        // isLocalPlayback), so the buffering watchdog, RESOLVE_GRACE_MS and the stuck detector are
        // deliberately untouched here - they answer a different mechanism.
        // ⚠️ AND THE ONE COST, STATED: N+1 is enqueued only once the current period is
        // fully buffered (MediaPeriodQueue.shouldLoadNextMediaPeriod ->
        // MediaPeriodHolder.isFullyBuffered, which tests getBufferedPositionUs() ==
        // C.TIME_END_OF_SOURCE). Moving completion from ~dur-17 s to ~dur-50 s therefore starts the
        // NEXT track's resolve ~33 s earlier and keeps one more stream open for longer against a
        // shared-account CDN. That is the intended behaviour and it is what upstream's streaming
        // defaults do, but given the 403/rate-limit history it is the thing to watch first.
        // [CORRECTED 2026-12-04] The next track's RESOLVE no longer waits for that enqueue: NextItemPreload resolves it
        // at the current track's first READY (resolve only). Its stream OPEN and buffering still start at the enqueue
        // described here, so the open-stream cost above is unchanged.
        // [CORRECTED 2026-12-17] Still true for a Raw (Deezer) next song only. An Http next song (YouTube Music, a
        // Combine song that resolved there, OpenGonic, downloads) now opens and loads ~1 MB as soon as it is resolved,
        // then holds that connection open until the enqueue here. So for those, the open-stream cost above starts
        // earlier still. See NextItemPreload's class note.
        // [2026-12-04] resolveOnlyPreload: the main player only. Same values as the Builder line below (see
        // NextItemPreload.ResolveOnlyLoadControl), plus its own preload rule: [2026-12-17] buffer ahead for an Http
        // next song, refuse for anything else. The crossfade sidecar passes false and keeps this Builder result exactly.
        val loadControl = if (resolveOnlyPreload) NextItemPreload.ResolveOnlyLoadControl(state)
        else DefaultLoadControl.Builder()
            .setBufferDurationsMs(50_000, 50_000, 1_000, 2_000)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        ExoPlayer.Builder(this, factory)
            .setLoadControl(loadControl)
            .setRenderersFactory(RenderersFactory(this, audioEffectsProcessor))
            .setHandleAudioBecomingNoisy(handleAudioBecomingNoisy)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setAudioAttributes(musicAudioAttributes, false)
            // See the note at this function's signature: false is media3's default and it is what
            // made the quality sheet's volume slider inert and its readout 0%.
            .setDeviceVolumeControlEnabled(deviceVolumeControl)
            // 500 ms = Media3's own default, restored deliberately. The 150 ms here came from 464d4d3f
            // (2026-06-06), the same commit that made onDestroy call mediaSession.release() then
            // player.release() — the latter is SYNCHRONOUS ON THE MAIN THREAD, and the tight budget was
            // an ANR guard. That intent is preserved: 500 ms is still two orders of magnitude below any
            // service-destroy ANR threshold, so the guard costs at most 350 ms more in the worst case.
            // 150 ms was demonstrably too tight — it fired on a Pixel 10 / Android 17 (build 1036),
            // where the budget bounds renderer/codec teardown, not media-source teardown, so it does NOT
            // scale with queue size. Do not re-tighten without a concrete ANR attributable to this line.
            .setReleaseTimeoutMs(500)
            // Media3's stuck-buffering backstop, lowered from its 600_000 default (ExoPlayer
            // .DEFAULT_STUCK_BUFFERING_DETECTION_TIMEOUT_MS). It fires a StuckPlayerException with
            // ERROR_CODE_TIMEOUT into onPlayerError, where PlayerEventListener's generic tail re-prepares
            // and plays — which also produces the state transition that re-arms our own watchdog.
            //
            // WHAT THE 600s DEFAULT COST: two field reports on 2026-09-05 (same device, same build 1078,
            // 14 minutes apart) each show TEN MINUTES of unchanged buffered position on a one-item
            // timeline. BUFFERING_WATCHDOG_MS is 5_000 with one retry, so a live watchdog resolves or
            // gives up inside ~15s — meaning in both cases OUR WATCHDOG WAS NOT RUNNING AT ALL and this
            // detector was the only thing that ever noticed. It noticed after ten minutes of silence.
            //
            // ⚠️ 60s, NOT 30s, AND THE TWO NUMBERS IT MUST CLEAR ARE REAL: PlayerEventListener's
            // RESOLVE_GRACE_MS is 25_000 and StreamableLoader wraps a resolve in withTimeout(30_000).
            // media3's detector knows nothing about either — it counts any window with no change in
            // buffered position, and a stream that has not resolved yet has none — so a 30s threshold
            // would fire at the same instant the loader times out, racing two error paths onto one item.
            // 60s clears both with margin while still leaving this an order of magnitude below the
            // default. It is a BACKSTOP, not a competitor: at 60s it can only fire when the 5s watchdog
            // has already failed to act, which is exactly the condition worth reporting.
            // [CORRECTED 2026-12-22] TWO CLAIMS ABOVE DID NOT HOLD. A live watchdog does not always give up inside ~15s: since
            // 2026-10-03 it waited 50 s for a hanging stream open, and its retry started those 50 s again. So this fired first
            // with the watchdog running (Crashlytics 10d0bd1c, 1210: wd=live). The watchdog now has one 50 s clock per stall,
            // its retry included (PlayerEventListener.OPEN_GRACE_MS), and holds the song then. ⚠️ 60 s MUST STAY ABOVE THAT.
            //
            // Also note the detector's own precondition (StuckBufferingDetector.update, media3 1.11.0):
            // it counts only while STATE_BUFFERING && playWhenReady && no playback suppression, and any
            // change of period uid or buffered position restarts its clock. A paused stall is invisible
            // to it, so this does not bound every hang — only the ones the user is waiting on.
            .apply { stuckBufferingTimeoutMs?.let { setStuckBufferingDetectionTimeoutMs(it) } }
            .build()
            .also {
                it.trackSelectionParameters = it.trackSelectionParameters
                    .buildUpon()
                    .setAudioOffloadPreferences(audioOffloadPreferences)
                    .build()
                it.skipSilenceEnabled = effectiveSkipSilence()
            }
    }

    /**
     * [2026-11-08] SKIP SILENCE IS NOT APPLIED WHILE CROSSFADE IS ON (slider > 0), the user's decision (A2). The preference is
     * untouched and its switch shows "Not applied while crossfade is on" (SettingsPlayerFragment); only what the main player
     * is given changes. Why: AudioEffectsProcessor runs before SilenceSkippingAudioProcessor (RenderersFactory), so the next
     * song's leading silence used up part of the incoming fade-in unheard. The crossfade tail has had it off since H8
     * (CrossfadeController.maybePrepareSidecar). The three writers of exoPlayer.skipSilenceEnabled all go through this: the
     * player's creation, and both preference keys in [listener].
     */
    private fun effectiveSkipSilence(): Boolean =
        app.settings.getBoolean(SKIP_SILENCE, true) && app.settings.getInt(TRUE_CROSSFADE_SECONDS, 0) <= 0


    private val clearQueueReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_CLEAR_QUEUE) return
            mediaSession?.player?.run {
                clearMediaItems()
                stop()
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (app.settings.getBoolean(CLOSE_PLAYER, false)) {
            mediaSession?.player?.run { stop(); clearMediaItems() }
            stopSelf()
        }
    }

    companion object {
        // 90s, chosen against the OBSERVED storm rather than a round number: the build-1039 service
        // creation storms ran 42-73 s, so this clears the worst measured case with ~25% margin while
        // holding 40-60 MB for a quarter less time than a 120 s window would. Expiring mid-storm is not a
        // correctness risk (see scheduleRestoreSnapshotRelease) — it costs one disk read and rebuild.
        private const val RESTORE_SNAPSHOT_TTL_MS = 90_000L

        const val CLOSE_PLAYER = "close_player"
        private const val ACTION_CLEAR_QUEUE = "dev.rschwertley.gladix.auto.CLEAR_QUEUE"
        const val SKIP_SILENCE = "skip_silence"
        // ⚠⚠ crossfade_enabled / crossfade_duration ARE GONE AS OF BUILD 2 AND ARE NOT
        // MIGRATED. They belonged to Track Fade (fade the outgoing track into silence), which the
        // true crossfade replaced on 2026-10-15; TRUE_CROSSFADE_SECONDS below is the live key and
        // always was a separate one. The two old entries are ABANDONED IN PLACE on purpose: nothing
        // reads them, so a stale value costs nothing, and deleting prefs on upgrade is a migration
        // with a failure mode for no benefit. SKIP_FADE_ON_ALBUMS keeps its key AND its meaning - it
        // now gates CrossfadeController.armRefusal instead of the old fade.

        // Single source of truth for the fade range. It was previously written out separately in the
        // settings slider, the audio-fx sheet's coerceIn, the audio-fx layout XML and the summary
        // string; when the range was retuned from 1-12 to 1-5 (530681cf, 2026-08-02) the string was
        // missed, so the label advertised a range the widgets had stopped allowing. The summary is
        // now formatted from these, so it cannot drift again. The layout XML still hardcodes 1..5 —
        // resource attributes can't reference these, so that one file remains a manual match.
        // [CORRECTED 2026-11-18] This described Track Fade's range constants, which went with Track Fade
        // (see the note above). The live fade range is CrossfadeController.FADE_SECONDS_MIN/MAX (0..12 s);
        // the line below is SKIP_FADE_ON_ALBUMS, which this note never described.

        const val SKIP_FADE_ON_ALBUMS = "skip_fade_on_albums"

        // ⚠⚠ A FRESH KEY, NOT A REUSE OF crossfade_* - DELIBERATE. The crossfade_* keys hold
        // Track Fade's on/off and its 1-5s duration, which are STILL LIVE in this build. Reusing them
        // would make one stored value mean two different features during the overlap between builds,
        // and would silently inherit Track Fade's on-by-default (d0ad6b93, 2026-09-24) for a feature
        // that must ship OFF. A separate key makes "off" the honest default for every existing user.
        // [CORRECTED 2026-11-18] "STILL LIVE" was true while both features shipped; Track Fade is gone and
        // nothing reads crossfade_* now (abandoned in place, see the note above SKIP_FADE_ON_ALBUMS). The
        // reason for a fresh key stands: an old stored value must not switch this feature on.
        // 0 = off, and 0 is the default; range 0..10s (CrossfadeController.FADE_SECONDS_MIN/MAX).
        // [CORRECTED 2026-11-13] 0..12 s since the slider maximum went to 12 (the user's decision).
        const val TRUE_CROSSFADE_SECONDS = "true_crossfade_seconds"

        const val CACHE_SIZE = "cache_size"

        // Function-level suppression: getCache has exactly ONE try/catch (the corrupt-cache wipe+rebuild
        // recovery below), so this scopes to precisely that one finding with no collateral. The swallow is
        // deliberate best-effort recovery and the cause is now logged (Log.w) — rethrowing would change the
        // wipe-and-retry control flow. Not try-scoped only because it's a return-position try.
        // ⚠️ MUST REMAIN A SINGLETON. Registered as singleOf(PlayerService::getCache) in DI.kt, and that
        // registration is the ONLY thing making the recovery below safe.
        // SimpleCache's constructor takes an exclusive lock on its directory. If getCache ever ran a second
        // time while an instance was live, the first SimpleCache(...) would throw ("Another SimpleCache
        // instance uses the folder"), the catch would deleteRecursively() the LIVE cache's files out from
        // under the running instance, and the retry would hand back a second cache over a directory the
        // first one still holds in-memory spans for. Those spans then point at deleted files, and the next
        // commitFile()/read fails a checkState — which is exactly the bare IllegalStateException that
        // PlayerEventListener's isDataSourceTeardownRace guard exists to absorb. It would be absorbed
        // silently, so this would not announce itself.
        // If you ever change this to a factory, scope it per-directory, or add a second caller, the
        // wipe-and-retry must move behind a check that no live instance holds the lock.
        @Suppress("SwallowedException")
        @OptIn(UnstableApi::class)
        fun getCache(
            app: Application,
            settings: SharedPreferences,
        ): SimpleCache {
            val cacheDir = File(app.cacheDir, "exo-player")
            val cacheSize = settings.getInt(CACHE_SIZE, 250)
            val evictor = LeastRecentlyUsedCacheEvictor(cacheSize * 1024 * 1024L)
            return try {
                SimpleCache(cacheDir, evictor, StandaloneDatabaseProvider(app))
            } catch (e: Exception) {
                // Corrupt/locked ExoPlayer cache → wipe and rebuild (deliberate recovery). Log the cause so
                // a recurring rebuild (disk full / corruption / lock) isn't invisible — control flow unchanged.
                Log.w("GladixPlayback", "ExoPlayer cache init failed, recreating: ${e.message}")
                cacheDir.deleteRecursively()
                SimpleCache(cacheDir, evictor, StandaloneDatabaseProvider(app))
            }
        }

        const val STREAM_QUALITY = "stream_quality"
        const val UNMETERED_STREAM_QUALITY = "unmetered_stream_quality"
        val streamQualities = arrayOf("highest", "medium", "lowest")

        fun selectServerIndex(
            app: App,
            extensionId: String,
            streamables: List<Streamable>,
            downloaded: List<String>,
        ) = if (downloaded.isNotEmpty()) streamables.size
        else if (streamables.isNotEmpty()) {
            val streamable = streamables.select(app, extensionId, { it.isOriginal }) { it.quality }
            streamables.indexOf(streamable)
        } else -1

        private fun <E> List<E>.select(
            app: App,
            settings: SharedPreferences,
            quality: (E) -> Int,
            // "lowest" at the app level: the May 17 decision (810dc984), restored 2026-11-03. Mirrored at
            // SettingsPlayerFragment's Mobile row and StartProbe. The extension call passes "off".
            // [CORRECTED 2026-11-07] StartProbe is removed; SettingsPlayerFragment's row is the only mirror.
            default: String = streamQualities[2],
            isOriginal: ((E) -> Boolean)? = null,
        ): E? {
            if (app.isUnmetered) {
                // ⚠️ THE WI-FI DEFAULT IS SPLIT BY LEVEL. The extension level must default to "off" so an
                // untouched extension setting defers to the app; the app level defaults to "medium" (May
                // 17 decision, restored 2026-11-03), mirrored at SettingsPlayerFragment's Wi-Fi row.
                val unmeteredQuality = settings.getString(
                    UNMETERED_STREAM_QUALITY, if (default == "off") "off" else streamQualities[1]
                )
                if (unmeteredQuality != "off") return selectQuality(unmeteredQuality, quality, isOriginal, false)
                if (default == "off") return null  // extension level — stop here
                // app level — fall through to stream_quality
                return selectQuality(settings.getString(STREAM_QUALITY, default), quality, isOriginal, false)
            }
            return selectQuality(settings.getString(STREAM_QUALITY, default), quality, isOriginal, true)
        }

        private fun <E> List<E>.selectQuality(
            final: String?, quality: (E) -> Int, isOriginal: ((E) -> Boolean)? = null, metered: Boolean,
        ): E? {
            // [DECIDED 2026-12-18] THE ORIGINAL-FILE EXCEPTION. A server list that offers the original file (an option
            // titled "Source", or one marked extras[ORIGINAL_EXTRA] = "1"; see isOriginal) does not follow the
            // 2026-11-06 rule "Medium = middle of the list": "highest" and "medium" pick the original, "lowest" picks
            // the option nearest MOBILE_KBPS, or the original when it is itself about that size (selectNearMobile).
            // Why: R6 (Jellyfin) lists the original plus server-side HLS transcodes at every step below its bitrate, so
            // the middle of the list was a transcode: 224 kbps HLS for a FLAC on Wi-Fi's default "medium", 64 kbps on
            // mobile's "lowest". The original plays as a plain file (Range seeks, cached, no transcode on the user's
            // server). ~128 kbps on mobile matches Deezer's mobile default, whose "lowest" is its MP3 128 rung.
            // Every other list keeps the 2026-11-06 rule. A server picked by hand in the quality sheet is not chosen
            // here at all (MediaItemUtils.buildServer writes serverIndex, and toMetaData only selects when it is unset).
            // Only selectServerIndex passes isOriginal: the rule is about servers, not the sources inside one.
            // [2026-12-19] ON MOBILE DATA "medium" NO LONGER PICKS THE ORIGINAL OUTRIGHT (found on 1205: Mobile = Medium on
            // mobile data played an OpenGonic FLAC's original; the rule above planned only for Lowest there). It picks the
            // option nearest MEDIUM_KBPS (320), or the original when that is about 320 or below, or when there is no option
            // above the Lowest band to step down to (selectNearMedium). Wi-Fi, "highest", "lowest" and lists without an
            // original are unchanged.
            val original = isOriginal?.let { firstOrNull(it) }
            if (original != null) when (final) {
                streamQualities[0] -> return original
                streamQualities[1] -> return if (metered) selectNearMedium(original, quality) else original
                streamQualities[2] -> return selectNearMobile(original, quality)
            }
            return when (final) {
                streamQualities[0] -> maxBy { quality(it) }
                streamQualities[1] -> sortedBy { quality(it) }[size / 2]
                streamQualities[2] -> minBy { quality(it) }
                else -> null
            }
        }

        // [2026-12-18] Mobile's pick in a list with an original (see selectQuality's note): the original when its own
        // bitrate is known and within MOBILE_KBPS_MAX, otherwise the other option nearest MOBILE_KBPS (the lower one on a
        // tie). Options with no bitrate (quality <= 0) are skipped; with none left, the original.
        private fun <E> List<E>.selectNearMobile(original: E, quality: (E) -> Int): E {
            if (kbps(quality(original)) in 1..MOBILE_KBPS_MAX) return original
            return filter { it !== original && quality(it) > 0 }.minWithOrNull(
                compareBy<E>({ kotlin.math.abs(kbps(quality(it)) - MOBILE_KBPS) }, { kbps(quality(it)) })
            ) ?: original
        }

        // [2026-12-19] Medium's pick on mobile data in a list with an original (see selectQuality's note). The original when
        // its own bitrate is known and within MEDIUM_KBPS_MAX. Otherwise the option nearest MEDIUM_KBPS (the lower one on a
        // tie), from options ABOVE MOBILE_KBPS_MAX only, and the original when there are none.
        // Why the floor: OpenGonic's original reports Int.MAX_VALUE, never its bitrate, and it lists a 320 transcode only for
        // files above 320 and a 128 one only for files above 128. So a 256 kbps MP3 lists the original and 128; nearest-320
        // without the floor picks 128, which is Lowest's pick. With no option above the Lowest band, the original is at most
        // about 320 by that construction. R6: a FLAC lists Source plus 64..320 transcodes, so Medium picks 320; a 192 kbps
        // file's Source reports 192 000, within MEDIUM_KBPS_MAX, so Medium plays it.
        private fun <E> List<E>.selectNearMedium(original: E, quality: (E) -> Int): E {
            if (kbps(quality(original)) in 1..MEDIUM_KBPS_MAX) return original
            return filter { it !== original && kbps(quality(it)) > MOBILE_KBPS_MAX }.minWithOrNull(
                compareBy<E>({ kotlin.math.abs(kbps(quality(it)) - MEDIUM_KBPS) }, { kbps(quality(it)) })
            ) ?: original
        }

        // Streamable.quality has no unit in :common: R6 reports bits per second (bitrate, q * 1000), Deezer a rank, Saavn
        // kbps. A value of 10 000 or more is read as bits per second; anything below as kbps already.
        private fun kbps(quality: Int) = if (quality >= 10_000) quality / 1000 else quality

        private const val MOBILE_KBPS = 128
        // "About 128": a 128 kbps original whose container reports a little more still counts as small enough.
        private const val MOBILE_KBPS_MAX = 144
        // [2026-12-19] Medium on mobile data, same margin as MOBILE_KBPS_MAX (one eighth over).
        private const val MEDIUM_KBPS = 320
        private const val MEDIUM_KBPS_MAX = 360

        // [2026-12-18] Marks a server as the original file for selectQuality's exception when its title is not "Source".
        // Set by an extension in Streamable.extras (OpenGonic adds it in its own repo).
        const val ORIGINAL_EXTRA = "gladix_original"
        private val Streamable.isOriginal get() = title == "Source" || extras[ORIGINAL_EXTRA] == "1"


        fun <T> List<T>.select(
            app: App, extensionId: String, isOriginal: ((T) -> Boolean)? = null, quality: (T) -> Int,
        ): T {
            val extSettings =
                extensionPrefId(ExtensionType.MUSIC.name, extensionId).prefs(app.context)
            return select(app, extSettings, quality, "off", isOriginal)
                ?: select(app, app.settings, quality, isOriginal = isOriginal)
                ?: first()
        }

        // Takes App rather than Application so a FAILED connection has somewhere to go. It previously
        // did `printStackTrace()` and nothing else: a controller that never connected left no trace in
        // Crashlytics, no snackbar, and no state change — which is why a service/controller churn loop
        // was invisible until it OOM'd the process (build 1039, 2026-08-23). Routing to app.throwFlow
        // gives it the same non-fatal path as every other reported error.
        // [2026-11-14] [reportTo] and [onFailure] are for PlayerViewModel.reconnectIfDead (b1b80943): a retry reports to
        // app.silentThrowFlow so it is recorded without a second raw snackbar, and [onFailure] runs on the main thread after
        // the report. The defaults leave the widget and notification-resume callers exactly as they were.
        fun getController(
            app: App,
            reportTo: MutableSharedFlow<Throwable> = app.throwFlow,
            onFailure: () -> Unit = {},
            block: (MediaController) -> Unit,
        ): () -> Unit {
            val context = app.context
            val sessionToken =
                SessionToken(context, ComponentName(context, PlayerService::class.java))
            val playerFuture = MediaController.Builder(context, sessionToken).buildAsync()
            context.listenFuture(playerFuture) { result ->
                val controller = result.getOrElse {
                    it.printStackTrace()
                    // scope.launch bridges the non-suspend callback to the suspending emit; runCatching so
                    // a failure to record can never re-crash the caller (often a BroadcastReceiver).
                    runCatching { app.scope.launch { reportTo.emit(it) } }
                    onFailure()
                    return@listenFuture
                }
                block(controller)
            }
            return { MediaController.releaseFuture(playerFuture) }
        }

        fun getPendingIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context,
            0,
            Intent().setComponent(context.getMainActivity()).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("fromNotification", true)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}