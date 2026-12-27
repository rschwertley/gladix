package dev.brahmkshatriya.echo.utils

import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.Track

/**
 * [2026-12-26] A PODCAST EPISODE SHOWS ITS PODCAST'S NAME WHERE A SONG SHOWS ITS ARTISTS (the user's request).
 * Episodes have no artists; their show is the track's album, of type Show (DeezerParser.toEpisode; OpenGonic the same).
 *
 * DISPLAY ONLY. Likes, radio, History and scrobbling keep reading Track.artists, which stays empty: the show's name must never be
 * taken for an artist's, so do not use this to build a search, a dedup key or anything that is saved.
 */
object PodcastShow {

    /** The show to name instead of the artists: a podcast episode's, when it has no named artist. Null for every song. */
    val Track.showAsArtist: Album?
        get() = album?.takeIf { show ->
            type == Track.Type.Podcast && show.type == Album.Type.Show && show.title.isNotBlank() &&
                artists.none { it.name.isNotBlank() }
        }

    /** The artists' names, or the show's name ([showAsArtist]). Empty for a song without artists, as before. */
    val Track.artistLine: String
        get() = showAsArtist?.title ?: artists.joinToString(", ") { it.name }

    /** Track.subtitleWithE (length and artists) with the show in the artists' place. A line the extension wrote itself stays. */
    val Track.rowLine: String?
        get() {
            val show = showAsArtist?.takeIf { subtitle == null } ?: return subtitleWithE
            return copy(artists = listOf(Artist(id = "", name = show.title))).subtitleWithE
        }
}
