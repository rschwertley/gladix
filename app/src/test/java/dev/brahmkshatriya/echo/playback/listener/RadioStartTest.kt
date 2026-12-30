package dev.brahmkshatriya.echo.playback.listener

import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** [2026-12-28] A radio started from an album, playlist or artist starts with one of its songs, and one after an album never replays it. */
class RadioStartTest {

    private val abba = Artist("a1", "ABBA")
    private val arrival = Album("al1", "Arrival", artists = listOf(abba))
    private val playlist = Playlist("p1", "Mine", false)

    private fun song(title: String, artist: Artist = Artist("x", "Other"), album: Album? = null) =
        Track(id = title, title = title, artists = listOf(artist), album = album)

    private val tiger = song("Tiger", abba, arrival)
    private val money = song("Money", abba, arrival)
    private val station = listOf(song("One"), song("Two"), song("Three"))

    private fun ids(page: RadioStart.Page) = page.songs.map { it.id }

    @Test
    fun aStationThatStartsWithTheAlbumIsLeftAlone() {
        val page = listOf(tiger) + station
        val out = RadioStart.of(page, arrival, listOf(money))
        assertSame(page, out.songs)
        assertFalse(out.added)
    }

    @Test
    fun theAlbumsSongInTheStationComesFirstWithoutItsListBeingKnown() {
        val out = RadioStart.of(station + tiger, arrival, emptyList())
        assertEquals(listOf("Tiger", "One", "Two", "Three"), ids(out))
        assertFalse(out.added)
    }

    @Test
    fun aStationWithoutTheAlbumGetsOneOfItsSongsInFront() {
        val out = RadioStart.of(station, arrival, listOf(tiger, money), Random(1))
        assertTrue(ids(out).first() in setOf("Tiger", "Money"))
        assertEquals(listOf("One", "Two", "Three"), ids(out).drop(1))
        assertTrue(out.added)
    }

    @Test
    fun anAlbumWhoseSongsAreNotHereInTimeStartsAsBefore() {
        val out = RadioStart.of(station, arrival, emptyList())
        assertSame(station, out.songs)
        assertFalse(out.added)
    }

    @Test
    fun aStationWithNoSongsStillStartsWithTheAlbum() {
        assertEquals(listOf("Tiger"), ids(RadioStart.of(emptyList(), arrival, listOf(tiger))))
    }

    @Test
    fun aPlaylistStartsWithOneOfItsSongs() {
        val mine = song("Mine")
        assertEquals("Mine", ids(RadioStart.of(station + mine, playlist, listOf(mine))).first())
        assertEquals(listOf("One", "Two", "Three"), ids(RadioStart.of(station, playlist, emptyList())))
    }

    @Test
    fun anArtistStartsWithTheirOwnSongAndNotAnothersFromTheirPage() {
        val byName = song("Fernando", Artist("other id", " abba "))
        assertEquals("Fernando", ids(RadioStart.of(station + byName, abba, emptyList())).first())
        val own = listOf(song("Someone Else"), tiger)
        assertEquals("Tiger", ids(RadioStart.of(station, abba, own)).first())
    }

    @Test
    fun aReRecordingAnUnplayableSongAndOneTheQueueWouldDropAreNeverTheFirst() {
        val remake = song("Tiger (Re-Recorded)", abba, arrival)
        val dead = money.copy(id = "dead", isPlayable = Track.Playable.No("gone"))
        val taken = song("Taken", abba, arrival)
        val own = listOf(remake, dead, taken, tiger)
        repeat(20) {
            val out = RadioStart.of(listOf(remake) + station, arrival, own, Random(it)) { t -> t.id == "Taken" }
            assertEquals("Tiger", ids(out).first())
        }
        assertFalse(RadioStart.of(station, arrival, listOf(remake)).added)
    }

    @Test
    fun theFirstSongStaysFirstAndArtistsStaySpacedWhenQueued() {
        val more = listOf(song("A", abba), song("B", abba), song("C"), song("D", Artist("d", "D")), song("E", Artist("e", "E")))
        val out = RadioStart.of(more, arrival, listOf(tiger)).songs
        val queued = RadioShaping.space(out, { RadioShaping.artistKey(it.artists.first().name) }, emptyList()).items
        assertEquals("Tiger", queued.first().id)
        assertEquals(out.map { it.id }.toSet(), queued.map { it.id }.toSet())
        assertTrue(queued.drop(1).take(3).none { it.artists.first().name == "ABBA" })
    }

    @Test
    fun theRadioAfterAnAlbumLeavesTheWholeAlbumOut() {
        val finished = RadioStart.FinishedAlbums()
        finished.add(5, arrival)
        assertTrue(finished.holds(5, tiger))
        assertTrue(finished.holds(5, song("Dum Dum", abba, Album("folder 2", "arrival", artists = listOf(abba)))))
        assertFalse(finished.holds(5, song("Waterloo", abba, Album("al2", "Waterloo", artists = listOf(abba)))))
        assertFalse(finished.holds(5, song("Hello", album = Album("al3", "Arrival", artists = listOf(Artist("j", "Journey"))))))
        assertFalse(finished.holds(5, song("Loose")))
    }

    @Test
    fun aNewQueueMayPlayTheAlbumAgain() {
        val finished = RadioStart.FinishedAlbums()
        finished.add(5, arrival)
        assertFalse(finished.holds(6, tiger))
        finished.add(6, Album("al2", "Waterloo"))
        assertFalse(finished.holds(6, tiger))
    }
}
