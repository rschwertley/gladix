package dev.brahmkshatriya.echo.ui.player.more.lyrics

import dev.brahmkshatriya.echo.common.helpers.ClientException
import dev.brahmkshatriya.echo.common.models.ExtensionType
import dev.brahmkshatriya.echo.common.models.ImportType
import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.common.models.Metadata
import dev.brahmkshatriya.echo.extension.DeezerPipeArlRefusedException
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsResult.afterPicking
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsResult.mayLoad
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsResult.onlyFor
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsResult.toState
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsResult.tryAgain
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsViewModel.State
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

class LyricsResultTest {

    private fun state(lyric: Lyrics.Lyric?) = Result.success(Lyrics("1", "Song", lyrics = lyric)).toState()
    private fun line(text: String) = Lyrics.Item(text, 0, 1000)

    @Test
    fun `lyrics without a word are no lyrics`() {
        val empty = listOf(
            null, Lyrics.Simple(" \n"), Lyrics.Timed(emptyList()), Lyrics.Timed(listOf(line(""), line(" "))),
            Lyrics.WordByWord(listOf(emptyList())),
        )
        for (lyric in empty) assertEquals("$lyric", State.Empty, state(lyric))
    }

    @Test
    fun `lyrics with words are shown`() {
        val full = listOf(
            Lyrics.Simple("a"), Lyrics.Timed(listOf(line(""), line("a"))), Lyrics.WordByWord(listOf(listOf(line("a")))),
        )
        for (lyric in full) assertEquals(State.Loaded(Result.success(Lyrics("1", "Song", lyrics = lyric))), state(lyric))
    }

    @Test
    fun `a server that has nothing for the song means no lyrics`() {
        val error = Exception("Error 70: couldn't find a track with that id")
        assertEquals(State.Empty, Result.failure<Lyrics>(error).toState())
        assertEquals(State.Empty, Result.failure<Lyrics>(Exception("wrapped by the app", error)).toState())
    }

    @Test
    fun `real failures stay errors`() {
        val errors = listOf(
            UnknownHostException("example.com"), Exception("Error 40: Wrong username or password"), Exception("Error 0: lyrics"),
            Exception("Error 700: other"), Exception("Login required"), Exception(),
        )
        for (error in errors) assertEquals(State.Loaded(Result.failure(error)), Result.failure<Lyrics>(error).toState())
    }

    // Plays [answers] in order, the last one again and again: what came out, and how many requests it took.
    private fun loads(answers: List<Result<String>>): Pair<Result<String>, Int> = runBlocking {
        var asked = 0
        tryAgain({}) { answers[minOf(asked++, answers.lastIndex)] } to asked
    }

    private val lyrics = Result.success("lyrics")
    private fun failed(error: Throwable) = Result.failure<String>(error)

    @Test
    fun `lyrics that load are asked for once`() = assertEquals(lyrics to 1, loads(listOf(lyrics)))

    @Test
    fun `a dropped connection is tried once more`() {
        assertEquals(lyrics to 2, loads(listOf(failed(IOException("reset")), lyrics)))
        val second = failed(IOException("still down"))
        assertEquals(second to 2, loads(listOf(failed(IOException("reset")), second)))
    }

    @Test
    fun `an extension's own timeout is tried once more`() {
        val timeout = runCatching { runBlocking { withTimeout(1) { while (true) yield() } } }.exceptionOrNull()!!
        assertEquals(lyrics to 2, loads(listOf(failed(timeout), lyrics)))
        assertEquals(failed(timeout) to 2, loads(listOf(failed(timeout))))
    }

    @Test
    fun `a cancelled request is not a failure`() {
        val cancelled = failed(CancellationException("extension"))
        assertEquals(lyrics to 4, loads(listOf(cancelled, cancelled, cancelled, lyrics)))
        assertEquals(lyrics to 3, loads(listOf(cancelled, failed(IOException("reset")), lyrics)))
        assertEquals(cancelled to 6, loads(listOf(cancelled)))
    }

    @Test
    fun `sign in and not found are shown at once`() {
        for (error in listOf(ClientException.LoginRequired(), Exception("Error 70: not found"), Exception(ClientException.LoginRequired())))
            assertEquals(failed(error) to 1, loads(listOf(failed(error))))
    }

    @Test
    fun `Deezer refusing its lyrics sign-in was asked again already, and is not a login error`() {
        val refusal = Exception("wrapped by the app", DeezerPipeArlRefusedException("\"Invalid Arl provided\""))
        assertEquals(failed(refusal) to 1, loads(listOf(failed(refusal))))
        assertEquals(State.Loaded(Result.failure(refusal)), Result.failure<Lyrics>(refusal).toState())
    }

    @Test
    fun `our own cancelled load gives no result`() = runBlocking {
        var result: Result<String>? = null
        val job = launch {
            result = tryAgain({}) { runCatching { kotlinx.coroutines.awaitCancellation() } }
        }
        yield()
        job.cancelAndJoin()
        assertEquals(null, result)
    }

    private fun source(id: String) = Metadata("", "", ImportType.BuiltIn, ExtensionType.LYRICS, id, id, "1", "", "")
    private fun feed(source: String, song: String) = Result.success(Triple(source(source), "feed", song))

    @Test
    fun `another source loads whatever was shown`() {
        val shown = listOf(
            State.Loaded(Result.success(Lyrics("1", "Song", lyrics = Lyrics.Simple("words")))), State.Empty, State.Loading, State.Initial,
            State.Loaded(Result.failure(IOException("reset"))),
        )
        for (state in shown) {
            // Picked, then switched back.
            assertEquals(true, state.afterPicking("b", "a").mayLoad(searching = false))
            assertEquals(true, state.afterPicking("a", "b").mayLoad(searching = false))
            assertEquals(state, state.afterPicking("a", "a"))
        }
        assertEquals(false, shown[0].mayLoad(searching = false))
        assertEquals(false, State.Empty.mayLoad(searching = false))
    }

    @Test
    fun `the last source's lyrics are not shown for the new one`() {
        assertEquals(null, feed("a", "song").onlyFor("b", "song"))
        assertEquals(null, feed("a", "song").onlyFor("a", "next song"))
        assertEquals(feed("a", "song"), feed("a", "song").onlyFor("a", "song"))
        val error = Result.failure<Triple<Metadata, String, String>>(IOException("reset"))
        assertEquals(error, error.onlyFor("b", "song"))
    }
}
