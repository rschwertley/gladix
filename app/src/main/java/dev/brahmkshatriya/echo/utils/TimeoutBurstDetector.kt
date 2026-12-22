package dev.brahmkshatriya.echo.utils

import android.content.Context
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
 */
class TimeoutBurstDetector(context: Context) {

    private val prefs = context.getSharedPreferences("gladix_timeout_burst", Context.MODE_PRIVATE)
    private val windows = HashMap<String, ArrayDeque<Long>>()

    @Synchronized
    fun onTimeout(
        extensionId: String, kind: String, network: String, timeout: Throwable, mergeWithinMs: Long = 0L,
    ): HealthMonitor.TimeoutBurstException? {
        val key = "${extensionId}_$kind"
        val now = SystemClock.elapsedRealtime()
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
        val cooldownKey = "timeout_burst_$key"
        val wallNow = System.currentTimeMillis()
        if (wallNow - prefs.getLong(cooldownKey, 0L) in 0 until COOLDOWN_MS) return null
        prefs.edit { putLong(cooldownKey, wallNow) }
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
    }
}
