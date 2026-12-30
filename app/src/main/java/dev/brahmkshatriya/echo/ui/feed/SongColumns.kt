package dev.brahmkshatriya.echo.ui.feed

/**
 * [2026-12-28] The sums of a sideways song row (Shelf.Lists.Tracks): how its songs are split into columns, how tall it is, and which
 * song of the list a slot shows. One place, so the row (HorizontalListViewHolder), its columns (ShelfViewHolder.ThreeTracks) and
 * its heading's arrow agree. perColumn is R.integer.shelf_tracks_per_page: 3 on phone, 2 on TV.
 */
object SongColumns {
    fun <T> split(songs: List<T>, perColumn: Int): List<List<T>> = songs.chunked(perColumn)

    fun count(songs: Int, perColumn: Int): Int = (songs + perColumn - 1) / perColumn

    /** The place in the whole list of the song in [slot] (0 = top) of [column]. */
    fun position(column: Int, slot: Int, perColumn: Int): Int = column * perColumn + slot

    /** A full column, or less when the whole row has fewer songs than that. */
    fun heightPx(songs: Int, perColumn: Int, songPx: Int, gapPx: Int): Int {
        val inColumn = songs.coerceIn(1, perColumn)
        return songPx * inColumn + gapPx * (inColumn - 1)
    }
}
