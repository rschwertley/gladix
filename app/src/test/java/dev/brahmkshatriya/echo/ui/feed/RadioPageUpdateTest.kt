package dev.brahmkshatriya.echo.ui.feed

import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListUpdateCallback
import dev.brahmkshatriya.echo.common.models.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [2026-12-28] An open radio page that updates changes only the rows that differ (FeedAdapter.DiffCallback, as Paging compares lists). */
class RadioPageUpdateTest {

    private fun rows(vararg titles: String) = titles.mapIndexed { i, title ->
        FeedType.Media("page", "ext", null, null, Track(id = title, title = title), i.toLong())
    }

    private class Changes : ListUpdateCallback {
        var inserted = 0
        var removed = 0
        var moved = 0
        val payloads = mutableListOf<Any?>()
        override fun onInserted(position: Int, count: Int) { inserted += count }
        override fun onRemoved(position: Int, count: Int) { removed += count }
        override fun onMoved(fromPosition: Int, toPosition: Int) { moved++ }
        override fun onChanged(position: Int, count: Int, payload: Any?) { repeat(count) { payloads += payload } }
    }

    private fun changes(old: List<FeedType>, new: List<FeedType>) = Changes().also {
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = new.size
            override fun areItemsTheSame(o: Int, n: Int) = FeedAdapter.DiffCallback.areItemsTheSame(old[o], new[n])
            override fun areContentsTheSame(o: Int, n: Int) = FeedAdapter.DiffCallback.areContentsTheSame(old[o], new[n])
            override fun getChangePayload(o: Int, n: Int) = FeedAdapter.DiffCallback.getChangePayload(old[o], new[n])
        }, true).dispatchUpdatesTo(it)
    }

    @Test fun sameSongsChangeNothing() {
        val c = changes(rows("a", "b", "c"), rows("a", "b", "c"))
        assertEquals(listOf(0, 0, 0, 0), listOf(c.inserted, c.removed, c.moved, c.payloads.size))
    }

    @Test fun topUpOnlyAddsRows() {
        val c = changes(rows("a", "b", "c"), rows("a", "b", "c", "d", "e"))
        assertEquals(listOf(2, 0, 0, 0), listOf(c.inserted, c.removed, c.moved, c.payloads.size))
    }

    @Test fun movedSongMovesItsRowAndRenumbersTheOnesBetween() {
        val c = changes(rows("a", "b", "c", "d", "e"), rows("a", "c", "d", "b", "e"))
        assertEquals(listOf(0, 0, 1), listOf(c.inserted, c.removed, c.moved))
        assertEquals(3, c.payloads.size)
        c.payloads.forEach { assertNotNull(it) }
    }

    @Test fun removedSongTakesOnlyItsRow() {
        val c = changes(rows("a", "b", "c", "d"), rows("a", "c", "d"))
        assertEquals(listOf(0, 1, 0), listOf(c.inserted, c.removed, c.moved))
        assertTrue(c.payloads.size == 2 && c.payloads.all { it != null })
    }
}
