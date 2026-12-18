package dev.brahmkshatriya.echo.extensions

import android.content.Context
import android.os.Process
import androidx.core.content.edit
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.ExtensionType
import dev.brahmkshatriya.echo.common.models.Message
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.extensions.repo.DexLoader
import dev.brahmkshatriya.echo.utils.CrashKeys
import kotlinx.coroutines.flow.first
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * [2026-12-06] AN EXTENSION THAT CRASHES GLADIX IS TURNED OFF, ONCE PER CRASH, AND CAN ALWAYS BE TURNED BACK ON.
 * Any uncaught crash kills the app, whatever thread it is on, so the guard sits on the default uncaught handler.
 *
 * At the crash ([install]'s handler):
 * - The crash's own top frame (not its causes'), skipping runtime and platform frames (SKIPPED). If that class was defined
 *   by a third-party extension's own loader (DexLoader.ownerOf), the extension is blamed. Built-ins (Deezer, Unified,
 *   Offline) are loaded by Gladix's own loader, so they can never be blamed; nor can Gladix's code (an androidx frame on top
 *   means Gladix was running).
 * - Blamed: the throwing_extension_id crash key is set to its id, and a marker file is written (time, type, id, name).
 * - Always, blamed or not: the handler that was there before this one runs (Crashlytics', or Android's own), so the fatal
 *   is still reported and the process still dies the normal way. Each step is wrapped on its own, so one failing never
 *   stops the next.
 *
 * At the next launch ([applyPendingMarker]): the extension is turned off with the same database write as the Extensions
 * switch (ExtensionLoader.setExtensionEnabled), and a message says so once the main screen is listening.
 * - ONLY A MARKER NEWER THAN THE LAST ONE APPLIED COUNTS (LAST_APPLIED_KEY). So a marker that could not be deleted can
 *   never turn the extension off again after the user turns it back on: the 1108 lesson, a state the user could not clear.
 * - Nothing else is touched: no login, no setup, no current selection. If the extension was the current one,
 *   ExtensionLoader.setCurrentExtension already falls back to the first enabled one.
 *
 * Known and accepted:
 * - An extension that crashes as it loads can crash once more before the switch-off write lands.
 * - If Gladix calls an extension on the main thread and it throws, that extension is blamed. Arguably right, and reversible.
 * - On a process started before the phone was unlocked, Crashlytics may install its handler after this one; that report
 *   then lacks the key, but the marker is still written.
 */
object ExtensionCrashGuard {

    private const val MARKER_FILE = "extension_crash_marker"
    private const val LAST_APPLIED_KEY = "extension_crash_last_applied"

    // Runtime and platform frames: never anyone's own code, so the top frame is the first frame past these.
    private val SKIPPED = listOf(
        "java.", "javax.", "kotlin.", "kotlinx.coroutines.", "android.", "com.android.internal.",
        "dalvik.", "libcore.", "sun.",
    )

    private val installed = AtomicBoolean(false)

    private fun markerFile(context: Context) = File(context.filesDir, MARKER_FILE)

    /** Installs the handler once per process, chained to the one already installed. Call after unlock (filesDir is CE storage). */
    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val marker = markerFile(context.applicationContext)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            val owner = runCatching { topFrameOwner(error) }.getOrNull()
            if (owner != null) {
                runCatching { CrashKeys.onExtensionCrash(owner.id) }
                runCatching {
                    marker.writeText(
                        listOf(System.currentTimeMillis().toString(), owner.type.name, owner.id, owner.name)
                            .joinToString("\n")
                    )
                }
            }
            if (previous != null) previous.uncaughtException(thread, error)
            else {
                // Android always installs one (RuntimeInit's), so this is a fallback only: die the way it would.
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
    }

    /**
     * The extension whose own loader defined [error]'s top frame (its own, not its causes'), skipping runtime and platform
     * frames; null for Gladix's code, a built-in, or no frame.
     * [2026-12-11] Also used by PlayerEventListener.skipFamilyOf for the ThirdParty skip family, so the crash guard and the
     * skip report decide "a third-party extension's own code threw this" the same way.
     */
    fun topFrameOwner(error: Throwable): DexLoader.Owner? {
        val top = error.stackTrace.firstOrNull { frame -> SKIPPED.none { frame.className.startsWith(it) } }
            ?: return null
        return DexLoader.ownerOf(top.className)
    }

    private class Marker(val time: Long, val type: ExtensionType, val id: String, val name: String)

    private fun parse(text: String): Marker? {
        val parts = text.split("\n", limit = 4)
        if (parts.size < 4) return null
        val time = parts[0].trim().toLongOrNull() ?: return null
        val type = ExtensionType.entries.firstOrNull { it.name == parts[1].trim() } ?: return null
        val id = parts[2].trim().takeIf { it.isNotEmpty() } ?: return null
        return Marker(time, type, id, parts[3].trim().ifEmpty { id })
    }

    /**
     * The next-launch half. Run on a background scope with an exception handler (MainApplication runs it on App.scope).
     * The time is saved and the marker deleted BEFORE the wait for the screen, so a launch that never shows a screen (Android
     * Auto, a widget) cannot leave a marker that turns the extension off a second time; the message is then lost, the
     * switch-off is not.
     */
    suspend fun applyPendingMarker(app: App, loader: ExtensionLoader) {
        val file = markerFile(app.context)
        if (!file.exists()) return
        val marker = runCatching { parse(file.readText()) }.getOrNull()
        val lastApplied = app.settings.getLong(LAST_APPLIED_KEY, 0L)
        if (marker == null || marker.time <= lastApplied) {
            file.delete()
            return
        }
        loader.setExtensionEnabled(marker.type, marker.id, false)
        app.settings.edit { putLong(LAST_APPLIED_KEY, marker.time) }
        file.delete()
        // messageFlow keeps nothing sent while nobody is listening (see App.messageFlow): its only subscriber is the main
        // screen's lifecycle-gated SnackBarHandler. So wait for it, without holding up startup.
        app.messageFlow.subscriptionCount.first { it > 0 }
        app.messageFlow.emit(Message(app.context.getString(R.string.extension_crashed_turned_off, marker.name)))
    }
}
