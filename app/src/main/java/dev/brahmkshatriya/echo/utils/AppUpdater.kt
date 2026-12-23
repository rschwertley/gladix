// ⚠️ READ BEFORE REMOVING THE SUPPRESSION BELOW (or the @Suppress("KotlinConstantConditions") on
// updateApp, lookUpAppUpdate and installAppUpdate - the `when (appType)` moved to lookUpAppUpdate and
// the unzip test to installAppUpdate on 2026-10-28). BuildConfig.BUILD_TYPE is a compile-time
// constant, so in any single variant every arm of that `when (appType)` except that variant's own is
// provably dead, and every `appType == "..."` test is provably true or false. These two suppressions silence exactly the warnings that fact would
// raise — and that is the mechanism by which three separate defects lived in this file undetected until
// 2026-09-05, all of them in code no variant had ever executed:
//   1. NO "release" ARM AT ALL, so this fork's only distributed variant fell to `else -> return null` and
//      was never told about any update — silently, forever.
//   2. The download branch read `if (appType == "stable")`, a test that is CONSTANT FALSE in every
//      variant that can reach it except stable, which this fork never builds.
//   3. (2) then routed the new release arm into unzipApk, failing every update with "No APK file found
//      in the zip".
// Kept rather than removed because they predate all of the above and their original reason is not
// recorded anywhere I could find — an unexplained suppression is a reason for more caution, not less.
// But whoever removes them should expect real findings, not noise: the warnings they hide are about
// branches that cannot run, which is precisely the defect class this file keeps producing.
@file:Suppress("UNREACHABLE_CODE")

package dev.brahmkshatriya.echo.utils

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.core.content.edit
import androidx.core.content.pm.PackageInfoCompat
import dev.brahmkshatriya.echo.BuildConfig
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.helpers.ContinuationCallback.Companion.await
import dev.brahmkshatriya.echo.common.models.Message
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.extensions.cache.CapabilityProbeFailure
import dev.brahmkshatriya.echo.ui.common.ErrorCategory
import dev.brahmkshatriya.echo.ui.common.classify
import dev.brahmkshatriya.echo.utils.CacheUtils.getFromCache
import dev.brahmkshatriya.echo.utils.CacheUtils.saveToCache
import dev.brahmkshatriya.echo.utils.ContextUtils.appVersion
import dev.brahmkshatriya.echo.utils.ContextUtils.getTempFile
import dev.brahmkshatriya.echo.utils.Serializer.toData
import dev.brahmkshatriya.echo.utils.Serializer.toJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.StreamResetException
import java.text.DateFormat
import java.util.Date
import java.io.EOFException
import java.io.File
import java.io.IOException
import javax.net.ssl.SSLException
import java.util.zip.ZipFile

object AppUpdater {

    // ⚠⚠ SELF-UPDATE EVIDENCE. THE ONLY PART OF THE UPDATE PATH WITH NO EVIDENCE AT ALL WAS
    // THE PART THAT WORKS. Every field report about the self-updater is a FAILURE, and that is
    // structural rather than bad luck: a SUCCESSFUL self-install kills this process to replace the
    // package, so the success can never report itself. The same fact is why the comment at
    // InstallationUtils.installApp claiming the app path could not reach its throw was wrong (only a
    // SUCCEEDING replace kills us; a failing one returns a result) - see the correction there.
    // The evidence exists one launch later, and that is what this reads.
    private const val KEY_LAST_RUN_VERSION = "last_run_version_code"
    private const val KEY_LAST_RUN_UPDATE_TIME = "last_run_update_time"
    private const val KEY_PENDING_SELF_UPDATE = "pending_self_update_version"
    const val KEY_LAST_UPDATE_SUMMARY = "last_update_summary"

    /**
     * Called once per process from MainApplication.initAfterUnlock. Compares the versionCode we last
     * ran against the running one and, if we were replaced, records it.
     *
     * ⚠⚠ THE THREE-TERM `replaced` GATE IS NOT BELT-AND-BRACES, IT IS THE WHOLE CORRECTNESS
     * ARGUMENT - BECAUSE THE STORED VALUE IS RESTORABLE ONTO A DIFFERENT DEVICE. AndroidManifest.xml
     * declares no `allowBackup`, no `dataExtractionRules` and no `fullBackupContent`, and res/xml holds
     * no rules file, so allowBackup defaults to TRUE and every SharedPreferences file - this one
     * included - is eligible for cloud backup and device-to-device transfer. A restore onto a FRESH
     * install brings back the old device's last_run_version_code, and a stored value lower than the
     * running one reads EXACTLY like "we self-updated". The gate rejects it:
     *   lastUpdateTime > firstInstallTime   a fresh install has them EQUAL - no in-place replace has
     *                                       ever happened - so a restored value cannot pass
     *   lastUpdateTime != storedUpdateTime  the replace happened SINCE OUR LAST RUN, not at some point
     *   storedUpdateTime >= firstInstallTime  the stored timestamp belongs to THIS install; one
     *                                       restored from another device predates it
     * ⚠️ RESIDUAL, STATED SO NOBODY READS THE GATE AS AIRTIGHT: a restore followed later by a
     * genuine update on the new device passes all three and reports a from-version that was never run
     * HERE. The third term makes that require the old device's last update to postdate this install,
     * which a restore-at-setup cannot do; a late D2D transfer could. Accepted - it mislabels a
     * from-version, it does not invent an update.
     * ⚠️ THE BACKUP BEHAVIOUR ITSELF IS ACCEPTED, NOT AN OPEN DEFECT - it is inherited from
     * upstream Echo, it is opt-out platform default, and the restore it enables is what users expect.
     * The full decision, what is eligible, and the conditions for reopening it are recorded at
     * MainApplication.initAfterUnlock's call to this. THIS GATE IS NOT A MITIGATION OF THAT: it
     * exists because a RESTORED VERSION-CODE WOULD BE FACTUALLY WRONG here - it would report an
     * update that never happened on this device - which is a correctness problem in this function,
     * not a security one in the backup.
     *
     * ⚠️ SharedPreferences RATHER THAN saveToCache, DELIBERATELY. saveToCache picks its folder
     * from `T::class.java.simpleName`, so a Long and an Int of the same name land in DIFFERENT folders
     * and read back as absent - which silently broke `last_update_check` for months. These values are
     * versionCodes and timestamps, i.e. exactly the Int/Long confusion that trap is made of. The
     * injected SharedPreferences is also ALREADY LOADED on this path (applyLocale(settings) reads it
     * on the next line), so the read is an in-memory map lookup and costs no disk I/O.
     * Cost beyond that: ONE getPackageInfo binder call, the same class as the one
     * CrashKeys.recordInstallSource already makes on the main thread at onCreate.
     */
    fun recordSelfUpdateOnLaunch(context: Context, settings: SharedPreferences) {
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val running = PackageInfoCompat.getLongVersionCode(info)
            val stored = settings.getLong(KEY_LAST_RUN_VERSION, -1L)
            val storedUpdateTime = settings.getLong(KEY_LAST_RUN_UPDATE_TIME, -1L)
            val pending = settings.getLong(KEY_PENDING_SELF_UPDATE, -1L)
            val replaced = info.lastUpdateTime > info.firstInstallTime &&
                info.lastUpdateTime != storedUpdateTime &&
                storedUpdateTime >= info.firstInstallTime
            if (stored > 0L && stored != running && replaced) {
                // `pending` is written at the "ready" stage below, naming the versionCode we handed to
                // the installer. If we are now RUNNING that version, the replace was OURS - which is
                // the one thing install_source cannot tell us: our ACTION_VIEW install and a user
                // tapping an APK in a file manager are BOTH performed by the system package
                // installer and report the same installer package. install_source still separates
                // Play (com.android.vending) from either.
                val ours = pending == running
                val downgrade = running < stored
                CrashKeys.onAppUpdateCompleted(stored, running, ours, downgrade)
                settings.edit {
                    putString(
                        KEY_LAST_UPDATE_SUMMARY,
                        "$stored → $running · " +
                            (if (ours) "self-update" else "external") +
                            (if (downgrade) " · downgrade" else "")
                    )
                }
            }
            // Unconditional, and the remove is part of it: a marker left by an install the user
            // DECLINED (or that failed) must not survive to label an unrelated later replace as ours.
            settings.edit {
                putLong(KEY_LAST_RUN_VERSION, running)
                putLong(KEY_LAST_RUN_UPDATE_TIME, info.lastUpdateTime)
                remove(KEY_PENDING_SELF_UPDATE)
            }
        }
    }

    private val client = OkHttpClient()

    // Package names of stores that own updates for anything they installed. If we were installed by
    // one of these, self-update MUST NOT run: the user updates through that store, and handing them
    // a sideloaded APK over a store install is wrong for them and, for Play, a policy problem.
    private val STORE_INSTALLERS = setOf(
        "com.android.vending",              // Google Play
        "com.google.android.feedback",      // legacy Play installer id, still present on old installs
        "com.amazon.venezia",               // Amazon Appstore
        "com.sec.android.app.samsungapps",  // Samsung Galaxy Store
        "com.huawei.appmarket",             // Huawei AppGallery
        "org.fdroid.fdroid",                // F-Droid
    )

    // True when this copy was installed by a store that manages its own updates.
    //
    // FAILS CLOSED: any exception returns true (= skip the self-update). "Never offer a store user
    // an APK" is a hard requirement, and the asymmetry is stark — a false skip costs a sideloader
    // one missed update, a false allow puts a sideloaded APK over a Play install.
    //
    // A NULL installer is the one case treated as "not a store", deliberately: it is the normal
    // answer for `adb install` and for manual installs where no installing package was recorded,
    // and it is also what remains if the installing package was itself later uninstalled. Both of
    // those are sideloads. (A device whose Play Store has been removed would self-update — correct:
    // there is no longer a store to update through.)
    //
    // API 30+ exposes both names. initiatingPackageName is verified by the system, while
    // installingPackageName can be reassigned by the installer via setInstallerPackageName, so a
    // match on EITHER counts. Below 30 only the legacy single value exists.
    // ⚠⚠ [2026-10-28] NOW DERIVED FROM [installChannel], AND IT GIVES THE SAME ANSWER FOR EVERY INPUT:
    // Sideload is exactly "non-empty and none in STORE_INSTALLERS" (PLAY_INSTALLERS is a subset), and
    // empty and thrown both map to Unknown. The reasoning above is unchanged and still governs.
    private fun App.isStoreInstall(): Boolean = installChannel() != InstallChannel.Sideload

    private val PLAY_INSTALLERS = setOf("com.android.vending", "com.google.android.feedback")

    /**
     * Where this copy came from - for Settings -> App updates, which shows a different section per
     * channel. [InstallChannel.Sideload] is what a GitHub download produces (a browser or file manager
     * recorded as installer); Obtainium lands here too, which is right - it installs GitHub releases.
     * [InstallChannel.Unknown] keeps isStoreInstall's fail-closed rule: no recorded installer (`adb`),
     * or a lookup that threw. Settings must not offer an in-app install where the gate refuses one.
     */
    enum class InstallChannel { Sideload, Play, OtherStore, Unknown }

    fun App.installChannel(): InstallChannel = runCatching {
        val pm = context.packageManager
        val names = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val info = pm.getInstallSourceInfo(context.packageName)
            listOfNotNull(info.initiatingPackageName, info.installingPackageName)
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(pm.getInstallerPackageName(context.packageName))
        }
        // NO recorded installer at all -> UNKNOWN, and unknown resolves to "skip", same fail-closed
        // reasoning as the catch below. This previously returned false (allow), which silently turned
        // "the platform told us nothing" into "not a store" — the wrong default for an absolute
        // requirement. Known cost, accepted: `adb install` records no installer, so developer builds
        // no longer self-update. Browser and file-manager sideloads DO record one (the initiating app),
        // so GitHub distribution is unaffected.
        when {
            names.isEmpty() -> InstallChannel.Unknown
            names.any { it in PLAY_INSTALLERS } -> InstallChannel.Play
            names.any { it in STORE_INSTALLERS } -> InstallChannel.OtherStore
            else -> InstallChannel.Sideload
        }
    }.getOrDefault(InstallChannel.Unknown)

    /**
     * What [updateApp] found. Three-way since 2026-10-28: it returned `File?`, so "the check failed"
     * and "no update" were both null, and ExtensionsViewModel.update could not reset the 24h throttle
     * for a failed APP check - only extension failures reached `anyFailed`. A GitHub failure on the app
     * repo therefore cost a day of not checking.
     * [Failed] has ALREADY been reported (throwFlow) by updateApp; the caller only decides the throttle.
     * A cancellation is never a [Failed] - it is rethrown, see getGithubUpdateUrl.
     */
    sealed interface AppUpdateCheck {
        /**
         * [updateApp]'s answer when a release exists (2026-10-30). The automatic pass no longer installs:
         * it offers the release in AppUpdateDialogFragment and waits for Update. Only [installAppUpdate]
         * returns [Ready] now.
         */
        data class Found(val available: AppLookup.Available) : AppUpdateCheck
        data class Ready(val apk: File) : AppUpdateCheck
        /** No update, a store install, a local build, or the install permission declined. */
        data object None : AppUpdateCheck
        data class Failed(val error: Throwable) : AppUpdateCheck
    }

    /** What [lookUpAppUpdate] found. Failure is a throw, never a value here. */
    sealed interface AppLookup {
        /** A store or Unknown install, or a local build: this copy has no self-update channel. */
        data object NotApplicable : AppLookup
        data object UpToDate : AppLookup
        /**
         * [version] is the release tag (or "nightly run <id>"), shown on Settings' Update row. [notes] is
         * the release's raw Markdown "body" (null for nightly, or a release without one); shown through
         * [releaseNotesText]. Serializable because it is persisted as [KEY_APP_UPDATE_KNOWN].
         */
        @Serializable
        data class Available(val version: String, val url: String, val notes: String? = null) : AppLookup
    }

    /**
     * getGithubUpdateUrl's answer: the release TAG as well as the asset url, so Settings can name the
     * version it offers. Extension and add-extension callers read [url] only (getUpdateFileUrl).
     */
    data class GithubUpdate(val version: String, val url: String, val notes: String? = null)

    /** Epoch ms of the last app check GitHub ANSWERED, automatic or manual. See [lookUpAppUpdate]. */
    const val KEY_LAST_APP_UPDATE_CHECK = "last_app_update_check"

    // ⚠️ THE OFFERED RELEASE IS HELD STATE, NOT A MESSAGE (2026-10-30). messageFlow drops what is emitted
    // while MainActivity is stopped (see the residual-risk note in installAppUpdate), so the "Update
    // available" dialog is shown from these two keys when the Activity resumes, which is also what lets it
    // reappear on the next app open when the 24h throttle skips the check.
    //   KEY_APP_UPDATE_KNOWN     the newest release lookUpAppUpdate found, as Available JSON. Written on
    //                            Available, removed on UpToDate, dropped once the running build IS that tag.
    //   KEY_APP_UPDATE_ANSWERED  the tag the user answered: Later at once, Update only once the download
    //                            starts (installAppUpdate's onInstallStart). The AUTOMATIC pass does not
    //                            offer an answered tag again; a forced check does. A different tag is a new
    //                            question - string inequality, the same convention as getGithubUpdateUrl.
    //                            [CORRECTED 2026-12-19] Update answers once the download has finished
    //                            (installAppNow, on Ready); onInstallStart is gone. A download that failed
    //                            partway had answered the tag, so it was never offered again automatically.
    // SharedPreferences, like KEY_LAST_APP_UPDATE_CHECK, not saveToCache (the folder trap).
    const val KEY_APP_UPDATE_KNOWN = "app_update_known"
    const val KEY_APP_UPDATE_ANSWERED = "app_update_answered"

    /** The release waiting for an answer, or null. Store/Unknown installs never have one. */
    fun knownAppUpdate(app: App): AppLookup.Available? {
        if (app.isStoreInstall()) return null
        val known = app.settings.getString(KEY_APP_UPDATE_KNOWN, null)
            ?.toData<AppLookup.Available>()?.getOrNull() ?: return null
        if (known.version == appVersion().substringBefore('_')) {
            app.settings.edit { remove(KEY_APP_UPDATE_KNOWN) }
            return null
        }
        return known
    }

    fun answeredAppUpdate(app: App): String? = app.settings.getString(KEY_APP_UPDATE_ANSWERED, null)

    fun answerAppUpdate(app: App, version: String) {
        app.settings.edit { putString(KEY_APP_UPDATE_ANSWERED, version) }
    }

    // ⚠️ AN IGNORED DIALOG IS "NOT NOW" (2026-11-01). Back or an outside tap answers nothing, so the same tag
    // may be offered again automatically - but at most once per APP_UPDATE_REOFFER_MS, at the next daily
    // check, never on every foreground. Persisted, not per-process, so it holds across a process that lives
    // for days AND across a cold start. Keyed on the tag: a newer release is never blocked by it.
    // 23h, not 24h: the dialog is shown a moment AFTER the check that found it, so a full 24h would still
    // be running at the next daily check and push the re-offer to the day after.
    private const val KEY_APP_UPDATE_PROMPTED = "app_update_prompted"
    private const val KEY_APP_UPDATE_PROMPTED_AT = "app_update_prompted_at"
    private const val APP_UPDATE_REOFFER_MS = 23 * 60 * 60 * 1000L

    fun promptedRecently(app: App, version: String): Boolean =
        app.settings.getString(KEY_APP_UPDATE_PROMPTED, null) == version &&
            System.currentTimeMillis() - app.settings.getLong(KEY_APP_UPDATE_PROMPTED_AT, 0L) <
            APP_UPDATE_REOFFER_MS

    fun markAppUpdatePrompted(app: App, version: String) {
        app.settings.edit {
            putString(KEY_APP_UPDATE_PROMPTED, version)
            putLong(KEY_APP_UPDATE_PROMPTED_AT, System.currentTimeMillis())
        }
    }

    // True once installAppUpdate has started in this process. The two answer stages below are written only
    // while it is false, so they never overwrite an install's furthest stage (see CrashKeys.onAppUpdateStage).
    @Volatile
    private var installAttempted = false

    /** app_update_stage "awaiting_answer": a release was found and is being offered. */
    fun markAppUpdateAwaitingAnswer() {
        if (!installAttempted) CrashKeys.onAppUpdateStage("awaiting_answer")
    }

    /** app_update_stage "skipped": the user picked Later. */
    fun markAppUpdateSkipped() {
        if (!installAttempted) CrashKeys.onAppUpdateStage("skipped")
    }

    /**
     * The release notes as plain text. There is no Markdown renderer in the app (2026-10-30), so this
     * strips our release-note Markdown - headings, bullets, emphasis, inline code, links, images, HTML
     * comments, rules - to readable text. Blank when there are no notes; the dialog shows
     * no_release_notes then.
     */
    fun releaseNotesText(markdown: String?): String {
        if (markdown.isNullOrBlank()) return ""
        val text = markdown.replace("\r\n", "\n")
            .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
            .lines().joinToString("\n") { raw ->
                var l = raw.trimEnd()
                if (l.matches(Regex("^\\s*([-*_])\\s*(\\1\\s*){2,}$"))) return@joinToString ""
                l = l.replace(Regex("^\\s{0,3}#{1,6}\\s+"), "")
                l = l.replace(Regex("^(\\s*)[-*+]\\s+"), "\$1• ")
                l = l.replace(Regex("!\\[[^\\]]*\\]\\([^)]*\\)"), "")
                l = l.replace(Regex("\\[([^\\]]+)\\]\\([^)]*\\)"), "\$1")
                l = l.replace(Regex("(\\*\\*|__)(.+?)\\1"), "\$2")
                l = l.replace(Regex("(?<![\\w*])\\*(?!\\s)([^*\\n]+?)(?<!\\s)\\*(?![\\w*])"), "\$1")
                l = l.replace(Regex("(?<![\\w_])_(?!\\s)([^_\\n]+?)(?<!\\s)_(?![\\w_])"), "\$1")
                l.replace("`", "")
            }
        return text.replace(Regex("\n{3,}"), "\n\n").trim()
    }

    @Suppress("KotlinConstantConditions")
    // [announce] (2026-11-01): false for the AUTOMATIC pass, whose failed lookup goes to silentThrowFlow -
    // Crashlytics, no snackbar (the August "automatic pass is silent" decision, which the extension lookups already
    // followed). A forced pass keeps the snackbar. Settings' Check now does not come through here.
    suspend fun updateApp(app: App, announce: Boolean = true): AppUpdateCheck {
        // Install-source gate. This is the ONLY thing standing between a Play user and a sideloaded
        // APK, and it must run before any network work. It sits ALONGSIDE the build-type check
        // below, it does not replace it: they answer different questions. Build type answers "is
        // this a channel that publishes releases at all" (debug/release have no tag scheme or
        // assets); install source answers "did this copy come from a store". A stable build can be
        // distributed both ways, which is exactly why the build type cannot decide this.
        // Scoped to the APP update only — updateApp has no extension callers, so extension updates
        // (including for Play users, which is intended) are untouched.
        if (app.isStoreInstall()) return AppUpdateCheck.None
        // Gate PASSED — record it. Placed here, after the isStoreInstall() return and before the
        // build-type branch below, so the key means "the gate let us proceed" rather than "we checked".
        // That is the reading that makes the requirement verifiable: install_source = com.android.vending
        // together with app_update_attempted = true is a violation, and nothing else can set this key
        // (updateApp has no extension callers). It can be true while no network call follows — a debug
        // build returns null at the `else` branch — which is correct for this question. (Before the
        // "release" arm was added on 2026-09-05 this sentence also said "or plain release build"; release
        // now has its own arm and does reach the network.)
        CrashKeys.onAppUpdateGatePassed()
        val found = runCatching { lookUpAppUpdate(app) }.getOrElse {
            if (it is CancellationException) throw it
            // REPORT, then return Failed - already reported, so the caller only decides the throttle
            // (see AppUpdateCheck). Until 2026-10-28 this returned null, the same value as "no update".
            // Until the emit below, the app-update CHECK was the only network path in the app that could fail with no
            // signal anywhere: no snackbar, no Crashlytics non-fatal, and the caller silently falls
            // through to the extension branch. A user could sit on a months-stale build indefinitely
            // and it was invisible to them AND to us — so an absence of app-update failures in
            // Crashlytics was never evidence they weren't happening; this path structurally could
            // not report one. Emitting to throwFlow also yields a snackbar, which matches what the
            // extension path already does on the same failure (ExtensionsViewModel.getExtensionUpdate),
            // and SnackBarHandler collapses the duplicate when both fail for one reason (e.g. offline).
            // [2026-12-09] Two exceptions, the user's decisions. A RATE LIMIT is never reported, as on the extension check
            // (ExtensionsViewModel.getExtensionUpdate): GitHub's unauthenticated per-address limit, which nothing can act on;
            // a check the user asked for still says so, as a plain message. On the AUTOMATIC pass a connection failure
            // (ErrorCategory.Network: refused, no route, DNS, timeout) is not reported either; "Check now" shows it
            // (ExtensionsViewModel.appUpdateFailureText). Our repo's HTTP errors (githubHttpError: 404, 403, others) are not
            // Network and still report on both paths.
            when {
                it.isGithubRateLimit() -> if (announce) app.messageFlow.emit(
                    Message(it.message ?: "GitHub rate limit reached, try again later")
                )
                announce -> app.throwFlow.emit(it)
                classify(it) == ErrorCategory.Network -> Unit
                else -> app.silentThrowFlow.emit(it)
            }
            return AppUpdateCheck.Failed(it)
        }
        val available = found as? AppLookup.Available ?: return AppUpdateCheck.None
        // ⚠️ LOOK, DO NOT INSTALL (2026-10-30). This used to call installAppUpdate straight away, so the
        // daily pass downloaded and launched the installer unasked. The caller now offers the release
        // (ExtensionsViewModel.offerAppUpdate) and installAppUpdate runs only from Update.
        return AppUpdateCheck.Found(available)
    }

    /**
     * The release lookup, moved out of [updateApp] (2026-10-28) so Settings -> App updates ->
     * "Check now" can ask GitHub WITHOUT downloading, installing or touching the shared 24h stamp.
     * Throws on failure and never reports - each caller decides that (updateApp: throwFlow; the
     * manual check: its own row, plus silentThrowFlow for the unclassified case). A cancellation is
     * rethrown by getGithubUpdateUrl / getGithubWorkflowId.
     * ⚠️ The install-source gate is repeated here, not only in updateApp, because the manual check
     * reaches this directly. CrashKeys.onAppUpdateGatePassed stays in updateApp: that key means "the
     * automatic path passed the gate", and a manual check must not set it.
     */
    @Suppress("KotlinConstantConditions")
    suspend fun lookUpAppUpdate(app: App): AppLookup {
        if (app.isStoreInstall()) return AppLookup.NotApplicable
        // (!) LOCALE-RESOLVED, AND THAT IS A HAZARD, NOT A DETAIL. This getString decides WHICH REPO the
        // app fetches its own updates from, and values-bn/strings.xml carries its own copy of
        // app_github_repo. The two are identical today (rschwertley/gladix, checked 2026-09-05), so
        // nothing is wrong right now — but a device in that locale reads the override, not values/, and a
        // divergence would silently point self-update at a different repo for those users only.
        // `translatable="false"` does NOT prevent this: it is a tooling hint that keeps a string out of
        // translation exports, and has no effect on resource resolution once an override exists in the
        // tree. Same shape as the self-update string finding. If this ever needs to be guaranteed
        // locale-invariant, it belongs in BuildConfig, not in resources.
        val githubRepo = app.context.getString(R.string.app_github_repo)
        val appType = BuildConfig.BUILD_TYPE
        val version = appVersion()

        val found = when (appType) {
            // THIS FORK'S SIDELOAD CHANNEL. `release` is the variant actually distributed outside
            // Play here (signed with the debug key so it upgrades in place over the historical debug
            // APKs — see app/build.gradle.kts). Before 2026-09-05 this `when` had no "release" arm, so
            // every sideloaded user fell to `else -> return null` and was NEVER told about a new
            // version: no update, no error, no snackbar, indistinguishable from "up to date".
            //
            // Same body as "stable" deliberately — both are "check this repo's GitHub releases" — but
            // kept as a separate arm rather than merged, because "stable" is UPSTREAM's channel and is
            // never built here (see the buildTypes note). Merging them would re-imply that stable is
            // one of ours.
            //
            // ⚠️ WHAT THE GITHUB RELEASE MUST LOOK LIKE, since getGithubUpdateUrl matches on it:
            //   TAG   must equal versionName.substringBefore('_'), i.e. "v3.1.NNNNN" zero-padded to 5
            //         digits (build.gradle.kts: version = "3.1." + gitCount.padStart(5,'0'),
            //         versionName = "v${'$'}version_${'$'}gitHash(${'$'}gitCount)"). A tag that differs in ANY
            //         way — no "v", unpadded count, a suffix — compares unequal and offers an update
            //         forever; a tag equal to the running version correctly offers nothing.
            //   ASSET must be a file ending ".apk". Assets are sorted so a name CONTAINING the device's
            //         Build.SUPPORTED_ABIS.first() (e.g. "arm64-v8a") wins; with a single universal
            //         APK the sort is a no-op and it is picked anyway.
            //   It reads /releases/LATEST, so the release must be published and not a draft or
            //         pre-release.
            "release" -> {
                val currentVersion = version.substringBefore('_')
                val updateUrl = "https://api.github.com/repos/$githubRepo/releases"
                getGithubUpdateUrl(currentVersion, updateUrl, client, app.context, needBody = true)
                    ?.let { AppLookup.Available(it.version, it.url, it.notes) } ?: AppLookup.UpToDate
            }

            // UPSTREAM'S CHANNEL, NOT BUILT HERE — kept so a stable build would still work if one were
            // ever produced. See the buildTypes note in app/build.gradle.kts.
            "stable" -> {
                val currentVersion = version.substringBefore('_')
                val updateUrl = "https://api.github.com/repos/$githubRepo/releases"
                getGithubUpdateUrl(currentVersion, updateUrl, client, app.context, needBody = true)
                    ?.let { AppLookup.Available(it.version, it.url, it.notes) } ?: AppLookup.UpToDate
            }

            "nightly" -> {
                val hash = version.substringBefore("(").substringAfter('_')
                getGithubWorkflowId(hash, githubRepo, client)?.let { id ->
                    AppLookup.Available(
                        "nightly run $id", "https://nightly.link/$githubRepo/actions/runs/$id/artifact.zip"
                    )
                } ?: AppLookup.UpToDate
            }

            // debug (local dev) and anything unrecognised. NOT "no channel publishes for you" — see
            // the "release" arm above; this is now genuinely only local builds.
            else -> return AppLookup.NotApplicable
        }
        // GitHub ANSWERED - this is what Settings shows as "Last checked". Deliberately not the shared
        // last_update_check, which records ATTEMPTS and is reset on failure or cancellation, and
        // SharedPreferences rather than saveToCache, which picks its folder from the value's class.
        app.settings.edit {
            putLong(KEY_LAST_APP_UPDATE_CHECK, System.currentTimeMillis())
            // Held state for the dialog and Settings' row - see KEY_APP_UPDATE_KNOWN.
            if (found is AppLookup.Available)
                putString(KEY_APP_UPDATE_KNOWN, found.toJson<AppLookup.Available>())
            else remove(KEY_APP_UPDATE_KNOWN)
        }
        return found
    }

    /**
     * From "offered" onwards, moved verbatim out of [updateApp] (2026-10-28) so Settings' "Update to
     * vX" runs the same permission prompt, download, stage keys and failure reporting as the
     * automatic path.
     * [CORRECTED 2026-10-30] The automatic path no longer calls this: updateApp returns Found and the
     * install runs only from Update (ExtensionsViewModel.installAppNow - the dialog or Settings). So the
     * "next check is 24h away" cost of a declined permission below no longer applies: the tag stays
     * unanswered (onInstallStart never ran) and the dialog returns on the next app open.
     * [CORRECTED 2026-12-19] onInstallStart is removed: the answer is now saved by installAppNow once this returns
     * Ready, so a failed download leaves the tag unanswered too. A declined permission still returns None first.
     */
    @Suppress("KotlinConstantConditions")
    suspend fun installAppUpdate(
        app: App,
        available: AppLookup.Available,
        ensureInstallPermission: suspend () -> Boolean,
    ): AppUpdateCheck {
        val messageFlow = app.messageFlow
        val appType = BuildConfig.BUILD_TYPE
        val url = available.url
        // An update EXISTS and its asset url resolved. Everything above this line is "we looked";
        // everything below is "we are updating". See CrashKeys.onAppUpdateStage for how to read the
        // furthest-stage-reached semantics.
        installAttempted = true
        CrashKeys.onAppUpdateStage("offered")

        // Ask for the install permission HERE — after we know an update exists, before we pull the
        // APK. Gating at the call site instead would prompt every user every 24h even when nothing
        // is available; gating after the download would spend ~40MB on a user who then declines.
        // The default no-op keeps this a pure addition for any caller that doesn't pass one.
        //
        // A DECLINE MUST NOT BE SILENT, and this is the only `None` return on the path that the user can
        // do something about. Everything else that returns None here is either correct (no update, a store
        // install) or already reported via throwFlow. This one meant: an update EXISTS, we resolved its
        // url, and we then stopped — with no message, no error, and no way to tell it apart from "you are
        // up to date". The next check is 24h away (ExtensionsViewModel saves last_update_check BEFORE
        // calling us), so a single mis-tap postponed the update for a day and said nothing.
        //
        // A MESSAGE, NOT A LOG LINE: "allow installing unknown apps" is a setting the user owns and can
        // fix in about ten seconds, which makes it worth their attention; a log line would only help us,
        // and we are not the ones who can act. It is deliberately NOT gated on the caller's `force` flag,
        // matching the "downloading update for X" emit below — the no-announcement rule covers checks that
        // found nothing, not work that actually started and then stopped.
        //
        // PLAIN Message, NO Action button, for two reasons: Message.Action's handler is a plain
        // `() -> Unit`, so it cannot call this suspend helper again to re-open the settings screen, and it
        // has no Activity to launch one from — updateApp holds `app` and a lambda, not a host. The text
        // therefore has to be self-contained about what to do.
        //
        // ⚠️ THIS MESSAGE MUST BE ABLE TO REPEAT — the user has to leave, grant the permission, come back
        // and check again, so one showing is not enough. It does repeat, and the reason is worth stating
        // because it is not obvious: emitting to app.messageFlow DIRECTLY bypasses SnackBarHandler.create,
        // which is the only thing that touches the deduped, activity-recreation-surviving `messages` queue.
        // MainActivity observes app.messageFlow itself, so a direct emit is shown and forgotten. Every
        // other update-path message works this way too (ExtensionsViewModel.message, "Downloading update
        // for X"), which is why those repeat on every check.
        //
        // ⚠️ SO DO NOT "TIDY" THIS INTO createSnack/SnackBarHandler.create. That would enrol it in the
        // dedupe (by text + action name) and it would then be suppressed for as long as an identical entry
        // sits in the queue — exactly wrong for a message whose whole purpose is to reappear on the next
        // check. Queue entries are dropped on dismissal, so the suppression is not permanent, but the
        // semantics are still wrong for this one.
        //
        // RESIDUAL RISK, ACCEPTED AND NOT FIXED HERE: app.messageFlow's only subscriber is a
        // lifecycle-gated observe() (ContextUtils.observe -> flowWithLifecycle, STARTED).
        // WHERE THAT SUBSCRIBER ACTUALLY IS, since the two obvious descriptions sound contradictory and are
        // not: there is ONE flow. SnackBarHandler holds `private val messageFlow = app.messageFlow` — an
        // ALIAS, not a second flow — and the collector is `observe(handler.messageFlow) { createSnackBar }`
        // inside `fun MainActivity.setupSnackBar(...)`. So the CODE lives in SnackBarHandler and the
        // LIFECYCLE OWNER is MainActivity; both readings describe the same collector. A direct emit like
        // this one reaches that collector normally — what it bypasses is create(), i.e. the dedupe and the
        // recreation-surviving `messages` queue, not the observer.
        // ⚠️ SO THE DROP RISK IS UNAFFECTED BY WHICH DESCRIPTION YOU USE: same observe, same STARTED gate.
        // What the bypass costs is different: no dedupe (intended — see above), no queueing behind a
        // showing snackbar, and no survival across activity recreation. Its 64-slot
        // DROP_OLDEST buffer stops an emit from suspending, but a buffer does not retain values for a
        // subscriber that is not there yet, so a message emitted while MainActivity is STOPPED is still
        // lost. That is a live concern for this particular message, because it is emitted immediately after
        // returning from the system settings screen, i.e. right at the moment our Activity is coming back
        // to STARTED. Making it survive that window needs a held-state mechanism (something the Activity
        // drains on start), not a bigger buffer and not a different emit shape.
        //
        // ⚠️ AND THE MITIGATION, SO THE RISK ABOVE IS NOT OVER-RATED: THE MESSAGE IS MOST RELIABLE EXACTLY
        // WHERE IT MATTERS MOST. The two paths fail in opposite directions.
        //   NORMAL PATH — the user was just on the system permission screen, so our Activity left and is
        //     returning: the drop risk is real here. But it is also the path where they need the snackbar
        //     LEAST, because they have just seen and dismissed the screen themselves and have the context.
        //   NO-HANDLER PATH — ACTION_MANAGE_UNKNOWN_APP_SOURCES has no handler, waitForResult throws, and
        //     ensureCanInstallPackages returns false HAVING SHOWN NOTHING. Our Activity never left, so the
        //     observer is still STARTED and the emit lands. That is the path where this message is the only
        //     thing the user will ever see — and it is the path where it works.
        // Read the two notes together: the drop is structural, and it is anti-correlated with need.
        //
        // ⚠⚠ THIRD INSTANCE OF ONE MECHANISM THIS SESSION — THIS IS THE ARGUMENT FOR THE HELD-STATE FIX,
        // AND IT BELONGS HERE SO IT IS NOT REDISCOVERED A FOURTH TIME. All three are a hot flow with NO
        // RETENTION and a subscriber that exists only while STARTED:
        //   1. queueFlow — a replay-0 emission dropped while the observer was stopped.
        //   2. awaitInstallation — a replay-0 future that then never completes.
        //   3. messageFlow — this one.
        // Each was diagnosed independently, each carries its own local note, and none is fixable by a
        // bigger buffer (buffers do not retain for an ABSENT subscriber) or a different emit shape.
        //
        // ⚠⚠ [CORRECTED 2026-09-12] THIS USED TO END "One mechanism, three sites, one fix."
        // THE MECHANISM IS SHARED; THE FIX IS NOT, AND (2) IS THE ODD ONE OUT. Sites 1 and 3 lose a
        // PRESENTATION - a queue row, a snackbar - to a subscriber that no longer exists, and the held-state
        // remedy fits them: accumulate ungated, render gated, drain on STARTED.
        // Site 2 loses a COMPLETION to a subscriber that IS STILL THERE. awaitInstallation runs in
        // viewModelScope, which survives the config change along with installedFlow; only the COLLECTOR
        // dies. So there is nothing to accumulate FOR - the awaiting coroutine never went away.
        // ⚠️ AND THE OBVIOUS FIX IS UNAVAILABLE RATHER THAN UNNECESSARY, WHICH IS THE PART WORTH
        // STATING: "just ungate the collector" cannot be done there, because installApp needs a
        // FragmentActivity to launch the installer intent. That is a real constraint of the Android
        // installer API, not an oversight, and it is why site 2 cannot follow sites 1 and 3 to app scope.
        // Site 2 was CLOSED 2026-09-12 on its own terms: its substantial case is already covered by the
        // onDestroy observer in configureExtensionsUpdater, and what remains is a millisecond race on a
        // path that has never executed. See the corrected note at awaitInstallation.
        // So: ONE MECHANISM, THREE SITES, TWO FIXES AND A CLOSURE.
        //
        // ⚠️ THE 2026-09-10 STAGE-KEY RENAME DOES NOT REDUCE THE CASE FOR THE HELD-STATE FIX. It removed a
        // false claim from the key; it changed nothing about delivery. The real fix is still the mechanism
        // named above — something the Activity DRAINS ON START rather than a flow that must be observed at
        // emit time — which would fix this message AND every other one emitted while backgrounded, and
        // would make instrumenting delivery unnecessary because delivery would stop being conditional.
        // Deliberately NOT instrumented instead: a key at SnackBarHandler.createSnackBar would measure a
        // mechanism already known to be unreliable rather than fixing it, and would need a message-identity
        // discriminator to be readable at all, on a path that has fired once.
        //
        // In the normal case the user has ALREADY seen the system "install unknown apps" screen by now —
        // ensureCanInstallPackages launches it and re-queries afterwards — so this reads as the follow-up
        // to something they just did rather than an unprompted demand. The exception is a device with no
        // handler for ACTION_MANAGE_UNKNOWN_APP_SOURCES: there the helper catches the failure and returns
        // false having shown NOTHING, and this message is the only thing the user ever sees. That case is
        // an argument for the message, not against it.
        if (!ensureInstallPermission()) {
            // ⚠️ NAMES WHAT IT OBSERVES, NOT AN OUTCOME. Was "permission_denied" until 2026-09-10; that
            // implied the user had been told, and this key cannot observe that — it is written HERE, before
            // the emit below, and that emit can be dropped (see the residual-risk note above). Renamed so
            // the key stops making a claim it cannot support. It DOES support: the update was offered,
            // downloaded, and the install was refused for want of permission.
            CrashKeys.onAppUpdateStage("install_permission_missing")
            messageFlow.emit(
                Message(
                    app.context.run {
                        getString(
                            R.string.install_permission_needed_for_update, getString(R.string.app_name)
                        )
                    }
                )
            )
            return AppUpdateCheck.None
        }

        messageFlow.emit(
            Message(
                app.context.run {
                    getString(R.string.downloading_update_for_x, getString(R.string.app_name))
                }
            )
        )
        return runCatching {
            val download = downloadUpdate(app.context, url, client).getOrThrow()
            // Transfer complete and length-checked. If this is the LAST stage a report shows, the failure
            // is between here and the installer — which for builds 1072-1078 was the unzip branch below
            // running on a plain release APK.
            CrashKeys.onAppUpdateStage("downloaded")
            // WHY THE UNZIP BRANCH EXISTS AT ALL: only "nightly" downloads a zip. Its url is
            // nightly.link/<repo>/actions/runs/<id>/artifact.zip, and nightly.link serves GitHub ACTIONS
            // ARTIFACTS, which the Actions API only ever exposes as a zip - the APK is an entry inside it.
            // Every other channel points at a GitHub RELEASE ASSET, which is the plain .apk that was
            // uploaded. So the zip is a property of one channel's artifact hosting, not of the app.
            //
            // (!) THE OLD FORM WAS `if (appType == "stable") download else unzipApk(download)` - AN
            // EXCLUSION LIST OF ONE. It asked "is this not stable" when the real question is "is this
            // nightly", so adding the "release" arm above on 2026-09-05 silently put this fork's ONLY
            // distributed variant on the unzip side. The symptom is not a crash and does not name the
            // cause: an APK is itself a zip, so ZipFile() opens it happily and unzipApk then fails looking
            // for a nested ".apk" entry, giving the user "No APK file found in the zip" on every single
            // update attempt, forever.
            //
            // In this form a future channel that serves a plain APK needs NO CHANGE HERE - it falls to
            // `download` by default, which is the safe side. Only a channel that genuinely ships a zip
            // has to be named.
            //
            // (!) OBSERVED IN THE FIELD, NOT ONLY REASONED. Confirmed on BUILD 1078, device DNP-NX9,
            // 2026-09-07 01:51:
            //     java.lang.Exception: No APK file found in the zip
            //         AppUpdater.unzipApk (AppUpdater.kt:335)
            //         AppUpdater.updateApp (AppUpdater.kt:180)
            // with app_update_attempted = true. So a real user WAS offered an update, the download
            // completed, and this branch ate it - the self-updater failed on the first genuine attempt it
            // ever made. Recorded because the change above was scoped while we believed nobody had reached
            // this code yet: it was originally argued from a source read alone, and the field event turns
            // "we reasoned this was broken" into "this was observed broken". Anyone weighing whether the
            // arm change was worth its risk should weigh it against a confirmed failure, not a predicted
            // one.
            val apk = if (appType == "nightly") unzipApk(download) else download
            // ⚠️ THE ONE putInt THAT MAKES A LATER SUCCESS ATTRIBUTABLE. Nothing the platform
            // exposes separates "our updater launched the install" from "the user tapped an APK in a
            // file manager" - both are performed by the system package installer. But WE know, here,
            // that we are about to hand this exact versionCode over; recordSelfUpdateOnLaunch reads it
            // back on the next launch. Written BEFORE installApp because a SUCCESSFUL install kills
            // this process and no line after it would run.
            runCatching {
                val archive = app.context.packageManager.getPackageArchiveInfo(apk.path, 0)
                if (archive != null) app.settings.edit {
                    putLong(KEY_PENDING_SELF_UPDATE, PackageInfoCompat.getLongVersionCode(archive))
                }
            }
            CrashKeys.onAppUpdateStage("ready")
            AppUpdateCheck.Ready(apk)
        }.getOrElse {
            if (it is CancellationException) throw it
            // Same reasoning as the check above, and this is the likelier half to fail: the APK
            // transfer is a long-lived stream, and a reset during BODY transfer happens after
            // newCall().await() has returned, so OkHttp's retryOnConnectionFailure cannot recover
            // it. Note the user has already been told "downloading update" by the emit above, so
            // staying silent here left them watching a download that never resolved.
            // [2026-12-19] A failure nobody can act on is shown, not reported (Crashlytics 01a3384a, 1198: an EOFException partway
            // through the download). The same rule as the Dec 9 lookup change in updateApp, and the Nov 29 extension download
            // change (ExtensionsViewModel.getExtensionUpdate): throwFlow also records a non-fatal (App.init's collector), so these
            // go to messageFlow as error_updating_x instead. See isUnactionableDownloadFailure for what counts.
            if (isUnactionableDownloadFailure(it)) messageFlow.emit(
                Message(app.context.run { getString(R.string.error_updating_x, getString(R.string.app_name)) })
            ) else app.throwFlow.emit(it)
            return AppUpdateCheck.Failed(it)
        }
    }

    /**
     * [2026-12-19] installAppUpdate's download failures that are not reported (the user's decision): the connection, or the
     * host's side. CapabilityProbeFailure.isPlainNetworkFailure is the existing check (classify's Network arm: DNS, refused, no
     * route, timeouts, a redirected TLS; plus a failed TLS handshake, OkHttp's call timeout, a dropped or reset socket). Added
     * here only: EOF (the stream ended early, 01a3384a), any TLS error mid-transfer, OkHttp's HTTP/2 stream reset and
     * connection shutdown, and an HTTP 5xx or rate limit (429, or 403 with X-RateLimit-Remaining 0, as githubHttpError).
     * Still reported: "Incomplete download" and "removed before install" (plain IOExceptions with our own message), other 4xx,
     * storage and file errors, anything unrecognised. Never `is IOException`: a full disk or a missing file is one too.
     */
    private fun isUnactionableDownloadFailure(t: Throwable): Boolean =
        CapabilityProbeFailure.isPlainNetworkFailure(t) ||
            generateSequence(t) { it.cause }.take(MAX_DOWNLOAD_CAUSE_DEPTH).any {
                it is EOFException || it is SSLException ||
                    it is StreamResetException || it is ConnectionShutdownException ||
                    (it is UpdateHttpException &&
                        (it.code in 500..599 || it.code == 429 || (it.code == 403 && it.rateLimitSpent)))
            }

    private const val MAX_DOWNLOAD_CAUSE_DEPTH = 8

    /** [2026-12-19] downloadUpdate's non-2xx answer, typed so isUnactionableDownloadFailure can read the code. */
    class UpdateHttpException(val code: Int, val rateLimitSpent: Boolean, message: String) : IOException(message)

    private val githubRegex = Regex("https://api\\.github\\.com/repos/([^/]*)/([^/]*)/")
    // Matches a github.com BROWSER url and captures user/repo from the first two path segments:
    // https://github.com/<user>/<repo> and any suffix (/, /releases, /releases/latest, /releases/tag/…),
    // with optional http/www. `[^/]+` stops at the next slash so trailing paths/slashes are ignored.
    private val githubBrowserRegex = Regex("^https?://(?:www\\.)?github\\.com/([^/]+)/([^/]+)")
    /**
     * GitHub refused us for the whole IP, not for one repo.
     *
     * ⚠⚠ ITS WHOLE PURPOSE IS TO BE RECOGNISABLE AT THE PASS LEVEL, because the right response
     * is to STOP, and "stop" is a decision only the caller looping over extensions can take.
     * Unauthenticated api.github.com allows 60 requests/hour/IP and one update pass spends 1 (the app
     * check) + 1 per installed extension with an updateUrl - across ALL extension types, not just
     * music. A user with eight extensions spends nine per pass.
     */
    class GithubRateLimitException(
        message: String, val resetEpochSec: Long?
    ) : Exception(message)

    /**
     * A 404 from the releases endpoint: the repo has no releases, or no longer exists.
     *
     * ⚠⚠ IT EXISTS TO BE EXCLUDED FROM `anyFailed`, NOT TO BE RENDERED DIFFERENTLY. The
     * message and every emit path are unchanged; the ONLY consumer is ExtensionsViewModel.updateExt,
     * which maps it to ExtUpdate.PermanentlyFailed so the 24h throttle is not zeroed. Before this,
     * a dead repo set anyFailed on every pass, the pass zeroed last_update_check, and the next
     * launch ran the whole update pass again - permanently. Same loop shape as the rate limit, from
     * the opposite cause: a failure that retrying can never fix.
     * ⚠️ 404 ONLY. 403 stays a plain Exception and therefore transient, deliberately: that
     * arm covers a refusal that CAN clear (secondary rate limiting, a temporarily private repo), and
     * treating it as permanent would stop retrying something that would have succeeded.
     */
    class GithubNoReleasesException(message: String) : Exception(message)

    /**
     * ⚠⚠ WALKS THE WHOLE CAUSE CHAIN, AND MUST. This exception is wrapped at least twice before
     * any caller sees it - getUpdateFileUrl's runIOCatching, then getExtensionUpdate's
     * `it.named(extension.name)` - so an `is` test against the throwable, or against its ROOT cause,
     * silently never matches. That exact pattern has produced three dead branches in this codebase
     * already; see the wrong-node type-check record. Do not "simplify" this to `this is ...` or to
     * `rootCause is ...`.
     */
    fun Throwable.isGithubRateLimit(): Boolean {
        var t: Throwable? = this
        while (t != null) {
            if (t is GithubRateLimitException) return true
            t = t.cause
        }
        return false
    }

    /**
     * ⚠⚠ WALKS THE CHAIN, AND UNLIKE THE RATE LIMIT IT HAS NO CHOICE. A rate limit is
     * RETHROWN UNWRAPPED by getGithubUpdateUrl's getOrElse, so a top-level check would nearly work
     * there; this one is always wrapped by that same getOrElse into
     * "Failed to fetch latest release for $user/$repo", and then again by getExtensionUpdate's
     * named(). A direct `is` test would never match - the third instance of the wrong-node type
     * check this project has recorded.
     */
    fun Throwable.isGithubNoReleases(): Boolean {
        var t: Throwable? = this
        while (t != null) {
            if (t is GithubNoReleasesException) return true
            t = t.cause
        }
        return false
    }

    /** The rate-limit reset, if GitHub told us one. Same chain-walk reasoning as above. */
    fun Throwable.githubRateLimitReset(): Long? {
        var t: Throwable? = this
        while (t != null) {
            if (t is GithubRateLimitException) return t.resetEpochSec
            t = t.cause
        }
        return null
    }

    // GitHub's error body. EVERY non-200 returns this shape - {"message": ..., "documentation_url":
    // ...} - and it is precisely what produced four months of MissingFieldException: it parses as an
    // object and has NONE of tag_name/created_at/assets, so kotlinx reports "required ... missing at
    // path: $" and the STATUS never appears anywhere in the report.
    @Serializable
    data class GithubErrorResponse(val message: String? = null)

    // ETag + the release it belongs to. A conditional request that 304s DOES NOT COUNT against the
    // rate limit, which is why this is the fix for the CAUSE rather than for the symptom: a repeat
    // pass over unchanged repos becomes nearly free instead of spending the quota again.
    @Serializable
    data class CachedRelease(val etag: String, val response: GithubReleaseResponse)

    // Explicit folder name, NOT the T::class.java.simpleName default - see the saveToCache folder
    // trap (an Int literal wrote to int/ while the reader looked in long/, silent in both
    // directions, and it broke last_update_check for months). Naming it here removes the class from
    // the path entirely, so a future rename of CachedRelease cannot orphan the cache.
    private const val GITHUB_RELEASE_CACHE = "github_release"

    /**
     * Turns a non-200 into an exception that says WHAT HAPPENED.
     *
     * ⚠️ THE 403 SPLIT IS NOT COSMETIC: a rate limit and a genuine refusal need OPPOSITE
     * responses (stop the pass and wait vs. this repo is not reachable), so they must not share a
     * branch. X-RateLimit-Remaining == "0" is what separates them; 429 is treated as a rate limit
     * outright.
     * The reset TIME comes from the X-RateLimit-Reset header, not from the message body - GitHub's
     * rate-limit text says "try again later" and never names a time, so the body alone cannot make
     * the advice concrete.
     */
    private fun githubHttpError(user: String, repo: String, response: Response): Exception {
        val body = runCatching { response.body.string() }.getOrNull().orEmpty()
        val apiMessage = runCatching { body.toData<GithubErrorResponse>().getOrThrow().message }
            .getOrNull()?.takeIf { it.isNotBlank() }
        val suffix = apiMessage?.let { ": $it" } ?: ""
        val remaining = response.header("X-RateLimit-Remaining")
        val resetSec = response.header("X-RateLimit-Reset")?.toLongOrNull()
        val rateLimited = response.code == 429 ||
            (response.code == 403 && remaining == "0")
        return when {
            rateLimited -> GithubRateLimitException(
                "GitHub rate limit reached" + (resetSec?.let {
                    " " + EM_DASH + " try again after " +
                        DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it * 1000))
                } ?: " " + EM_DASH + " try again later"),
                resetSec
            )

            response.code == 403 ->
                Exception("GitHub refused the request for $user/$repo (403)$suffix")

            // Typed, and the message is byte-identical to what it threw before - see
            // GithubNoReleasesException for why the type exists and why 403 above does not get one.
            response.code == 404 -> GithubNoReleasesException(
                "No releases found for $user/$repo " + EM_DASH +
                    " it may have no releases, or may no longer exist"
            )

            else -> Exception("GitHub returned HTTP ${response.code} for $user/$repo$suffix")
        }
    }

    private const val EM_DASH = "—"

    suspend fun getGithubUpdateUrl(
        currentVersion: String,
        updateUrl: String,
        client: OkHttpClient,
        // Enables ETag caching. Optional so AddViewModel's one-off add flow needs no change; every
        // looping caller SHOULD pass it, since the loop is what spends the quota.
        context: Context? = null,
        // OPT-IN, for the app lookup only (it shows the release notes): a cached release with no "body" -
        // cached before 2026-10-30, when the field was added - is not revalidated with If-None-Match, so
        // GitHub answers 200 with the body instead of a bodyless 304. One full request per repo, once.
        // Extension and add-extension callers leave it false and are unchanged.
        needBody: Boolean = false,
    ) = run {
        // Every message below names the repo. This function has TWO callers — updateApp (the APP
        // update, repo = app_github_repo) and getUpdateFileUrl (the EXTENSION update, repo = that
        // extension's) — and their failures were previously worded identically, so a user-facing
        // report could not be attributed to either path. The repo is a plain string, so it survives
        // R8 obfuscation and shows up in the in-app trace view where class names do not.
        // Diagnostics only: no control flow or exception type changes.
        val (user, repo) = githubRegex.find(updateUrl)?.destructured
            ?: throw Exception("Invalid Github URL: $updateUrl")
        val url = "https://api.github.com/repos/$user/$repo/releases/latest"
        // ⚠⚠ THE STATUS IS CHECKED BEFORE THE BODY IS DESERIALISED. IT WAS NOT, FOR FOUR
        // MONTHS, AND THAT IS THE WHOLE BUG: the old body read `it.body.string().toData<...>()`
        // unconditionally, so 403 rate-limit, 403 refusal, 404 no-releases, 404 repo-gone, 401 and
        // every 5xx collapsed into ONE MissingFieldException naming three absent fields. The error
        // was muted in May and rose to 8 events on build 1106 alone; three unrelated repos failed
        // identically within one second, which is what proved the REQUESTS were failing rather than
        // the repos having lost their releases.
        val cacheKey = "$user/$repo"
        val cached = context?.getFromCache<CachedRelease>(cacheKey, GITHUB_RELEASE_CACHE, true)
            ?.takeUnless { needBody && it.response.body == null }
        val request = Request.Builder().url(url)
            .apply { cached?.let { header("If-None-Match", it.etag) } }
            .build()
        val res = runCatching {
            client.newCall(request).await().use { response ->
                when {
                    // 304 carries NO BODY - the cached copy is the answer, and this request cost
                    // nothing against the hourly limit.
                    response.code == 304 -> cached?.response ?: throw Exception(
                        "GitHub returned 304 for $user/$repo with no cached release"
                    )

                    response.isSuccessful -> response.body.string()
                        .toData<GithubReleaseResponse>().getOrThrow()
                        .also { parsed ->
                            response.header("ETag")?.let { tag ->
                                context?.saveToCache(
                                    cacheKey, CachedRelease(tag, parsed), GITHUB_RELEASE_CACHE, true
                                )
                            }
                        }

                    else -> throw githubHttpError(user, repo, response)
                }
            }
        }.getOrElse {
            // ⚠⚠ CANCELLATION FIRST, UNWRAPPED, NEVER REPORTED. Until 2026-10-28 it fell to the wrap
            // below: Crashlytics, build 1136 (GitHub install) - "Failed to fetch latest release for
            // rschwertley/gladix" caused by JobCancellationException, the Activity destroyed ~1 s after
            // launch, which cleared viewModelScope mid-request. Wrapped, it slipped past updateApp's own
            // `is CancellationException` guard, was emitted to throwFlow (a buffered emit does not
            // suspend, so a cancelled coroutine still reports), and the pass carried on cancelled.
            if (it is CancellationException) throw it
            // ⚠️ A RATE LIMIT IS RETHROWN UNWRAPPED, DELIBERATELY. The wrapper below exists to
            // attribute a failure to a REPO, and a rate limit is not about the repo - it is about the
            // IP, and the next repo would fail identically. Wrapping it would also make the
            // pass-level test depend on the chain walk surviving one more layer than necessary.
            if (it is GithubRateLimitException) throw it
            throw UpdateLookupException("Failed to fetch latest release for $user/$repo", it)
        }
        // ⚠️ STRING INEQUALITY, AND IT MUST STAY THAT WAY — THIS FUNCTION IS SHARED BY THREE CALLERS WITH
        // THREE DIFFERENT NOTIONS OF "version". Verified 2026-09-05:
        //   updateApp (APP update)            -> currentVersion = versionName.substringBefore('_'),
        //                                        i.e. "v3.1.NNNNN", our 5-digit zero-padded gitCount.
        //   ExtensionsViewModel:282 (EXT)     -> the installed extension's own version string.
        //   AddViewModel:116 (ADD EXTENSION)  -> "" — a SENTINEL meaning "no current version, take
        //                                        whatever is latest". With "", any non-empty tag compares
        //                                        unequal, which is exactly the intent.
        //
        // ⚠️ THE TRAP: a "parse the number and require strictly greater" rule looks like an obvious
        // improvement here and CANNOT go in this function. Extension tags are authored by third parties in
        // arbitrary shapes ("1.2.3", "v0.9-beta", a date) — none of them parse as our scheme, so a numeric
        // rule would refuse every extension update. And it would turn AddViewModel's "" sentinel from
        // "take latest" into "never offer anything", breaking the add-extension flow outright. If a numeric
        // constraint is ever wanted for the APP path, it belongs behind an OPT-IN parameter defaulting to
        // "no constraint", never as a change to this comparison.
        //
        // Considered and deliberately NOT done (2026-09-05): `!=` also offers a LOWER tag, i.e. a
        // downgrade. Left alone because the OS refuses a lower versionCode at install time, so the live
        // cost is one spurious prompt and a failed install — the same cost as the mis-tag case below, and
        // not worth constraining a shared function for.
        //
        // NOTE this compares the TAG against the RUNNING BUILD, never against the asset. A release whose
        // tag disagrees with its own APK's versionName is offered, installs as a permitted same-code
        // reinstall, and is then offered again on every check — a loop that no client-side rule here can
        // detect, ending only when a later release whose tag matches its binary supersedes it.
        // ⚠️ NOTHING CHECKS THAT THEY AGREE — not here, not at build time, not at upload. The only thing
        // working against it is that the APK filename now carries its own build number and variant
        // (`base { archivesName }` in app/build.gradle.kts), so tagging a release is COPYING a number off
        // the filename rather than recalling it. Whether the tag and the filename actually match is still
        // an unchecked manual step.
        if (res.tagName != currentVersion) {
            GithubUpdate(
                res.tagName,
                res.assets.sortedByDescending {
                    it.name.contains(Build.SUPPORTED_ABIS.first())
                }.firstOrNull {
                    it.name.endsWith("apk")
                }?.browserDownloadUrl ?: throw Exception("No EApk assets found for $user/$repo"),
                res.body
            )
        } else {
            null
        }
    }

    private suspend fun getGithubWorkflowId(
        hash: String,
        githubRepo: String,
        client: OkHttpClient
    ) = runCatching {
        val url =
            "https://api.github.com/repos/$githubRepo/actions/workflows/nightly.yml/runs?per_page=1&conclusion=success"
        val request = Request.Builder().url(url).build()
        client.newCall(request).await().body.string().toData<GithubRunsResponse>().getOrThrow()
            .workflowRuns.firstOrNull { it.sha.take(7) != hash }?.id
    }.getOrElse {
        // Same as getGithubUpdateUrl: a cancellation is not a failure to fetch.
        if (it is CancellationException) throw it
        throw UpdateLookupException("Failed to fetch workflow ID", it)
    }

    @Serializable
    data class GithubReleaseResponse(
        @SerialName("tag_name")
        val tagName: String,
        @SerialName("created_at")
        val createdAt: String,
        val assets: List<Asset>,
        // The release notes (Markdown). Defaulted so CachedRelease entries written before it existed still
        // decode; see getGithubUpdateUrl's needBody.
        val body: String? = null,
    ) {
        @Serializable
        data class Asset(
            val name: String,
            @SerialName("browser_download_url")
            val browserDownloadUrl: String
        )
    }

    @Serializable
    data class GithubRunsResponse(
        @SerialName("workflow_runs")
        val workflowRuns: List<Run>
    ) {
        @Serializable
        data class Run(
            val id: Long,
            @SerialName("head_sha")
            val sha: String,
        )
    }

    suspend fun downloadUpdate(
        context: Context,
        url: String,
        client: OkHttpClient
    ) = runIOCatching(android.net.Uri.parse(url).host) {
        val request = Request.Builder().url(url).build()
        val response = client.newCall(request).await()
        // ⚠⚠ STATUS BEFORE BODY, AND THIS FUNCTION DID NOT CHECK IT. The Sep 14-23 fix
        // added status handling to the METADATA path only (the `response.isSuccessful` arm in
        // getGithubRelease, alongside its 304 and rate-limit arms); the ASSET download still read
        // whatever came back. A 404/403/503 body was therefore written into a .apk and failed much
        // later, at unzipApk or in the installer, as something unrelated to the real cause.
        // ⚠️ NOT THE CAUSE OF Crashlytics 1122 - recorded so the two are not conflated. A
        // GitHub error body is small JSON, so `expected` would have been ~100 and matched the bytes
        // written; it cannot produce "got 0 of 9804420". That was our own temp-dir wipe - see
        // ContextUtils.cleanupTempApks. This arm closes a DIFFERENT, still-open hole.
        if (!response.isSuccessful) {
            response.close()
            // [2026-12-19] Typed, message unchanged, so installAppUpdate can tell a 5xx or rate limit from another 4xx.
            throw UpdateHttpException(
                response.code, response.header("X-RateLimit-Remaining") == "0",
                "Update download failed: HTTP ${response.code} for $url"
            )
        }
        val expected = response.body.contentLength()
        val file = context.getTempFile()
        // ⚠⚠ COUNT WHAT copyTo TRANSFERRED; DO NOT STAT THE FILE AGAIN. This was
        // `val actual = file.length()` AFTER the copy, and that is a fresh stat() of the PATH - so
        // anything that unlinked the file mid-download reported 0 bytes transferred when in fact the
        // whole body had arrived (File.length() returns 0 for a missing file rather than throwing).
        // copyTo's return value is the real transferred count and cannot be affected by the path
        // disappearing underneath it.
        // ⚠️ THIS CHANGE IS ONLY SAFE ALONGSIDE THE AGE GATE IN cleanupTempApks, and that
        // ordering is the point: on its own, an honest count makes the length check PASS on a file
        // that no longer exists, and the failure just moves to the installer in a less readable
        // form. The existence check below is the belt for the one unlinker we cannot stop - Android
        // reclaiming cacheDir under storage pressure.
        val actual = response.body.byteStream()
            .use { input -> file.outputStream().use { output -> input.copyTo(output) } }
        // Length check. Note OkHttp already throws on a short FIXED-LENGTH body, so this is not the
        // primary guard and will rarely fire — its value is that when it does, the failure is a
        // readable "incomplete download" instead of an opaque installer parse error, and the
        // truncated file is removed rather than left for the next cleanupTempApks pass. -1 means a
        // chunked/compressed response with no declared length: nothing to compare, accept as before.
        if (expected >= 0 && actual != expected) {
            file.delete()
            throw IOException("Incomplete download: got $actual of $expected bytes")
        }
        // The bytes arrived, but the path may not still be there. A DISTINCT message from the one
        // above on purpose: "incomplete" means the transfer fell short; this means the transfer
        // succeeded and something removed the file before the installer could read it. Conflating
        // the two is what sent a 2026-10 investigation looking for a network fault.
        if (!file.exists()) throw IOException("Downloaded file was removed before install")
        file
    }

    private fun unzipApk(file: File): File {
        val zipFile = ZipFile(file)
        val apkFile = File.createTempFile("temp", ".apk", file.parentFile!!)
        zipFile.use { zip ->
            val apkEntry = zip.entries().asSequence().firstOrNull {
                !it.isDirectory && it.name.endsWith(".apk")
            } ?: throw Exception("No APK file found in the zip")
            zip.getInputStream(apkEntry).use { input ->
                apkFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }
        return apkFile
    }

    suspend fun getUpdateFileUrl(
        currentVersion: String,
        updateUrl: String,
        client: OkHttpClient,
        // Passed through purely to enable the ETag cache; see getGithubUpdateUrl.
        context: Context? = null,
    ) = runIOCatching {
        if (updateUrl.isEmpty()) return@runIOCatching null
        // Accept the api.github.com/repos/ form directly; normalize a github.com BROWSER url
        // (github.com/<user>/<repo>[/releases…]) to the api form getGithubUpdateUrl expects.
        val apiUrl = when {
            updateUrl.startsWith("https://api.github.com/repos/") -> updateUrl
            else -> githubBrowserRegex.find(updateUrl)?.destructured?.let { (user, repo) ->
                "https://api.github.com/repos/$user/${repo.removeSuffix(".git")}/releases"
            }
        }
        // Non-empty but not a recognizable GitHub url (GitLab, self-hosted, direct-APK host, …):
        // return null quietly instead of throwing. getExtensionUpdate/AddViewModel treat null as
        // "nothing to download" (silent on auto-checks; a benign "no update available" only when
        // user-triggered), so an unsupported-host extension no longer emits a recurring "error
        // updating extension" via throwFlow.emit on every silent auto-check.
        apiUrl?.let { getGithubUpdateUrl(currentVersion, it, client, context)?.url }
    }

    private suspend fun <T> runIOCatching(
        host: String? = null,
        block: suspend () -> T
    ) = withContext(Dispatchers.IO) {
        // ⚠⚠ A CANCELLATION IS RETHROWN, NOT WRAPPED (2026-10-28). It used to become
        // Result.failure(UpdateException(it)) like any other failure, and callers were safe only by
        // accident: withContext's dispatch back to Main has a prompt cancellation guarantee that DISCARDS
        // a cancelled caller's result and throws instead (kotlinx-coroutines 1.11.0
        // Builders.common.kt:452-455, slow path :501-503). A caller already on IO takes the undispatched
        // path (:487-498), gets the wrapped failure back, and reports a cancellation as an error.
        // fold, not an inner rethrow: an outer runCatching would catch the rethrow again.
        runCatching { block() }.fold(
            onSuccess = { Result.success(it) },
            onFailure = {
                if (it is CancellationException) throw it
                Result.failure(UpdateException(it, host = host))
            }
        )
    }

    /**
     * [2026-12-23] A failed release lookup, typed so App's isUpdateNetworkFailure can recognise the app's own check: updateApp and
     * the manual check emit it without the UpdateException that runIOCatching adds for extensions. It was a plain Exception; the
     * messages are the same, and nothing on screen reads the type.
     */
    class UpdateLookupException(message: String, cause: Throwable) : Exception(message, cause) {
        // Both lookups (getGithubUpdateUrl, getGithubWorkflowId) ask this host and no other.
        val host get() = "api.github.com"
    }

    class UpdateException(
        override val cause: Throwable,
        // WHAT was being updated: an extension name, or null for the app itself. runIOCatching has no
        // identity to supply, so it leaves this null and the caller re-tags (see
        // ExtensionsViewModel.named). Without it every update failure rendered as a bare
        // "Error while updating", which made an extension failure indistinguishable from an app one
        // in a user report — the ambiguity that cost a full round of investigation on 2026-08-17.
        val name: String? = null,
        // [2026-12-23] The download's host, for CrashKeys.onUpdateNetFailure. Null on a lookup: UpdateLookupException has it.
        val host: String? = null
    ) : Exception(cause) {
        override val message: String
            get() = "Update failed${name?.let { " for $it" } ?: ""}: ${cause.message}"
    }
}