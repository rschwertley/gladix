package dev.brahmkshatriya.echo.extension

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Set by the host (StreamableLoader's withClient, through CombineFailFast) while Combine resolves a song and has another
 * stream provider after this one: a refusal here does not mean silence, because Combine goes on to the next provider
 * (YouTube Music in GitHub #5). Read by [dev.brahmkshatriya.echo.extension.clients.DeezerTrackClient], which then gives
 * up sooner; see the [2026-12-04] notes there. Absent on every other path, so direct Deezer playback is unchanged.
 * It travels in the coroutine context because Combine calls our loadStreamableMedia inline, in the same coroutine
 * (CombineExtension.loadStreamableMedia, d8de78e). Kept in this module, not :common: the module is built into the app,
 * so the app can name the class, and no other extension can see it.
 */
class FallbackSourceHint : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<FallbackSourceHint>
}
