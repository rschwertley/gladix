package dev.brahmkshatriya.echo.ui.feed

import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension.Companion.EXTENSION_ID
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonClassDiscriminator

@OptIn(ExperimentalSerializationApi::class)
@JsonClassDiscriminator("clazzType")
@Serializable
sealed interface FeedType {

    enum class Enum {
        Header, HorizontalList,
        Category, CategoryGrid,
        Media, MediaGrid,
        Video, VideoHorizontal,
    }

    val feedId: String
    val id: String
    val type: Enum
    val extId: String
    @Suppress("RedundantNullableReturnType")
    val extras: Map<String, String>?

    val extensionId: String
        get() = extras?.let {
            if (it["cached"] == "true") it[EXTENSION_ID] else null
        } ?: extId

    val context: EchoMediaItem?
    val tabId: String?

    @Serializable
    data class Header(
        override val feedId: String,
        override val extId: String,
        override val context: EchoMediaItem?,
        override val tabId: String?,
        override val id: String,
        val title: String,
        val subtitle: String? = null,
        @Transient val more: Feed<Shelf>? = null,
        val tracks: List<Track>? = null,
        // [2026-12-26] The row's own items as a page, only when [more] is null (RowPage). HeaderViewHolder decides if it shows.
        @Transient val ownRow: RowPage? = null,
    ) : FeedType {
        override val type = Enum.Header
        override val extras: Map<String, String>? = null
    }

    @Serializable
    data class Category(
        override val feedId: String,
        override val extId: String,
        override val context: EchoMediaItem?,
        override val tabId: String?,
        val shelf: Shelf.Category,
        override val type: Enum = Enum.Category,
    ) : FeedType {
        override val id = shelf.id
        override val extras: Map<String, String>? = shelf.extras
    }

    @Serializable
    data class Media(
        override val feedId: String,
        override val extId: String,
        override val context: EchoMediaItem?,
        override val tabId: String?,
        val item: EchoMediaItem,
        val number: Long?,
        val row: ListRow? = null,
    ) : FeedType {
        override val id = item.id
        override val type: Enum = Enum.Media
        override val extras: Map<String, String>? = item.extras
    }

    /**
     * [2026-12-26] The sideways row a full-width item came from, when a tab's only row is drawn as a list (toFeedType's rowAsList):
     * [id] and [title] for the Library label, as ShelfViewHolder's cards pass them, and [songs] true for a Shelf.Lists.Tracks, whose
     * tap hands over the whole row (FeedAdapter.getAllTracks). The id is left out of equals: R9 puts the time in it, so every
     * row would otherwise be redrawn when the live copy replaces the saved one.
     */
    @Serializable
    class ListRow(val id: String, val title: String, val songs: Boolean) {
        override fun equals(other: Any?) = other is ListRow && other.title == title && other.songs == songs
        override fun hashCode() = 31 * title.hashCode() + songs.hashCode()
    }

    @Serializable
    data class Video(
        override val feedId: String,
        override val extId: String,
        override val context: EchoMediaItem?,
        override val tabId: String?,
        val item: Track,
        override val type: Enum = Enum.Video,
    ) : FeedType {
        override val id = item.id
        override val extras: Map<String, String>? = item.extras
    }

    @Serializable
    data class MediaGrid(
        override val feedId: String,
        override val extId: String,
        override val context: EchoMediaItem?,
        override val tabId: String?,
        val item: EchoMediaItem,
        val number: Int? = null,
    ) : FeedType {
        override val id = item.id
        override val type: Enum = Enum.MediaGrid
        override val extras: Map<String, String>? = item.extras
    }

    @Serializable
    data class HorizontalList(
        override val feedId: String,
        override val extId: String,
        override val context: EchoMediaItem?,
        override val tabId: String?,
        val shelf: Shelf.Lists<*>,
    ) : FeedType {
        override val id = shelf.id
        override val type = Enum.HorizontalList
        override val extras: Map<String, String>? = shelf.extras
    }

    companion object {
        fun List<Shelf>.toFeedType(
            feedId: String,
            extId: String,
            context: EchoMediaItem?,
            tabId: String?,
            noVideos: Boolean = false,
            start: Long = 0,
            isTv: Boolean = false,
            // [2026-12-26] These three: see RowPage.kt. rowAsList = this page is one sideways row, to be drawn as a list.
            // ownRowPages = offer a row's own items as its page; the live copy only, because a saved copy cannot tell "no page" from
            // "a page not saved" (Shelf.Lists.more is @Transient), and the extension's page must win where there is one.
            rowAsList: Boolean = false,
            ownRowPages: Boolean = false,
            declared: Set<String>? = null,
            // [2026-12-28] The TV player's Info panel: every item is a full-width row (see [asRow]).
            oneColumn: Boolean = false,
        ): List<FeedType> = mapIndexed { index, shelf ->

            when (shelf) {
                is Shelf.Category -> if (shelf.feed == null) listOf(
                    Header(
                        feedId, extId, context, tabId, shelf.id, shelf.title, shelf.subtitle,
                    )
                ) else listOf(Category(feedId, extId, context, tabId, shelf))

                is Shelf.Item -> when (val item = shelf.media) {
                    is Track -> if (!noVideos) when (item.type) {
                        Track.Type.Video -> listOf(Video(feedId, extId, context, tabId, item))
                        Track.Type.HorizontalVideo -> listOf(
                            Video(feedId, extId, context, tabId, item, Enum.VideoHorizontal)
                        )

                        else -> listOf(Media(feedId, extId, context, tabId, item, null))
                    } else {
                        val index = start + index
                        listOf(Media(feedId, extId, context, tabId, item, index))
                    }

                    else -> listOf(Media(feedId, extId, context, tabId, item, null))
                }

                is Shelf.Lists<*> -> {
                    // TV-only: drop the category preview's expand arrow — categories are browse
                    // suggestions and the 6-item preview (capped below via shelf.more, unaffected) is
                    // plenty on TV. Other shelves (media/tracks) keep their "see all" arrow on TV.
                    val more = if (isTv && shelf is Shelf.Lists.Categories) null else shelf.more
                    val tracks = if (shelf is Shelf.Lists.Tracks) shelf.list else null
                    // [2026-11-27] NO HEADER ROW WHEN IT WOULD DRAW NOTHING (1191, an extension's Home): a carousel sent with no title,
                    // no subtitle, no "see all" and no shuffle got a Header whose HeaderViewHolder.bind hides every child, leaving
                    // item_shelf_header's 48dp minHeight blank (a device dump showed it: an empty 126 px row above the All songs /
                    // Liked songs / Folders chips). Any extension. Linear shelves only: the HorizontalList that follows is its own
                    // row type, so tap runs (FeedAdapter.getAllTracks splits on type changes) are unchanged. A Grid shelf keeps its
                    // Header, which is what separates its cells from a neighbouring grid's run.
                    val drawsNothing = shelf.title.isEmpty() && shelf.subtitle.isNullOrEmpty() && more == null && tracks == null
                    // [2026-12-26] The whole tab is this one row: its heading, then one full-width row per item, without numbers.
                    val asList = rowAsList && size == 1 && shelf.isPlainRow()
                    val ownRow = if (ownRowPages && !asList) shelf.ownRowPage(feedId, context, tabId, declared) else null
                    val header: List<FeedType> = if (shelf.type == Shelf.Lists.Type.Linear && drawsNothing) listOf() else listOf(
                        Header(
                            feedId, extId, context, tabId,
                            shelf.id, shelf.title, shelf.subtitle, more, tracks, ownRow
                        )
                    )
                    if (asList) {
                        val row = ListRow(shelf.id, shelf.title, shelf is Shelf.Lists.Tracks)
                        header + shelf.list.filterIsInstance<EchoMediaItem>().map {
                            Media(feedId, extId, context, tabId, it, null, row)
                        }
                    } else header + if (shelf.type == Shelf.Lists.Type.Linear) listOf(
                    HorizontalList(feedId, extId, context, tabId, shelf)
                )
                else when (shelf) {
                    // Cap the on-tab grid PREVIEW to 6 (3 rows of 2). shelf.more != null means
                    // there's an expand target, i.e. this is a preview; the expanded view is a
                    // separate feed of individual Shelf.Category items (Enum.Category, different
                    // branch, more == null) and is never capped here.
                    is Shelf.Lists.Categories ->
                        (if (shelf.more != null) shelf.list.take(6) else shelf.list).map {
                            Category(feedId, extId, context, tabId, it, Enum.CategoryGrid)
                        }

                    is Shelf.Lists.Items -> shelf.list.map {
                        MediaGrid(feedId, extId, context, tabId, it)
                    }

                    // [2026-11-21] `index`, 0-based, NOT `index + 1`: MediaGridViewHolder.bind adds 1 for display, as the Media
                    // branch above and ItemShelfMediaBinding.bind do (0-based number, +1 at the holder). Passing index + 1 here
                    // added it twice, so a Grid track shelf started at "2." (seen on an extension's top songs, 2026-11-21). Both + 1s
                    // were upstream's (f6f35c18). Only Grid track shelves reach this branch; Linear ones are HorizontalList, which
                    // numbers its own way, and no shelf in this tree is one (Deezer's artist Top and Offline's are Linear).
                    // [CORRECTED 2026-11-21] Deezer's artist Top is not a track shelf at all: it is a Linear Shelf.Lists.Items
                    // (DeezerArtistClient), so it never reaches this `when`. Offline's track shelves are Linear Shelf.Lists.Tracks.
                    is Shelf.Lists.Tracks -> shelf.list.mapIndexed { index, item ->
                        MediaGrid(feedId, extId, context, tabId, item, index)
                    }
                }
                }
            }
        }.flatten().let { rows -> if (isTv) rows.map { it.asRow(oneColumn) } else rows }

        /**
         * [2026-12-28] TV: a song is always a full-width row, so one sent in a grid is not drawn as a cover card among others. In the
         * player's panel ([all]) every other card is a row too. The rows' width is FeedAdapter.getSpanSize's.
         */
        internal fun FeedType.asRow(all: Boolean): FeedType = when {
            this is MediaGrid && (all || item is Track) -> Media(feedId, extId, context, tabId, item, number?.toLong())
            this is Video && all && type == Enum.VideoHorizontal -> copy(type = Enum.Video)
            else -> this
        }
    }
}