package dev.brahmkshatriya.echo.cast

import android.os.SystemClock

/**
 * [2026-12-22] When the user last picked a Cast device. A cast session that resumes right after a pick is a cast the user started;
 * any other resume is the Cast framework rejoining by itself, and that must never load or start anything
 * (CastSessionController.onCastResumed).
 * TWO WRITERS, because a route callback alone cannot tell the two apart: the framework's own rejoin selects the route with the
 * same call as our picker (MediaRouter.selectRoute in cast-framework 23.0.0 zzbx), so both report SELECTION_SOURCE_APP.
 *  - our picker, at the tap itself (QualitySelectionBottomSheet.CastOnlyChooserFragment);
 *  - Android's output switcher, however it was opened, by SELECTION_SOURCE_SYSTEM (CastSessionController.routeCallback).
 * A pick nobody recorded counts as no pick. In memory only: a pick means nothing to the next process. Main thread.
 */
object CastSelection {

    // Between the tap and the session beginning to resume. Chosen, not measured.
    private const val WINDOW_MS = 10_000L

    private var pickedAtMs: Long? = null

    fun record() {
        pickedAtMs = SystemClock.elapsedRealtime()
    }

    fun clear() {
        pickedAtMs = null
    }

    /** Whether there was a pick no more than [WINDOW_MS] before [sinceMs], or after it. A pick is used once. */
    fun take(sinceMs: Long): Boolean {
        val picked = pickedAtMs ?: return false
        pickedAtMs = null
        return picked >= sinceMs - WINDOW_MS
    }
}
