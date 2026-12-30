package dev.brahmkshatriya.echo.playback

import dev.brahmkshatriya.echo.common.helpers.Page
import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeedData
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.playback.StationSongs.inQueueOrder
import dev.brahmkshatriya.echo.playback.StationSongs.withSeedFirst
import dev.brahmkshatriya.echo.playback.listener.RadioCovers
import dev.brahmkshatriya.echo.playback.listener.RadioShaping
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** [2026-12-28] StationSongs.inQueueOrder: a radio's page shows what Up Next has, in its order. */
class StationSongsTest {

    private fun song(title: String, artist: String) =
        Track(id = title, title = title, artists = listOf(Artist(id = artist, name = artist)))

    // The user's 1218 report: OpenGonic, song radio from Sweet Caroline (Elvis Presley).
    private val seed = song("Sweet Caroline", "Elvis Presley")
    private val crunchy = song("Crunchy Granola Suite", "Neil Diamond")
    private val burning = song("Burning Love", "Elvis Presley")
    private val believin = song("Don't Stop Believin'", "Journey")
    private val cruel = song("Don't Be Cruel", "Cheap Trick")
    private val reply = listOf(crunchy, burning, believin, cruel)

    // As PlayerRadio.appendDeduped adds a station's songs behind what is queued.
    private fun List<Track>.append(songs: List<Track>): List<Track> {
        fun Track.artist() = RadioShaping.artistKey(artists.first().name)
        val title = RadioCovers.titleOf(seed)
        fun isCover(song: Track) = RadioCovers.titleOf(song) == title
        return this + RadioCovers.arrange(
            songs, { it.artist() }, ::isCover, count { !isCover(it) }, map { it.artist() }, coverLast = isCover(last())
        ).items
    }

    /** [2026-12-30] The user's 1219 report: the song by its other artist came right after it. */
    @Test fun theSameSongByOthersComesLaterOnThePageAndInUpNext() {
        val neil = song("Sweet Caroline", "Neil Diamond").copy(id = "neil")
        val station = listOf(neil) + (1..14).map { song("Other $it", "Artist $it") }
        val upNext = listOf(seed).append(station)
        assertEquals(11, upNext.indexOf(neil))
        assertEquals(station.size + 1, upNext.size)
        assertEquals(upNext, page(station.toFeed(), seed, upNext).data)
        // And before the radio is in the queue.
        assertEquals(upNext, page(station.toFeed(), seed, emptyList()).data)
    }

    // The page as MediaDetailsViewModel.seedFirst builds it.
    private fun page(station: Feed<Track>, seed: Track, queue: List<Track>) = runBlocking {
        station.withSeedFirst(seed).inQueueOrder(seed) { queue }.getPagedData(null).pagedData.loadPage(null)
    }

    private fun titles(songs: List<Track>) = songs.map { it.title }

    @Test fun sweetCarolinePageMatchesUpNext() {
        val upNext = listOf(seed).append(reply)
        assertEquals(titles(listOf(seed, crunchy, believin, cruel, burning)), titles(upNext))
        assertEquals(titles(upNext), titles(page(reply.toFeed(), seed, upNext).data))
    }

    @Test fun stationHeavyOnOneArtistMatches() {
        val heavy = (1..6).map { song("Elvis $it", "Elvis Presley") } + (1..9).map { song("Other $it", "Artist $it") }
        val upNext = listOf(seed).append(heavy)
        val station = listOf(seed) + heavy
        assertNotEquals(titles(station), titles(upNext))
        assertEquals(titles(upNext), titles(page(heavy.toFeed(), seed, upNext).data))
    }

    @Test fun movesRemovalsAndTopUpsAreFollowed() {
        val first = listOf(seed).append(reply)
        val moved = listOf(seed, burning, crunchy, believin, cruel)
        val removed = first - believin
        val toppedUp = first.append(listOf(song("Hound Dog", "Elvis Presley"), song("Africa", "Toto")))
        for (queue in listOf(moved, removed, toppedUp))
            assertEquals(titles(queue), titles(page(reply.toFeed(), seed, queue).data))
    }

    @Test fun stationReplyIsShownWhenTheRadioIsNotInTheQueue() {
        val asBefore = titles(listOf(seed) + reply)
        assertEquals(asBefore, titles(page(reply.toFeed(), seed, emptyList()).data))
        // Only the song it started from: the station's songs are still on their way.
        assertEquals(asBefore, titles(page(reply.toFeed(), seed, listOf(seed)).data))
    }

    @Test fun songsNotYetInUpNextAreNotListed() {
        val paged = Feed<Track>(emptyList()) {
            PagedData.Continuous<Track> { Page(reply, "more") }.toFeedData()
        }
        val upNext = listOf(seed).append(reply)
        val shown = page(paged, seed, upNext)
        assertEquals(titles(upNext), titles(shown.data))
        assertNull(shown.continuation)
    }

    @Test fun seedIsAddedOnlyWhenTheQueueLostIt() {
        val rest = listOf(believin, cruel, burning)
        assertEquals(titles(listOf(seed) + rest), titles(page(reply.toFeed(), seed, rest).data))
        val seedLater = listOf(burning, seed, crunchy)
        assertEquals(titles(seedLater), titles(page(reply.toFeed(), seed, seedLater).data))
    }

    @Test fun rowsKeepTheStationsOwnCopies() {
        val loaded = crunchy.copy(artists = listOf(Artist(id = "x", name = "Unknown")))
        assertSame(crunchy, StationSongs.queueRows(reply, listOf(seed, loaded), seed)!![1])
    }
}
