package dev.brahmkshatriya.echo.utils

import android.content.Context
import androidx.core.content.edit
import com.google.firebase.crashlytics.FirebaseCrashlytics
import dev.brahmkshatriya.echo.BuildConfig
import dev.brahmkshatriya.echo.di.App
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.launch

class HealthMonitor(private val app: App) {

    enum class Scope { PERSISTENT, MEMORY_ONLY }

    /**
     * Base for every HealthMonitor report.
     *
     * Fields are `val`s, not merely interpolated into [message]: the message is a human-readable
     * rendering, and string-parsing it back was previously the ONLY way to recover this data — which
     * breaks silently the first time somebody reformats a message.
     *
     * [extensionId] is the extension the report is ABOUT. report() writes it straight into the
     * `throwing_extension_id` crash key, so attribution comes from the report itself rather than from
     * whatever the last throwFlow-routed error happened to leave on the Crashlytics singleton. null
     * where a report genuinely has no extension (the restore-time integrity checks).
     *
     * [CORRECTED 2026-10-10] THE FIRST PARAGRAPH WAS FALSE IN EVERY RELEASE BUILD UP TO AND
     * INCLUDING 1119, AND IS TRUE AGAIN FROM THE NEXT ONE. The claim: these are `val`s rather
     * than merely values interpolated into [message], so the data can be recovered without
     * string-parsing a message somebody may have reformatted. What actually shipped: nothing
     * in-app READS them, so R8 stripped all three ConsecutiveSkipException fields and their
     * getters - the 1119 release usage.txt lists skipCount, lastExtensionId, lastCauses and
     * getSkipCount/getLastExtensionId/getLastCauses as removed - leaving the interpolated message
     * as the only surviving copy, i.e. exactly the situation the paragraph says it prevents. And
     * it was worse than cosmetic: the stripping is what left the five family subclasses
     * structurally identical and therefore MERGEABLE, which is the correction on report()'s trim
     * below. proguard-rules.pro rule 5 keeps the members as of the same day, restoring the claim.
     * Left standing rather than rewritten: the design was right, and it was only ever wrong about
     * what the shrinker left of it.
     */
    sealed class HealthException(message: String, val extensionId: String?) : Exception(message) {
        /** [2026-12-24] The half of [report]'s cooldown signature that comes from the text. Only [ServerOutageException] differs. */
        open val signatureText: String? get() = message
    }

    /**
     * Split into concrete families ON PURPOSE — do not collapse it back.
     *
     * Crashlytics groups a non-fatal on the exception CLASS plus the top stack frames, and this had
     * exactly one construction site (PlayerEventListener.reportAndResetConsecutiveSkips), so every trip
     * produced an identical class and byte-identical frames. A 403 storm from one extension and a
     * buffering stall from another landed in ONE issue, and there was no way to mute the expected family
     * without also hiding the one being watched for. The differing MESSAGE does not help: it is the issue
     * subtitle, and subtitles are not part of the grouping key. Neither is a custom key — keys are
     * per-event metadata, while mute/close act on the issue.
     *
     * ⚠️ NAMES ARE DELIBERATELY FLAT, NOT NESTED. `report()` derives both the Crashlytics issue identity
     * and the `health_report_type` key from `javaClass.simpleName`, and for a nested class that returns
     * ONLY the inner name — declaring these as `ConsecutiveSkipException.Stall` would title the issue
     * "Stall" with no context. Keep any future family a sibling with a fully-qualifying name.
     *
     * The family comes from PlayerEventListener's `recentSkipFamily`, computed per skip from the cause
     * and PlaybackException in hand, NOT from string-matching [lastCauses] — see the note on this file's
     * [HealthException] about why parsing the message back is the thing these `val`s exist to prevent.
     *
     * The MESSAGE FORMAT IS UNCHANGED, and must stay that way: [lastCauses] carries the probe fields, and
     * `report()`'s dedupe signature is simpleName + message. The two families already produced different
     * messages (a stall run reads `StuckBuffering loaded=… …`, an error run reads `CODE ext:… Class …`),
     * so prefixing a different class name changes the signature STRING without changing the PARTITIONING —
     * the 10-minute cooldown was already per-family and still is. Scope is MEMORY_ONLY, so the only cost of
     * the renamed signatures is that the first trip after an update reports instead of being suppressed,
     * once. (A PERSISTENT report renamed this way would instead strand dead keys in the prefs forever and
     * restart every cooldown — relevant if ResumptionUtils' or StreamableLoader's reports are ever split.)
     *
     * NOT split on extension-attributability. That sounds like the natural axis and is the wrong one: the
     * `ext:` field in a cause comes from an AppException in the chain, and an HTTP 403 on a STREAM URL is a
     * Media3 `InvalidResponseCodeException` from the datasource carrying no AppException — so an
     * extension-attributable split would not separate a 403 storm from a stall at all. The error family
     * was subdivided on 2026-09-03 — on Media3 error codes and types we own, for the reason below.
     * [DECIDED 2026-12-11] One narrow split on attribution, inside the residual only. The August reason, as recorded: an
     * unknown cause goes to the residual because misfiling it into a muted family is invisible, the worst direction to
     * fail. We now accept that risk only for failures PROVEN to be thrown by a third-party extension's own code (the
     * first AppException names a non-built-in extension AND the deepest cause's top frame was defined by that
     * extension's loader), which go to [ConsecutiveSkipThirdPartyException]. Every typed family is tested first, so the
     * paragraph above still holds for them, and the residual now holds only our own code and the built-ins. Trigger:
     * Spotify's "PlayPlay request failed: HTTP 403" reopening the residual on 1201.
     */
    sealed class ConsecutiveSkipException(
        val skipCount: Int, val lastExtensionId: String, val lastCauses: String
    ) : HealthException(
        "skipCount=$skipCount lastExtensionId=$lastExtensionId lastCauses=$lastCauses", lastExtensionId
    )

    /**
     * ⚠️ THE ERROR FAMILIES BELOW EXIST BECAUSE CRASHLYTICS MUTE IS PER-ISSUE. One class per DECISION,
     * never one per cause: if two families would always be triaged the same way they must be merged. The
     * six real causes seen so far collapse to three outcomes — watch the network ones (they neighbour the
     * buffering-stall investigation), watch our own guards, mute everything a third party refused.
     * [2026-12-09] Two more decisions, the user's, from the residual family's 1199 samples: WATCH Refused (Deezer's
     * gateway refusing every song, the closest thing to an outage this extension reports) and MUTE Device (the phone's
     * own decoder, audio output or DRM system, which nothing here can fix). The residual Error family is to be read.
     * [DECIDED 2026-12-11] MUTE ThirdParty (the user's decision): a third-party extension's own failure, proven by who
     * threw it, that no typed family matched. Nothing here can fix it; see the attribution note on ConsecutiveSkipException.
     *
     * ⚠️ CLASSIFIED FROM TYPES WE OWN OR THAT ANDROID OWNS — NEVER FROM A THIRD-PARTY CLASS NAME OR
     * MESSAGE STRING. We know the built-in extensions; we do not know the third-party universe, and a
     * rule keyed on "TrackUnavailableException" or on message text works until somebody installs an
     * extension nobody here has read. See PlayerEventListener.skipFamilyOf for what that leaves
     * classifiable and what deliberately falls to the residual bucket.
     * [2026-12-09] One message match, for Refused: a contract with our OWN in-repo Deezer extension, not a third party's
     * text (PlayerEventListener.DEEZER_GATEWAY_403_MESSAGE).
     */
    /** Every skip in the run came from the buffering watchdog — `recordSkip(null)`, no error object. */
    class ConsecutiveSkipStallException(
        skipCount: Int, lastExtensionId: String, lastCauses: String
    ) : ConsecutiveSkipException(skipCount, lastExtensionId, lastCauses)

    /**
     * A timeout or connection failure. WATCHED: this neighbours the buffering-stall park, and a run that
     * times out is the closest thing to it that carries a throwable.
     */
    class ConsecutiveSkipNetworkException(
        skipCount: Int, lastExtensionId: String, lastCauses: String
    ) : ConsecutiveSkipException(skipCount, lastExtensionId, lastCauses)

    /**
     * [2026-12-09] The phone itself failed: Media3's DRM_SYSTEM_ERROR, DECODER_* or AUDIO_TRACK_* codes. MUTABLE: a broken
     * codec service or DRM system on one device, not the source and not the network (1199: DECODER_INIT_FAILED "Error
     * 0x80000002" three songs in a row; a Spotify DRM_SYSTEM_ERROR). It used to be residual. The breaker still stops at 3.
     */
    class ConsecutiveSkipDeviceException(
        skipCount: Int, lastExtensionId: String, lastCauses: String
    ) : ConsecutiveSkipException(skipCount, lastExtensionId, lastCauses)

    /**
     * A third party refused, or the content or its extension is gone. MUTABLE: nothing here is
     * actionable from this side — a broken scraper, an expired token, a queue restored against an
     * extension the user has since uninstalled.
     */
    class ConsecutiveSkipUnavailableException(
        skipCount: Int, lastExtensionId: String, lastCauses: String
    ) : ConsecutiveSkipException(skipCount, lastExtensionId, lastCauses)

    /**
     * [2026-12-09] Deezer's gateway answered HTTP 403 ("API call failed with status 403"): per the Nov 12 note at
     * DeezerExtension's LikedFetchRefused, a refusal in front of the gateway (region, IP or bot), not an expired session,
     * and usually every song rather than one. WATCHED: kept apart from Unavailable, muted in Crashlytics since 2026-10-15 (seen 2026-12-09), because a run of these
     * is close to an outage. It used to be residual (ERROR_CODE_IO_UNSPECIFIED). The breaker still stops at 3.
     */
    class ConsecutiveSkipRefusedException(
        skipCount: Int, lastExtensionId: String, lastCauses: String
    ) : ConsecutiveSkipException(skipCount, lastExtensionId, lastCauses)

    /**
     * [2026-12-11] A third-party extension's own failure that no typed family matched. Owner decided by WHO threw it, never
     * by message text: the first AppException names a non-built-in extension (importType) AND the deepest cause's top frame
     * was defined by that extension's own loader (ExtensionCrashGuard.topFrameOwner). Either test failing or unanswerable
     * leaves the run in the residual [ConsecutiveSkipErrorException]. MUTED in Crashlytics. The breaker still stops at 3.
     * First seen as Spotify's "PlayPlay request failed: HTTP 403" in the residual on 1201.
     */
    class ConsecutiveSkipThirdPartyException(
        skipCount: Int, lastExtensionId: String, lastCauses: String
    ) : ConsecutiveSkipException(skipCount, lastExtensionId, lastCauses)

    /**
     * One of OUR OWN named guards fired. WATCHED.
     *
     * ⚠️ NAMED TYPES ONLY — NEVER A BASE CLASS. Routing `is IllegalStateException` here would fill the one
     * bucket that is actually read with every unrelated app-side throw, which is the state this split
     * exists to escape. A guard earns a place here by being given a name (see WrongItemException);
     * anything anonymous belongs in the residual family, where an unexpected cause is visible as such.
     */
    class ConsecutiveSkipInternalException(
        skipCount: Int, lastExtensionId: String, lastCauses: String
    ) : ConsecutiveSkipException(skipCount, lastExtensionId, lastCauses)

    /**
     * RESIDUAL. A throwable that none of the families above recognised — which is signal, not noise: it
     * means a cause the split did not anticipate, most likely from an extension nobody here has read.
     * [CORRECTED 2026-12-11] Not "most likely from an extension" any more: a failure proven to be a third-party
     * extension's own code goes to [ConsecutiveSkipThirdPartyException], so this holds our own code, the built-ins, and
     * whatever cannot be attributed.
     * Deliberately keeps its original name so the existing Crashlytics issue is not orphaned.
     */
    class ConsecutiveSkipErrorException(
        skipCount: Int, lastExtensionId: String, lastCauses: String
    ) : ConsecutiveSkipException(skipCount, lastExtensionId, lastCauses)

    class OrphanedSessionException(val savedTrackCount: Int, val firstTrackId: String) :
        HealthException("savedTrackCount=$savedTrackCount firstTrackId=$firstTrackId", null)

    // Tripwire for the resumption fix: on restore, the track at the saved index must be the track
    // that was current at save time. Fires only if a future change re-poisons the persisted index
    // with a non-full-basis value (e.g. a windowed index). Diagnostic only — restore still proceeds.
    /**
     * The saved INDEX pointed at a track whose id is not the saved CURRENT_ID.
     *
     * ⚠️ `found` IS THE SEVERITY, NOT A DETAIL — read it first. This fires PRE-HEAL (see the report site in
     * ResumptionUtils.recoverQueue for why), so a mismatch that resolveCurrentIndex silently corrected and
     * one that left the user on a different track both arrive here and used to be indistinguishable:
     *   found = true  -> the saved current track IS in the restored list, at resolvedIndex. The stale index
     *                    was corrected by id and the restore is CORRECT. Cosmetic.
     *   found = false -> the saved current track is ABSENT. resolveCurrentIndex fell back to the stale
     *                    index, so the user resumes on a DIFFERENT TRACK.
     * The two are reported at different Scopes for exactly that reason.
     *
     * The message carries both indices and healed=, so the dedupe signature (class + message) separates
     * them. That re-partitions this signature against pre-2026-09-07 reports — deliberately: the counts
     * being merged was the defect.
     */
    class ResumeIndexMismatchException(
        val expectedId: String,
        val actualId: String,
        val index: Int,
        val size: Int,
        val resolvedIndex: Int,
        val found: Boolean,
    ) : HealthException(
        "resume index/id mismatch: index=$index resolved=$resolvedIndex size=$size healed=$found " +
            "expected=$expectedId actual=$actualId",
        null
    )

    // Benign teardown race: a media3 datasource raised a bare IllegalStateException from one of its
    // checkState() lifecycle assertions because the player/cache was torn down while a load was still
    // closing. Suppressed at the player layer (PlayerEventListener.onPlayerError) so it never reaches the
    // user; reported here rate-limited so the FREQUENCY is still visible. The original ISE is attached as
    // the cause, so its retraceable close-cascade stack survives.
    // The message is deliberately CONSTANT: report()'s dedupe signature is simpleName + message, so a
    // varying message (track id, extension) would defeat the cooldown and turn this back into spam.
    class DataSourceTeardownRaceException(cause: Throwable) : HealthException(
        "IllegalStateException during media3 datasource close/teardown", null
    ) {
        init { initCause(cause) }
    }

    /**
     * [2026-12-21] Two different songs in a row from one extension failed the same way ("reset" or "5xx"), so the player holds
     * instead of skipping on (PlayerEventListener.serverFailsEverySong). The bounded outage report scoped in Aug 13-24; it was
     * never built: no such type here, and no commit message names one.
     * [2026-12-21, same day] Also "dead-run": a run of "not available" songs whose server turned out to be down
     * (PlayerEventListener.holdDeadRun). The message no longer says "two songs in a row" for that reason. It holds only the kind and the extension, so
     * [report]'s cooldown bounds it to one per pair. No cause attached: a data source's message can carry a signed link.
     * [2026-12-21, later] Also "proxy-<code>": the proxy or tunnel in front of the server said it is down
     * (PlayerEventListener.holdForProxyError), sent from the first song, so there "every song" is assumed, not shown.
     * [CORRECTED 2026-12-24] The message no longer holds only the kind and the extension (Crashlytics 84bae227, 1214: nothing said
     * which code or server). [detail] is one "code host" per song: never a path, query or title. It is left out of [signatureText],
     * which is the old text byte for byte, so the cooldown is still one per extension and kind and those already running still count.
     */
    class ServerOutageException(extensionId: String, val kind: String, val detail: String? = null) : HealthException(
        "server fails every song: kind=$kind ext=$extensionId" + detail?.let { " [$it]" }.orEmpty(), extensionId
    ) {
        override val signatureText: String = "server fails every song: kind=$kind ext=$extensionId"
    }

    /**
     * [2026-12-09] Timeouts that cluster: TimeoutBurstDetector.BURST_COUNT of them within its window, for one extension and kind
     * ("api" for an extension call, "stream" for the player's stall hold). Single timeouts are no longer recorded (App's
     * collector); this is what replaces them, because a pattern is the signal (the 2026-10-03 dead-HTTP/2 connection was found
     * through timeouts) and one timeout on a bad connection is not.
     * NOT a HealthException and not recorded through [report]: it is emitted on App.silentThrowFlow, so App's collector records
     * it and writes its keys (timeout_kind, timeout_count, timeout_window_s, timeout_network), which every other report sets
     * to "none". The message is FIXED, so the issue groups as one; the cooldown is TimeoutBurstDetector's own. The cause is the
     * last timeout in the burst, so its stack shows. Kept by proguard rule 5's HealthMonitor** wildcard.
     * [CORRECTED 2026-12-21] "The issue groups as one" was the problem: every extension and kind landed in one issue
     * (Crashlytics 957640fb), so muting one silenced all of them. Now one subclass per kind, the split that works for the
     * ConsecutiveSkip families, plus a made-up top frame per kind and extension ([burstFrame]). Whether Crashlytics groups on
     * that frame is UNPROVEN: if it does not, the split per kind remains. 957640fb does not split; new bursts open new issues.
     */
    sealed class TimeoutBurstException(
        val extensionId: String,
        val kind: String,
        val count: Int,
        val windowS: Int,
        val network: String,
        cause: Throwable,
    ) : Exception("timeouts clustered", cause) {
        init {
            this.stackTrace = arrayOf(burstFrame(kind, extensionId)) + this.stackTrace
        }
    }

    /** [2026-12-21] Kind "stream": the player's stall hold. */
    class TimeoutBurstStreamException(
        extensionId: String, kind: String, count: Int, windowS: Int, network: String, cause: Throwable,
    ) : TimeoutBurstException(extensionId, kind, count, windowS, network, cause)

    /** [2026-12-21] Kind "api": an extension call that timed out. */
    class TimeoutBurstApiException(
        extensionId: String, kind: String, count: Int, windowS: Int, network: String, cause: Throwable,
    ) : TimeoutBurstException(extensionId, kind, count, windowS, network, cause)

    /** [2026-12-21] Kind "api_drop": a connection cut during an extension call. */
    class TimeoutBurstApiDropException(
        extensionId: String, kind: String, count: Int, windowS: Int, network: String, cause: Throwable,
    ) : TimeoutBurstException(extensionId, kind, count, windowS, network, cause)

    private val prefs = app.context.getSharedPreferences("gladix_health_monitor", Context.MODE_PRIVATE)
    private val memoryTimestamps = ConcurrentHashMap<String, Long>()

    // [2026-12-09] ExtensionResolutionTimeout is removed (see StreamableLoader.load). Its message held durationMs, so each
    // report left its own PERSISTENT key that nothing will read again. Removed once, matched on the MESSAGE half of report()'s
    // signature, "_extensionId=<id> durationMs=<n>", which no other report type writes: the class-name half is not reliable,
    // because proguard rule 5 kept HealthMonitor's names only from 2026-10-10 and this class dates from 2026-06-04, so older
    // release builds may have written its keys under an obfuscated name. Other keys and cooldowns are untouched.
    // OFF THE MAIN THREAD: the first `by inject` of this single is in PlayerService.onCreate, on the main thread, and the
    // first prefs read blocks until the file is loaded. app.scope runs on Dispatchers.IO. Nothing writes these keys any more,
    // so a report() running meanwhile cannot race it.
    init {
        app.scope.launch {
            if (prefs.getBoolean(RESOLUTION_TIMEOUT_KEYS_CLEARED, false)) return@launch
            val resolutionTimeoutKey = Regex("_extensionId=\\S* durationMs=-?\\d+\$")
            val stale = prefs.all.keys.filter { resolutionTimeoutKey.containsMatchIn(it) }
            prefs.edit {
                stale.forEach { remove(it) }
                putBoolean(RESOLUTION_TIMEOUT_KEYS_CLEARED, true)
            }
        }
    }

    // [2026-12-07] memoryTimestamps never dropped a key, and a skip report's message carries its lastCauses, so
    // nearly every trip added a new ~1 KB key. Kept to MEMORY_CAP, oldest report first. Dropping a key only ends
    // its cooldown early, and the oldest report is the one most likely past its cooldown already.
    private fun trimMemoryTimestamps() {
        val over = memoryTimestamps.size - MEMORY_CAP
        if (over <= 0) return
        memoryTimestamps.entries.sortedBy { it.value }.take(over)
            .forEach { memoryTimestamps.remove(it.key, it.value) }
    }

    private companion object {
        // [2026-12-21] The extensions a timeout burst gets its own frame for; any other id is "other", so third-party ids cannot
        // open an unbounded number of issues. The exact id is still in the throwing_extension_id key.
        // The ids as the extensions declare them (extId in their gradle.properties; "Youtube_music" from phone captures and
        // AndroidAutoCallback's icon table; "unified" is UnifiedExtension.UNIFIED_ID), compared exactly.
        val BURST_EXTENSIONS = setOf(
            "deezer", "Youtube_music", "spotify", "jellyfin", "saavn_music", "echo_combine", "unified",
        )

        // In the app's package so Crashlytics can read it as our frame. No such class exists, so there is nothing to retrace.
        fun burstFrame(kind: String, extensionId: String): StackTraceElement {
            val extension = extensionId.takeIf { it in BURST_EXTENSIONS } ?: "other"
            return StackTraceElement(
                "dev.brahmkshatriya.echo.TimeoutBurst", "${kind}_$extension", "TimeoutBurst.kt", 1
            )
        }

        const val MEMORY_CAP = 200
        const val RESOLUTION_TIMEOUT_KEYS_CLEARED = "resolution_timeout_keys_cleared_v1"
    }

    fun report(exception: HealthException, scope: Scope, cooldownMs: Long) {
        val signature = "${exception.javaClass.simpleName}_${exception.signatureText}"
        val now = System.currentTimeMillis()
        val lastReported = when (scope) {
            Scope.PERSISTENT -> prefs.getLong(signature, 0L)
            Scope.MEMORY_ONLY -> memoryTimestamps[signature] ?: 0L
        }
        if (now - lastReported < cooldownMs) return
        when (scope) {
            Scope.PERSISTENT -> prefs.edit { putLong(signature, now) }
            Scope.MEMORY_ONLY -> {
                memoryTimestamps[signature] = now
                trimMemoryTimestamps()
            }
        }
        // ⚠⚠ DROP THE SUPERTYPES' <init> FRAMES, KEEP THE MOST-DERIVED ONE. THIS IS WHAT MAKES THE
        // FAMILY SPLIT ACTUALLY REACH CRASHLYTICS. The 2026-09 split into ConsecutiveSkipStall/Network/
        // Unavailable/Internal/Error produced five classes and ONE issue anyway: construction runs
        // HealthException.<init> -> ConsecutiveSkipException.<init> -> <Family>Exception.<init>, so the TOP
        // frame was a base <init> shared by all five. Observed as Crashlytics issue 17f8c8,
        // "HealthMonitor$ConsecutiveSkipException.<init>", 21 events / 10 users, holding the subclasses as
        // VARIANTS - so per-family mute, the entire point of the split, was impossible.
        // ⚠️ TRIMMING ALL <init> FRAMES IS THE OBVIOUS FIX AND IT DOES NOT WORK. The next frame is
        // reportAndResetConsecutiveSkips, which is ALSO common to all five families - it swaps one shared
        // top frame for another. Only the most-derived <init> differs per family, so that is the one to
        // keep, and everything above it is what gets dropped.
        // ⚠️ THIS CHANGES THE STACK, NOT THE SIGNATURE, and the distinction is load-bearing: the
        // note above warns that renaming strands PERSISTENT prefs keys and restarts every cooldown.
        // `signature` is simpleName + message and is computed before this line, so dedupe and all
        // cooldowns are untouched. Do not "simplify" this by rebuilding the exception instead.
        // ⚠️ TWO HONEST LIMITS. Crashlytics' grouping is theirs: this changes the INPUT it keys on,
        // the rest is their call. And 17f8c8 does NOT retroactively split - new events group fresh and the
        // old issue stays as history. `health_report_type` already allowed FILTERING by family; it is
        // MUTING that needed this.
        //
        // ⚠⚠ [CORRECTED 2026-10-10] THE TRIM BELOW IS A NO-OP IN A RELEASE BUILD, AND THE
        // MECHANISM THE BLOCK ABOVE NAMES WAS NEVER THE WHOLE FAULT. The claim: five classes produced
        // one issue because construction runs HealthException.<init> -> ConsecutiveSkipException.<init>
        // -> <Family>Exception.<init>, so the TOP frame was a base <init> shared by all five, and
        // keeping only the most-derived <init> is what makes the split reach Crashlytics. Read against
        // build 1119's release mapping.txt, two things are wrong with that:
        //      1. THERE ARE NO <init> FRAMES ON THE DEVICE. R8 inlines every family constructor,
        //         and ConsecutiveSkipException's, into
        //         PlayerEventListener.reportAndResetConsecutiveSkips, so stackTrace[0].methodName is
        //         that method (obfuscated), the while loop below exits immediately at i=0, and
        //         `if (i > 0)` never fires. The two <init> frames a Crashlytics report shows are RETRACE
        //         EXPANSIONS of one physical frame, rebuilt server-side from the inline table AFTER this
        //         code has run. Nothing here can reach them.
        //      2. THERE ARE NO FIVE CLASSES EITHER. Only ConsecutiveSkipErrorException has a class entry
        //         in that mapping (as "qx1"); the other four families and ConsecutiveSkipException have
        //         none. One dex class for all five means ONE issue whatever the frames say, and
        //         health_report_type - the filtering fallback the block above relies on - reads "qx1"
        //         for every report. Issue 1fc0baac is titled "qx1:" for that reason.
        // WHY THE ORIGINAL READING LOOKED RIGHT, which is the half worth keeping: per the 2026-09
        // session record (the user's summaries, not verifiable from this tree) the GitHub APK had
        // ALWAYS been a DEBUG build until the 2026-09-04/05 distribution audit found it - so every
        // report behind the 2026-09 split came from an UN-MINIFIED build, where the classes really are
        // five and the <init> frames really are physical, and the 2026-09-05 triage names a
        // "ConsecutiveSkipErrorException" issue with 9 events. When GitHub switched to release builds,
        // R8 began merging the families: 17f8c8, then qx1. R8 and AGP did not change underneath this -
        // THE BUILD TYPE DID, and the split was never once checked against a release mapping.txt.
        // THE FIX IS proguard-rules.pro RULE 5 (-keep ... HealthMonitor** { *; }), not more frame
        // surgery. THE TRIM IS KEPT UNCHANGED, DELIBERATELY: it is correct for an un-minified build
        // (debug, and any local build with minify off) and inert otherwise, so leaving it costs nothing
        // while removing it would be a behaviour change for no gain. Whether a release build ALSO needs
        // a synthesized family-specific top frame is a question the NEXT release mapping answers: if
        // the family constructors are still inlined into reportAndResetConsecutiveSkips, the innermost
        // retraced frame is the shared ConsecutiveSkipException.<init> again and only the CLASS NAME
        // will have split. Decide then, with the mapping in hand; do not pre-build for it.
        // [2026-12-21] Never sees a TimeoutBurstException: that is not a HealthException and App's collector records it directly,
        // so its made-up top frame (burstFrame) stays on top. Sent through here, the trim could cut that frame off: it looks at
        // the frame below the top one first, and would drop the top one when that is an <init>.
        exception.stackTrace.let { trace ->
            var i = 0
            while (i + 1 < trace.size && trace[i + 1].methodName == "<init>") i++
            if (i > 0) exception.stackTrace = trace.copyOfRange(i, trace.size)
        }
        // BuildConfig.HAS_FIREBASE is a compile-time boolean (no Firebase type referenced), so in
        // no-json builds this branch is dead and FirebaseCrashlytics is never loaded.
        //
        // ALWAYS WRITE, NEVER OMIT. Crashlytics keys are sticky on the singleton, so a key this path
        // skips silently keeps whatever the previous report left there — indistinguishable from a value
        // written on purpose. This path deliberately does NOT go through App.throwFlow (that would put a
        // snackbar in front of the user for every breaker trip), so nothing else populates these keys for
        // a HealthMonitor report. `throwing_extension_id` was the worst of them: it named a DIFFERENT
        // exception entirely, and only 1 of the 7 breaker trip sites happened to have a throwFlow emit
        // immediately before it — so it was wrong far more often than right (the 2026-08-19 "deezer"
        // attribution was correct by coincidence, and a triage decision was made on it).
        //
        // extension_id / player_state / is_playing are LIVE @Volatile snapshots maintained by
        // PlayerService, so copying them here is correct, not merely fresher. throwing_extension_id comes
        // from the exception's OWN identity — never a cause-chain walk, which would find nothing: these
        // exceptions carry no cause.
        if (BuildConfig.HAS_FIREBASE) FirebaseCrashlytics.getInstance().apply {
            setCustomKey("health_report_type", exception.javaClass.simpleName)
            setCustomKey("throwing_extension_id", exception.extensionId ?: "none")
            setCustomKey("extension_id", app.crashExtensionId)
            setCustomKey("player_state", app.crashPlayerState)
            setCustomKey("is_playing", app.crashIsPlaying)
            // ⚠⚠ ALWAYS "none" HERE, AND THAT IS THE CORRECT VALUE RATHER THAN A PLACEHOLDER.
            // deezer_gateway is written by App.kt's collector from a cause-chain walk for a
            // DeezerGatewayException. The exceptions THIS path records carry no cause at all - stated a
            // few lines above, and the same fact that makes throwing_extension_id read the exception's
            // own identity instead of walking - so a walk here could only ever return null.
            // WHY IT IS WRITTEN AT ALL: it is a SNAPSHOT key (CrashKeys doc note 4), and this path
            // deliberately does not go through App.throwFlow, so nothing else populates it for a
            // HealthMonitor report. Omitted, it would keep the LAST throwFlow report's gateway refusal
            // and attach a Deezer error to an unrelated breaker trip - exactly the
            // throwing_extension_id defect recorded above, on a new key.
            setCustomKey("deezer_gateway", "none")
            // [2026-12-09] Snapshot keys of a TimeoutBurstException (written by App's collector), reset for the same reason.
            setCustomKey("timeout_kind", "none")
            setCustomKey("timeout_count", "none")
            setCustomKey("timeout_window_s", "none")
            setCustomKey("timeout_network", "none")
            // Twin of the call in App.kt's throwFlow collector, and it must stay a twin. report_age_s is
            // the only key carrying the instant a report was RECORDED (every age_s_* is the age at its own
            // checkpoint; process_age_s is first-write). A key present on one recording path and absent on
            // the other is worse than one that exists nowhere: on a HealthMonitor report the absence would
            // read as a value — "this arrived at an unknown time" is indistinguishable from "this key
            // isn't set on this build" once both kinds of report sit in the same issue list.
            CrashKeys.onReportRecorded()
            recordException(exception)
        }
    }
}
