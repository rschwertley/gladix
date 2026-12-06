package dev.brahmkshatriya.echo.playback.listener

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** StationLearning with a fake clock: early-skip verdict, push then drop, expiry, likes, and the per-queue reset. */
class StationLearningTest {

    private var clock = 0L
    private val learning = StationLearning<String> { clock }

    @Test fun earlyMeansUnderThirtySecondsAndUnderHalf() {
        assertTrue(StationLearning.isEarly(10_000, 200_000))
        assertFalse(StationLearning.isEarly(30_000, 200_000))
        assertFalse(StationLearning.isEarly(20_000, 30_000))
        assertTrue(StationLearning.isEarly(5_000, 0))
        assertTrue(StationLearning.isEarly(5_000, -1))
    }

    @Test fun oneEarlySkipPushesTwoDrop() {
        assertEquals(1, learning.onEarlySkip(1, "a"))
        assertEquals(setOf("a"), learning.pushed(1))
        assertTrue(learning.dropped(1).isEmpty())
        clock += 60_000
        assertEquals(2, learning.onEarlySkip(1, "a"))
        assertTrue(learning.pushed(1).isEmpty())
        assertEquals(setOf("a"), learning.dropped(1))
    }

    @Test fun skipsExpireAfterTwentyMinutes() {
        learning.onEarlySkip(1, "a")
        clock += StationLearning.PUSH_MS + 1
        assertTrue(learning.pushed(1).isEmpty())
        assertEquals(1, learning.onEarlySkip(1, "a"))
    }

    @Test fun aNewQueueForgets() {
        learning.onEarlySkip(1, "a")
        learning.onLike(1, "ext", "song")
        assertTrue(learning.pushed(2).isEmpty())
        assertTrue(learning.takeLikes(2).isEmpty())
    }

    @Test fun blankArtistIsIgnored() {
        assertEquals(0, learning.onEarlySkip(1, ""))
        assertTrue(learning.pushed(1).isEmpty())
    }

    @Test fun likesAreHandedOutOnceAndCapped() {
        repeat(StationLearning.LIKE_CAP + 2) { learning.onLike(1, "ext", "s$it") }
        val taken = learning.takeLikes(1)
        assertEquals(StationLearning.LIKE_CAP, taken.size)
        assertEquals("s2", taken.first().track)
        assertTrue(learning.takeLikes(1).isEmpty())
    }
}
