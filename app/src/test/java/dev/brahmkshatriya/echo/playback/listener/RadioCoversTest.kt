package dev.brahmkshatriya.echo.playback.listener

import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [2026-12-30] RadioCovers: the starting song sung by others plays later, and never twice in a row. "C" marks a cover here. */
class RadioCoversTest {

    private fun others(range: IntRange) = range.map { "s$it" }
    private fun artist(song: String) = song.substringAfter('/', "")
    private fun isCover(song: String) = song.startsWith("C")

    private fun arrange(
        songs: List<String>, behind: Int = 0, tail: List<String> = emptyList(), pushed: Set<String> = emptySet(),
        coverLast: Boolean = true, queued: List<String> = emptyList(),
    ) = RadioCovers.arrange(songs, ::artist, ::isCover, behind, tail, pushed, coverLast, queued)

    @Test fun tenOtherSongsPlayFirst() {
        val out = arrange(listOf("C1") + others(1..15))
        assertEquals(others(1..10) + "C1" + others(11..15), out.items)
        assertTrue(out.early.isEmpty())
    }

    @Test fun aCoverAlreadyFarDownStays() {
        val songs = others(1..12) + "C1" + others(13..15)
        assertEquals(songs, arrange(songs).items)
    }

    @Test fun aShortListPutsItLast() {
        val out = arrange(listOf("s1", "C1", "s2", "s3"))
        assertEquals(listOf("s1", "s2", "s3", "C1"), out.items)
        assertEquals(listOf("C1"), out.early)
    }

    @Test fun twoCoversAreNeverNextToEachOther() {
        assertEquals(others(1..10) + "C1" + "s11" + "C2" + "s12", arrange(listOf("C1", "C2") + others(1..12)).items)
        assertEquals(listOf("s1", "s2", "C1", "s3", "C2"), arrange(listOf("C1", "C2", "s1", "s2", "s3")).items)
        // Nor behind one that ends the queue.
        assertEquals(listOf("s1", "C1", "s2"), arrange(listOf("C1", "s1", "s2"), behind = 10).items)
    }

    @Test fun nothingIsDroppedWithoutOtherSongs() {
        assertEquals(listOf("C1", "C2"), arrange(listOf("C1", "C2")).items)
    }

    @Test fun songsQueuedEarlierCount() {
        assertEquals(others(1..4) + "C1" + others(5..8), arrange(listOf("C1") + others(1..8), behind = 6, coverLast = false).items)
        val songs = listOf("s1", "C1", "s2")
        assertEquals(songs, arrange(songs, behind = 10, coverLast = false).items)
    }

    @Test fun aTopUpMovesACoverThatWasTooEarly() {
        val out = arrange(others(4..14), behind = 3, coverLast = false, queued = listOf("C1"))
        assertEquals(others(4..10) + "C1" + others(11..14), out.items)
        assertTrue(out.early.isEmpty())
    }

    @Test fun aCoverKeepsTheArtistSpacing() {
        val songs = listOf("C1/neil") + others(1..9) + "s10/neil" + others(11..16)
        val out = arrange(songs).items
        assertEquals(songs.size, out.size)
        assertTrue(out.indexOf("C1/neil") - out.indexOf("s10/neil") >= RadioShaping.ARTIST_GAP)
    }

    @Test fun withoutCoversItIsTheSpacingAlone() {
        val songs = listOf("a/x", "b/x", "c/y", "d/z", "e/w")
        assertEquals(RadioShaping.space(songs, ::artist, listOf("y")).items, arrange(songs, tail = listOf("y")).items)
    }

    private fun song(title: String, artist: String) = Track(id = "$title $artist", title = title, artists = listOf(Artist(artist, artist)))
    private val elvis = song("Sweet Caroline", "Elvis Presley")
    private val neil = song("Sweet Caroline (Remastered)", "Neil Diamond")

    @Test fun pagesCountOn() {
        val pages = RadioCovers.Pages(elvis)
        val rest = (1..12).map { song("Other $it", "Artist $it") }
        val (first, seen) = pages.next(listOf(neil) + rest.take(4), pages.start(seedShown = true))
        assertEquals(rest.take(4) + neil, first)
        val (second, _) = pages.next(listOf(song("Sweet Caroline", "DJ Otzi")) + rest.drop(4), seen)
        assertEquals("Sweet Caroline", second[6].title)
    }

    @Test fun theStartIsAskedOncePerQueue() {
        val queue = RadioCovers.InQueue()
        assertEquals(elvis, queue.startOf(1) { elvis })
        assertEquals(elvis, queue.startOf(1) { neil })
        assertNull(queue.startOf(2) { null })
        assertNull(queue.startOf(2) { neil })
    }

    @Test fun aCoverTheUserMovedStays() {
        val queue = RadioCovers.InQueue()
        queue.placed(1, neil, isEarly = true, behind = 0)
        assertTrue(queue.isEarly(1, neil, behind = 0))
        assertFalse(queue.isEarly(1, neil, behind = 2))
        assertFalse(queue.isEarly(2, neil, behind = 0))
    }
}
