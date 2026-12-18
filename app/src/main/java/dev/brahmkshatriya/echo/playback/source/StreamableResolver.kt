package dev.brahmkshatriya.echo.playback.source

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource.Resolver
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.playback.MediaItemUtils.toKey
import dev.brahmkshatriya.echo.playback.source.StreamableDataSource.Companion.uri
import dev.brahmkshatriya.echo.utils.CacheUtils.saveToCache
class StreamableResolver(
    private val context: Context,
    private val current: MutableMap<String, Result<Streamable.Media.Server>>,
) : Resolver {

    @OptIn(UnstableApi::class)
    override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
        val (id, index) = dataSpec.uri.toString().toKey().getOrNull() ?: return dataSpec
        val streamable = runCatching {
            (current[id] ?: error("Server not found for $id")).getOrThrow().sources[index]
        }
        // [2026-12-18] The cache key is GoogleVideo.cacheKeyFor's (song + format for a googlevideo link, the URL for every
        // other source, as before). The "player" mapping is keyed by it too, so UnifiedExtension.getCached, which walks
        // the SimpleCache keys, still finds each entry's song.
        val cacheKey = streamable.getOrNull()?.let { GoogleVideo.cacheKeyFor(id, it) }
        val uri = streamable.map {
            if (!it.isLive && cacheKey != null)
                context.saveToCache(cacheKey, dataSpec.uri.toString(), "player")
            it.uri
        }
        return dataSpec.copy(uri = uri.getOrNull(), key = cacheKey, customData = Resolved(id, streamable))
    }

    /**
     * [2026-12-17] What resolveDataSpec hands StreamableDataSource.open in customData: the resolved source and the song it
     * belongs to (the key's track id, which is the queue item's mediaId and state.servers' key). The id is what makes
     * StreamableDataSource's open and byte counts per song, so a background preload's opens are never read as the current
     * song's (PlayerEventListener.armBufferingWatchdog's arm two). CacheDataSource keeps customData on the upstream spec
     * (it builds that spec with buildUpon, which copies it; media3 1.11.1).
     */
    class Resolved(val mediaId: String, val source: Result<Streamable.Source>)

    companion object {

        @OptIn(UnstableApi::class)
        fun DataSpec.copy(
            uri: Uri? = null,
            uriPositionOffset: Long? = null,
            httpMethod: Int? = null,
            httpBody: ByteArray? = null,
            httpRequestHeaders: Map<String, String>? = null,
            position: Long? = null,
            length: Long? = null,
            key: String? = null,
            flags: Int? = null,
            customData: Any? = null,
        ): DataSpec {
            return DataSpec.Builder()
                .setUri(uri ?: this.uri)
                .setUriPositionOffset(uriPositionOffset ?: this.uriPositionOffset)
                .setHttpMethod(httpMethod ?: this.httpMethod)
                .setHttpBody(httpBody ?: this.httpBody)
                .setHttpRequestHeaders(httpRequestHeaders ?: this.httpRequestHeaders)
                .setPosition(position ?: this.position)
                .setLength(length ?: this.length)
                .setKey(key ?: this.key)
                .setFlags(flags ?: this.flags)
                .setCustomData(customData ?: this.customData)
                .build()
        }
    }
}