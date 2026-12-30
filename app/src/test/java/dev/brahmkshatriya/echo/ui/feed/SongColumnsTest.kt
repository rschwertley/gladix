package dev.brahmkshatriya.echo.ui.feed

import org.junit.Assert.assertEquals
import org.junit.Test

/** [2026-12-28] The sideways song row: three songs per column on phone, two on TV, and the right song behind every slot. */
class SongColumnsTest {
    private val twenty = (1..20).toList()

    @Test fun twentySongsAreSevenColumnsOfThree() {
        val columns = SongColumns.split(twenty, 3)
        assertEquals(listOf(3, 3, 3, 3, 3, 3, 2), columns.map { it.size })
        assertEquals(columns.size, SongColumns.count(20, 3))
    }

    @Test fun tvKeepsTwoPerColumn() {
        assertEquals(List(10) { 2 }, SongColumns.split(twenty, 2).map { it.size })
        assertEquals(10, SongColumns.count(20, 2))
    }

    @Test fun everySlotIsItsOwnSongOnEveryColumn() {
        for (perColumn in 2..3) for (size in 1..20) {
            val songs = twenty.take(size)
            SongColumns.split(songs, perColumn).forEachIndexed { column, shown ->
                shown.forEachIndexed { slot, song ->
                    assertEquals(song, songs[SongColumns.position(column, slot, perColumn)])
                }
            }
        }
    }

    // 72dp songs, 8dp between them.
    @Test fun heightFitsTheSongs() {
        assertEquals(232, SongColumns.heightPx(20, 3, 72, 8))
        assertEquals(232, SongColumns.heightPx(3, 3, 72, 8))
        assertEquals(152, SongColumns.heightPx(2, 3, 72, 8))
        assertEquals(72, SongColumns.heightPx(1, 3, 72, 8))
    }
}
