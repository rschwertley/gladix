package dev.brahmkshatriya.echo.extension.clients

import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.extension.DeezerParser
import dev.brahmkshatriya.echo.extension.DeezerSession
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** [2026-12-28] linkedTracks against the code it replaced, which is kept here word for word, on the real parser. */
class LinkedTracksTest {

    private val parser = DeezerParser(DeezerSession())
    private var parsed = 0

    private fun JsonElement.safeObj(): JsonObject? = runCatching { jsonObject }.getOrNull()
    private fun JsonObject.toTrack(): Track = parser.run { parsed++; this@toTrack.toTrack() }

    // DeezerAlbumClient.loadTracks as it was.
    private fun oldAlbum(dataArray: List<JsonElement>, albumId: String) = dataArray.mapIndexed { index, song ->
        val currentTrack = song.jsonObject.toTrack()
        val nextTrack = dataArray.getOrNull(index + 1)?.jsonObject?.toTrack()
        currentTrack.copy(
            extras = currentTrack.extras + mapOf(
                "NEXT" to nextTrack?.id.orEmpty(),
                "album_id" to albumId
            )
        )
    }

    // DeezerRadioClient.loadTracks as it was, for a song's radio.
    private fun oldRadio(dataArray: List<JsonElement>) = dataArray.mapIndexed { index, song ->
        val track = song.safeObj()?.toTrack() ?: return@mapIndexed null
        val next = dataArray.getOrNull(index + 1)?.safeObj()?.toTrack()
        val nextId = next?.id.orEmpty()
        val addlExtras = mapOf("artist_id" to track.artists.firstOrNull()?.id.orEmpty())
        track.copy(extras = track.extras + mapOf("NEXT" to nextId) + addlExtras)
    }.filterNotNull()

    private fun newAlbum(songs: List<JsonElement>, albumId: String) =
        linkedTracks(songs, { it.jsonObject.toTrack() }, { mapOf("album_id" to albumId) })

    private fun newRadio(songs: List<JsonElement>) = linkedTracks(songs, { it.safeObj()?.toTrack() }) { track ->
        mapOf("artist_id" to track.artists.firstOrNull()?.id.orEmpty())
    }

    private fun song(id: Int, more: String = "") = """{"SNG_ID":"$id","SNG_TITLE":"Song $id","DURATION":"200","ALB_ID":"9",
        "ALB_TITLE":"Album","ALB_PICTURE":"abc","ARTISTS":[{"ART_ID":"a$id","ART_NAME":"Artist $id"}],"TRACK_NUMBER":"$id",
        "TRACK_TOKEN":"t$id","TRACK_TOKEN_EXPIRE":"5","GAIN":"-7","SNG_CONTRIBUTORS":{"writer":["W"]}$more}"""

    private fun array(vararg songs: String): List<JsonElement> = Json.parseToJsonElement(songs.joinToString(",", "[", "]")).jsonArray

    private val songs = array(
        song(1), song(2, ""","VERSION":"(Live)""""), """{"data":${song(3)}}""", song(4, ""","FALLBACK":{"SNG_ID":"44"}"""), song(1)
    )

    // Equal tracks, and their extras in the same order too, which Map equality does not check.
    private fun assertSame(old: List<Track>, new: List<Track>) {
        assertEquals(old, new)
        assertEquals(old.map { it.extras.toList() }, new.map { it.extras.toList() })
    }

    @Test
    fun `an album is the same as before`() {
        val new = newAlbum(songs, "9")
        assertSame(oldAlbum(songs, "9"), new)
        assertEquals(listOf("2", "3", "4", "1", ""), new.map { it.extras["NEXT"] })
    }

    @Test
    fun `a radio is the same as before`() {
        val new = newRadio(songs)
        assertSame(oldRadio(songs), new)
        assertEquals(listOf("2", "3", "4", "1", ""), new.map { it.extras["NEXT"] })
    }

    @Test
    fun `an entry that is not a song is left out as before`() {
        val broken = array(song(1), "null", song(2), song(3), "false")
        val new = newRadio(broken)
        assertSame(oldRadio(broken), new)
        assertEquals(listOf("1" to "", "2" to "3", "3" to ""), new.map { it.id to it.extras["NEXT"] })
    }

    @Test
    fun `one song and no songs`() {
        for (list in listOf(array(song(1)), array())) {
            assertSame(oldAlbum(list, "9"), newAlbum(list, "9"))
            assertSame(oldRadio(list), newRadio(list))
        }
    }

    @Test
    fun `each song is parsed once`() {
        newAlbum(songs, "9")
        assertEquals(songs.size, parsed)
        parsed = 0
        oldAlbum(songs, "9")
        assertEquals(2 * songs.size - 1, parsed)
    }
}
