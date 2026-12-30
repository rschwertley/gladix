package dev.brahmkshatriya.echo.ui.extensions

import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.MusicExtension
import dev.brahmkshatriya.echo.common.models.ExtensionType
import dev.brahmkshatriya.echo.common.models.ImportType
import dev.brahmkshatriya.echo.common.models.Message
import dev.brahmkshatriya.echo.common.models.NetworkConnection
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtensionOrThrow
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getOrThrow
import dev.brahmkshatriya.echo.extensions.InstallationUtils.ensureCanInstallPackages
import dev.brahmkshatriya.echo.extensions.InstallationUtils.installApp
import dev.brahmkshatriya.echo.extensions.InstallationUtils.installFile
import dev.brahmkshatriya.echo.extensions.InstallationUtils.uninstallApp
import dev.brahmkshatriya.echo.extensions.InstallationUtils.uninstallFile
import dev.brahmkshatriya.echo.extensions.exceptions.AppException.Companion.toAppException
import dev.brahmkshatriya.echo.ui.common.ErrorCategory
import dev.brahmkshatriya.echo.ui.common.classify
import dev.brahmkshatriya.echo.ui.extensions.ExtensionInstallerBottomSheet.Companion.createLinksDialog
import dev.brahmkshatriya.echo.ui.extensions.list.ExtensionListViewModel
import dev.brahmkshatriya.echo.utils.AppUpdater
import dev.brahmkshatriya.echo.utils.AppUpdater.downloadUpdate
import dev.brahmkshatriya.echo.utils.AppUpdater.getUpdateFileUrl
import dev.brahmkshatriya.echo.utils.AppUpdater.githubRateLimitReset
import dev.brahmkshatriya.echo.utils.AppUpdater.isGithubNoReleases
import dev.brahmkshatriya.echo.utils.AppUpdater.isGithubRateLimit
import dev.brahmkshatriya.echo.utils.AppUpdater.updateApp
import dev.brahmkshatriya.echo.utils.CacheUtils.getFromCache
import dev.brahmkshatriya.echo.utils.CacheUtils.saveToCache
import dev.brahmkshatriya.echo.utils.ContextUtils.cleanupTempApks
import dev.brahmkshatriya.echo.utils.ContextUtils.collect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import org.koin.androidx.viewmodel.ext.android.viewModel
import java.io.File
import java.text.DateFormat
import java.util.Date

class ExtensionsViewModel(
    val extensionLoader: ExtensionLoader,
    val app: App
) : ExtensionListViewModel<MusicExtension>() {
    override val extensionsFlow = extensionLoader.music
    override val currentSelectionFlow = extensionLoader.current
    override fun onExtensionSelected(extension: MusicExtension) {
        extensionLoader.setupMusicExtension(extension, true)
    }

    // [2026-12-06] Through ExtensionLoader.setExtensionEnabled, the same write ExtensionCrashGuard uses.
    fun setExtensionEnabled(extensionType: ExtensionType, id: String, checked: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            extensionLoader.setExtensionEnabled(extensionType, id, checked)
        }
    }

    fun changeExtension(id: String) {
        viewModelScope.launch {
            runCatching {
                val ext = extensionLoader.music.getExtensionOrThrow(id)
                extensionLoader.setupMusicExtension(ext, true)
            }.getOrElse {
                if (it is CancellationException) throw it
                app.throwFlow.emit(it)
            }
        }
    }

    val lastSelectedManageExt = MutableStateFlow(0)
    val manageExtListFlow = extensionLoader.all.combine(lastSelectedManageExt) { _, last ->
        extensionLoader.getFlow(ExtensionType.entries[last]).value
    }

    fun moveExtensionItem(toPos: Int, fromPos: Int) {
        val type = ExtensionType.entries[lastSelectedManageExt.value]
        val flow = extensionLoader.priorityMap[type]!!
        val list = extensionLoader.getFlow(type).value.map { it.id }.toMutableList()
        list.add(toPos, list.removeAt(fromPos))
        flow.value = list
    }

    // 24 HOURS IS INTENTIONAL — it matches Google Play's own daily auto-update check cadence.
    // b00018c3 (2026-06-14) setting this back to 24h was a DELIBERATE decision, not a stray revert.
    // ⚠️ The 2026-06-13 session note describing 24h as "unintentional scope creep" is WRONG. Do not
    // "restore" 2h on the strength of that note. If this value ever changes, it should be for a
    // reason recorded right here.
    private val updateTime = 1000 * 60 * 60 * 24 // Check every 24hrs
    // Retry after a failed pass (2026-11-01) - see runUpdatePass's backoff note.
    private val failureRetryTime = 1000L * 60 * 60
    private fun shouldCheckForExtensionUpdates(): Boolean {
        val check = app.settings.getBoolean("check_for_updates", true)
        if (!check) return false
        val lastUpdateCheck = app.context.getFromCache<Long>("last_update_check") ?: 0
        val elapsed = System.currentTimeMillis() - lastUpdateCheck
        return elapsed > updateTime
    }

    private suspend fun message(msg: String) {
        app.messageFlow.emit(Message(msg))
    }

    fun update(activity: FragmentActivity, force: Boolean) = viewModelScope.launch {
        if (!force) extensionLoader.isLoaded.first { it }
        if (!force && !shouldCheckForExtensionUpdates()) return@launch
        // ⚠⚠ STAMPED ON ATTEMPT, BEFORE ANY NETWORK WORK - AND KEPT THAT WAY AS THE DOUBLE-PASS GUARD.
        // configureExtensionsUpdater calls update(this, false) on EVERY Activity creation, and this
        // ViewModel survives rotation, so a stamp written at the END would let a rotation mid-check start
        // a second pass. No recorded reason exists for the early write (upstream d7184731, 2025-06-28;
        // the Aug 24 note only says the window starts on attempt) - this is the role it is kept for.
        // ⚠⚠ A CANCELLED PASS GIVES THE WINDOW BACK (2026-10-28). Crashlytics, build 1136: the Activity
        // was destroyed ~1 s after launch, viewModelScope was cleared mid-check, and the stamp written
        // here stood for 24 hours although nothing was checked. Rotation does not cancel this scope, so
        // the guard above is untouched. previousCheck, not 0L: an automatic pass only starts once that
        // value is over 24h old, so restoring it re-arms the next launch, while a manual check (force)
        // inside the window gets back exactly the window it had.
        val previousCheck = app.context.getFromCache<Long>("last_update_check") ?: 0L
        app.context.saveToCache("last_update_check", System.currentTimeMillis())
        try {
            runUpdatePass(activity, force)
        } catch (e: CancellationException) {
            app.context.saveToCache("last_update_check", previousCheck)
            throw e
        }
    }

    private suspend fun runUpdatePass(activity: FragmentActivity, force: Boolean) {
        activity.cleanupTempApks()
        // Automatic (force = false) is an UNPROMPTED background check and must stay silent unless
        // something actually happens — Play doesn't announce that it looked, and F-Droid removed even
        // its index-progress notification. `force` is the correct discriminator: it is false only at
        // configureExtensionsUpdater's startup call, and true at all three user-initiated entry
        // points (ManageExtensionsFragment, SettingsBottomSheet, SettingsOtherFragment). Progress
        // messages further down ("downloading update for X") are deliberately NOT gated — those fire
        // only when work is genuinely under way, which is worth telling the user about either way.
        if (force) message(app.context.getString(R.string.checking_for_extension_updates))
        // ⚠️ THE APP HALF ONLY LOOKS (2026-10-30). It used to install straight away (permission prompt,
        // download, installer, awaitInstallation - and skipped the extensions for that pass). Now a found
        // release is OFFERED (offerAppUpdate -> AppUpdateDialogFragment) and the extensions update in the
        // same pass as always. The install runs from Update via installAppNow, the same code as Settings.
        // Under appUpdateMutex so Settings' Check now / Update cannot overlap this app check; the
        // manual side uses tryLock and shows "already running" rather than waiting.
        val appCheck = appUpdateMutex.withLock { updateApp(app, announce = force) }
        if (appCheck is AppUpdater.AppUpdateCheck.Found) offerAppUpdate(appCheck.available, force)
        // A failed APP check resets the throttle like `anyFailed` below (see AppUpdater.AppUpdateCheck),
        // with the same two exceptions the extension pass has: a rate limit (retrying sooner is the loop
        // the note below closes) and "no releases" (a draft or missing release on our own repo, which a
        // retry every launch cannot fix - ExtUpdate.PermanentlyFailed's reasoning). Already reported by
        // updateApp, so nothing is emitted here.
        val appFailed = appCheck is AppUpdater.AppUpdateCheck.Failed &&
            !appCheck.error.isGithubRateLimit() && !appCheck.error.isGithubNoReleases()
        runCatching {
            var anyUpdateFound = false
            var anyFailed = false
            var rateLimited: Throwable? = null
            // ⚠⚠ `for` WITH A `break`, NOT forEach - THE LOOP MUST BE ABLE TO STOP. Once
            // GitHub has rate-limited the IP every remaining request is guaranteed to fail, and
            // continuing spends quota that other apps on the same IP also need, turns one cause
            // into N identical reports, and delays the reset for nothing.
            for (ext in extensionLoader.all.value) {
                // announce = force: an automatic pass records check failures without interrupting.
                when (val result = updateExt(ext, announce = force)) {
                    ExtUpdate.Updated -> anyUpdateFound = true
                    ExtUpdate.Failed -> anyFailed = true
                    ExtUpdate.UpToDate -> Unit
                    // Deliberately NOT anyFailed, and deliberately not a break. See
                    // ExtUpdate.PermanentlyFailed. The user has already been told (manual) or the
                    // report already filed silently (automatic); all this arm decides is that the
                    // throttle survives, so the next pass is tomorrow rather than next launch.
                    ExtUpdate.PermanentlyFailed -> Unit
                    is ExtUpdate.RateLimited -> {
                        rateLimited = result.error
                        break
                    }
                }
            }
            // ONE message for the pass. Always shown, even on an automatic check: unlike "all
            // extensions up to date", this is the answer to "why has nothing updated in months",
            // and the user cannot ask a question they do not know they have.
            // Raw text, not an R.string: the message is BUILT in AppUpdater.githubHttpError
            // from GitHub's X-RateLimit-Reset header, so the concrete time is the whole point
            // and a static resource could not carry it. (R.string.error does not exist; do not
            // reach for it.)
            // [CORRECTED 2026-12-09] "Always shown, even on an automatic check" (2026-09-17) no longer holds: the message is
            // shown only when the user asked (force). Reason: by the update-message rule of the Sep 14-23 session notes (§2.3, "did we
            // already tell the user something was happening?"), an automatic check has told the user nothing, so its rate
            // limit has nothing to answer and stays quiet too. The August "automatic pass silenced" decision below covered
            // only the status messages. The reason above still applies to "Check now", where the user asks why nothing updated.
            if (rateLimited != null && force) {
                message(
                    rateLimited.message ?: "GitHub rate limit reached, try again later"
                )
            }
            // ⚠⚠ EXACTLY ONE NON-FATAL PER PASS, AND THE COUNT IS THE POINT. Zero would
            // be wrong: this issue sat MUTED SINCE MAY and rose to 8 events on build 1106
            // alone, and a silent fix would remove the only evidence that it is still
            // happening. Eight per pass is what caused the mute. One per pass keeps the trend
            // readable at a rate nobody needs to mute.
            // [CORRECTED 2026-12-09] Now zero: the rate limit is no longer reported (the user's decision). The issue was muted
            // again on 2026-10-19, so the one-per-pass count was never read, and a rate limit leads to no action: GitHub's
            // unauthenticated per-address limit, often a shared carrier address. It is still "try again later" for the
            // 24 h throttle (appFailed above, and ExtUpdate.RateLimited ends the pass early).
            // Only claim "up to date" when we actually found out AND the user asked. Two
            // separate gates:
            //  - anyFailed: a failed check or download used to land here too, so a transient
            //    GitHub error reassured the user that everything was current. On failure we stay
            //    silent rather than adding a second message — the failure already produced its
            //    own snackbar via throwFlow.
            //  - force: an unprompted background check that finds nothing says NOTHING. A manual
            //    check still confirms the result, because the user asked and deserves an answer.
            // ⚠⚠ THE ZEROING STAYS FOR ORDINARY FAILURES AND MUST NOT FIRE ON A RATE
            // LIMIT. Its intent is right - a transient failure should not cost 24 hours of not
            // checking - but it cannot tell a transient failure from a SELF-INFLICTED one, and
            // for a rate limit "retry sooner" is exactly backwards.
            // ⚠⚠ THE LOOP IT CLOSED, WHICH IS WHY THIS MATTERS: a rate-limited pass fails
            // every extension -> anyFailed -> throttle zeroed -> the NEXT LAUNCH runs a full pass
            // -> rate-limited again. The failure removed the only thing preventing the failure.
            // ⚠️ NEITHER HALF WAS A MISTAKE ON ITS OWN, AND THE RECORD SHOULD NOT READ AS
            // ONE. Both landed in the same August 2026 session ("last_update_check zeroed on
            // failure and fixed (0L), throttle restored to 24h, automatic pass silenced"). The
            // zeroing was INTENDED; it had simply never taken effect, because saveToCache picks
            // its folder from T::class.java.simpleName and the old `0` Int literal wrote to int/
            // while this reads getFromCache<Long> out of long/ - silent in both directions, which
            // is exactly why the zeroing looked harmless when it was written. Fixing the folder
            // made a deliberate change live, and the two together made a loop. Neither change
            // considered the rate-limit case.
            // ⚠️ AND "CHECKS ON EVERY COLD START" HAS NOW BEEN REACHED TWICE BY TWO ROUTES.
            // The same session had it from a throttle wrongly set to 2h on the strength of a bad
            // summary note. Same user-visible outcome, unrelated mechanism - so a report of
            // over-frequent checking does NOT identify its own cause.
            if (rateLimited != null) {
                // Back off until the limit actually resets rather than for a full day: update()
                // already stamped `now`, so subtracting the window and adding the wait lands the
                // next eligible check just after the reset. No reset time -> leave the 24h stamp.
                val waitMs = rateLimited.githubRateLimitReset()
                    ?.let { it * 1000 - System.currentTimeMillis() }
                    ?.coerceIn(0L, updateTime.toLong())
                if (waitMs != null) app.context.saveToCache(
                    "last_update_check",
                    System.currentTimeMillis() - updateTime + waitMs + 60_000L
                )
            } else if (anyFailed || appFailed) {
                // [CORRECTED 2026-11-01] No longer zeroed: an ordinary failure backs off failureRetryTime (~1h),
                // the same "subtract the window, add the wait" arithmetic as the rate limit above. Zero let every
                // return to the foreground (configureExtensionsUpdater's onStart pass) re-run a failing pass back
                // to back. Rate limit and no-releases are unchanged.
                app.context.saveToCache(
                    "last_update_check", System.currentTimeMillis() - updateTime + failureRetryTime
                )
            }
            else if (!anyUpdateFound && force)
                message(app.context.getString(R.string.all_extensions_up_to_date))
        }.getOrElse { if (it is CancellationException) throw it; app.throwFlow.emit(it) }
    }

    /**
     * Settings -> App updates (SettingsOtherFragment), Sideload installs only. Rendered as the Check now
     * row's summary and the Update row's visibility - a persistent row rather than a snackbar, because
     * messageFlow drops what is emitted while the Activity is stopped (see updateApp's residual-risk
     * note) and a TV user has just come back from the installer.
     */
    sealed interface AppUpdateUi {
        data object Idle : AppUpdateUi
        data object Checking : AppUpdateUi
        /** The automatic pass (or another manual action) holds [appUpdateMutex]. */
        data object Busy : AppUpdateUi
        data object UpToDate : AppUpdateUi
        data class Available(val found: AppUpdater.AppLookup.Available) : AppUpdateUi
        data class Downloading(val found: AppUpdater.AppLookup.Available) : AppUpdateUi
        data class Failed(val text: String) : AppUpdateUi
    }

    val appUpdateUi = MutableStateFlow<AppUpdateUi>(AppUpdateUi.Idle)

    /**
     * The release the "Update available" dialog should show next, or null. Collected by
     * configureExtensionsUpdater while the Activity is RESUMED - held state, not a messageFlow emit, so
     * nothing is lost while the Activity is stopped. Cleared there once the dialog is shown.
     */
    val appUpdatePrompt = MutableStateFlow<AppUpdatePrompt?>(null)

    /** [byItself]: see [InstallPrompt]. */
    data class AppUpdatePrompt(val found: AppUpdater.AppLookup.Available, val byItself: Boolean)

    // ⚠️ WHEN THE DIALOG IS OFFERED (2026-10-30). Settings' row always reflects the release. The dialog:
    //   AUTOMATIC (the startup pass, and the saved release on a new Activity - see init): not for a tag in
    //     KEY_APP_UPDATE_ANSWERED, and at most once per process (appUpdatePromptShown).
    //     [CORRECTED 2026-11-01] Once per process PER RELEASE (appUpdatePromptShownFor). The flag was a
    //     plain Boolean, so after one dialog no NEWER release was offered until the process died - and a
    //     music app's process can live for days, now that the check also runs on return to foreground.
    //     [CORRECTED 2026-11-01, later] Not per process at all now: an IGNORED dialog (Back, outside tap)
    //     re-offers the same tag at most once per ~24h, persisted - AppUpdater.promptedRecently. This also
    //     limits init's offer: a cold start within that window no longer re-offers an ignored release.
    //   FORCED (Settings' Check now, a manual "check for updates" pass): always, answered or not - the user
    //     asked.
    private fun offerAppUpdate(found: AppUpdater.AppLookup.Available, force: Boolean) {
        if (appUpdateUi.value !is AppUpdateUi.Downloading) appUpdateUi.value = AppUpdateUi.Available(found)
        if (!force && (AppUpdater.promptedRecently(app, found.version) ||
                AppUpdater.answeredAppUpdate(app) == found.version)) return
        AppUpdater.markAppUpdateAwaitingAnswer()
        appUpdatePrompt.value = AppUpdatePrompt(found, byItself = !force)
    }

    /** The dialog's Later: answered at once, and app_update_stage "skipped". */
    fun skipAppUpdate(found: AppUpdater.AppLookup.Available) {
        AppUpdater.answerAppUpdate(app, found.version)
        AppUpdater.markAppUpdateSkipped()
    }

    // A release found earlier and not yet answered is offered again on the next app open, even when the
    // 24h throttle skips this launch's check - from the saved KEY_APP_UPDATE_KNOWN, no network.
    // [CORRECTED 2026-11-01] Not on every app open: an ignored release is re-offered here only once
    // AppUpdater.promptedRecently has lapsed (~24h after it was last shown).
    init {
        AppUpdater.knownAppUpdate(app)?.let { offerAppUpdate(it, force = false) }
    }

    // One app check or app install at a time: the automatic pass's updateApp, Check now, Update.
    // ⚠️ ACCEPTED EDGE: the automatic pass releases it before awaitInstallation, so pressing Update while
    // the automatic pass's system install dialog is open can start a second download. Rare, and the
    // installer handles a repeated same-version install.
    // [CORRECTED 2026-10-30] The automatic pass no longer installs, so that edge is gone: every install now
    // runs inside installAppNow, which holds this mutex until awaitInstallation returns.
    private val appUpdateMutex = Mutex()

    /**
     * Settings -> App updates -> Check now. APP ONLY, not update(force = true), for three reasons:
     * update() installs straight away (this shows the version and waits for Update); it spends one
     * GitHub request per extension against the 60/hour unauthenticated limit on every press; and it
     * writes and resets the shared last_update_check.
     * ⚠⚠ THIS NEVER WRITES last_update_check, so the automatic window is left EXACTLY as it was
     * whether the check succeeds, fails or is cancelled - restore-on-cancel has nothing to restore here.
     * "Last checked" is AppUpdater.KEY_LAST_APP_UPDATE_CHECK, written by lookUpAppUpdate when GitHub
     * answers.
     */
    fun checkAppNow() = viewModelScope.launch {
        if (!appUpdateMutex.tryLock()) {
            appUpdateUi.value = AppUpdateUi.Busy
            return@launch
        }
        try {
            if (app.networkFlow.value == NetworkConnection.NotConnected) {
                appUpdateUi.value = AppUpdateUi.Failed(
                    app.context.getString(R.string.app_update_no_connection)
                )
                return@launch
            }
            appUpdateUi.value = AppUpdateUi.Checking
            when (val found = AppUpdater.lookUpAppUpdate(app)) {
                // A forced check: the dialog shows even for an answered tag (offerAppUpdate).
                is AppUpdater.AppLookup.Available -> offerAppUpdate(found, force = true)
                else -> appUpdateUi.value = AppUpdateUi.UpToDate
            }
        } catch (e: CancellationException) {
            appUpdateUi.value = AppUpdateUi.Idle
            throw e
        } catch (e: Exception) {
            appUpdateUi.value = AppUpdateUi.Failed(appUpdateFailureText(e))
        } finally {
            appUpdateMutex.unlock()
        }
    }

    /**
     * Settings -> App updates -> Update to vX. The automatic path's own install code
     * (AppUpdater.installAppUpdate + awaitInstallation), so permission prompt, download, stage keys
     * and failure reporting are identical. Never touches last_update_check either.
     * [from] is the dialog's release (AppUpdateDialogFragment); Settings' row passes none and uses the
     * row's. Since 2026-10-30 this is the ONLY place the app installs. The tag is answered once the
     * download starts (onInstallStart), so a declined permission leaves it unanswered and the dialog
     * returns on the next app open.
     * [CORRECTED 2026-12-19] Answered once the download has finished (installAppUpdate returns Ready), not when it starts;
     * onInstallStart is gone. Download start was chosen only so a declined permission would not count (the user's account
     * of Oct 30), and Ready keeps that; a download that failed partway (Crashlytics 01a3384a, 1198) had answered the tag,
     * so no automatic pass offered it again. An unanswered tag still comes back at most once per ~23h, never on every
     * open (AppUpdater.promptedRecently, stamped whenever the dialog is shown).
     */
    fun installAppNow(
        activity: FragmentActivity, from: AppUpdater.AppLookup.Available? = null,
    ) = viewModelScope.launch {
        // A tap while downloading is ignored (the row stays enabled for TV focus - see SettingsOtherFragment).
        if (appUpdateUi.value is AppUpdateUi.Downloading) return@launch
        val offered = from ?: (appUpdateUi.value as? AppUpdateUi.Available)?.found ?: return@launch
        if (!appUpdateMutex.tryLock()) {
            appUpdateUi.value = AppUpdateUi.Busy
            // The dialog has no row to show Busy on.
            if (from != null) message(app.context.getString(R.string.app_update_busy))
            return@launch
        }
        try {
            appUpdateUi.value = AppUpdateUi.Downloading(offered)
            val result = AppUpdater.installAppUpdate(app, offered) { activity.ensureCanInstallPackages() }
            // Failed and None (permission declined) were already reported or messaged by installAppUpdate.
            if (result is AppUpdater.AppUpdateCheck.Ready) {
                // [2026-12-19] Answered once the APK is downloaded, before the installer: a successful install replaces
                // this process, so nothing after awaitInstallation would run. A failed download is not an answer.
                AppUpdater.answerAppUpdate(app, offered.version)
                awaitInstallation(result.apk).onFailure {
                    if (it is CancellationException) throw it
                    app.throwFlow.emit(it)
                }
            }
        } finally {
            // A successful install replaces this process; anything else offers the update again.
            if (appUpdateUi.value is AppUpdateUi.Downloading) appUpdateUi.value = AppUpdateUi.Available(offered)
            appUpdateMutex.unlock()
        }
    }

    /**
     * Plain, actionable text for a failed manual check. Only the unclassified case is REPORTED, to
     * silentThrowFlow (Crashlytics, never the screen - the row already says it): no connection, a rate
     * limit and a missing release are expected outcomes, and reporting them would bury an unexpected one.
     */
    private suspend fun appUpdateFailureText(e: Throwable): String = app.context.run {
        when {
            e.isGithubRateLimit() -> e.githubRateLimitReset()?.let {
                getString(
                    R.string.app_update_rate_limited_x,
                    DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it * 1000))
                )
            } ?: getString(R.string.app_update_rate_limited)

            e.isGithubNoReleases() -> getString(R.string.app_update_no_release)
            // classify walks the cause chain; getGithubUpdateUrl wraps the network cause.
            classify(e) == ErrorCategory.Network -> getString(R.string.app_update_no_connection)
            else -> {
                app.silentThrowFlow.emit(e)
                getString(R.string.app_update_failed)
            }
        }
    }

    data class PromptResult(
        val file: File,
        val accepted: Boolean,
        val type: ImportType,
        val id: String,
        val supportedLinks: List<String>
    )

    /**
     * [2026-12-28] [byItself]: from the automatic update pass, not from something the user pressed. On TV such a prompt starts on its X
     * (or Later, AppUpdatePrompt), so an OK meant for the page behind it never installs.
     */
    data class InstallPrompt(val file: File, val byItself: Boolean)

    val installPromptFlow = MutableSharedFlow<InstallPrompt>()
    private val promptResultFlow = MutableSharedFlow<PromptResult>()
    val installFileFlow = MutableSharedFlow<File>()
    val installedFlow = MutableSharedFlow<Pair<File, Result<Unit>>>()
    val linksDialogFlow = MutableSharedFlow<Pair<File, List<String>>>()

    private suspend fun install(id: String, type: ImportType, file: File): Result<Unit> {
        return if (type == ImportType.App) awaitInstallation(file)
        else runCatching { installFile(app.context, extensionLoader.fileIgnoreFlow, id, file) }
    }

    // SUBSCRIBE-THEN-EMIT, VIA onSubscription. NOT COSMETIC, AND DO NOT REORDER BACK.
    //
    // This used to be `installFileFlow.emit(file)` followed by `installedFlow.first { ... }` — emit first,
    // subscribe second. Both flows are replay-0 MutableSharedFlows, and a replay-0 emission with no
    // subscriber is DISCARDED, not deferred. So any path where the collector finishes installing before
    // this coroutine gets as far as subscribing loses the result permanently, and `first { }` then waits
    // forever: no message and no failure. A silent strand, on the app-update path that has never once
    // executed.
    // ⚠️ [CORRECTED 2026-09-12] THIS USED TO ADD "and the caller has already written
    // last_update_check, so nothing retries for 24h". THAT NO LONGER HOLDS, and the reason is worth
    // keeping: the reset above is now `0L` rather than `0`, so it writes to the folder
    // shouldCheckForExtensionUpdates actually reads (saveToCache picks its folder from
    // T::class.java.simpleName). While it was `0` the reset silently went to the `int` folder and the 24h
    // lockout really did apply. It does not now - a strand leaves last_update_check at 0, so the NEXT
    // launch re-checks. The strand is still a hang; it is no longer also a 24-hour one.
    // [CORRECTED 2026-11-01] The failure reset is now a ~1h backoff, not 0 (runUpdatePass), so "the NEXT launch
    // re-checks" becomes "a launch or foreground return an hour later re-checks".
    //
    // The window is normally closed by luck rather than by design: configureExtensionsUpdater's collector
    // calls installApp, which suspends almost immediately at waitForResult (launching the installer), and
    // that suspension hands the main thread back so this coroutine can subscribe. The luck runs out when
    // installApp fails WITHOUT ever suspending — FileProvider.getUriForFile throws IllegalArgumentException
    // synchronously for a path the provider does not cover — because runCatching then emits the failure
    // with no suspension in between.
    //
    // onSubscription runs its block AFTER this collector is registered and BEFORE any value is collected,
    // which is the exact guarantee needed: the install cannot start until someone is listening for how it
    // ends. Same replay-0 mechanism as the Aug/Sep queueFlow defect, opposite direction — that one lost an
    // emission because the SUBSCRIBER was gone, this one because the subscriber had not arrived yet.
    //
    // ⚠⚠ [CORRECTED 2026-09-12] THIS USED TO SAY THE CONFIG-CHANGE HALF WAS "DELIBERATELY LEFT
    // OPEN". IT IS MOSTLY CLOSED, AND RE-SCOPING IT WOULD BE RE-SOLVING A SOLVED PROBLEM.
    // The claim was: "if the ACTIVITY is destroyed (a config change) while an install is in flight,
    // installFileFlow's emit reaches no collector at all and is dropped the same way."
    // THE IN-FLIGHT CASE IS HANDLED, by the DefaultLifecycleObserver registered in
    // configureExtensionsUpdater a few lines below: on Activity destroy it emits
    // `file to Result.failure(CancellationException())`, and `first { }` here receives it. It works because
    // the AWAITING side outlives the Activity - ExtensionsViewModel is Activity-scoped, so viewModelScope
    // and installedFlow both survive a config change; only the COLLECTOR dies and is recreated.
    // ⚠️ WHAT ACTUALLY REMAINS is much narrower: awaitInstallation must BEGIN inside the
    // recreation gap, between the old Activity's onDestroy and the new one's configureExtensionsUpdater.
    // Then onSubscription's emit finds no collector, `currentFile` was never set so the observer cannot
    // help either (and has already run), and this waits forever. A millisecond race, on a path that has
    // never executed. CLOSED 2026-09-12 as not worth retention machinery - see the census note in
    // AppUpdater for why the messageFlow remedy is not available here anyway.
    private suspend fun awaitInstallation(file: File): Result<Unit> {
        return installedFlow
            .onSubscription { installFileFlow.emit(file) }
            .first { it.first == file }.second
    }

    fun promptDismissed(
        file: File, install: Boolean, type: ImportType, id: String, supportedLinks: List<String>
    ) = viewModelScope.launch {
        promptResultFlow.emit(PromptResult(file, install, type, id, supportedLinks))
    }

    // Tri-state. A plain Boolean conflated "no update available" with "we never found out", which
    // is what let update() report "all extensions up to date" straight after a failed check or a
    // failed download. Failed also covers a failed INSTALL, which previously returned `true` — it
    // suppressed the up-to-date message correctly but for the wrong reason, and reported nothing.
    // ⚠⚠ RateLimited IS NOT "Failed WITH A NICER NAME" - IT SELECTS A DIFFERENT PASS-LEVEL
    // BEHAVIOUR AND CARRIES THE ERROR TO DO IT. A normal failure is per-extension: report it, keep
    // going, the next repo may be fine. A rate limit is IP-wide: every remaining repo is guaranteed
    // to fail, so the pass stops, reports ONCE, and backs off until the limit resets. The throwable
    // rides along because only it knows the reset time (X-RateLimit-Reset).
    private sealed interface ExtUpdate {
        data object Updated : ExtUpdate
        data object UpToDate : ExtUpdate
        data object Failed : ExtUpdate
        data class RateLimited(val error: Throwable) : ExtUpdate

        /**
         * A failure retrying cannot fix - today only a 404 from the releases endpoint.
         *
         * ⚠⚠ DISTINCT FROM [Failed] FOR EXACTLY ONE REASON: it must not set `anyFailed`,
         * because that zeroes last_update_check and a dead repo would then re-run the whole pass on
         * every launch, for ever. It is NOT quieter than [Failed] - the error still reaches
         * throwFlow (manual) or silentThrowFlow (automatic) from getExtensionUpdate, untouched.
         * ⚠️ AND UNLIKE [RateLimited] IT DOES NOT BREAK THE LOOP. A rate limit means the
         * next repo would fail identically; a missing repo says nothing about any other, so the
         * pass continues and the remaining extensions are still checked.
         */
        data object PermanentlyFailed : ExtUpdate
    }

    private suspend fun updateExt(
        ext: Extension<*>, show: Boolean = false, announce: Boolean = true,
    ): ExtUpdate {
        val file = getExtensionUpdate(ext, show, announce).getOrElse {
            // Order matters only for readability - the two classifiers are disjoint by construction
            // (different exception types). Both walk the cause chain; see their notes.
            return when {
                it.isGithubRateLimit() -> ExtUpdate.RateLimited(it)
                it.isGithubNoReleases() -> ExtUpdate.PermanentlyFailed
                else -> ExtUpdate.Failed
            }
        } ?: return ExtUpdate.UpToDate
        val type = ext.metadata.importType
        if (type == ImportType.File) {
            // announce is false only for the automatic pass (runUpdatePass).
            installPromptFlow.emit(InstallPrompt(file, byItself = !announce))
            val result = promptResultFlow.first { it.file == file }
            if (!result.accepted) return ExtUpdate.Updated
        }
        install(ext.id, type, file).onFailure {
            if (it is CancellationException) throw it
            app.throwFlow.emit(it)
            return ExtUpdate.Failed
        }
        message(app.context.getString(R.string.extension_updated_successfully, ext.name))
        return ExtUpdate.Updated
    }

    fun update(extension: Extension<*>) = viewModelScope.launch { updateExt(extension, true) }

    fun installWithPrompt(files: List<File>) = viewModelScope.launch {
        files.forEach { file ->
            installPromptFlow.emit(InstallPrompt(file, byItself = false))
            val result = promptResultFlow.first { it.file == file }
            if (!result.accepted) return@forEach
            install(result.id, result.type, result.file).onFailure {
                if (it is CancellationException) throw it
                app.throwFlow.emit(it)
                return@forEach
            }
            message(app.context.getString(R.string.extension_installed_successfully))
            if (result.type == ImportType.App)
                linksDialogFlow.emit(file to result.supportedLinks)
        }
    }

    // ⚠️ ONLY THE BRANCH THAT MATCHES THE IMPORT TYPE RUNS (2026-10-28). Since upstream's d7184731
    // ("extension loader overhaul", no reason recorded) BOTH ran and only the matching result was
    // reported: an App extension also had uninstallFile pointed at its installed APK (a double
    // FileRepository reload and a delete that silently fails), and a File extension also ran
    // uninstallApp on its file's package name - which would prompt to uninstall an INSTALLED APP of the
    // same package if one existed. Everything the result handling below relies on lives inside
    // uninstallApp/waitForResult and is unchanged: completion on Activity destroy, the PackageManager
    // check before reporting, and CancellationException on a back-out.
    // BuiltIn never reaches here (ExtensionInfoFragment inflates the menu only for non-BuiltIn); it is
    // a no-op rather than an uninstallFile on its empty path.
    fun uninstall(activity: FragmentActivity, extension: Extension<*>) = viewModelScope.launch {
        val path = extension.metadata.path
        val result = when (extension.metadata.importType) {
            ImportType.App -> runCatching { uninstallApp(activity, path) }.exceptionOrNull()
            ImportType.File -> runCatching {
                uninstallFile(extensionLoader.fileIgnoreFlow, path)
            }.exceptionOrNull()
            ImportType.BuiltIn -> return@launch
        }
        if (result == null) message(app.context.getString(R.string.extension_uninstalled_successfully))
        else if (result is CancellationException) throw result
        else app.throwFlow.emit(result)
    }

    companion object {
        // "Never twice in one app session": process-lifetime, so a new Activity (and its new ViewModel)
        // does not offer the same release again. Set when the dialog is actually shown. Main thread only.
        // The TAG shown, not a Boolean (2026-11-01): a newer release is a new question - see offerAppUpdate.
        // [CORRECTED 2026-11-01, later] This process-lifetime field is gone. "Never twice per session" never
        // re-offered an ignored dialog in a long-lived process; it is replaced by the persisted
        // AppUpdater.markAppUpdatePrompted / promptedRecently (same tag, at most once per ~24h).

        fun FragmentActivity.configureExtensionsUpdater() {
            val viewModel by viewModel<ExtensionsViewModel>()
            collect(viewModel.installPromptFlow) {
                ExtensionInstallerBottomSheet.newInstance(it.file, it.byItself).show(supportFragmentManager, null)
            }
            collect(viewModel.linksDialogFlow) {
                createLinksDialog(it.first, it.second)
            }
            // The "Update available" dialog, from held state while RESUMED (never after
            // onSaveInstanceState, so show() cannot throw). MainActivity only - Android Auto runs in the
            // service and never reaches this. A restored dialog (rotation) is not shown twice.
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    viewModel.appUpdatePrompt.collect { offer ->
                        val found = offer?.found ?: return@collect
                        if (supportFragmentManager.findFragmentByTag(AppUpdateDialogFragment.TAG) == null)
                            AppUpdateDialogFragment.newInstance(found, prompt = true, byItself = offer.byItself)
                                .show(supportFragmentManager, AppUpdateDialogFragment.TAG)
                        AppUpdater.markAppUpdatePrompted(viewModel.app, found.version)
                        viewModel.appUpdatePrompt.value = null
                    }
                }
            }

            viewModel.update(this, false)
            // ⚠️ ALSO ON RETURN TO FOREGROUND (2026-11-01). The call above runs once per
            // Activity creation, so an Activity kept alive in the background (Home; the playback service
            // keeps the process) was never checked again: a GitHub install sat several releases behind with no dialog. Every
            // later onStart runs the same throttled pass; within 24h shouldCheckForExtensionUpdates returns
            // at once, and the stamp written before any suspension keeps two calls from both running.
            // The first onStart is skipped - it belongs to the call above.
            // [CORRECTED 2026-11-01, later] Was registered for GitHub installs only. ALL installs now: the
            // extension checks (kept for Play since August) run in this same pass and were missed the same
            // way. Play's app half is still refused by updateApp's install-source gate before any network
            // work, and knownAppUpdate returns null for a store install, so Play never sees the dialog.
            // Offline: skipped, so a failed pass (which zeroes the throttle) cannot repeat on every return
            // to foreground with a snackbar each time. The launch call above is unchanged.
            // [CORRECTED 2026-11-01, later] A failed pass no longer zeroes the throttle (~1h backoff) and an
            // automatic one shows no snackbar; the offline skip stays, it saves a doomed pass.
            var firstStart = true
            lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    if (firstStart) firstStart = false
                    else if (viewModel.app.networkFlow.value != NetworkConnection.NotConnected)
                        viewModel.update(this@configureExtensionsUpdater, false)
                }
            })
            // ⚠️ NEVER RESET AFTER A SUCCESSFUL INSTALL, SO THE OBSERVER BELOW FIRES ON EVERY
            // LATER ACTIVITY DESTROY - once per rotation for the rest of the session - emitting a spurious
            // `Result.failure(CancellationException())` for a file that installed fine. Harmless TODAY and
            // recorded rather than fixed: awaitInstallation has already returned by then, so nothing is
            // subscribed to receive it. Written down because it explains an emission someone will
            // eventually see in a capture and reasonably read as a failed install.
            // It stops being harmless the moment anything else subscribes to installedFlow.
            var currentFile: File? = null
            collect(viewModel.installFileFlow) {
                currentFile = it
                viewModel.installedFlow.emit(it to runCatching { installApp(this, it) })
            }
            lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) {
                    val file = currentFile ?: return
                    viewModel.run {
                        viewModelScope.launch {
                            installedFlow.emit(
                                file to Result.failure(CancellationException())
                            )
                        }
                    }
                }
            })
        }
    }

    private val client = OkHttpClient()
    // Result<File?> rather than File?, so the caller can tell the two null cases apart:
    // success(null) = nothing to update, failure = we never found out. Both already emit to
    // throwFlow; only the return value was lossy.
    /**
     * @param announce whether a FAILURE OF THE CHECK may interrupt the user. True for a pass the user
     *   started; false for the automatic startup pass, where the failure is recorded but not shown.
     *
     * ⚠⚠ IT GATES ONLY THE FIRST FAILURE SITE, AND THE LINE IS THE `downloading update for X`
     * MESSAGE BELOW - NOT `force`. Everything before that emit happened without the user being told
     * anything, so staying silent costs them nothing. Everything AFTER it follows a progress message
     * they have already seen, and suppressing those failures would leave "downloading update for
     * Spotify" on screen with no outcome, forever. That progress emit is ungated on purpose (see the
     * note in update()): it fires only when work is genuinely under way.
     */
    private suspend fun getExtensionUpdate(
        extension: Extension<*>,
        show: Boolean = false,
        announce: Boolean = true,
    ): Result<File?> {
        val currentVersion = extension.version
        val updateUrl = extension.metadata.updateUrl ?: return Result.success(null)
        val url = runCatching {
            getUpdateFileUrl(currentVersion, updateUrl, client, app.context).getOrThrow()
        }.getOrElse {
            if (it is CancellationException) throw it
            val e = it.named(extension.name)
            // ⚠⚠ A RATE LIMIT DOES NOT EMIT HERE. throwFlow has TWO collectors - App.kt's
            // recordException AND setupExceptionHandler's snackbar - so an emission per extension
            // is a snackbar AND a Crashlytics non-fatal per extension, all from ONE cause. That is
            // what produced eight identical MissingFieldExceptions within one second from three
            // unrelated repos. The pass reports it once instead; see update().
            // ⚠️ AND THIS PATH WAS NEVER "SILENCED" BY THE force GATE. That gate covers only
            // the status messages ("checking for extension updates", "all extensions up to date");
            // failures emitted unconditionally, so an AUTOMATIC background pass has been showing
            // users snackbars for a check they never asked for.
            // A rate limit is reported ONCE for the whole pass (see update()), never per extension.
            // Anything else goes to the screen only if the user asked; it is RECORDED either way, via
            // App.silentThrowFlow - suppressing the emit entirely would suppress the Crashlytics
            // report too, and that is how a rising signal disappears.
            // [2026-12-09] "No releases" is not reported either, on either path. It is a permanent state, not a failure
            // (ExtUpdate.PermanentlyFailed keeps the 24 h throttle): a third-party extension whose repo has no GitHub
            // releases filed one report per user per day, 105 events from 33 users in 7 days. A manual check still says why,
            // as a plain message rather than throwFlow, whose other collector is Crashlytics. isGithubNoReleases walks the
            // cause chain, which it must: it arrives wrapped (UpdateException -> Exception -> GithubNoReleasesException).
            // The app's own check (AppUpdater.updateApp) still reports it: there it means our repo is broken.
            when {
                e.isGithubRateLimit() -> Unit
                e.isGithubNoReleases() -> if (announce) message(
                    "${extension.name}: ${app.context.getString(R.string.app_update_no_release)}"
                )
                announce -> app.throwFlow.emit(e)
                // [2026-12-09] The automatic pass does not report a connection failure (classify: refused, no route, DNS,
                // timeout), which nothing can act on; "Check now" still shows it. GitHub HTTP errors are not Network and still report.
                classify(e) == ErrorCategory.Network -> Unit
                else -> app.silentThrowFlow.emit(e)
            }
            return Result.failure(e)
        }
        if (url == null) {
            if (show) message(
                app.context.getString(R.string.no_update_available_for_x, extension.name)
            )
            return Result.success(null)
        }
        // ⚠⚠ THIS EMIT IS THE LINE `announce` IS DRAWN AT. Everything above it happened
        // without the user being told anything; everything below follows THIS message.
        message(app.context.getString(R.string.downloading_update_for_x, extension.name))
        val file = runCatching {
            downloadUpdate(app.context, url, client).getOrThrow()
        }.getOrElse {
            if (it is CancellationException) throw it
            val e = it.named(extension.name)
            // ⚠️ DELIBERATELY IGNORES `announce` - DO NOT "FINISH" THE GATING BY ADDING IT.
            // The user has just been told "downloading update for X" on ANY pass, automatic
            // included. Silence after that is not quiet, it is a hang: the message stays on screen
            // and nothing ever resolves it. Same reasoning at updateExt's install() failure.
            // [CORRECTED 2026-11-29] This was app.throwFlow.emit(e), which also records a Crashlytics non-fatal
            // (App.init collects throwFlow and calls recordException) - so every failed download from a
            // third-party release host became a report we cannot act on (Crashlytics 5f0ae294, HTTP 500).
            // Neither decision behind this site wanted that: June 11 restored the emit meaning "visible to the
            // user without routing to Crashlytics", on the belief that throwFlow did not record; September's
            // rule above is only that the user is never left in silence. messageFlow keeps the second and
            // drops the report. The lookup failure above stays recorded (silentThrowFlow), deliberately.
            message(app.context.getString(R.string.error_updating_x, extension.name))
            return Result.failure(e)
        }
        return Result.success(file)
    }

    // getUpdateFileUrl/downloadUpdate wrap failures as UpdateException, which carries no identity, so
    // an extension update error rendered as a bare "Error while updating" — indistinguishable from an
    // app-update failure in a user report. Re-tag with the extension name. The cause chain is carried
    // over unchanged and anything that isn't an UpdateException passes straight through, so the
    // Result contract and control flow are identical to before.
    private fun Throwable.named(name: String): Throwable =
        (this as? AppUpdater.UpdateException)?.let { AppUpdater.UpdateException(it.cause, name, it.host) } ?: this

}
