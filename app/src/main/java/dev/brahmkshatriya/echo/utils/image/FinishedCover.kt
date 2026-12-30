package dev.brahmkshatriya.echo.utils.image

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.graphics.applyCanvas
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withTranslation
import coil3.size.Size
import coil3.transform.Transformation
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Shelf

/**
 * [2026-12-30] A PLAYLIST COVER BEHIND A SIGNED ADDRESS THAT RUNS OUT. Any extension may send these extras on a Playlist:
 * - [EXTRA]: the image's address. What follows its "?" is only a signature: the image is stored without it, so a new signature does
 *   not download it again. The Playlist's own `cover` must be a lasting picture: it is shown when this one does not load.
 * - [NAME]: "1" when the image leaves its top left empty for the playlist's name, which the app then writes on the big covers.
 * - [UNTIL]: when the address stops working, in epoch milliseconds. Absent: never.
 * - [PENDING]: "1" while the address is not known yet. The app shows the row without it, then sends the item to the extension's
 *   loadPlaylist with [AWAIT], which waits for it and returns the item with the extras above (FeedData.findLateCovers).
 * ⚠ The signature can hold the account's id: never log this address, put it in a report or share it. No toString for that reason.
 */
class FinishedCover private constructor(val url: String, val name: String?, private val untilMs: Long?) {

    val key get() = url.substringBefore('?')

    /** For the car, which loads the address itself, so a dead one could not be replaced there. */
    val urlForCar get() = url.takeIf { untilMs == null || System.currentTimeMillis() + CAR_MARGIN_MS < untilMs }

    companion object {
        private const val EXTRA = "gladix_cover"
        private const val NAME = "gladix_cover_name"
        private const val UNTIL = "gladix_cover_until"
        private const val PENDING = "gladix_cover_pending"
        const val AWAIT = "gladix_cover_await"
        private const val CAR_MARGIN_MS = 60 * 60 * 1000L

        fun of(item: EchoMediaItem): FinishedCover? {
            val extras = (item as? Playlist)?.extras ?: return null
            val url = extras[EXTRA]?.takeIf { it.isNotBlank() } ?: return null
            return FinishedCover(url, item.title.takeIf { extras[NAME] == "1" && it.isNotBlank() }, extras[UNTIL]?.toLongOrNull())
        }

        fun isPending(item: EchoMediaItem) = item is Playlist && item.extras[PENDING] == "1"

        /**
         * The item with the cover [covers] has for it, if it still waits for one. Only for the same playlist showing the same picture:
         * a daily mix keeps its id when its songs, and so its cover, change.
         */
        fun <T : EchoMediaItem> T.withLateCover(covers: Map<String, Playlist>): T {
            if (covers.isEmpty() || this !is Playlist || !isPending(this)) return this
            val late = covers[id]?.takeIf { it.cover == cover } ?: return this
            val found = late.extras.filterKeys { it == EXTRA || it == NAME || it == UNTIL }
            @Suppress("UNCHECKED_CAST")
            return copy(extras = extras - PENDING + found) as T
        }

        fun Shelf.withLateCovers(covers: Map<String, Playlist>): Shelf = when (this) {
            is Shelf.Item -> copy(media = media.withLateCover(covers))
            is Shelf.Lists.Items -> copy(list = list.map { it.withLateCover(covers) })
            else -> this
        }

        fun List<Shelf>.playlists(): List<Playlist> = flatMap { shelf ->
            when (shelf) {
                is Shelf.Item -> listOfNotNull(shelf.media as? Playlist)
                is Shelf.Lists.Items -> shelf.list.filterIsInstance<Playlist>()
                else -> emptyList()
            }
        }
    }

    /**
     * Writes the name in the empty top left: bold black, at most two lines, as large as fits without breaking a word. Drawn at [sidePx],
     * not at the image's or the view's size, so the letters are sharp and every view of that kind shares one picture.
     */
    class NameTransformation(private val name: String, private val sidePx: Int) : Transformation() {
        override val cacheKey = "CoverName-$sidePx-$name"

        override suspend fun transform(input: Bitmap, size: Size): Bitmap = createBitmap(sidePx, sidePx).applyCanvas {
            val edge = minOf(input.width, input.height)
            val left = (input.width - edge) / 2
            val top = (input.height - edge) / 2
            val side = sidePx.toFloat()
            drawBitmap(
                input, Rect(left, top, left + edge, top + edge), RectF(0f, 0f, side, side), Paint(Paint.FILTER_BITMAP_FLAG)
            )
            val text = fitted((side * WIDTH).toInt())
            withTranslation(side * MARGIN, side * MARGIN) { text.draw(this) }
        }

        private fun fitted(width: Int): StaticLayout {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }
            val words = name.split(' ')
            var part = LARGEST
            while (true) {
                paint.textSize = sidePx * part
                val layout = StaticLayout.Builder.obtain(name, 0, name.length, paint, width)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setIncludePad(false)
                    .setMaxLines(if (part <= SMALLEST) MAX_LINES else Int.MAX_VALUE)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .build()
                val fits = layout.lineCount <= MAX_LINES && words.all { paint.measureText(it) <= width }
                if (fits || part <= SMALLEST) return layout
                part -= STEP
            }
        }

        // Parts of the cover's side. Chosen by eye for the empty corner, not measured from the image.
        private companion object {
            const val MARGIN = 0.07f
            const val WIDTH = 0.6f
            const val LARGEST = 0.13f
            const val SMALLEST = 0.06f
            const val STEP = 0.005f
            const val MAX_LINES = 2
        }
    }
}
