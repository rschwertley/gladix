package dev.brahmkshatriya.echo.di

import android.app.Application
import android.content.Context.CONNECTIVITY_SERVICE
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.mayakapps.kache.FileKache
import com.mayakapps.kache.KacheStrategy
import dev.brahmkshatriya.echo.BuildConfig
import dev.brahmkshatriya.echo.common.helpers.ClientException
import dev.brahmkshatriya.echo.common.helpers.MediaUnavailableException
import dev.brahmkshatriya.echo.common.models.Message
import dev.brahmkshatriya.echo.common.models.NetworkConnection
import dev.brahmkshatriya.echo.extension.DeezerAccountChangedException
import dev.brahmkshatriya.echo.extension.DeezerAlbumUnavailableException
import dev.brahmkshatriya.echo.extension.DeezerDeadArlException
import dev.brahmkshatriya.echo.extension.DeezerGatewayException
import dev.brahmkshatriya.echo.extension.DeezerPlaylistUnavailableException
import dev.brahmkshatriya.echo.extension.DeezerProxyTunnelException
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.builtin.offline.OfflineExtension
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension
import dev.brahmkshatriya.echo.extensions.exceptions.AppException
import dev.brahmkshatriya.echo.extensions.exceptions.InvalidExtensionListException
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.playback.exceptions.PlayerException
import dev.brahmkshatriya.echo.playback.source.CombineFailFast
import dev.brahmkshatriya.echo.utils.AppUpdater
import dev.brahmkshatriya.echo.utils.AppUpdater.isGithubRateLimit
import dev.brahmkshatriya.echo.utils.CrashKeys
import dev.brahmkshatriya.echo.utils.HealthMonitor
import dev.brahmkshatriya.echo.utils.TimeoutBurstDetector
import dev.brahmkshatriya.echo.utils.failedWhileConnecting
import dev.brahmkshatriya.echo.utils.othersNetworkFailure
import dev.brahmkshatriya.echo.utils.scrubbedForCrashlytics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import dev.brahmkshatriya.echo.ui.common.hasRedirectedTls
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ⚠⚠ A RUNTIME PERMISSION ASKED FOR BY SOMETHING THAT HAS NO ACTIVITY, AND THE
 * [result] IS WHY IT IS A REQUEST RATHER THAN AN EVENT. PlayerService's CastSessionController has
 * to KNOW the answer before it binds a socket or sends a LOAD, so a fire-and-forget emission is
 * not enough - the deferred is the return path.
 * ⚠️ COMPLETED EXACTLY ONCE, BY WHOEVER GETS THERE FIRST, and every path has to
 * complete it: granted, denied, dialog cancelled, or the asker giving up. CompletableDeferred
 * makes a second complete() a no-op returning false rather than a throw, which is what lets the
 * asker cancel its own wait (CastSessionController.onCastEnded) without racing the collector.
 * ⚠⚠ [outcome] EXISTS SO THE BROKER NEEDS NO LOG TAG OF ITS OWN. What happened -
 * whether a rationale was shown, whether a denial is permanent - is only knowable on the Activity
 * side, and only interesting to the asker, which has the tag the capture is filtered on. So the
 * broker reports rather than logs, and every Cast line stays on the Cast tag.
 */
data class PermissionRequest(
    val permission: String,
    val result: CompletableDeferred<PermissionResult>,
)

/**
 * The answer to a [PermissionRequest]. [granted] is the decision; [outcome] is the short string
 * the asker logs - `granted`, `rationaleShown+granted`, `denied`, `deniedPermanently`,
 * `rationaleDeclined`, or the asker's own `noUi` / `timeout`, which never reach the broker.
 */
data class PermissionResult(val granted: Boolean, val outcome: String)

data class App(
    val context: Application,
    val settings: SharedPreferences,
) {
    // ⚠️ THE BUFFER IS LOAD-BEARING. With the default zero buffer these are SUSPEND-on-emit flows, so
    // `emit` blocks until EVERY current subscriber has accepted the value — which makes error REPORTING
    // able to stall the code that is reporting. That is not theoretical: ExtensionUtils.getOrThrow awaits
    // `throwableFlow.emit(it)` inline in the caller's coroutine before returning null, so any failing
    // extension call on the browse/settings/feed paths waits on these subscribers. And the throwFlow
    // collector below has NO suspension point (printStackTrace + six setCustomKey + recordException are
    // all blocking), so collectLatest cannot cancel it — a stuck Crashlytics call wedges the collector and
    // every emitter behind it, with no way out short of a process restart.
    // DROP_OLDEST makes emit non-suspending unconditionally. 64 slots means normal operation loses
    // nothing; only a pathological burst drops, and dropping an error REPORT is strictly better than
    // hanging the caller that produced it. Nothing depends on the back-pressure: both subscribers are
    // fire-and-forget (Crashlytics record, snackbar) and getOrThrow discards the result either way.
    // Do not remove the buffer to "not lose reports" — losing a report is the trade being made.
    // ⚠⚠ TWO SUBSCRIBERS, AND THEY DO NOT BEHAVE THE SAME - NEITHER CALL SITE SHOWS THIS, and
    // it is why a Crashlytics count and what a user actually saw can differ:
    //   App.init (just below)                 UNGATED - runs on App.scope, always collecting, so
    //                                         EVERY emission becomes a Crashlytics non-fatal.
    //   MainActivity.setupExceptionHandler    LIFECYCLE-GATED - ContextUtils.observe is
    //                                         flowWithLifecycle(lifecycle), i.e. STARTED, so the
    //                                         snackbar only appears while the Activity is started.
    // ⚠️ AND THE BUFFER DOES NOT CLOSE THAT GAP. replay = 0: extraBufferCapacity stops emit
    // SUSPENDING for a SLOW collector; it does NOT hold values for an ABSENT one. An emission while the
    // Activity is stopped is recorded and never seen.
    // ⚠️ SO A COUNT ON A CRASHLYTICS ISSUE IS AN UPPER BOUND ON WHAT THE USER SAW, NOT A MATCH.
    // Do not read "8 events" as "8 snackbars" when reasoning about someone's experience.
    val throwFlow = MutableSharedFlow<Throwable>(
        extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /**
     * Record-only sibling of [throwFlow]: reaches Crashlytics, NEVER the screen.
     *
     * ⚠⚠ IT EXISTS BECAUSE "REPORT IT BUT DO NOT INTERRUPT" IS UNEXPRESSIBLE ON ONE FLOW. Both
     * of throwFlow's subscribers read the same emissions, so suppressing the snackbar by skipping the
     * emit ALSO suppresses the report - which is how a rising signal becomes invisible. (That is not
     * hypothetical: the extension-update MissingFieldException was muted in May precisely because it
     * was too noisy, and the noise and the signal were the same emission.)
     *
     * ⚠️ IT IS COLLECTED BY MERGING INTO App.init's EXISTING COLLECTOR, not by a second
     * recordException call site, DELIBERATELY. That collector sets six CrashKeys plus
     * onReportRecorded(); a parallel call site would have to duplicate all of them and would drift -
     * see the note at HealthMonitor's recordException, which is the OTHER site and already has to be
     * kept in step by hand.
     *
     * USE IT FOR: a failure the user did not ask about and cannot act on (a background update check).
     * DO NOT use it for anything the user is waiting on, or for anything that follows a progress
     * message already shown - silence there reads as a hang.
     */
    val silentThrowFlow = MutableSharedFlow<Throwable>(
        extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    // Same shape, same fix. messageFlow is worse than throwFlow in one respect: its only subscriber is
    // SnackBarHandler's lifecycle-gated observe(), with no ungated sibling, so a message emitted while the
    // Activity is stopped was already lost with no record anywhere.
    val messageFlow = MutableSharedFlow<Message>(
        extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /**
     * Runtime permission requests from code with no Activity; see [PermissionRequest].
     * Collected by PermsUtils.setupPermissionRequests from MainActivity.
     *
     * ⚠⚠ ITS subscriptionCount IS PART OF THE CONTRACT, NOT AN IMPLEMENTATION
     * DETAIL. The collector is ContextUtils.observe, i.e. lifecycle-gated to STARTED - so with the
     * app backgrounded there is NOBODY to show a dialog, and an emission is simply dropped (same
     * gap the note on [messageFlow] describes). An asker that then waited on its deferred would
     * hang for its whole timeout with no prompt on screen, which for a Cast session is a spinner
     * the user cannot explain. So an asker MUST check `subscriptionCount.value` first and treat 0
     * as "cannot ask" - CastSessionController.onCastStarted is the worked example.
     * ⚠️ A SMALL BUFFER, DELIBERATELY: a request is only ever user-initiated, so
     * eight in flight already means something is wrong, and dropping the oldest is correct - its
     * deferred is then completed by the asker's own timeout rather than left pending forever.
     */
    val permissionRequestFlow = MutableSharedFlow<PermissionRequest>(
        extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    // Safety net for UNCAUGHT exceptions in background coroutines launched on `scope` — e.g. an extension's
    // background token refresh throwing a raw IllegalStateException. Without a handler these hit the default
    // uncaught handler and CRASH the app; here they route to throwFlow and degrade to the exact same non-fatal
    // path as every other extension error (the throwFlow collector below does printStackTrace + Crashlytics
    // recordException with isLoginRequired() suppression; the ExceptionUtils collector shows the snackbar).
    // Notes: CoroutineExceptionHandler is never invoked for CancellationException (normal cancellation) — the
    // guard is defensive so it can never be reported. We bridge the non-suspend handler to the suspending emit via
    // scope.launch (safe: SupervisorJob keeps `scope` alive after a child fails), wrapped in runCatching so a
    // failure to record can never re-crash or loop. We only emit — the existing collectors do the handling.
    // The `: CoroutineExceptionHandler` annotation is LOAD-BEARING, not style. Without it the property's
    // type must be inferred from the initializer, whose lambda body references `scope`, whose type is
    // inferred from an expression containing this handler — a cycle the compiler reports as "Type checking
    // has run into a recursive problem", pointing at the SCOPE line rather than the annotation that was
    // removed. All four handlers (App, ExtensionLoader, PlayerService, Downloader) carry this note.
    // ⚠⚠ CALLED vs LAUNCHED — THIS IS WHY SOME EXTENSION FAILURES ARE NON-FATALS AND ONE WAS A FATAL.
    // It is the single most useful distinction for triaging an extension crash, so it lives here rather
    // than in a summary:
    //   CALLED — anything we invoke through ExtensionUtils.get/getAs/getIf is wrapped in nested runCatching
    //     and rethrown as toAppException(this). That is where BOTH the catching and the ATTRIBUTION come
    //     from (App.throwingExtensionId walks the chain for the first AppException). Every extension
    //     failure that surfaced correctly took this path: Tidal serving HTML instead of JSON, Combine
    //     failing to fetch Spotify secrets, YTM's ytmkt MissingFieldException.
    //   LAUNCHED — a coroutine started on a SCOPE is not called by us and returns no Result to anyone. It
    //     is only as safe as the scope it runs on: a throw goes to that scope's CoroutineExceptionHandler,
    //     and if there is none, to the DEFAULT UNCAUGHT HANDLER, which kills the process.
    // BUILD 974 WAS THE SECOND KIND: a Spotify 500 (api-partner.spotify.com/pathfinder/v2/query) died with
    // NO APP FRAMES between the extension and the dispatcher — SpotifyApi.call -> invokeSuspend ->
    // DispatchedTask.run — which is the signature of a launch nobody was catching. This handler, and its
    // three siblings (ExtensionLoader, PlayerService, Downloader), are the fix for that class; they landed
    // in 92ab2e08 = build 997, 23 builds after that crash.
    //
    // ⚠️ AND THE LIMIT OF THAT FIX, STATED RATHER THAN ROUNDED UP: a handler protects THE SCOPE IT IS
    // INSTALLED ON. An extension that creates its OWN CoroutineScope and launches on it is outside every
    // handler we own, and nothing in this app can reach it. The 974 stack shows LimitedDispatcher$Worker,
    // and no scope of ours uses limitedParallelism (the only such dispatcher in this tree is
    // EffectsListener's broadcast one), which SUGGESTS the coroutine was on a scope the Spotify extension
    // created internally. INFERENCE, NOT PROOF — LimitedDispatcher can also appear via withContext on a
    // limited dispatcher inside an ordinary scope, and the extension is a third-party APK nobody here can
    // read. So: THE FIX COVERS THE CLASS; WHETHER IT COVERS THAT EXACT CRASH IS UNKNOWABLE. Do not record
    // it as closed-by-verification; it is closed by the class being guarded and 94 builds of silence.
    //
    // ⚠️ THE GENERAL RULE UNDERNEATH THIS, cross-referenced so it does not read as a local
    // judgement made twice: THE CODE THAT KNOWS ABOUT THE FAILURE REPORTS IT. That is exactly why CALLED
    // works and LAUNCHED does not - the call site holds the Result, the scope holds nothing.
    // The same rule decides a question one subsystem over, in the service-to-UI direction: a custom
    // command's SessionResult is discarded by its caller (see PlayerViewModel.withBrowser), and the fix
    // belongs in the PlayerCallback HANDLER - which knows what failed and can emit to app.messageFlow or
    // throwFlow, as playItem already does - NOT in the dispatch helper, which could only ever learn an
    // error code with no message. That note was nearly aimed at the helper before this rule was applied.
    private val exceptionHandler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        runCatching { scope.launch { throwFlow.emit(throwable) } }
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    // Updated by PlayerService whenever player state changes; read at crash-record time.
    @Volatile var crashExtensionId: String = "none"
    @Volatile var crashPlayerState: Int = 1  // Player.STATE_IDLE
    @Volatile var crashIsPlaying: Boolean = false

    private suspend fun getCache() = FileKache(
        context.cacheDir.resolve("kache").toString(),
        50 * 1024 * 1024
    ) {
        strategy = KacheStrategy.LRU
    }

    // CancellationException MUST propagate: runCatching caught it, so a CANCELLED first attempt fell into
    // the recovery path and ran deleteRecursively() on a cache another coroutine may still be using, then
    // rebuilt over it. That is the wipe-underneath-a-running-instance shape already documented at
    // PlayerService.getCache, and cancellation is not a corrupt cache - it is this coroutine being told to
    // stop. Only a real failure should trigger the wipe.
    private val fileCache = scope.async(Dispatchers.IO, CoroutineStart.LAZY) {
        try {
            getCache()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Corrupt/locked kache -> wipe and rebuild. Deliberate best-effort recovery; if the rebuild
            // also fails the exception completes this Deferred and every awaiter sees it, which is the
            // correct outcome (a failure they can report, not a hang).
            context.cacheDir.resolve("kache").deleteRecursively()
            getCache()
        }
    }

    // 60s, and deliberately generous. The job of this bound is to convert INFINITY into something finite,
    // not to enforce responsiveness - so it should sit far above any plausible normal duration, because a
    // value tuned too tight converts a slow-but-working cache into a failed load, on a path with known I/O
    // and OOM history. It is nearly free: the Deferred is LAZY and single-instance, so construction happens
    // ONCE PER PROCESS and every await after the first returns immediately on a completed Deferred. The
    // bound can therefore only bite on the first track load of a session.
    // NOT measured. Nobody has established what FileKache construction normally costs; if that number is
    // ever wanted it needs a deliberate timing pass, not a guess dressed up as one.
    private val fileCacheTimeoutMs = 60_000L

    // ⚠️ NO CAUSE, DELIBERATELY. Do not "improve" this by attaching the timeout as a cause.
    // PlayerEventListener classifies errors off `rootCause`, the DEEPEST node in the chain, and its
    // silent-skip family matches `rootCause is TimeoutCancellationException`. Attaching a
    // TimeoutCancellationException here would make every cache timeout resolve to it, and a slow cache
    // would silently skip every track in the queue - the same shape as the May 2026 bug where each track
    // skipped until one had a fresh token. Causeless, this resolves to itself and reaches the explicit
    // branch in onPlayerError that pauses and surfaces the message instead.
    class FileCacheTimeoutException(ms: Long) :
        Exception("Timed out waiting for the file cache after ${ms}ms")

    // The raw Deferred is PRIVATE so this is the only way in - the rule is structural, not advisory. That Deferred is a single
    // lazily-started instance shared process-wide and sits on the critical path of every track load
    // (Cached.loadMedia -> StreamableLoader.loadTrack -> StreamableMediaSource), so an unbounded await
    // there means one stalled cache init hangs ALL playback, silently, until the process is killed.
    // Bounding it does NOT poison the Deferred: withTimeoutOrNull cancels the AWAITING coroutine, not the
    // async, which keeps running on `scope` independently. So a transient stall self-heals - the next
    // caller's await returns immediately once it completes - while a permanent one degrades to a bounded
    // failure per load instead of a permanent hang. Throwing rather than returning null keeps every call
    // site unchanged: they already run inside runCatching, so this surfaces as an ordinary failed load.
    suspend fun awaitFileCache(): FileKache =
        withTimeoutOrNull(fileCacheTimeoutMs) { fileCache.await() } ?: throw FileCacheTimeoutException(fileCacheTimeoutMs)

    private val _networkFlow = MutableStateFlow(NetworkConnection.NotConnected)
    val networkFlow = _networkFlow.asStateFlow()
    val isUnmetered get() = networkFlow.value == NetworkConnection.Unmetered

    // [2026-12-21] The default network became a different one, or the one we are on became VALIDATED (Android reached the internet
    // through it). [CORRECTED 2026-12-21, same day] VALIDATED only: a new network was one event on arrival and one more when
    // validated, so one switch cost the hold two of its four tries. An event, not a state, and separate from networkFlow on purpose: that one is metered / unmetered / none, so a
    // switch between two Wi-Fi networks, or a Wi-Fi that starts working, does not change it, and it is what extensions are
    // told (NetworkConnectionProvider) and what isUnmetered reads. Its one reader is the server hold
    // (PlayerEventListener.onDefaultNetworkChanged).
    private val _defaultNetworkChanges =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val defaultNetworkChanges = _defaultNetworkChanges.asSharedFlow()

    // [2026-12-09] See the timeout block in the collector below. Declared above init so it exists before the collector runs.
    private val timeoutBurst = TimeoutBurstDetector(context)

    init {
        scope.launch {
            // merge, so silentThrowFlow gets the SAME key-setting and recordException as throwFlow.
            merge(throwFlow, silentThrowFlow).collectLatest {
                it.printStackTrace()
                // [2026-12-23] The extension-list fetch and the update checks do not report a failure that is only the network
                // (isUpdateNetworkFailure, the user's decision). Before the timeout gate, so their timeouts do not add up to a
                // burst for extension "unknown" either. The snackbar (the other collector) is unchanged.
                // [2026-12-23] Not dropped silently (the user's decision): a Crashlytics log line and a counter key ride along with
                // the next report from this process (CrashKeys.onUpdateNetFailure).
                if (it.isUpdateNetworkFailure()) {
                    CrashKeys.onUpdateNetFailure(it.causeClassNames(), it.updateHost())
                    return@collectLatest
                }
                // [2026-12-25] Nor a third-party extension's stream that is not readable audio (unreadableThirdPartyStream, the user's
                // decision; Crashlytics 10d0bd1c on 1215, a radio station): nothing here can fix the address. A Crashlytics log line
                // rides along with the next report. The snackbar, the retry and the skip are unchanged.
                it.unreadableThirdPartyStream()?.let { extensionId ->
                    CrashKeys.onUnreadableStream(extensionId)
                    return@collectLatest
                }
                // [2026-12-09] A SINGLE TIMEOUT IS NOT RECORDED; A CLUSTER IS (TimeoutBurstDetector, the user's decision). Both
                // kinds arrive here: an extension call ("api", Crashlytics Http2Stream$StreamTimeout) and the player's stall
                // hold, whose PlayerException is emitted on this same throwFlow ("stream", onPlayerError's isStreamStall). One
                // timeout on a bad connection says nothing, and ~86 a week were pushing other reports out of the per-session
                // limit. A burst is emitted on silentThrowFlow and recorded below like any other report. Only recording changes:
                // the snackbar (the other collector), the pause and every retry are untouched. Not counted while networkFlow says
                // offline, and a DNS failure is filtered below as before.
                // [2026-12-19] A CONNECTION DROPPED PARTWAY THROUGH AN EXTENSION'S REPLY GOES THE SAME WAY (isDroppedMidReply, the
                // user's decision; Crashlytics 2ae952c1, YouTube Music: ktor's "Invalid chunk ... ended unexpectedly"). The same
                // error was closed in July with no fix and came back, so muting it by hand does not hold. Its own kind ("api_drop"),
                // so drops get their own window and cooldown, and several within DROP_MERGE_MS for one extension count as one (a
                // feed fires several calls at once, and one bad moment can cut them all). Timeouts are counted exactly as before.
                // What the user sees is unchanged.
                // [2026-12-21] A song whose server refuses the connection counts as "stream" too (isStreamUnreachable): the server
                // hold tries up to four more times, and each failed try would otherwise be its own report. DNS stays out.
                // [2026-12-22] An extension call that is refused or has no route counts too, as "api" (isApiUnreachable, the user's
                // decision; Crashlytics e50f0d76, an OpenGonic server that was off): one says nothing, as with a DNS failure. Several
                // within DROP_MERGE_MS for one extension count as one, since a Home load fires several calls at once.
                // [CORRECTED 2026-12-30] No longer as "api" and no longer reported: "api_refused", a log line only (the user's decision).
                // Nothing here can fix a server that is off or a network that blocks it, the reason connect timeouts are not reported
                // (below), and as "api" it could reopen Deezer's burst issue. The merge is unchanged.
                // [2026-12-24] Never a chosen Deezer proxy's failure, a timeout included (isDeezerProxyTunnelFailure; Crashlytics
                // abd28557, 1214): it falls through to the filter below, which does not report it.
                // [2026-12-28] Nor a burst of calls ("api", "api_drop") inside another person's extension: a log line instead
                // (TimeoutBurstDetector.isReported).
                // [2026-12-30] Nor extension calls that timed out while still connecting ("api_connect", the user's decision; Crashlytics
                // a846b5a7): a log line too.
                val dropped = !it.isTimeout() && it.isDroppedMidReply()
                val refused = !it.isTimeout() && !dropped && it.isApiUnreachable()
                if (it !is HealthMonitor.TimeoutBurstException &&
                    (it.isTimeout() || dropped || refused || it.isStreamUnreachable()) && !it.isDnsLookupFailure() &&
                    !it.isDeezerProxyTunnelFailure()
                ) {
                    val network = networkFlow.value
                    if (network != NetworkConnection.NotConnected) {
                        val streamExtensionId = it.stallExtensionId()
                        val isStream = streamExtensionId != null || it.hasPlayerException()
                        timeoutBurst.onTimeout(
                            extensionId = (if (isStream) streamExtensionId else it.throwingExtensionId()) ?: TimeoutBurstDetector.NO_EXTENSION,
                            kind = when {
                                dropped -> "api_drop"
                                isStream -> "stream"
                                refused -> TimeoutBurstDetector.API_REFUSED
                                it.isTimeout() && it.failedWhileConnecting() -> TimeoutBurstDetector.API_CONNECT
                                else -> "api"
                            },
                            network = network.name,
                            timeout = it,
                            mergeWithinMs = if (dropped || refused) TimeoutBurstDetector.DROP_MERGE_MS else 0L,
                        // Cannot be refused: silentThrowFlow is DROP_OLDEST, whose tryEmit always enqueues (SharedFlow.tryEmitLocked,
                        // kotlinx-coroutines 1.11.0), and this collector is subscribed. Lost only if 64 more errors arrive before it is
                        // taken. collectLatest starts each block UNDISPATCHED (ChannelFlowTransformLatest), so a block with no suspension
                        // point, like this one and the recording below, runs to the end even if a newer error arrives.
                        )?.let { burst -> silentThrowFlow.tryEmit(burst) }
                    }
                    return@collectLatest
                }
                // [2026-12-28] Nor a single network failure inside another person's extension that the gate above does not count: a TLS
                // failure, "Broken pipe", the extension's own timeout type (othersNetworkFailure, the user's decision). A log line
                // instead. The snackbar is unchanged.
                it.othersNetworkFailure()?.let { extensionId ->
                    CrashKeys.onUnreportedNetworkFailure(extensionId, it.causeClassNames())
                    return@collectLatest
                }
                // BuildConfig.HAS_FIREBASE is a compile-time boolean (no Firebase type referenced),
                // so in no-json builds this branch is dead and FirebaseCrashlytics is never loaded.
                // LoginRequired is an EXPECTED "user not signed in" signal (any extension can raise it), not a
                // fault — so skip Crashlytics for it. This ONLY suppresses recordException: the throwFlow emission
                // is untouched, so the "Sign in" snackbar (the separate setupExceptionHandler collector), the feed
                // login shelf, and the player's LoginOrAuth stop() all still fire. isLoginRequired walks the cause
                // chain to catch BOTH forms — the player path's PlayerException→AppException.LoginRequired AND the
                // AA getList path's RAW ClientException.LoginRequired (which classify() would miss).
                // HAS_FIREBASE is a REAL build toggle (true only when google-services.json is present — false
                // in the no-Firebase / F-Droid variant, where FirebaseCrashlytics isn't on the classpath).
                // Lint sees only THIS build's baked-true value ("condition always true" / "can be simplified"),
                // but the guard MUST stay or the no-Firebase build won't compile. Do NOT simplify. Suppression
                // Two distinct inspections fire here: KotlinConstantConditions ("condition always true", the
                // ID already IDE-generated for the analogous constant-BuildConfig check in AppUpdater) and
                // SimplifyBooleanWithConstants ("boolean expression can be simplified"). The latter's ID is
                // the shortName derived from SimplifyBooleanWithConstantsInspection (no explicit shortName in
                // the Kotlin plugin's registration → class name minus "Inspection"), confirmed against the
                // plugin jar — not guessed.
                // ⚠️ THIS BLOCK MUST STAY runCatching-WRAPPED. Recorded as a KNOWN GAP on
                // 2026-08-20 and CLOSED in build 1057 (f2b661b0); the note is kept rather than deleted
                // because the failure it prevents is completely invisible and the wrap looks removable.
                // FirebaseCrashlytics.getInstance() throws when the default FirebaseApp is absent, and
                // getInstance() itself NPEs if the component is missing - most likely AT STARTUP, before
                // Firebase has initialised, which is exactly when early errors are emitted. This block has
                // no suspension point, so collectLatest cannot cancel it: unwrapped, a throw propagates out
                // of collectLatest, kills this collector for the life of the process, and silences every
                // later non-fatal AND every snackbar with no error anywhere.
                // Before 1057 it was worse: emit then suspended FOREVER on the then-0-buffer
                // MutableSharedFlow, so one early failure took the whole process's reporting down
                // permanently. That is a plausible reason some classes of startup error (a DNS failure on
                // an extension call, say) were under-reported on builds before 1057.
                // Swallowing is correct here: failing to RECORD an error must never escalate into losing
                // all subsequent ones. Pairs with the DROP_OLDEST buffer above - that stops a stuck
                // collector blocking emitters, this stops a throwing one disappearing entirely.
                @Suppress("KotlinConstantConditions", "SimplifyBooleanWithConstants", "SwallowedException")
                // [2026-11-13] Nor a connection the user's network redirected (ErrorCategory.hasRedirectedTls, the user's
                // decision; Crashlytics 37e6ec83): the TLS check refused it correctly and nothing in the app can fix the network.
                // June muted one such issue by hand ("Deezer CONNECT 403 tunnel", a hostile proxy); this filters the class. The
                // snackbar still shows, with the plain network_redirecting line.
                // [2026-11-14] Nor a Deezer playlist this account cannot open (isPlaylistUnavailable; Crashlytics dc8c93d2).
                // The snackbar still shows, with the exception's own message.
                // [2026-12-05] Nor a Deezer account switch during a liked-list load (isDeezerAccountChanged): the message only.
                // [2026-12-09] Nor a DNS lookup failure (isDnsLookupFailure): 61 events from 34 users in 7 days, 60 of them extension
                // calls through ExtensionUtils.get, and never actionable. The snackbar and all playback handling are unchanged.
                // [2026-12-09] Nor a chosen Deezer proxy that would not open the tunnel (isDeezerProxyTunnelFailure; a reset at the
                // first Home load on 1200): nothing here can fix the proxy, and the message tells the user to choose another.
                // Other network errors (timeouts, resets) still report on purpose.
                // [CORRECTED 2026-12-21] Timeouts, and resets during an extension call (isDroppedMidReply), now report only as a burst.
                // [CORRECTED 2026-12-23] And none at all from the extension-list fetch or the update checks (isUpdateNetworkFailure).
                // [2026-12-13] Nor a GitHub rate limit (isGithubRateLimit, which walks the cause chain). The Dec 9 rule: rate limits
                // are never reported, and the message shows only when the user asked. 1200 applied it at each update path
                // (AppUpdater.updateApp, ExtensionsViewModel.getExtensionUpdate), but AddViewModel.download was missed and reported
                // one on 1201 ("Update failed: GitHub rate limit reached"). This filter covers every path, present and future.
                // The snackbar collector is unchanged.
                // [2026-12-18] Nor a Deezer album that cannot be opened (isDeezerAlbumUnavailable). Deezer's DATA_ERROR on
                // album::getData means the album was removed or is blocked in the user's region, so nothing here can fix it
                // (precedent: GitHub rate limits, 2026-12-09). The user still gets the "Album not available" page.
                if (BuildConfig.HAS_FIREBASE && !it.isLoginRequired() && !it.isAuthRejection() && !it.hasRedirectedTls() &&
                    !it.isPlaylistUnavailable() && !it.isDeezerAccountChanged() && !it.isDnsLookupFailure() &&
                    !it.isDeezerProxyTunnelFailure() && !it.isGithubRateLimit() && !it.isDeezerAlbumUnavailable()
                )
                    runCatching {
                    FirebaseCrashlytics.getInstance().apply {
                        // extension_id is the PLAYING extension (crashExtensionId, written by
                        // PlayerService's onMediaItemTransition — grep `crashExtensionId =`) — NOT the
                        // thrower. Most browse/feed
                        // errors come from a non-playing extension, so this systematically mis-attributes
                        // them. Kept unchanged for historical comparability with existing issues, and
                        // duplicated by playing_extension_id. Read throwing_extension_id for attribution.
                        setCustomKey("extension_id", crashExtensionId)
                        // The extension that actually threw, walked off the AppException in the chain
                        // (ExtensionUtils.get:30 wraps every extension call, so one is present for any
                        // error routed through that helper). ALWAYS written — Crashlytics keys are sticky
                        // on the singleton, so omitting it would leave the previous report's value
                        // attached to a host-side error. "none" now means a genuine HOST-side failure —
                        // the two AndroidAutoCallback sites that bypass ExtensionUtils.get (performSearch
                        // and getList) wrap explicitly, so the AA browse/search path attributes correctly.
                        // AndroidAutoCallback:294 stays deliberately unwrapped: Job.join() does not rethrow
                        // the joined job's failure, so the only throwable reaching it is from Media3's
                        // notifySearchResultChanged — host-side, and "none" is the right answer there.
                        val burst = it as? HealthMonitor.TimeoutBurstException
                        setCustomKey("throwing_extension_id", burst?.extensionId ?: it.throwingExtensionId() ?: "none")
                        // [2026-12-09] A timeout burst's snapshot keys, "none" on every other report (HealthMonitor.report
                        // resets them too), for the same always-write reason as the keys around them.
                        setCustomKey("timeout_kind", burst?.kind ?: "none")
                        setCustomKey("timeout_count", burst?.count?.toString() ?: "none")
                        setCustomKey("timeout_window_s", burst?.windowS?.toString() ?: "none")
                        setCustomKey("timeout_network", burst?.network ?: "none")
                        // "none" = this report came through throwFlow, NOT HealthMonitor. Written for the
                        // same always-write reason as the keys around it: HealthMonitor.report sets
                        // health_report_type to its exception type, and without this line that value would
                        // stick on the singleton and mislabel the NEXT throwFlow report as a health report.
                        setCustomKey("health_report_type", "none")
                        setCustomKey("player_state", crashPlayerState)
                        setCustomKey("is_playing", crashIsPlaying)
                        // Deezer gateway refusal detail, or "none". ALWAYS WRITTEN, per doc note 4 in
                        // CrashKeys: this is a SNAPSHOT, not an accumulator, so a skipped write would
                        // leave the previous report's refusal attached to an unrelated error. The
                        // twin "none" write is in HealthMonitor.report for the same reason.
                        setCustomKey("deezer_gateway", it.deezerGatewayDetail() ?: "none")
                        // Age at THIS instant, not at any checkpoint. See CrashKeys.onReportRecorded for
                        // why the checkpoint keys cannot answer "when did this happen".
                        // ⚠️ HealthMonitor.kt has the OTHER recordException call site; a report arriving
                        // through it carries no report_age_s unless the same call is added there.
                        CrashKeys.onReportRecorded()
                        recordException(it)
                    }
                }
            }
        }
        // Network-state monitoring is best-effort. Some OEM/framework builds reject the ConnectivityManager
        // binder call from the system server (e.g. OnePlus 7 / GM1913 / Android 11 threw SecurityException/
        // RemoteException "Package android does not belong to <uid>"). Because this runs in the App singleton's
        // CONSTRUCTOR, that used to cascade through Koin (App -> ExtensionLoader) and crash app launch entirely.
        // Guard it so a flaky framework call degrades to "no live network updates" instead of failing to start.
        try {
            val connectivityManager =
                context.getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val networkCallback = object : ConnectivityManager.NetworkCallback() {
                // ⚠⚠ [ADDED 2026-11-03] onAvailable ALONE COULD LEAVE Wi-Fi READ AS METERED FOR A WHOLE
                // SESSION. Its isActiveNetworkMetered is a synchronous ConnectivityManager call made inside
                // the callback, which Android's onAvailable docs warn may not be current yet (docs, not
                // platform source), and nothing corrected it until the next onAvailable/onLost. On build
                // 1166 a phone on WIFI / NOT_METERED streamed every auto-played song at 128: Deezer's Mobile
                // setting (Lowest) can only be reached through PlayerService.select's METERED branch.
                // onCapabilitiesChanged follows onAvailable for the default network and on every later
                // capability change, so it is the authority; onAvailable's read stays as the fallback
                // (1c9e4a3f, 2026-05-16) for devices where it is the only callback that arrives.
                // `current` is the default network as last reported, so a late callback about a network
                // that is no longer the default cannot overwrite the state of the one that is.
                @Volatile
                private var current: Network? = null

                // [2026-12-21] For defaultNetworkChanges: by Network identity, so only a real change is an event. One callback
                // thread, so a plain var.
                private var validated: Network? = null

                // Once per network that becomes validated. A default that is not validated clears it, so going back to the one
                // before is an event again.
                private fun noteValidated(network: Network, caps: NetworkCapabilities?) {
                    if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true) validated = null
                    else if (validated != network) {
                        validated = network
                        _defaultNetworkChanges.tryEmit(Unit)
                    }
                }

                override fun onAvailable(network: Network) {
                    current = network
                    val isMetered = connectivityManager.isActiveNetworkMetered
                    _networkFlow.value = if (isMetered) NetworkConnection.Metered
                    else NetworkConnection.Unmetered
                    // A network that was already validated before it became the default. Null on failure, which waits for
                    // onCapabilitiesChanged.
                    noteValidated(
                        network, runCatching { connectivityManager.getNetworkCapabilities(network) }.getOrNull()
                    )
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (current != null && network != current) return
                    current = network
                    _networkFlow.value =
                        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                            NetworkConnection.Unmetered
                        else NetworkConnection.Metered
                    noteValidated(network, caps)
                }

                override fun onLost(network: Network) {
                    // Only the network we are on. A default-network switch reports the new one through
                    // onAvailable; a late onLost for the old one must not mark a connected device offline.
                    if (current != null && network != current) return
                    current = null
                    validated = null
                    _networkFlow.value = NetworkConnection.NotConnected
                }
            }
            connectivityManager.registerDefaultNetworkCallback(networkCallback)
            _networkFlow.value = when {
                connectivityManager.activeNetwork == null -> NetworkConnection.NotConnected
                connectivityManager.isActiveNetworkMetered -> NetworkConnection.Metered
                else -> NetworkConnection.Unmetered
            }
        } catch (e: Exception) {
            // Degrade gracefully rather than crash construction: assume an online-but-metered connection so
            // extensions still treat the device as connected (NotConnected would make them behave as offline)
            // and playback stays on the conservative metered-quality path. No live updates on this device.
            e.printStackTrace()
            _networkFlow.value = NetworkConnection.Metered
            scope.launch { throwFlow.emit(e) }  // record non-fatally (same Crashlytics path as everywhere else)
        }
    }

    // True if this throwable (or anything in its cause chain) is a login-required signal. Matches BOTH
    // ClientException.LoginRequired (raw form the AA getList path emits) and AppException.LoginRequired (the
    // wrapped form the player/getOrThrow paths emit) — Unauthorized is a subclass of each, so it's covered.
    // Id of the extension that threw: the first AppException in the cause chain. Same walk shape as
    // isLoginRequired below. Uses Metadata.id (not .name) so values line up with extension_id /
    // playing_extension_id and stay filterable. First-found is correct even through Unified —
    // toAppException returns an existing AppException as-is (AppException.kt:60), so the chain holds
    // exactly one, carrying the SUB-extension's metadata rather than "unified".
    private fun Throwable.throwingExtensionId(): String? {
        var t: Throwable? = this
        while (t != null) {
            (t as? AppException)?.let { return it.extension.id }
            t = t.cause
        }
        return null
    }

    /**
     * Detail of a [DeezerGatewayException] anywhere in the cause chain, for the `deezer_gateway` key;
     * null when there is none.
     *
     * ⚠⚠ WHY THE KEY EXISTS AT ALL: THE EXCEPTION CARRIES ITS CAUSE AND THE REPORT DID NOT.
     * DeezerGatewayException splits message from detail on purpose - a generic sentence for the user,
     * `method`/`errorText` for the log - and Crashlytics renders the MESSAGE. So the 1113 issue arrived
     * as 12 events across 3 users with a fixed string and nothing else: no method, no Deezer sentence,
     * no way to tell an unsupported gateway LANG from a stale CSRF token from a refused getUserData.
     * Those need different fixes. This key is the one place the distinction can land.
     *
     * ⚠⚠ THE CHAIN WALK IS MANDATORY, NOT STYLISTIC - same reason as [isAuthRejection]. What
     * reaches this collector is AppException.Other WRAPPING the refusal (ExtensionUtils.get ->
     * toAppException's `else -> Other(this, extension)`), so a check on the top node can never match.
     * Fifth recorded instance of the wrong-node type check in this repo.
     *
     * ⚠⚠ TWO ARMS, AND THE SECOND IS NOT BELT-AND-BRACES. The typed arm is the real one and is
     * available because :app has `implementation(project(":deezer-extension"))` and the BUILT-IN Deezer
     * is constructed directly - ExtensionLoader's `lazy { DeezerExtension() }`, importType BuiltIn - so
     * its classes are on the app's own classloader and `is` matches. An `is` check also survives R8,
     * which renames classes but rewrites type checks consistently.
     * WHAT THE SECOND ARM COVERS: ExtensionParser.loadFrom does `DexLoader(...).loadClass(className)`
     * for non-built-in import types, so a Deezer extension installed as an APK or file would throw a
     * same-named class from a DIFFERENT classloader - a distinct runtime type that `is` cannot match.
     * Without the fallback that user's reports would read "none", which is indistinguishable from "no
     * gateway error" and would send the next reader after the instrument instead of the bug.
     * ⚠️ WHY THE FALLBACK MATCHES THE MESSAGE AND NOT THE CLASS NAME: R8 renames classes, so a
     * `::class.simpleName` comparison breaks per release - measured, tl0 -> ul0 between builds 1109 and
     * 1110. String LITERALS survive minification, which is what makes a message match stable. Same
     * technique and the same cross-module coupling as [DEEZER_AUTH_REJECTED_MESSAGE].
     * ⚠️ THE FALLBACK FORWARDS toString() WHOLE AND PARSES NOTHING, so the exception's field
     * order is free to change. It renders `DeezerGatewayException(method=..., lang=..., error=...)`,
     * i.e. the same three values the typed arm formats, in a shape a reader can still scan.
     *
     * ⚠️ SCRUBBED BECAUSE errorText IS DEEZER'S OWN TEXT, through the same helper that guards
     * lastCauses (URLs stripped, length capped). `method` and `lang` are ours and are short, so only
     * the third field needs it. IT CAPS AND STRIPS URLs; IT DOES NOT STRIP IDENTIFIERS - the two
     * measured error forms carry none, and page.get's gateway_input carries no user id (the account id
     * travels as the x-deezer-user HEADER), but that is an observation about today's payloads rather
     * than a guarantee about Deezer's wording.
     */
    private fun Throwable.deezerGatewayDetail(): String? {
        var t: Throwable? = this
        while (t != null) {
            (t as? DeezerGatewayException)?.let {
                return "gw=${it.method} lang=${it.lang} " +
                        "err=${it.errorText.scrubbedForCrashlytics(MAX_GATEWAY_ERROR_LEN)}"
            }
            // [2026-11-16] DeezerAlbumUnavailableException: the same three fields plus the album id the request asked for (a public
            // catalogue id), so a report can be looked up on deezer.com. Album only, not every page method (the user's decision).
            // The message arm is the DexLoader fallback, as for DEEZER_GATEWAY_MESSAGE.
            (t as? DeezerAlbumUnavailableException)?.let {
                return "gw=deezer.pageAlbum alb_id=${it.albumId} lang=${it.lang} " +
                        "err=${it.errorText.scrubbedForCrashlytics(MAX_GATEWAY_ERROR_LEN)}"
            }
            // [2026-11-18] Not the MediaUnavailableException wrapper: DeezerApi.callApi builds it from the album exception's
            // own message, so without this the walk would stop on the wrapper and lose alb_id instead of reaching the cause.
            if (t !is MediaUnavailableException &&
                (t.message == DEEZER_GATEWAY_MESSAGE || t.message == DEEZER_ALBUM_UNAVAILABLE_MESSAGE)
            )
                return t.toString().scrubbedForCrashlytics(MAX_GATEWAY_DETAIL_LEN)
            t = t.cause
        }
        return null
    }

    // [2026-11-14] DeezerApi's DeezerPlaylistUnavailableException anywhere in the chain (it arrives wrapped in
    // AppException.Other, so the top node never matches). A typed check: :app depends on :deezer-extension (see
    // isAuthRejection's correction). Suppresses reporting only.
    private fun Throwable.isPlaylistUnavailable(): Boolean {
        var t: Throwable? = this
        while (t != null) {
            if (t is DeezerPlaylistUnavailableException) return true
            t = t.cause
        }
        return false
    }

    // [2026-12-05] DeezerExtension's DeezerAccountChangedException anywhere in the chain, as isPlaylistUnavailable. Suppresses
    // reporting only.
    private fun Throwable.isDeezerAccountChanged(): Boolean {
        var t: Throwable? = this
        while (t != null) {
            if (t is DeezerAccountChangedException) return true
            t = t.cause
        }
        return false
    }

    // [2026-12-09] DeezerApi's DeezerProxyTunnelException anywhere in the chain, as isDeezerAccountChanged. Thrown only on a
    // client with a proxy chosen in Deezer's settings (its note). Suppresses reporting only.
    private fun Throwable.isDeezerProxyTunnelFailure(): Boolean =
        generateSequence(this) { it.cause }.take(32).any { it is DeezerProxyTunnelException }

    // [2026-12-18] DeezerApi's DeezerAlbumUnavailableException anywhere in the chain (DeezerApi.callApi puts it
    // under a MediaUnavailableException, see deezerGatewayDetail), as isDeezerProxyTunnelFailure. Typed, so a Deezer extension loaded
    // through DexLoader instead of the built-in one still reports. Suppresses reporting only.
    private fun Throwable.isDeezerAlbumUnavailable(): Boolean =
        generateSequence(this) { it.cause }.take(32).any { it is DeezerAlbumUnavailableException }

    // [2026-12-09] java.net.UnknownHostException anywhere in the chain. The deepest node is android.system.GaiException, which
    // is not one, so a rootCause check would never match (the wrong-node lesson). Not gated on networkFlow: DNS can fail while
    // Android still reports a connection. Suppresses reporting only.
    // [2026-12-09] A timeout anywhere in the chain (the wrong-node lesson: an extension call wraps it). OkHttp's read, stream,
    // connect and TLS-handshake timeouts are all SocketTimeoutException, and a coroutine withTimeout is
    // TimeoutCancellationException (RawDataSource.open rewraps it as a SocketTimeoutException with this as the cause).
    // OkHttp's callTimeout counts too: RealCall.timeoutExit (okhttp 5.5.1, RealCall.kt:465-471) reports it as a plain
    // InterruptedIOException("timeout"), the parent of SocketTimeoutException, after cancel() closed the socket, so a
    // "Socket closed" sits underneath. Exact class and message, as isProxyTunnelFailure does, so no other interrupted I/O counts.
    private fun Throwable.isTimeout(): Boolean = generateSequence(this) { it.cause }.take(32).any {
        it is java.net.SocketTimeoutException || it is kotlinx.coroutines.TimeoutCancellationException ||
            (it.javaClass == java.io.InterruptedIOException::class.java && it.message == "timeout")
    }

    // [2026-12-19] A connection cut partway through an extension's reply (see the timeout gate in init). EOFException is a JDK
    // type, so `is` matches it under whatever copy of ktor or okio an extension ships (ktor wraps it in its own
    // ClosedByteChannelException, whose name an extension may shrink or relocate, so that is not matched). The two OkHttp
    // types are the HTTP/2 forms, as AppUpdater.isUnactionableDownloadFailure. A plain SocketException is left out: OkHttp
    // raises "Socket closed" when a call is cancelled.
    // [CORRECTED 2026-12-21] Not every SocketException is left out now: two of them are drops too, see isConnectionLost.
    // Only for an extension other than Offline, and never on playback. An EOFException is also what reading a damaged or
    // truncated file throws: a PlayerException chain can be a damaged song (playback errors do reach this collector;
    // a6e38fc8, a DNS failure during playback, was one), and Offline reads local files. Both keep reporting every time, as
    // do errors from no extension. A call through Unified still names Offline here: Unified wraps with the sub-extension
    // (UnifiedExtension.client), and toAppException returns an existing AppException as it is.
    private fun Throwable.isDroppedMidReply(): Boolean {
        val chain = generateSequence(this) { it.cause }.take(32).toList()
        if (chain.any { it is PlayerException }) return false
        val extensions = chain.filterIsInstance<AppException>()
        if (extensions.isEmpty() || extensions.any { it.extension.id == OfflineExtension.metadata.id }) return false
        return chain.any {
            it is java.io.EOFException || it is okhttp3.internal.http2.StreamResetException ||
                it is okhttp3.internal.http2.ConnectionShutdownException
        } || (chain.any { it.isConnectionLost() } && !isDeezerProxyTunnelFailure())
    }

    // [2026-12-21] The socket forms of a dropped reply: ECONNABORTED and ECONNRESET (Crashlytics 591e5f2e, 1205: "Software caused
    // connection abort" from SocketInputStream.socketRead0 while DeezerApi.decodeJsonStream read a feed reply; it reported on
    // one event). Tested on every node of the chain, as isDnsLookupFailure. By message, because the platform gives both a plain
    // SocketException. The exact class keeps out its subclasses (ConnectException, which is ECONNREFUSED, and
    // NoRouteToHostException), and the messages keep out "Socket closed" (a cancelled call). Timeouts are other types.
    // The message does not say how far the call had got, so a reset before the reply started counts as a drop too.
    // isDroppedMidReply leaves out a chosen Deezer proxy's failed tunnel, whose cause can be this same "Connection reset"
    // (DeezerProxyTunnelException): that is never reported (2026-12-09), and must not add up to a burst.
    private fun Throwable.isConnectionLost(): Boolean =
        javaClass == java.net.SocketException::class.java && message.orEmpty().let {
            it.startsWith("Software caused connection abort") || it.startsWith("Connection reset")
        }

    private fun Throwable.hasPlayerException(): Boolean =
        generateSequence(this) { it.cause }.take(32).any { it is PlayerException }

    // [2026-12-21] Connection refused or no route, on playback only (PlayerEventListener.holdForServer's tries).
    // [CORRECTED 2026-12-22] This said an extension call that is refused still reports on its own. It is counted now too, see
    // isApiUnreachable.
    private fun Throwable.isStreamUnreachable(): Boolean {
        val chain = generateSequence(this) { it.cause }.take(32).toList()
        return chain.any { it is PlayerException } &&
            chain.any { it.isRefusedOrNoRoute() }
    }

    // [2026-12-23] One node: the refused / no-route test isStreamUnreachable, isApiUnreachable and isUpdateNetworkFailure share.
    private fun Throwable.isRefusedOrNoRoute(): Boolean =
        this is java.net.ConnectException || this is java.net.NoRouteToHostException

    // [2026-12-22] The same for an extension call (an AppException, no PlayerException), subclasses of ConnectException included:
    // OpenGonic throws its own when a proxy answers for a server that is down. A refused connection from no extension still
    // reports every time, as it can be ours, and a chosen Deezer proxy's failed tunnel stays out (never reported, 2026-12-09).
    // [CORRECTED 2026-12-23] Except from the extension-list fetch and the update checks, see isUpdateNetworkFailure.
    // [2026-12-30] Never reported now, a log line per burst (TimeoutBurstDetector.API_REFUSED).
    private fun Throwable.isApiUnreachable(): Boolean {
        val chain = generateSequence(this) { it.cause }.take(32).toList()
        return chain.any { it is AppException } && chain.none { it is PlayerException } &&
            chain.any { it.isRefusedOrNoRoute() } &&
            !isDeezerProxyTunnelFailure()
    }

    // [2026-12-23] isApiUnreachable's counterpart for our own GitHub and extension-list requests, which carry no AppException: the
    // extension list (AddViewModel, InvalidExtensionListException) and the update checks and downloads (AppUpdater's
    // UpdateException, and UpdateLookupException for the app's own check, which never gets an UpdateException). Never reported,
    // not even as a burst (the user's decision). Seen: ConnectException to 127.0.0.1 (DNS blocked, Dec 23), "Broken pipe"
    // (Dec 16), the HTTP/2 SETTINGS preface (Jul 14).
    // Everything else from these paths still reports: bad JSON, missing release fields, HTTP 4xx/5xx, "Incomplete download". None
    // of those has a network type beneath it. Socket errors go by message, since "Too many open files" is a SocketException too
    // and would be ours. The two preface errors are plain IOExceptions (okhttp 5.5.1, Http2Reader.kt:76 and :122), so by message.
    // TLS errors are never matched, even with a reset or timeout beneath them: they can come from our own setup (the user's
    // decision). A certificate the network swapped is still filtered below, as from everywhere (hasRedirectedTls, 2026-11-13).
    private fun Throwable.isUpdateNetworkFailure(): Boolean {
        val chain = generateSequence(this) { it.cause }.take(32).toList()
        if (chain.none {
                it is InvalidExtensionListException || it is AppUpdater.UpdateException || it is AppUpdater.UpdateLookupException
            }) return false
        if (chain.any { it is javax.net.ssl.SSLException }) return false
        return isDnsLookupFailure() || isTimeout() || chain.any {
            it.isRefusedOrNoRoute() || it.isConnectionLost() ||
                it is okhttp3.internal.http2.StreamResetException ||
                it is okhttp3.internal.http2.ConnectionShutdownException ||
                (it is java.net.SocketException && it.message.orEmpty().contains("Broken pipe")) ||
                (it is java.io.IOException && it.message.orEmpty().let { m ->
                    m == "Required SETTINGS preface not received" || m.startsWith("Expected a SETTINGS frame but was")
                })
        }
    }

    // [2026-12-23] The chain's class names, outermost first, for CrashKeys.onUpdateNetFailure. No messages: they can hold a full URL.
    private fun Throwable.causeClassNames(): String =
        generateSequence(this) { it.cause }.take(8).joinToString(" < ") { it.javaClass.simpleName }

    // [2026-12-23] The host an update or extension-list request was sent to (before any redirect). The host only, never the link.
    private fun Throwable.updateHost(): String? = generateSequence(this) { it.cause }.take(32).firstNotNullOfOrNull {
        when (it) {
            is InvalidExtensionListException -> android.net.Uri.parse(it.link).host
            is AppUpdater.UpdateException -> it.host
            is AppUpdater.UpdateLookupException -> it.host
            else -> null
        }
    }

    // [2026-12-25] The extension id when this is a playback error for a stream no extractor could read, from a third-party extension; null
    // for anything else, so it still reports. By type: a stuck player is a StuckPlayerException and never matches.
    // Still reported: our own extensions (Deezer, OpenGonic), where it can be our bug; Offline, a damaged file (isDroppedMidReply's
    // note); a song with no extension; and Combine, which can be playing Deezer's stream and does not say whose it is.
    // Unified's songs name their real extension in EXTENSION_ID.
    // [2026-12-25] DECIDED, NOT BUILT (the user's decision): reading a station's .pls or .m3u, or opening as HLS one its extension marked
    // as plain. Both can end here (StreamableMediaSource opens a stream as declared). No report of a working station failing this
    // way, and it would touch the playback error path. Reopen only if someone reports a station that plays elsewhere but not here.
    @OptIn(UnstableApi::class)
    private fun Throwable.unreadableThirdPartyStream(): String? {
        val chain = generateSequence(this) { it.cause }.take(32).toList()
        if (chain.none { it is UnrecognizedInputFormatException }) return null
        val item = chain.filterIsInstance<PlayerException>().firstOrNull()?.mediaItem ?: return null
        val id = runCatching {
            if (item.extensionId == UnifiedExtension.UNIFIED_ID) item.track.extras[UnifiedExtension.EXTENSION_ID]
            else item.extensionId
        }.getOrNull() ?: return null
        val reported = setOf(
            ExtensionLoader.DEEZER_ID, ExtensionLoader.OPENGONIC_ID, OfflineExtension.metadata.id,
            UnifiedExtension.UNIFIED_ID, CombineFailFast.COMBINE_ID,
        )
        return id.takeIf { it !in reported }
    }

    // The playing item's extension for a player error, which carries no AppException to name it.
    private fun Throwable.stallExtensionId(): String? =
        generateSequence(this) { it.cause }.take(32).filterIsInstance<PlayerException>().firstOrNull()
            ?.mediaItem?.extensionId

    // [2026-12-19] Also android.system.GaiException on its own (Crashlytics a6e38fc8, 1201). PlayerEventListener.onPlayerError's
    // network-down hold emits PlayerException(mediaItem, rootCause), so the chain is PlayerException -> GaiException with no
    // UnknownHostException above it. The wrapper is left as it is: changing what it carries would regroup other issues.
    // Matched by name because the class is hidden from the SDK (absent from android.jar 34-37); R8 does not rename platform
    // classes. GaiException carries a resolver (getaddrinfo) error, so it is a DNS failure.
    // [2026-12-19] Also java.nio.channels.UnresolvedAddressException: ktor-based extensions throw it when a lookup fails, not
    // UnknownHostException. Not rare: seen Jul 3 and again by September, muted by hand each time. Same Dec 9 rule,
    // reporting only. PlayerEventListener.onPlayerError's isNetworkDown already counts it as a network failure.
    private fun Throwable.isDnsLookupFailure(): Boolean =
        generateSequence(this) { it.cause }.take(32).any {
            it is java.net.UnknownHostException || it is java.nio.channels.UnresolvedAddressException ||
                it.javaClass.name == "android.system.GaiException"
        }

    private fun Throwable.isLoginRequired(): Boolean {
        var t: Throwable? = this
        while (t != null) {
            if (t is ClientException.LoginRequired || t is AppException.LoginRequired) return true
            t = t.cause
        }
        return false
    }

    /**
     * A credential REFUSAL from an extension's own login screen. Suppressed from Crashlytics for the
     * same reason as [isLoginRequired]: it is a user mistake, not a fault.
     *
     * ⚠⚠ MATCHED ON THE MESSAGE TEXT. String literals survive R8 (it renames classes, not
     * string contents), which is what makes this stable where a CLASS-NAME STRING match would not be:
     * the minified name changed tl0 -> ul0 between builds 1109 and 1110, so every release minted a NEW
     * Crashlytics issue for the same user error.
     *
     * ⚠⚠ [CORRECTED 2026-10-03] THIS NOTE SAID THE MESSAGE MATCH WAS USED "BECAUSE THE TYPE IS
     * UNREACHABLE FROM HERE" - that "DeezerAuthRejectedException lives in the Deezer extension module,
     * so :app has no compile-time reference to it" and "there is no `is` check available at any level
     * of care". THAT IS FALSE AGAINST THE CURRENT TREE. app/build.gradle.kts has
     * `implementation(project(":deezer-extension"))`, and two app files already import the module's
     * types (ExtensionLoader and LoginFragment both import DeezerExtension). The dependency arrived
     * with 8f4c2f29, "Converted Deezer extension from submodule to local module", so the claim was
     * presumably true once and was not re-checked when the note was written.
     * ⚠️ THE R8 HALF ABOVE IS CORRECT AND IS A DIFFERENT CLAIM. Class RENAMING defeats a
     * `::class.simpleName` string comparison; it does not defeat an `is` check, which R8 rewrites
     * consistently. So a typed check was available AND stable, and the reason recorded here for not
     * using one was wrong even though the code is fine.
     * ⚠️ NOTHING IS BEING CHANGED HERE ON THE STRENGTH OF THAT. This function suppresses
     * REPORTING; switching its predicate is a behaviour change on a suppression path and does not
     * belong in a correction. [deezerGatewayDetail] above is the new code and DOES use the typed check,
     * with the message match kept only for the dex-classloader case the type cannot reach.
     * ⚠️ AND THE REASON THIS IS WORTH THE PARAGRAPHS: the false premise was about to be
     * inherited. deezer_gateway was first scoped as a message-and-toString match for no reason except
     * that this note said a type check was impossible - a comment asserting something, read as
     * established because it sits in the tree.
     *
     * ⚠⚠ THE CHAIN WALK IS MANDATORY, NOT STYLISTIC. The throwable that reaches this
     * collector is AppException.Other WRAPPING the refusal (ExtensionUtils.get -> toAppException's
     * `else -> Other(this, extension)`), so a check on the top node can never match. Fourth recorded
     * instance of the wrong-node type check in this repo.
     *
     * ⚠️ IT SUPPRESSES REPORTING ONLY. The throwFlow emission is untouched, so the login
     * screen still shows the message - ExceptionUtils renders AppException.Other as
     * "<ext name>: <cause title>" and getFinalTitle falls through to the cause's message.
     *
     * ⚠️ WHAT STAYS REPORTED, DELIBERATELY: getArlByEmail's two SIBLING throws, which are
     * plain Exceptions with different messages ("Login failed: no access_token in response" /
     * "no ARL in response"). Its own comment calls that split out - an explicit error from Deezer is
     * a refusal, no error at all is a SHAPE SURPRISE and stays retryable and reportable. Do not widen
     * this to cover them.
     *
     * ⚠️ AND IT COVERS MORE THAN "WRONG PASSWORD", CORRECTLY. The exception's own doc records
     * that a suspended account, a forced password reset or a region block can share the same Deezer
     * error, and that the handling deliberately does not try to name which. All are user-actionable.
     */
    private fun Throwable.isAuthRejection(): Boolean {
        var t: Throwable? = this
        while (t != null) {
            // [2026-12-30] A dead ARL typed on the sign-in form too: the same user mistake.
            if (t.message == DEEZER_AUTH_REJECTED_MESSAGE || t is DeezerDeadArlException) return true
            t = t.cause
        }
        return false
    }

    companion object {
        // Byte-identical to DeezerAuthRejectedException's super-constructor message. A comment at that
        // declaration points back here; changing either text silently RE-ENABLES reporting, and the
        // only symptom is a Crashlytics issue reappearing per release.
        private const val DEEZER_AUTH_REJECTED_MESSAGE =
            "Deezer did not accept these credentials."

        // Byte-identical to DeezerGatewayException's super-constructor message. Used ONLY by
        // deezerGatewayDetail's fallback arm, for a Deezer extension loaded through DexLoader rather
        // than the built-in one; the typed `is` check handles every other case. If the two texts drift
        // apart, those users' reports read "none" and nothing else breaks - a quieter failure than
        // DEEZER_AUTH_REJECTED_MESSAGE's, which silently re-enables reporting.
        private const val DEEZER_GATEWAY_MESSAGE = "Deezer refused this request."

        // [2026-11-16] Byte-identical to DeezerAlbumUnavailableException's message, for the same fallback arm. If they drift
        // apart, a DexLoader-loaded Deezer's album reports read "none"; nothing else breaks.
        private const val DEEZER_ALBUM_UNAVAILABLE_MESSAGE = "This album isn’t available."

        // Matches the .take(300) on DeezerApi's GATEWAY-ERROR println, so the logcat line and this key
        // cannot truncate the same sentence differently. Crashlytics caps a key VALUE at 1024 chars;
        // 300 + the two short labelled fields leaves that untroubled.
        private const val MAX_GATEWAY_ERROR_LEN = 300

        // The fallback arm scrubs a whole toString() rather than one field, so it gets its own cap:
        // 300 for the error text plus the method, lang and the type name around them.
        private const val MAX_GATEWAY_DETAIL_LEN = 400
    }
}
