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
 *
 * [2026-12-30] NOR ARE EXTENSION CALLS THAT TIMED OUT BEFORE THEY WERE CONNECTED, Deezer's included (the user's decision; Crashlytics
 * a846b5a7, 1218: three TLS handshakes on mobile data that got no answer). The phone never reached the server, nothing here can fix
 * that, and the issue reopened on each build. App passes them as [API_CONNECT] ([failedWhileConnecting]), so they have their own window
 * and never add to an "api" burst; three of them give the log line above. A timeout on an open connection is still "api": that is the
 * 2026-10-03 dead connection. "stream" is unchanged, connecting or not.
 * [2026-12-30, later] Refused and unreachable extension calls (App.isApiUnreachable) the same way and for the same reason, as
 * [API_REFUSED]: a kind of its own, since these are merged within [DROP_MERGE_MS] and timeouts are not.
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
        // [CORRECTED 2026-12-22] "Drops only" below: refused extension calls (App.isApiUnreachable, [API_REFUSED]) pass it too.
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

        /** [2026-12-30] The kind of an extension call that timed out while connecting. Never reported, see the class note. */
        const val API_CONNECT = "api_connect"

        /** [2026-12-30] The kind of an extension call that was refused or had no route. Never reported, see the class note. */
        const val API_REFUSED = "api_refused"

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
        // [2026-12-30] No [API_CONNECT] or [API_REFUSED] burst is, from anywhere.
        internal fun isReported(extensionId: String, kind: String) = when (kind) {
            "stream" -> true
            API_CONNECT, API_REFUSED -> false
            else -> extensionId == NO_EXTENSION || extensionId in REPORTED_API
        }
    }
}

/**
 * [2026-12-30] Whether OkHttp was still finding or opening a connection (DNS, TCP connect, proxy tunnel, TLS handshake) when this
 * was thrown. By stack frame: the exception type is the same SocketTimeoutException before and after, and an OkHttp EventListener sits
 * on a client, which each extension makes itself. okhttp 5.5.1, read: ConnectPlan does the TCP connect (on its own thread), the tunnel
 * and the handshake; the two finders call it and the DNS lookup, and return before the request is sent (RealCall.initExchange). So no
 * timeout on an open connection has any of the three classes in its stack.
 * Suppressed exceptions are not looked at: OkHttp puts an earlier failed attempt there, which says nothing about this one.
 * Release keeps the names (proguard rule 4, -keep class okhttp3.**). If a new OkHttp renames them these timeouts report again, as
 * before; TimeoutBurstDetectorTest fails first. An extension's own time limit (withTimeout) has no such frame, so it still counts.
 */
internal fun Throwable.failedWhileConnecting(): Boolean = generateSequence(this) { it.cause }.take(32).any { node ->
    node.stackTrace.any { it.className in CONNECTING_CLASSES }
}

internal val CONNECTING_CLASSES = setOf(
    "okhttp3.internal.connection.ConnectPlan",
    "okhttp3.internal.connection.FastFallbackExchangeFinder",
    "okhttp3.internal.connection.SequentialExchangeFinder",
)
