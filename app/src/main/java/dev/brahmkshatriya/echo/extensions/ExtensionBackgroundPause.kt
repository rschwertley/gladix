package dev.brahmkshatriya.echo.extensions

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [2026-12-07] A PER-EXTENSION PAUSE OF BACKGROUND CALLS (the user's decision, after the 1198 OpenGonic aborts).
 * An extension whose search outlives its own timeout twice within [WINDOW_MS] (RadioFallback's SearchMatcher, MatchRun.stuck:
 * the call ignored cancellation) gets no BACKGROUND calls for [PAUSE_MS]:
 * - the radio fallback (RadioFallback.similarTracks returns nothing, not counted as empty);
 * - the next-song resolve-only preload and its re-resolves (NextItemPreload), so the next song resolves at the transition
 *   instead, as it did before the preload existed.
 * Calls the user starts (a tap, a search, a page, playing a song) are never paused. Nothing is persisted: a new process
 * starts clean, which the radio crash-loop marker covers (RadioFallback's RESCUE_MARKER_PREFS).
 * Only stuck overruns count, never errors or slow-but-finishing searches: the Dec 6 OpenGonic station, which spent its
 * budget on searches that each finished, is not a stuck one (RadioSourceChain.reserveForLastMs).
 */
object ExtensionBackgroundPause {
    private const val WINDOW_MS = 10 * 60_000L
    private const val PAUSE_MS = 10 * 60_000L
    private const val STUCK_LIMIT = 2

    private val stuckAt = mutableMapOf<String, MutableList<Long>>()

    // Extension id -> paused until (epoch ms). NextItemPreload collects it to re-evaluate its preload when a pause starts.
    private val pausedUntil = MutableStateFlow<Map<String, Long>>(emptyMap())
    val paused: StateFlow<Map<String, Long>> = pausedUntil.asStateFlow()

    fun isPaused(extensionId: String?, now: Long = System.currentTimeMillis()): Boolean {
        if (extensionId == null) return false
        val until = pausedUntil.value[extensionId] ?: return false
        return now < until
    }

    /** True while any pause may be running, so callers can skip an expensive id lookup in the common case. */
    fun anyPaused(): Boolean = pausedUntil.value.isNotEmpty()

    fun onStuck(extensionId: String, now: Long = System.currentTimeMillis()) {
        val start = synchronized(stuckAt) {
            val times = stuckAt.getOrPut(extensionId) { mutableListOf() }
            times.removeAll { now - it > WINDOW_MS }
            times += now
            if (times.size < STUCK_LIMIT || isPaused(extensionId, now)) return@synchronized false
            times.clear()
            pausedUntil.value = pausedUntil.value.filterValues { it > now } + (extensionId to now + PAUSE_MS)
            true
        }
        // The user approved this one line (2026-12-07): it says a pause started, for which extension, and for how long.
        if (start) Log.w("GladixRadio", "EXTPAUSE ext=$extensionId stuck=$STUCK_LIMIT window_s=${WINDOW_MS / 1000} pause_s=${PAUSE_MS / 1000}")
    }
}
