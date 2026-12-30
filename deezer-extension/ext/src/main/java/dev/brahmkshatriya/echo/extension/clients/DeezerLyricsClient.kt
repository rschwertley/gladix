package dev.brahmkshatriya.echo.extension.clients

import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeed
import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.extension.DeezerApi
import dev.brahmkshatriya.echo.extension.DeezerExtension
import dev.brahmkshatriya.echo.extension.arrOrNull
import dev.brahmkshatriya.echo.extension.objOrNull
import dev.brahmkshatriya.echo.extension.requireObj
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class DeezerLyricsClient(private val extension: DeezerExtension, private val api: DeezerApi) {

    // [2026-12-23] Failures are thrown. A catch-all used to return an empty list for them, so being offline read as "no lyrics"
    // and Cached.savingFeed saved that empty page over the saved lyrics. Empty now means Deezer answered and the song has none:
    // no lyrics on the track, or no track and no error. A missing `data`, or no track plus an error, is a failure.
    // [CORRECTED 2026-12-28] No track plus an error is not always a failure: see [lyricsOf].
    fun searchTrackLyrics(track: Track): Feed<Lyrics> = PagedData.Single {
        awaitAccount()
        lyricsOf(api.lyrics(track.id, byUser = track.extras[LYRICS_REFRESH_EXTRA] == "1"), track.title)
    }.toFeed()

    // [2026-12-28] Right after a cold start the saved account may not be here yet (DeezerExtension.setLoginUser), and the lyrics sign-in answers
    // a blank one with "Invalid Arl provided", which was shown as an error. A page load only, so it holds up no start-up or login code.
    // Still nothing after the wait: nobody is signed in, and handleArlExpiration says so with the sign-in button, as on Deezer's other pages.
    private suspend fun awaitAccount() {
        withTimeoutOrNull(ACCOUNT_WAIT_MS) { while (!api.hasArl) delay(100) }
        if (!api.hasArl) extension.handleArlExpiration()
    }

    companion object {
        private const val ACCOUNT_WAIT_MS = 3_000L

        /** [2026-12-28] On the song when the user pressed Refresh: ask Deezer in full at once (PipeTokens). Same string as the app's Cached. */
        const val LYRICS_REFRESH_EXTRA = "gladix_lyrics_refresh"

        /**
         * [2026-12-28] The lyrics in Deezer's answer, or an empty list when the song has none. Measured on pipe.deezer.com that day:
         * - a song without lyrics: `track` with `lyrics: null`, no errors.
         * - lyrics without times: `synchronizedLines: null` and the text.
         * - a song the lyrics service does not know: `track: null` with only TrackNotFoundError, "Track does not exist". It has no lyrics.
         *   Since Dec 23 that was shown as an error with Retry.
         * - anything else that refuses, such as JwtTokenMissingError: `track: null` with that error. A failure, and thrown.
         */
        internal fun lyricsOf(jsonObject: JsonObject, title: String): List<Lyrics> {
            val trackObject = jsonObject["data"].requireObj("data")["track"].objOrNull()
            if (trackObject == null) jsonObject["errors"].arrOrNull()?.firstOrNull {
                it.objOrNull()?.get("type")?.jsonPrimitive?.contentOrNull != "TrackNotFoundError"
            }?.let {
                throw Exception(it.objOrNull()?.get("message")?.jsonPrimitive?.contentOrNull ?: "Deezer lyrics request failed")
            }
            val lyricsObject = trackObject?.get("lyrics").objOrNull() ?: return emptyList()
            val lyricsId = lyricsObject["id"]?.jsonPrimitive?.content ?: ""
            val linesArray = lyricsObject["synchronizedLines"].arrOrNull()
            val lyrics = if (!linesArray.isNullOrEmpty()) {
                val lyrics = linesArray.map { lineObj ->
                    val line = lineObj.jsonObject["line"]?.jsonPrimitive?.contentOrNull ?: ""
                    val start = lineObj.jsonObject["milliseconds"]?.jsonPrimitive?.int ?: 0
                    val end = lineObj.jsonObject["duration"]?.jsonPrimitive?.int ?: 0
                    Lyrics.Item(line, start.toLong(), start.toLong() + end.toLong())
                }
                Lyrics.Timed(lyrics)
            } else {
                val lyricsText = lyricsObject["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return emptyList()
                Lyrics.Simple(lyricsText)
            }
            val writers = lyricsObject["writers"]
                ?.takeIf { it != JsonNull }
                ?.jsonPrimitive?.content
                ?.takeIf { it.isNotEmpty() }
            val extras = if (writers != null) mapOf("writers" to writers) else emptyMap()
            return listOf(Lyrics(lyricsId, title, lyrics = lyrics, extras = extras))
        }
    }
}
