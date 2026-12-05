package dev.brahmkshatriya.echo.ui.feed

import dev.brahmkshatriya.echo.common.models.Date
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Track
import org.junit.Assert.assertEquals
import org.junit.Test

/** [2026-12-05] FeedSort.DateAdded ("Recently added"): newest first, Reversed oldest first, undated rows last both ways. */
class FeedSortDateAddedTest {

    private fun row(id: String, addedMs: Long?) =
        Shelf.Item(Track(id = id, title = id, playlistAddedDate = addedMs?.let { Date(it) }))

    private val rows = listOf(
        row("mid", 2_000L),
        row("undated1", null),
        row("old", 1_000L),
        row("new", 3_000L),
        row("undated2", null),
    )

    private fun List<Shelf>.ids() = map { ((it as Shelf.Item).media as Track).id }

    @Test
    fun newestFirstByDefault() {
        assertEquals(listOf("new", "mid", "old", "undated1", "undated2"), rows.sortedByDateAdded(reversed = false).ids())
    }

    @Test
    fun reversedIsOldestFirstWithUndatedStillLast() {
        assertEquals(listOf("old", "mid", "new", "undated1", "undated2"), rows.sortedByDateAdded(reversed = true).ids())
    }
}
