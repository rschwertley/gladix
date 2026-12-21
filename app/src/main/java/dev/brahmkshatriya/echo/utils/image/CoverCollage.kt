package dev.brahmkshatriya.echo.utils.image

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import androidx.core.graphics.applyCanvas
import androidx.core.graphics.createBitmap
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.ErrorResult
import coil3.request.Options
import coil3.request.SuccessResult
import coil3.size.pxOrElse
import coil3.toBitmap
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Playlist
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * [2026-12-21] A PLAYLIST COVER MADE OF FOUR ALBUM COVERS, 2x2. Any extension may send [EXTRA] on a Playlist: exactly four
 * image addresses, one per line. Anything else, or another item type, has no collage and keeps its own cover, which the
 * extension also sets (to the first image) for the places that need one address: Android Auto's browse tiles, notifications.
 * Loaded by ImageUtils.loadCollageOr.
 */
data class CoverCollage(val urls: List<String>) {

    // The same four images give the same key on every surface, so one entry serves the row, the card and the page.
    val cacheKey get() = "cover_collage:" + urls.joinToString("\n")

    companion object {
        const val EXTRA = "gladix_cover_collage"

        fun of(item: EchoMediaItem): CoverCollage? {
            val urls = (item as? Playlist)?.extras?.get(EXTRA)
                ?.split('\n')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: return null
            return if (urls.size == 4) CoverCollage(urls) else null
        }
    }

    /**
     * Draws the collage at the size asked for, at most [MAX_PX]. Each tile is its own request at HALF that size, never the
     * original size, so the four together are no more pixels than one cover. They share the disk cache with the same images
     * loaded elsewhere, and may read the memory cache but never write to it: a half-size entry there would share its key
     * with the full cover's (see ImageUtils.playerCoverPx).
     * ALL FOUR OR NONE: one failed tile fails the request, and the caller shows the normal cover instead of a hole.
     */
    class CollageFetcher(
        private val data: CoverCollage,
        private val options: Options,
        private val imageLoader: ImageLoader,
    ) : Fetcher {
        override suspend fun fetch(): FetchResult = coroutineScope {
            val side = minOf(
                options.size.width.pxOrElse { MAX_PX }, options.size.height.pxOrElse { MAX_PX }, MAX_PX
            ).coerceAtLeast(2)
            val half = (side + 1) / 2
            val tiles = data.urls.map { url ->
                async {
                    val request = ImageUtils.collageTile(options.context, url, half)
                    when (val result = imageLoader.execute(request)) {
                        is SuccessResult -> result.image.toBitmap()
                        is ErrorResult -> throw result.throwable
                    }
                }
            }.awaitAll()
            // isSampled: a smaller collage is never reused for a bigger view (Coil 3.6.3, MemoryCacheService).
            ImageFetchResult(draw(tiles, half).asImage(), isSampled = true, dataSource = DataSource.DISK)
        }

        private fun draw(tiles: List<Bitmap>, half: Int) = createBitmap(half * 2, half * 2).applyCanvas {
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            tiles.forEachIndexed { i, tile ->
                // The middle square of a tile that is not square.
                val edge = minOf(tile.width, tile.height)
                val left = (tile.width - edge) / 2
                val top = (tile.height - edge) / 2
                val x = (i % 2) * half
                val y = (i / 2) * half
                drawBitmap(
                    tile, Rect(left, top, left + edge, top + edge), Rect(x, y, x + half, y + half), paint
                )
            }
        }

        companion object {
            private const val MAX_PX = 1080
        }
    }
}
