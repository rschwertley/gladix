package dev.brahmkshatriya.echo.playback.listener

import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.playback.listener.RadioVersions.isStandIn
import kotlin.random.Random

/**
 * [2026-12-28] THE FIRST SONG OF A RADIO STARTED FROM AN ALBUM, PLAYLIST OR ARTIST IS ONE OF ITS OWN, for every extension (the user's
 * rule). Extensions differ: Deezer starts an album's radio with a song of it, others with whatever is similar to it. Pure, so
 * RadioStartTest drives it without a player; PlayerRadio.play calls it on the first page of a station PlayerCallback.radio starts.
 * A song's radio never comes here: PlayerCallback.trackRadio plays the song itself first.
 */
internal object RadioStart {

    /** The station's first page as it is to be queued. [added]: its first song came from the album, not from the station. */
    class Page(val songs: List<Track>, val added: Boolean)

    /**
     * [page] starting with a song of [item]. In this order: as it is, when it already starts with one; with the first of the item's
     * songs that it has moved to the front; with one of [own], the item's songs as far as they are known, put in front; as it is.
     * [skipped]: songs the queue will not take (PlayerRadio's seed keys). Those, re-recordings and songs that cannot play neither
     * count as the first song nor are chosen. The copy of a chosen song further down is dropped here.
     */
    fun of(
        page: List<Track>, item: EchoMediaItem, own: List<Track>,
        random: Random = Random, skipped: (Track) -> Boolean = { false },
    ): Page {
        val ownIds = own.mapTo(HashSet()) { it.id }
        fun Track.usable() = isPlayable == Track.Playable.Yes && !isStandIn() && !skipped(this)
        fun Track.isOwn() = when (item) {
            is Artist -> isBy(item)
            is Album -> album?.id == item.id || id in ownIds
            else -> id in ownIds
        }
        // The first song the queue will take, which is the one that plays.
        if (page.firstOrNull { it.usable() }?.isOwn() == true) return Page(page, false)
        page.firstOrNull { it.usable() && it.isOwn() }?.let { first ->
            return Page(listOf(first) + page.filterNot { it.id == first.id }, false)
        }
        // An artist's page can list other artists' songs too.
        val first = own.filter { it.usable() && it.isOwn() }.randomOrNull(random) ?: return Page(page, false)
        return Page(listOf(first) + page.filterNot { it.id == first.id }, true)
    }

    private fun Track.isBy(artist: Artist): Boolean {
        val first = artists.firstOrNull() ?: return false
        if (first.id.isNotBlank() && first.id == artist.id) return true
        return RadioShaping.artistKey(first.name).let { it.isNotEmpty() && it == RadioShaping.artistKey(artist.name) }
    }

    /**
     * [2026-12-28] THE ALBUM A QUEUE PLAYED, so the radio that starts by itself after it leaves the whole album out. The songs that
     * played were already left out (RadioShaping.SessionKeys); one skipped past, or before the song that was tapped, was not. Kept
     * for one queue epoch: a radio started by hand is a new queue and may play the album. In memory only.
     */
    class FinishedAlbums {
        private var epoch = Long.MIN_VALUE
        private val albums = ArrayList<Album>()

        @Synchronized fun add(e: Long, album: Album) {
            if (e != epoch) { epoch = e; albums.clear() }
            if (albums.none { it.id == album.id }) albums += album
        }

        @Synchronized fun holds(e: Long, song: Track): Boolean = e == epoch && albums.any { song.isOn(it) }

        // By title and artist too: a server can give an album's songs another id than the album page's (OpenGonic's merged folders).
        private fun Track.isOn(finished: Album): Boolean {
            val on = album ?: return false
            if (on.id == finished.id) return true
            if (on.title.isBlank() || !on.title.trim().equals(finished.title.trim(), ignoreCase = true)) return false
            val names = finished.artists.map { RadioShaping.artistKey(it.name) }.filter { it.isNotEmpty() }
            return (artists + on.artists).any { RadioShaping.artistKey(it.name) in names }
        }
    }
}
