package dev.brahmkshatriya.echo.extension.clients

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** RadioSeeds: seed count, spread positions, liked weighting, and the front-loaded slots. */
class RadioSeedsTest {

    @Test fun seedCountIsTheSquareRootClamped() {
        assertEquals(0, RadioSeeds.seedCount(0))
        assertEquals(3, RadioSeeds.seedCount(3))
        assertEquals(4, RadioSeeds.seedCount(16))
        assertEquals(6, RadioSeeds.seedCount(30))
        assertEquals(10, RadioSeeds.seedCount(92))
        assertEquals(12, RadioSeeds.seedCount(144))
        assertEquals(12, RadioSeeds.seedCount(5000))
    }

    @Test fun positionsCoverEverySliceAndLeaveRoomForAWindow() {
        repeat(50) { seed ->
            val songs = 436
            val n = RadioSeeds.seedCount(songs)
            val pos = RadioSeeds.positions(songs, n, Random(seed))
            assertEquals(n, pos.size)
            val size = songs.toDouble() / n
            pos.forEachIndexed { i, p ->
                assertTrue(p >= (i * size).toInt())
                assertTrue(p < ((i + 1) * size).toInt())
                assertTrue(p + RadioSeeds.WINDOW <= songs)
            }
        }
    }

    @Test fun positionsInATinyListStayInRange() {
        val pos = RadioSeeds.positions(4, 4, Random(1))
        assertTrue(pos.all { it in 0..1 })
    }

    @Test fun likedIsAWeightNotAnOverride() {
        val window = listOf("liked", "x", "y")
        val r = Random(7)
        val counts = HashMap<String, Int>()
        repeat(5000) { counts.merge(RadioSeeds.pick(window, { it == "liked" }, r)!!, 1, Int::plus) }
        val liked = counts["liked"]!! / 5000.0
        // 3 / (3 + 1 + 1) = 0.6
        assertTrue("liked share $liked", liked in 0.55..0.65)
        assertTrue(counts["x"]!! > 0 && counts["y"]!! > 0)
    }

    @Test fun frontLoadPutsSeedsAtTaperingSlots() {
        assertEquals(listOf(0, 2, 5, 9, 14), RadioSeeds.frontLoadSlots(5))
        val out = RadioSeeds.frontLoad(listOf("S1", "S2", "S3"), (1..8).map { "r$it" })
        assertEquals(listOf("S1", "r1", "S2", "r2", "r3", "S3", "r4", "r5", "r6", "r7", "r8"), out)
    }

    @Test fun frontLoadWithTooFewOthersKeepsEverything() {
        val out = RadioSeeds.frontLoad(listOf("S1", "S2", "S3"), listOf("r1"))
        assertEquals(listOf("S1", "r1", "S2", "S3"), out)
    }

    @Test fun topUpIncludesAboutAQuarter() {
        assertEquals(0, RadioSeeds.includedOnTopUp(0))
        assertEquals(1, RadioSeeds.includedOnTopUp(4))
        assertEquals(3, RadioSeeds.includedOnTopUp(12))
        assertEquals(listOf(0, 4, 8), RadioSeeds.spread((0 until 12).toList(), 3))
    }
}
