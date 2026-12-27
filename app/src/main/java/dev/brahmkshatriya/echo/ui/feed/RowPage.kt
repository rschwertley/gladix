package dev.brahmkshatriya.echo.ui.feed

import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeedData
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Track
import kotlinx.coroutines.CancellationException

// [2026-12-26] HOW A SIDEWAYS ROW (a Linear Shelf.Lists.Tracks or Items) IS DRAWN, for every extension, by the shape of the data and
// never by extension id. Display only: the shelves, the saved copies and what radio, Combine, Unified and Android Auto read are
// untouched, because all of this happens when shelves become FeedType rows (FeedType.toFeedType).
// Seen with R9: every search tab arrives as one sideways row, so its Songs tab was 20 songs in columns of three.

/** Home's FeedData id (HomeFragment). Home can have tabs too, and its rows always stay sideways. */
const val HOME_FEED_ID = "home"

private const val OWN_ROW_PREFIX = "own-row"

// An empty page can be followed by more pages (PagedData.Concat always hands out one last key), so a few are followed.
private const val MAX_EMPTY_PAGES = 5

/** A sideways row of songs, albums, artists or playlists only: what a tab's full-width list can show in its place. */
fun Shelf.isPlainRow(): Boolean {
    if (this !is Shelf.Lists<*> || type != Shelf.Lists.Type.Linear) return false
    return when (this) {
        is Shelf.Lists.Tracks -> list.isNotEmpty()
        is Shelf.Lists.Items -> list.isNotEmpty() && list.all {
            it is Track || it is Album || it is Artist || it is Playlist
        }

        is Shelf.Lists.Categories -> false
    }
}

/** A page whose rows may be drawn as a list: it has tabs, and it is neither Home nor an artist, album, playlist or song page. */
fun FeedData.State<Feed.Data<Shelf>>.canShowRowAsList(feedId: String) =
    feedId != HOME_FEED_ID && item == null && !source?.tabs.isNullOrEmpty()

/**
 * [2026-12-26] True when all this data holds is one [isPlainRow]. Asked before the first row is shown, and the pages after the row
 * are read first, so the answer is final: a tab cannot turn from a row into a list, or back, while it loads (the 1160 and 1166
 * flash rule), and a saved copy gives the live copy's answer. Only a tab whose first page is exactly one such row waits for a
 * second page. A page that fails counts as "there is more", so the row stays sideways.
 */
suspend fun PagedData<Shelf>.isOnePlainRow(): Boolean {
    val first = loadPage(null)
    if (first.data.singleOrNull()?.isPlainRow() != true) return false
    var key = first.continuation ?: return true
    repeat(MAX_EMPTY_PAGES) {
        val page = try {
            loadPage(key)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
        if (page.data.isNotEmpty()) return false
        val next = page.continuation
        if (next == null || next == key) return true
        key = next
    }
    return false
}

/**
 * [2026-12-26] A row's own items as a full list, for its heading's arrow when the extension gives no page (Shelf.Lists.more == null):
 * the Sep 4 change to Deezer's rows (DeezerParser.toShelfItemsList), for every extension. HeaderViewHolder shows the arrow only when
 * the row holds more than fits. The page holds single items and no Shelf.Lists, so it has no heading and no arrow of its own.
 */
class RowPage(val feedId: String, val shelf: Shelf.Lists<*>, val page: Feed<Shelf>)

/**
 * Null when the row gets no such arrow: it has its own page, is not a sideways row of items, has one item, or has no title (which
 * keeps the 2026-11-27 rows without a heading as they are).
 * - [declared]: the ids of the songs the page on screen declares as one list (Feed.Buttons.customTrackList). A row holding only
 *   those opens as that list, with Play and Shuffle, so a tap there plays on from the song as it does on the row. Any other row's
 *   page declares nothing, as Deezer's see-all pages: a lone song starts Radio.
 * - THE ID IS NOT THE ROW'S. Opening a page saves it (Cached.savingFeed), and Cached.getFeedShelf gives a saved row the page saved
 *   under the row's own id as its `more`: with the row's id, our page would come back as if the extension had given one.
 */
fun Shelf.Lists<*>.ownRowPage(
    feedId: String, context: EchoMediaItem?, tabId: String?, declared: Set<String>?,
): RowPage? {
    if (more != null || type != Shelf.Lists.Type.Linear || title.isBlank()) return null
    val items: List<EchoMediaItem> = when (this) {
        is Shelf.Lists.Tracks -> list
        is Shelf.Lists.Items -> list
        is Shelf.Lists.Categories -> return null
    }
    if (items.size < 2) return null
    val songs = items.filterIsInstance<Track>().takeIf { songs ->
        !declared.isNullOrEmpty() && songs.size == items.size && songs.all { it.id in declared }
    }
    val buttons = songs?.let { Feed.Buttons(showPlayAndShuffle = true, customTrackList = it) }
    val page = Feed<Shelf>(listOf()) { _ ->
        PagedData.Single<Shelf> { items.map { Shelf.Item(it) } }.toFeedData(buttons)
    }
    return RowPage("$OWN_ROW_PREFIX-$feedId-${context?.id}-$tabId-$id", this, page)
}
