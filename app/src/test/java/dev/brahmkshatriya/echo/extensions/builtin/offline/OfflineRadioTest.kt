package dev.brahmkshatriya.echo.extensions.builtin.offline

import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** [2026-12-28] Offline's radio from an album, artist or playlist. */
class OfflineRadioTest {

    private fun songs(name: String, count: Int) =
        List(count) { Track(id = "$name$it", title = "$name $it", artists = listOf(Artist(name, name))) }

    private fun List<Track>.places(name: String) = indices.filter { this[it].id.startsWith(name) }

    @Test
    fun anAlbumsRadioStartsWithItAndSpreadsAFewMoreOfItsSongs() = repeat(20) {
        val out = OfflineRadio.ofAlbum(songs("album", 12), songs("artist", 40), songs("other", 25), Random(it))
        assertEquals(listOf(0, 5, 10, 15, 20), out.places("album"))
        assertEquals(25, out.places("artist").size)
        assertEquals(25, out.places("other").size)
        assertEquals(out.size, out.distinctBy { t -> t.id }.size)
    }

    @Test
    fun theAlbumsSongsAmongTheOthersAreNotCountedTwice() {
        val album = songs("album", 8)
        val out = OfflineRadio.ofAlbum(album, album + songs("artist", 30), album + songs("other", 20), Random(3))
        assertEquals(5, out.places("album").size)
        assertEquals(out.size, out.distinctBy { it.id }.size)
    }

    @Test
    fun anArtistWhoIsNotInTheLibraryStillGivesARadio() {
        val out = OfflineRadio.ofAlbum(songs("album", 10), emptyList(), songs("other", 25), Random(1))
        assertEquals(0, out.places("album").first())
        assertEquals(30, out.size)
    }

    @Test
    fun aSmallLibraryStillGivesARadio() {
        assertEquals(10, OfflineRadio.ofAlbum(songs("album", 10), emptyList(), emptyList()).size)
        assertEquals(13, OfflineRadio.ofAlbum(songs("album", 10), emptyList(), songs("other", 3)).size)
        assertEquals(1, OfflineRadio.ofAlbum(songs("album", 1), emptyList(), emptyList()).size)
        assertTrue(OfflineRadio.ofAlbum(emptyList(), emptyList(), emptyList()).isEmpty())
    }

    @Test
    fun aPlaylistOrArtistStartsWithItsOwnSongAndLosesNothing() {
        val own = songs("own", 3)
        val mix = songs("other", 20) + own
        val out = OfflineRadio.startingWith(own, mix)
        assertEquals("own0", out.first().id)
        assertEquals(mix.map { it.id }.toSet(), out.map { it.id }.toSet())
        assertEquals(mix, OfflineRadio.startingWith(emptyList(), mix))
    }

    @Test
    fun aReRecordingIsNotFirstWhenThereIsAnother() {
        val remake = Track(id = "remake", title = "Song (Re-Recorded)")
        val plain = Track(id = "plain", title = "Other Song")
        assertEquals("plain", OfflineRadio.startingWith(listOf(remake, plain), listOf(remake, plain)).first().id)
        assertEquals("remake", OfflineRadio.startingWith(listOf(remake), songs("other", 2) + remake).first().id)
    }
}
