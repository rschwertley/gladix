package dev.brahmkshatriya.echo.extension.clients

import dev.brahmkshatriya.echo.common.models.Track
import kotlinx.serialization.json.JsonElement

/**
 * [2026-12-28] An answer's songs in order, each with NEXT = the id of the entry after it ("" on the last song), then [extras].
 * Each entry is parsed once; albums and radio used to parse the following one a second time, only for its id. An entry [parse] gives
 * null for is left out, and the song before it gets an empty NEXT, as before.
 */
internal fun linkedTracks(
    songs: List<JsonElement>, parse: (JsonElement) -> Track?, extras: (Track) -> Map<String, String>,
): List<Track> {
    val tracks = songs.map(parse)
    return tracks.mapIndexedNotNull { index, track ->
        track?.copy(extras = track.extras + mapOf("NEXT" to tracks.getOrNull(index + 1)?.id.orEmpty()) + extras(track))
    }
}
