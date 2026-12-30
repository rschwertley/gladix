package dev.brahmkshatriya.echo.ui.player.more.lyrics

import dev.brahmkshatriya.echo.common.helpers.ClientException
import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.common.models.Metadata
import dev.brahmkshatriya.echo.extension.DeezerPipeArlRefusedException
import dev.brahmkshatriya.echo.extensions.exceptions.AppException
import dev.brahmkshatriya.echo.utils.Serializer.rootCause
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * [2026-12-28] WHAT THE LYRICS PAGE SHOWS FOR WHAT A SOURCE SENT, phone and TV: the lyrics, "No Lyrics", or the error with its button.
 * "No Lyrics" is for lyrics without a word in them, and for a server that says it has nothing for this song ([saysNotFound]). Every
 * other failure (no internet, sign in, a server error) stays an error.
 */
internal object LyricsResult {

    fun Result<Lyrics>.toState(): LyricsViewModel.State = fold(
        { if (it.lyrics.hasWords()) LyricsViewModel.State.Loaded(this) else LyricsViewModel.State.Empty },
        { if (it.saysNotFound()) LyricsViewModel.State.Empty else LyricsViewModel.State.Loaded(this) }
    )

    /** [2026-12-28] The page may load: nothing shown yet, or a load failed and no search is typed (its results are the user's to pick from). */
    fun LyricsViewModel.State.mayLoad(searching: Boolean) = this == LyricsViewModel.State.Initial ||
        ((this as? LyricsViewModel.State.Loaded)?.result?.isFailure == true && !searching)

    /**
     * [2026-12-28] What the page shows once [picked] is chosen as the source: the circle, so [mayLoad] lets its lyrics in whatever was there
     * before (lyrics, "No Lyrics", an error, a load still running). The source already in use keeps what is shown.
     */
    fun LyricsViewModel.State.afterPicking(picked: String, current: String?) =
        if (picked == current) this else LyricsViewModel.State.Initial

    /**
     * [2026-12-28] Null when these are the lyrics of another song or source than the ones shown. The flows reset one after the other at a
     * change, so the ones before can still be in one of them. A failure carries neither: both are reset before the next can fail.
     */
    fun <T> Result<Triple<Metadata, T, String>>.onlyFor(source: String?, song: String?) =
        takeIf { getOrNull()?.let { (metadata, _, id) -> metadata.id == source && id == song } != false }

    /**
     * [2026-12-28] ONE LYRICS REQUEST, TRIED AGAIN BY ITSELF BEFORE ITS ERROR IS SHOWN (the first load on TV failed, the same song loaded
     * a little later). While this runs the page shows the circle.
     * - Our own load was cancelled (another song, a reload): thrown on, so nothing is shown for it.
     * - The extension's side was cancelled while we still want the answer: not a failure, asked again, at most [MAX_CANCELLED] times.
     * - Sign in, "not supported" and a server's "not found": the same answer would come back, so at once. Also Deezer refusing its lyrics
     *   sign-in, which the extension has asked again itself (PipeTokens).
     * - Anything else, such as a dropped or slow connection: once more after [AGAIN_MS], then its error.
     */
    suspend fun <T> tryAgain(
        pause: suspend () -> Unit = { delay(AGAIN_MS) }, load: suspend () -> Result<T>,
    ): Result<T> {
        var cancelled = 0
        var again = false
        while (true) {
            val result = load()
            currentCoroutineContext().ensureActive()
            val error = result.exceptionOrNull() ?: return result
            if (error is CancellationException && error !is TimeoutCancellationException) {
                if (++cancelled > MAX_CANCELLED) return result
            } else {
                if (again || error.isFinal()) return result
                again = true
            }
            pause()
        }
    }

    private fun Throwable.isFinal() = saysNotFound() || generateSequence(this) { it.cause }.take(MAX_CAUSES).any {
        it is AppException.LoginRequired || it is AppException.NotSupported ||
            it is ClientException.LoginRequired || it is ClientException.NotSupported || it is DeezerPipeArlRefusedException
    }

    private const val AGAIN_MS = 1_500L
    private const val MAX_CANCELLED = 5
    private const val MAX_CAUSES = 20

    private fun Lyrics.Lyric?.hasWords() = when (this) {
        null -> false
        is Lyrics.Simple -> text.isNotBlank()
        is Lyrics.Timed -> list.any { it.text.isNotBlank() }
        is Lyrics.WordByWord -> list.any { line -> line.any { it.text.isNotBlank() } }
    }

    // Subsonic's code 70, "the requested data was not found". gonic answers a lyrics request with it for a song it has no row for, such
    // as a radio station or a podcast episode (its handlers_common.go, ServeGetLyrics and ServeGetLyricsBySongID). Read from the
    // message ("Error 70: ..."), because the extension's exception class is not visible here. A song it does have, without lyrics,
    // comes back as an empty list.
    private fun Throwable.saysNotFound() = rootCause.message?.startsWith("Error 70:") == true
}
