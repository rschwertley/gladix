package dev.brahmkshatriya.echo.playback.source

import android.content.Context
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.MusicExtension
import dev.brahmkshatriya.echo.extension.FallbackSourceHint
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.prefs
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension

/**
 * [2026-12-04] GitHub #5: a Combine song that Deezer refuses waited ~9-13 s (FLAC) for our Deezer ladder before Combine
 * tried YouTube. [hintFor] returns a [FallbackSourceHint] for a resolve
 * through Combine when Combine has a stream provider AFTER Deezer, and DeezerTrackClient then gives up sooner (its
 * [2026-12-04] notes: one attempt, no relay128, no last-step refresh, no rung repeat, substitute only at the top quality).
 * The Nov 6-8 rung decision kept those rungs where a refusal means silence; with a provider after Deezer it does not.
 *
 * ⚠️ IT READS COMBINE'S SAVED SETTINGS, so it is tied to Combine's keys and chain order: CombineExtension.getStreamExtensions
 * and getSelectedExtension at d8de78e (dutixlf main, 2026-10-14). If Combine changes them, the likely result is no hint
 * (today's behaviour). Anything unreadable, Deezer not in the chain, or Deezer last: null, so nothing changes.
 * Combine's stream list is the music extensions it is given (ExtensionLoader.injectProviders: not itself, not Unified),
 * enabled ones only, minus its metadata extension.
 */
object CombineFailFast {
    const val COMBINE_ID = "echo_combine"
    private const val KEY_METADATA_EXT = "metadata_extension"
    private const val KEY_STREAM_EXT = "stream_extension"

    fun hintFor(context: Context, extension: Extension<*>, all: List<MusicExtension>): FallbackSourceHint? {
        if (extension.id != COMBINE_ID) return null
        val chain = runCatching { streamChain(context, extension, all) }.getOrNull() ?: return null
        val deezer = chain.indexOf(ExtensionLoader.DEEZER_ID)
        return if (deezer >= 0 && deezer < chain.lastIndex) FallbackSourceHint() else null
    }

    // Ids in Combine's order. Each read is wrapped as Combine wraps it: a key saved as the other type throws.
    private fun streamChain(context: Context, combine: Extension<*>, all: List<MusicExtension>): List<String> {
        val prefs = combine.prefs(context)
        val given = all.filter { it.id != COMBINE_ID && it.id != UnifiedExtension.UNIFIED_ID && it.isEnabled }
        val metaValue = runCatching { prefs.getString(KEY_METADATA_EXT, null) }.getOrNull()
        val meta = if (metaValue != null) {
            given.find { it.id == metaValue || it.name == metaValue }
                ?: metaValue.toIntOrNull()?.let { given.getOrNull(it) }
                ?: given.firstOrNull()
        } else {
            val set = runCatching { prefs.getStringSet(KEY_METADATA_EXT, null) }.getOrNull()
            set?.takeIf { it.isNotEmpty() }?.let { s -> given.find { it.id in s } } ?: given.firstOrNull()
        }
        val exts = given.filter { it.id != meta?.id }
        val selectedSet = runCatching { prefs.getStringSet(KEY_STREAM_EXT, null) }.getOrNull()
        if (!selectedSet.isNullOrEmpty()) return exts.filter { it.id in selectedSet }.map { it.id }
        val result = mutableListOf<String>()
        for (i in 0..5) {
            val key = if (i == 0) KEY_STREAM_EXT else "${KEY_STREAM_EXT}_$i"
            val id = runCatching { prefs.getString(key, null) }.getOrNull()
            if (id == null || id == "none") break
            exts.find { it.id == id || it.name == id }?.let { result.add(it.id) }
        }
        return result.distinct()
    }
}
