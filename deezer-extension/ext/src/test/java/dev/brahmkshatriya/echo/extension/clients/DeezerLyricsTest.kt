package dev.brahmkshatriya.echo.extension.clients

import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.extension.clients.DeezerLyricsClient.Companion.lyricsOf
import dev.brahmkshatriya.echo.extension.refusesPipeToken
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** [2026-12-28] Deezer's answers, in the shapes measured on pipe.deezer.com (DeezerLyricsClient.lyricsOf). */
class DeezerLyricsTest {

    private fun lyrics(json: String) = lyricsOf(Json.parseToJsonElement(json).jsonObject, "Song")
    private fun track(lyrics: String) = """{"data":{"track":{"id":"1","isExplicit":false,"lyrics":$lyrics}}}"""
    private fun refused(vararg types: String) = """{"data":{"track":null},"errors":[${
        types.joinToString { """{"message":"$it message","type":"$it","path":["track","lyrics"]}""" }
    }]}"""

    @Test
    fun `a song without lyrics has none`() = assertEquals(emptyList<Lyrics>(), lyrics(track("null")))

    @Test
    fun `a song the lyrics service does not know has none`() =
        assertEquals(emptyList<Lyrics>(), lyrics(refused("TrackNotFoundError", "TrackNotFoundError")))

    @Test
    fun `lyrics with nothing in them are none`() {
        assertEquals(emptyList<Lyrics>(), lyrics(track("""{"id":"5","text":null,"writers":null,"synchronizedLines":null}""")))
        assertEquals(emptyList<Lyrics>(), lyrics(track("""{"id":"5","text":" ","writers":null,"synchronizedLines":[]}""")))
    }

    @Test
    fun `a refusal is still an error`() {
        val error = assertThrows(Exception::class.java) { lyrics(refused("JwtTokenMissingError")) }
        assertEquals("JwtTokenMissingError message", error.message)
        assertThrows(Exception::class.java) { lyrics(refused("TrackNotFoundError", "JwtTokenMissingError")) }
        assertThrows(Exception::class.java) { lyrics("""{"data":null}""") }
    }

    @Test
    fun `only a refused token asks for a new one`() {
        fun refuses(json: String) = Json.parseToJsonElement(json).jsonObject.refusesPipeToken()
        assertEquals(true, refuses(refused("JwtTokenExpiredError")))
        assertEquals(true, refuses(refused("JwtTokenInvalidError")))
        assertEquals(true, refuses(refused("JwtTokenMissingError")))
        assertEquals(false, refuses(refused("TrackNotFoundError")))
        assertEquals(false, refuses(track("null")))
    }

    @Test
    fun `timed and plain lyrics are read as before`() {
        val timed = lyrics(
            track("""{"id":"5","text":"a","writers":"W","synchronizedLines":[{"line":"a","milliseconds":1000,"duration":500}]}""")
        ).single()
        assertEquals(Lyrics.Timed(listOf(Lyrics.Item("a", 1000, 1500))), timed.lyrics)
        assertEquals(mapOf("writers" to "W"), timed.extras)
        val plain = lyrics(track("""{"id":"5","text":"a","writers":null,"synchronizedLines":null}""")).single()
        assertEquals(Lyrics.Simple("a"), plain.lyrics)
    }
}
