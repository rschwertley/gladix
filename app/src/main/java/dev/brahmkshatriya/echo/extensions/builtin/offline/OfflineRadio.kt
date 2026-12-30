package dev.brahmkshatriya.echo.extensions.builtin.offline

import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.playback.listener.RadioVersions.isStandIn
import kotlin.random.Random

/** [2026-12-28] The order of an album's, artist's or playlist's radio in the phone's library. Pure: see OfflineRadioTest. */
internal object OfflineRadio {
    private const val ALBUM_SONGS = 5
    private const val RELATED = 25
    private const val EVERY = 5
    private const val MIN_SONGS = 25

    /**
     * An album's radio: a song of the album, then its artists' songs and others mixed, with a few more of the album's songs in
     * every [EVERY]th place. With little else in the library, more of the album's songs, so that there is still a radio.
     * [related]: its artists' songs, empty when they are not in the library. [others]: random songs of the library.
     */
    fun ofAlbum(album: List<Track>, related: List<Track>, others: List<Track>, random: Random = Random): List<Track> {
        val ids = album.mapTo(HashSet()) { it.id }
        val rest = (related.distinctBy { it.id }.filter { it.id !in ids }.shuffled(random).take(RELATED) + others.filter { it.id !in ids })
            .distinctBy { it.id }.shuffled(random)
        val own = startingWith(album, album.distinctBy { it.id }.shuffled(random))
            .take(maxOf(ALBUM_SONGS, MIN_SONGS - rest.size))
        val out = ArrayList<Track>(own.size + rest.size)
        val ownLeft = ArrayDeque(own)
        val restLeft = ArrayDeque(rest)
        while (ownLeft.isNotEmpty() || restLeft.isNotEmpty()) {
            val ownTurn = out.size % EVERY == 0 || restLeft.isEmpty()
            out += if (ownTurn && ownLeft.isNotEmpty()) ownLeft.removeFirst() else restLeft.removeFirst()
        }
        return out
    }

    /** [songs] with the first one that is of [source] moved to the front, and not a re-recording if there is another. */
    fun startingWith(source: List<Track>, songs: List<Track>): List<Track> {
        val ids = source.mapTo(HashSet()) { it.id }
        val first = songs.firstOrNull { it.id in ids && !it.isStandIn() } ?: songs.firstOrNull { it.id in ids } ?: return songs
        return listOf(first) + songs.filterNot { it.id == first.id }
    }
}
