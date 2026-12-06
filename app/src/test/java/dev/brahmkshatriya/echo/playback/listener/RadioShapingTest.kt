package dev.brahmkshatriya.echo.playback.listener

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** RadioShaping: artist spacing (lossless, stable), the weak top-up test, and the per-queue song keys. */
class RadioShapingTest {

    private fun space(items: List<String>, tail: List<String> = emptyList(), pushed: Set<String> = emptySet()) =
        RadioShaping.space(items, { it.substringBefore('-') }, tail, pushed)

    private fun artistsOf(list: List<String>) = list.map { it.substringBefore('-') }

    private fun assertGap(list: List<String>, gap: Int = RadioShaping.ARTIST_GAP) {
        val a = artistsOf(list)
        for (i in a.indices) for (j in i + 1 until minOf(a.size, i + gap)) {
            assertTrue("artist ${a[i]} at $i and $j: $list", a[i] != a[j])
        }
    }

    @Test fun alreadySpacedIsUnchanged() {
        val items = listOf("a-1", "b-1", "c-1", "d-1", "a-2", "b-2")
        val out = space(items)
        assertEquals(items, out.items)
        assertEquals(0, out.moved)
    }

    @Test fun clusteredArtistIsSpreadAndNothingIsDropped() {
        val items = listOf("a-1", "a-2", "a-3", "b-1", "c-1", "d-1", "e-1", "f-1", "g-1", "h-1")
        val out = space(items)
        assertEquals(items.toSet(), out.items.toSet())
        assertEquals(items.size, out.items.size)
        assertGap(out.items)
        assertEquals("a-1", out.items.first())
        assertEquals(2, out.moved)
    }

    @Test fun firstSongOfAFreshQueueStaysFirst() {
        val out = space(listOf("seed-1", "seed-2", "x-1", "y-1"))
        assertEquals("seed-1", out.items.first())
    }

    @Test fun tailCountsAsAlreadyPlaced() {
        val out = space(listOf("a-9", "b-1", "c-1", "d-1"), tail = listOf("z", "y", "a"))
        // The tail's "a" is the last song queued, so a-9 needs three others after it first.
        assertEquals(listOf("b-1", "c-1", "d-1", "a-9"), out.items)
    }

    @Test fun songsThatNeverFitKeepTheirOrderAtTheEnd() {
        val out = space(listOf("a-1", "a-2", "a-3"))
        assertEquals(listOf("a-1", "a-2", "a-3"), out.items)
        assertEquals(2, out.moved)
    }

    @Test fun pushedArtistGoesLast() {
        val out = space(listOf("p-1", "a-1", "b-1", "c-1"), pushed = setOf("p"))
        assertEquals(listOf("a-1", "b-1", "c-1", "p-1"), out.items)
        assertEquals(1, out.pushed)
    }

    @Test fun blankArtistIsNeverHeldBack() {
        val out = RadioShaping.space(listOf("", "", "", "a"), { it }, emptyList())
        assertEquals(listOf("", "", "", "a"), out.items)
        assertEquals(0, out.moved)
    }

    @Test fun weakNeedsASpentStationAndTwoToFourSongs() {
        assertTrue(RadioShaping.isWeak(appended = 2, exhausted = true, failed = false))
        assertTrue(RadioShaping.isWeak(appended = 4, exhausted = true, failed = false))
        assertFalse(RadioShaping.isWeak(appended = 5, exhausted = true, failed = false))
        // Thin's territory, not weak's.
        assertFalse(RadioShaping.isWeak(appended = 1, exhausted = true, failed = false))
        assertFalse(RadioShaping.isWeak(appended = 0, exhausted = true, failed = false))
        // A healthy small page with a continuation is not weak (isThin's note).
        assertFalse(RadioShaping.isWeak(appended = 3, exhausted = false, failed = false))
        assertFalse(RadioShaping.isWeak(appended = 3, exhausted = true, failed = true))
    }

    @Test fun sessionKeysResetOnANewEpochAndAreBounded() {
        val keys = RadioShaping.SessionKeys(cap = 3)
        keys.addAll(1, listOf("a", "b"))
        assertTrue(keys.containsAny(1, listOf("x", "a")))
        assertFalse(keys.containsAny(2, listOf("a")))
        assertEquals(0, keys.size(2))
        keys.addAll(2, listOf("a", "b", "c", "d"))
        assertEquals(3, keys.size(2))
        assertFalse(keys.containsAny(2, listOf("a")))
        assertTrue(keys.containsAny(2, listOf("d")))
    }

    @Test fun artistKeyIsCaseAndSpaceInsensitive() {
        assertEquals("the frogmen", RadioShaping.artistKey("  The Frogmen "))
        assertEquals("", RadioShaping.artistKey(null))
    }
}
