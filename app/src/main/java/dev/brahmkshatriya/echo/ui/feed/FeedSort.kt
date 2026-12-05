package dev.brahmkshatriya.echo.ui.feed

import android.content.Context
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.ui.feed.FeedSort.entries
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.GLADIX_SORT_LABEL
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.EXPLICIT_MARK
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.secondLine
import dev.brahmkshatriya.echo.ui.media.MediaHeaderAdapter.Companion.toTrackString
import kotlinx.serialization.Serializable
import java.text.Collator

fun getSorts(data: List<Shelf>): List<FeedSort> {
    return entries.filter { it.shouldBeVisible(data) != null }
}

// [2026-11-08] The opt-in marker for a folder row: a Shelf.Category whose extras carry GLADIX_FOLDER = "1". Set by
// OpenGonic's folder rows and Offline's (Convertors' FileNode.toShelf). Marked rows, and only those, get the long-press
// menu (CategoryViewHolder, FolderMoreBottomSheet) and are kept first when a sort is on (FeedData.getFeedSourceData).
// Unmarked categories (Deezer's artist page, Home and Search browse grids) are unaffected by both.
const val GLADIX_FOLDER = "gladix_folder"

// [2026-11-18] FeedData.sortScope for pages opened from a marked folder row: one saved sort per extension for all of them.
const val FOLDER_SORT_SCOPE = "folders"

fun Shelf.isMarkedFolder() = this is Shelf.Category && feed != null && extras[GLADIX_FOLDER] == "1"

private fun Shelf.title() = when (this) {
    is Shelf.Category -> this.title
    is Shelf.Item -> this.media.title
    is Shelf.Lists<*> -> null
}

private fun Shelf.subtitle() = when (this) {
    is Shelf.Category -> this.subtitle
    is Shelf.Item -> this.media.subtitle
    is Shelf.Lists<*> -> null
}

private fun Shelf.builtLine() = this is Shelf.Item && (media is Album || media is Playlist)

private fun Shelf.shownLine(context: Context) =
    (if (builtLine()) (this as Shelf.Item).media.secondLine(context)?.removePrefix(EXPLICIT_MARK) else subtitle())
        ?.takeIf { it.isNotEmpty() }

// Whether the Subtitle sort is offered, without a Context: an album or playlist has a shown line when it has named
// artists / authors or a track count, or its own subtitle.
private fun Shelf.hasShownLine() = !subtitle().isNullOrEmpty() || when (val m = (this as? Shelf.Item)?.media) {
    is Album -> m.artists.any { it.name.isNotBlank() }
    is Playlist -> (!m.isEditable && m.authors.any { it.name.isNotBlank() }) || m.trackCount != null
    else -> false
}

// [2026-11-26] What a list's second line is, by the majority of its rows: album or song lists (the line is the artist, and
// FeedSort.Artists already sorts by it), playlist lists (the line is the owner), anything else (extension text). Decides
// which of Subtitle ("Details") and Creator is offered, and what a saved Subtitle sorts as (FeedSort.resolveFor). The sheet
// and the chip both go through these, on the same list (FeedData.loadedShelves), so they always agree.
enum class LineKind { ARTISTS, CREATOR, DETAILS }

// [2026-11-26] Marked folders are left out (sortRows), as in shouldBeVisible: they always sort by title.
fun List<Shelf>.lineKind(): LineKind {
    val rows = sortRows()
    var albums = 0
    var tracks = 0
    var playlists = 0
    rows.forEach {
        when ((it as? Shelf.Item)?.media) {
            is Album -> albums++
            is Track -> tracks++
            is Playlist -> playlists++
            else -> {}
        }
    }
    return when {
        albums * 2 > rows.size || tracks * 2 > rows.size -> LineKind.ARTISTS
        playlists * 2 > rows.size -> LineKind.CREATOR
        else -> LineKind.DETAILS
    }
}

// [2026-11-26] The rows a chosen sort actually orders: marked folders always sort by title (FeedData.getFeedSourceData's
// folder split), so they decide nothing about which other sorts to offer or what a list is.
private fun List<Shelf>.sortRows() = filterNot { it.isMarkedFolder() }

// [2026-11-26] An album list, by majority of sortRows: its Date sort is labelled "Release date" (FeedSort.titleFor).
private fun List<Shelf>.isAlbumList(): Boolean {
    val rows = sortRows()
    return rows.count { (it as? Shelf.Item)?.media is Album } * 2 > rows.size
}

// [2026-11-26] The owner a playlist row shows (MediaViewHolder.secondLine): null for your own (isEditable) and for one with no
// named author.
private fun Shelf.playlistOwner(): String? {
    val p = (this as? Shelf.Item)?.media as? Playlist ?: return null
    if (p.isEditable) return null
    return p.authors.map { it.name.trim() }.filter { it.isNotEmpty() }.joinToString(", ").ifEmpty { null }
}

private fun Shelf.duration() = when (this) {
    is Shelf.Category -> null
    is Shelf.Item -> when (val item = this.media) {
        is Track -> item.duration
        is Album -> item.duration
        is Playlist -> item.duration
        else -> null
    }

    is Shelf.Lists<*> -> null
}

private fun Shelf.date() = when (this) {
    is Shelf.Category -> null
    is Shelf.Item -> when (val item = this.media) {
        is Track -> item.releaseDate
        is Album -> item.releaseDate
        is Playlist -> item.creationDate
        else -> null
    }

    is Shelf.Lists<*> -> null
}

private fun Shelf.dateAdded() = when (this) {
    is Shelf.Category -> null
    is Shelf.Item -> when (val item = this.media) {
        is Track -> item.playlistAddedDate
        else -> null
    }

    is Shelf.Lists<*> -> null
}

private fun Shelf.artists() = when (this) {
    is Shelf.Category -> null
    is Shelf.Item -> when (val item = this.media) {
        is Track -> item.artists
        is EchoMediaItem.Lists -> item.artists
        else -> null
    }

    is Shelf.Lists<*> -> null
}

private fun Shelf.album() = when (this) {
    is Shelf.Category -> null
    is Shelf.Item -> when (val item = this.media) {
        is Track -> item.album
        else -> null
    }

    is Shelf.Lists<*> -> null
}

private fun Shelf.trackCount() = when (this) {
    is Shelf.Category -> null
    is Shelf.Item -> when (val item = this.media) {
        is EchoMediaItem.Lists -> item.trackCount
        else -> null
    }

    is Shelf.Lists<*> -> null
}

private fun Shelf.ifListItem(): EchoMediaItem.Lists? = when (this) {
    is Shelf.Category -> null
    is Shelf.Item -> when (media) {
        is EchoMediaItem.Lists -> media as EchoMediaItem.Lists
        else -> null
    }

    is Shelf.Lists<*> -> null
}

private fun Shelf.copy(subtitle: String) = when (this) {
    is Shelf.Category -> this.copy(subtitle = subtitle)
    // [2026-11-25] An album's relabel is marked GLADIX_SORT_LABEL so MediaViewHolder.secondLine shows it instead of
    // "artist • year". Albums only: track extras carry routing keys that are persisted, so they are left alone.
    // [CORRECTED 2026-11-25, same day] Albums AND playlists: a playlist's line is built too now ("owner • N songs"), so
    // its Date and Tracks relabels need the same marker. Tracks are still left alone, for the reason above.
    is Shelf.Item -> this.copy(
        media = media.copyMediaItem(
            subtitle = subtitle,
            extras = if (media is Album || media is Playlist) media.extras + (GLADIX_SORT_LABEL to "1")
            else media.extras
        )
    )
    is Shelf.Lists<*> -> throw IllegalStateException()
}

// Locale-aware, case- and accent-insensitive text order (Collator.PRIMARY), so "a-ha" sorts with the
// A's and "Édith" with the E's. No leading-"The" handling, by decision. A fresh Collator per sort:
// instances are not thread-safe.
private fun Context.textOrder(): Comparator<String> {
    val collator = Collator.getInstance(resources.configuration.locales[0])
    collator.strength = Collator.PRIMARY
    return Comparator { a, b -> collator.compare(a, b) }
}

// ⚠️ MISSING VALUES ARE KEPT, AFTER THE SORTED ROWS (2026-10-29). Date, Tracks, Artists and Albums used
// to DROP rows with no value, and since the GitHub #4 follow-up Play and taps queue what is shown, so the
// hidden songs stopped playing too. Duration, Subtitle and Title used to put them FIRST. `relabel`
// rewrites the subtitle of rows that have a value only; missing rows keep theirs.
// ⚠️ MISSING ROWS STAY LAST IN BOTH DIRECTIONS, the spreadsheet convention (blanks at the bottom whether
// ascending or descending). So "Reversed" is applied HERE, to the sorted rows only, and not by
// FeedData.getFeedSourceData reversing the whole result - which would have put the missing rows first.
// FeedData still reverses the list itself when Reversed is on with no sort field. FeedSort.Artists does
// the same split inline.
private fun <K : Any> List<Shelf>.sortedMissingLast(
    reversed: Boolean,
    order: Comparator<in K>,
    key: (Shelf) -> K?,
    relabel: ((Shelf, K) -> Shelf)? = null,
): List<Shelf> {
    val (has, missing) = map { it to key(it) }.partition { it.second != null }
    val sorted = has.sortedWith(compareBy<Pair<Shelf, K?>, K>(order) { it.second!! })
        .map { (shelf, k) -> relabel?.invoke(shelf, k!!) ?: shelf }
    return (if (reversed) sorted.reversed() else sorted) + missing.map { it.first }
}

// [2026-12-05] FeedSort.DateAdded's sort, outside the enum so a unit test can run it without a Context (FeedSortDateAddedTest):
// newest first, Reversed oldest first, undated rows last both ways, dated rows relabelled with their date.
internal fun List<Shelf>.sortedByDateAdded(reversed: Boolean): List<Shelf> =
    sortedMissingLast(reversed, reverseOrder(), { it.dateAdded() }) { shelf, date ->
        shelf.copy(subtitle = date.toString())
    }

enum class FeedSort(
    val title: Int,
    val sorter: Context.(List<Shelf>, reversed: Boolean) -> List<Shelf>
) {
    Title(R.string.sort_title, { list, reversed ->
        list.sortedMissingLast(reversed, textOrder(), { it.title()?.takeIf { t -> t.isNotEmpty() } })
    }),
    // [2026-11-25] Albums and playlists sort by the line actually shown (MediaViewHolder.secondLine, explicit marker
    // dropped), so the order matches the screen; everything else still sorts by its subtitle field. Every OTHER sort
    // reads model fields, not text: title, duration, date (Track/Album releaseDate, Playlist creationDate), dateAdded,
    // artists, album, trackCount.
    // [2026-11-26] Labelled "Details", not "Subtitle" (read as movie subtitles), and offered only on lists whose second line is
    // extension text (LineKind.DETAILS). Album and song lists get FeedSort.Artists instead, playlist lists get Creator. The
    // entry keeps its name because FeedSort.State is saved by name.
    Subtitle(R.string.sort_details, { list, reversed ->
        list.sortedMissingLast(reversed, textOrder(), { it.shownLine(this) })
    }),
    Duration(R.string.sort_duration, { list, reversed ->
        list.sortedMissingLast(reversed, naturalOrder(), { it.duration() })
    }),
    Date(R.string.sort_date, { list, reversed ->
        list.sortedMissingLast(reversed, naturalOrder(), { it.date() }) { shelf, date ->
            shelf.copy(subtitle = date.toString())
        }
    }),
    // Sorted, filtered and labelled by dateAdded() (Track.playlistAddedDate), matching shouldBeVisible.
    // It used date() - the release date - until 2026-10-29, so "Date added" behaved as "Date".
    // [2026-12-05] NEWEST FIRST, Reversed oldest first: "Recently added" means the latest at the top. It sorted oldest first
    // (naturalOrder), the opposite of a tab that sorts itself (ExtSortedTab: OpenGonic's DateAdded is newest first since
    // 2026-11-27), so Deezer's liked songs and OpenGonic's songs disagreed under the same chip.
    DateAdded(R.string.sort_date_added, { list, reversed -> list.sortedByDateAdded(reversed) }),
    Artists(R.string.artists, { list, reversed ->
        val (has, missing) = list.partition { !it.artists().isNullOrEmpty() }
        val sorted = has.flatMap { shelf ->
            shelf.artists().orEmpty().map {
                it to shelf.copy(subtitle = it.name)
            }
        }.sortedWith(compareBy(textOrder()) { it.first.name }).groupBy { it.first.id }
            .values.flatMap { it -> it.map { it.second } }
        (if (reversed) sorted.reversed() else sorted) + missing
    }),
    Album(R.string.albums, { list, reversed ->
        list.sortedMissingLast(reversed, textOrder(), { it.album()?.title }) { shelf, title ->
            shelf.copy(subtitle = title)
        }
    }),
    Tracks(R.string.tracks, { list, reversed ->
        list.sortedMissingLast(reversed, naturalOrder(), { it.trackCount() }) { shelf, _ ->
            shelf.copy(subtitle = shelf.ifListItem()?.toTrackString(this) ?: "???")
        }
    }),
    // [2026-11-26] Playlist lists (LineKind.CREATOR), Spotify's word. By owner name, not the shown text ("owner • N songs").
    // Playlists with no owner shown (yours, or no named author) come first as one group; then one group per owner, owners
    // A-Z. A-Z by title within every group. Reversed flips the order inside the own group and among the owners, but the own
    // group stays at the top. Rows that are not playlists stay last, as in sortedMissingLast.
    Creator(R.string.sort_creator, { list, reversed ->
        val order = textOrder()
        val (playlists, missing) = list.partition { (it as? Shelf.Item)?.media is Playlist }
        val (others, own) = playlists.partition { it.playlistOwner() != null }
        val byTitle = compareBy<Shelf, String>(order) { (it as Shelf.Item).media.title }
        val ownSorted = own.sortedWith(byTitle)
        val othersSorted = others.sortedWith(compareBy<Shelf, String>(order) { it.playlistOwner()!! }.then(byTitle))
        fun List<Shelf>.directed() = if (reversed) reversed() else this
        ownSorted.directed() + othersSorted.directed() + missing
    })
    ;

    // [2026-11-26] What a SAVED sort sorts as on this list. A Subtitle saved before 2026-11-26 follows the list's LineKind:
    // Artists on album and song lists, Creator on playlist lists, itself elsewhere. Used by FeedData.getFeedSourceData (and so
    // the chip, via appliedSortFlow) and by FeedSortBottomSheet's checked chip.
    fun resolveFor(data: List<Shelf>): FeedSort = if (this != Subtitle) this else when (data.lineKind()) {
        LineKind.ARTISTS -> Artists
        LineKind.CREATOR -> Creator
        LineKind.DETAILS -> Subtitle
    }

    // [2026-11-26] Every sort but Title is decided on sortRows (marked folders left out): folders always sort by title, so on an
    // all-folder page only Title is offered, and on a mixed page what the other rows support. Title still counts folders,
    // since Title (and Reversed) does reorder them.
    fun shouldBeVisible(data: List<Shelf>): FeedSort? {
        val rows = data.sortRows()
        val take = when (this) {
            Title -> data.any { it.title()?.isNotEmpty() ?: false }
            Subtitle -> rows.lineKind() == LineKind.DETAILS && rows.any { it.hasShownLine() }
            Creator -> rows.lineKind() == LineKind.CREATOR
            Date -> rows.any { it.date() != null }
            DateAdded -> rows.any { it.dateAdded() != null }
            Duration -> rows.any { it.duration() != null }
            Artists -> rows.any { it.artists()?.isNotEmpty() ?: false }
            Album -> rows.mapNotNull { it.album() }.toSet().size > 1
            Tracks -> rows.any { it.trackCount() != null }
        }
        return if (take) this else null
    }

    // [2026-11-26] The label for this list: Date reads "Release date" on an album list (Album.releaseDate is the release date in
    // every extension in this repo). Other lists keep "Date": song dates are a pressing date on Deezer
    // (DeezerParser.toTrack's PHYSICAL_RELEASE_DATE note) and a year on Offline, playlists use a modified date, mixed lists mix.
    fun titleFor(data: List<Shelf>): Int = if (this == Date && data.isAlbumList()) R.string.sort_release_date else title

    @Serializable
    data class State(
        val feedSort: FeedSort? = null,
        val reversed: Boolean = false,
        val save: Boolean = false,
    )
}