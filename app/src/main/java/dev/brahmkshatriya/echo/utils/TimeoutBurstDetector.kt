package dev.brahmkshatriya.echo.utils

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.core.content.edit

/**
 * [2026-12-09] Counts timeouts per extension and kind and says when they cluster: [BURST_COUNT] within [WINDOW_MS] gives one
 * [HealthMonitor.TimeoutBurstException], at most once per [COOLDOWN_MS] for that extension and kind. Fed only by App's
 * throwFlow / silentThrowFlow collector, which no longer records single timeouts.
 *
 * WHY THESE NUMBERS. Three in five minutes: the 2026-10-03 dead-HTTP/2 signature (Utils.getContentLength's note) was three
 * tracks failing the same way within ~23-26 s, and each stall hold already costs media3's own retries plus a press of play,
 * so three in five minutes is a user fighting it, not one bad moment. Six hours: one report per bad evening, a second only if
 * it is still bad after that.
 * The window is per process and in memory, since five minutes does not need to survive a restart. The cooldown is kept in
 * prefs under fixed key names (one per extension and kind, so a small bounded set), so a service that is killed and restarted
 * on a bad evening still makes one report.
 * Synchronized because the collector is its only caller today, not because it is called concurrently.
 *
 * [2026-12-28] BURSTS OF CALLS INSIDE ANOTHER PERSON'S EXTENSION ARE NOT REPORTED (the user's decision; Crashlytics 9d4ad2f4,
 * 1218, api_other from a Discord extension): nothing here can act on them. Only "api" and "api_drop", and only from
 * extensions outside [REPORTED_API]; see [isReported]. They get a Crashlytics log line instead ([CrashKeys.onUnreportedBurst]), one per burst and with no
 * cooldown, since a log line is lost with its process. Messages, retries and the server hold never read this class.
 * The clocks, the cooldown store and the log are parameters so that TimeoutBurstDetectorTest can run without Android.
 */
class TimeoutBurstDetector internal constructor(
    private val elapsed: () -> Long,
    private val wallClock: () -> Long,
    private val lastReport: (String) -> Long,
    private val saveReport: (String, Long) -> Unit,
    private val logUnreported: (extensionId: String, kind: String, count: Int, network: String) -> Unit,
) {

    private constructor(prefs: SharedPreferences) : this(
        SystemClock::elapsedRealtime, System::currentTimeMillis,
        { prefs.getLong(it, 0L) }, { key, at -> prefs.edit { putLong(key, at) } }, CrashKeys::onUnreportedBurst,
    )

    constructor(context: Context) : this(context.getSharedPreferences("gladix_timeout_burst", Context.MODE_PRIVATE))

    private val windows = HashMap<String, ArrayDeque<Long>>()

    @Synchronized
    fun onTimeout(
        extensionId: String, kind: String, network: String, timeout: Throwable, mergeWithinMs: Long = 0L,
    ): HealthMonitor.TimeoutBurstException? {
        val key = "${extensionId}_$kind"
        val now = elapsed()
        val window = windows.getOrPut(key) { ArrayDeque() }
        // [CORRECTED 2026-12-22] "Drops only" below: refused extension calls (App.isApiUnreachable) pass it too.
        // [2026-12-19] Drops only (App's timeout gate passes DROP_MERGE_MS for them, 0 for timeouts): one within
        // mergeWithinMs of the last one counted is the same bad moment, not another.
        if (mergeWithinMs > 0 && window.isNotEmpty() && now - window.last() < mergeWithinMs) return null
        window.addLast(now)
        while (now - window.first() > WINDOW_MS) window.removeFirst()
        if (window.size < BURST_COUNT) return null
        val count = window.size
        window.clear()
        if (!isReported(extensionId, kind)) {
            logUnreported(extensionId, kind, count, network)
            return null
        }
        val cooldownKey = "timeout_burst_$key"
        val wallNow = wallClock()
        if (wallNow - lastReport(cooldownKey) in 0 until COOLDOWN_MS) return null
        saveReport(cooldownKey, wallNow)
        // [2026-12-21] One class per kind, so each kind is its own Crashlytics issue (HealthMonitor.TimeoutBurstException).
        val windowS = (WINDOW_MS / 1000).toInt()
        return when (kind) {
            "stream" -> HealthMonitor.TimeoutBurstStreamException(extensionId, kind, count, windowS, network, timeout)
            "api_drop" -> HealthMonitor.TimeoutBurstApiDropException(extensionId, kind, count, windowS, network, timeout)
            else -> HealthMonitor.TimeoutBurstApiException(extensionId, kind, count, windowS, network, timeout)
        }
    }

    companion object {
        const val BURST_COUNT = 3
        const val WINDOW_MS = 5 * 60 * 1000L
        const val COOLDOWN_MS = 6 * 60 * 60 * 1000L
        const val DROP_MERGE_MS = 2_000L

        /** App's id for an error that names no extension. */
        const val NO_EXTENSION = "unknown"

        // [2026-12-28] Moved here unchanged from HealthMonitor, next to [REPORTED_API].
        // [2026-12-21] The extensions a timeout burst gets its own frame for; any other id is "other", so third-party ids cannot
        // open an unbounded number of issues. The exact id is still in the throwing_extension_id key.
        // The ids as the extensions declare them (extId in their gradle.properties; "Youtube_music" from phone captures and
        // AndroidAutoCallback's icon table; "unified" is UnifiedExtension.UNIFIED_ID), compared exactly.
        private val BURST_EXTENSIONS = setOf(
            "deezer", "Youtube_music", "spotify", "jellyfin", "saavn_music", "echo_combine", "unified",
        )

        /**
         * The name an extension's bursts are grouped under (HealthMonitor.burstFrame).
         * [2026-12-28] "app" for an error that names no extension; it was "other", whose api issue (9d4ad2f4) is closed.
         */
        fun category(extensionId: String) = when (extensionId) {
            in BURST_EXTENSIONS -> extensionId
            NO_EXTENSION -> "app"
            else -> "other"
        }

        // [2026-12-28] The extensions whose "api" and "api_drop" bursts are reported. YouTube Music, Spotify, Jellyfin and Saavn are
        // other people's, like every id outside BURST_EXTENSIONS: a log line only (the user's decision).
        private val REPORTED_API = setOf("deezer", "echo_combine", "unified")

        // [2026-12-28] Every "stream" burst is reported, since playback runs through Gladix. So is one with no extension: the
        // request can be our own.
        internal fun isReported(extensionId: String, kind: String) =
            kind == "stream" || extensionId == NO_EXTENSION || extensionId in REPORTED_API
    }
}
