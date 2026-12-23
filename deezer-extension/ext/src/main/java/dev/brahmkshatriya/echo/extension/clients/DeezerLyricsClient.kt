package dev.brahmkshatriya.echo.extension.clients

import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeed
import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.extension.DeezerApi
import dev.brahmkshatriya.echo.extension.arrOrNull
import dev.brahmkshatriya.echo.extension.objOrNull
import dev.brahmkshatriya.echo.extension.requireObj
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class DeezerLyricsClient(private val api: DeezerApi) {

    // [2026-12-23] Failures are thrown. A catch-all used to return an empty list for them, so being offline read as "no lyrics"
    // and Cached.savingFeed saved that empty page over the saved lyrics. Empty now means Deezer answered and the song has none:
    // no lyrics on the track, or no track and no error. A missing `data`, or no track plus an error, is a failure.
    fun searchTrackLyrics(track: Track): Feed<Lyrics> = PagedData.Single {
        val jsonObject = api.lyrics(track.id)
        val trackObject = jsonObject["data"].requireObj("data")["track"].objOrNull()
        if (trackObject == null) jsonObject["errors"].arrOrNull()?.firstOrNull()?.let {
            throw Exception(it.objOrNull()?.get("message")?.jsonPrimitive?.contentOrNull ?: "Deezer lyrics request failed")
        }
        val lyricsObject = trackObject?.get("lyrics").objOrNull() ?: return@Single emptyList()
        val lyricsId = lyricsObject["id"]?.jsonPrimitive?.content ?: ""
        val lyrics = if (lyricsObject["synchronizedLines"] != JsonNull) {
            val linesArray = lyricsObject["synchronizedLines"]!!.jsonArray
            val lyrics = linesArray.map { lineObj ->
                val line = lineObj.jsonObject["line"]?.jsonPrimitive?.content ?: ""
                val start = lineObj.jsonObject["milliseconds"]?.jsonPrimitive?.int ?: 0
                val end = lineObj.jsonObject["duration"]?.jsonPrimitive?.int ?: 0
                Lyrics.Item(line, start.toLong(), start.toLong() + end.toLong())
            }
            Lyrics.Timed(lyrics)
        } else {
            val lyricsText = lyricsObject["text"]!!.jsonPrimitive.content
            Lyrics.Simple(lyricsText)
        }
        val writers = lyricsObject["writers"]
            ?.takeIf { it != JsonNull }
            ?.jsonPrimitive?.content
            ?.takeIf { it.isNotEmpty() }
        val extras = if (writers != null) mapOf("writers" to writers) else emptyMap()
        listOf(Lyrics(lyricsId, track.title, lyrics = lyrics, extras = extras))
    }.toFeed()
}