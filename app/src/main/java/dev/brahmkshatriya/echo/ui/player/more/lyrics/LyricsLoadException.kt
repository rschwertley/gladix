package dev.brahmkshatriya.echo.ui.player.more.lyrics

import android.content.Context
import androidx.paging.LoadState
import dev.brahmkshatriya.echo.ui.common.ExceptionUtils.hasPlainTitle
import dev.brahmkshatriya.echo.ui.feed.FeedLoadingAdapter

/**
 * [2026-12-28] A lyrics error the app has no words of its own for: "Couldn't load lyrics. Try again.", never the source's or its server's raw
 * text, which stays in the details under View ([cause]). No internet, sign in and the like keep their own message.
 */
class LyricsLoadException(override val cause: Throwable) : Exception(cause) {
    companion object {
        /** Only for the row with View and Refresh; the sign-in, loading and empty rows are chosen by the error's own type. */
        fun LoadState.forLyrics(context: Context, adapter: FeedLoadingAdapter): LoadState =
            if (this is LoadState.Error && adapter.getStateViewType(this) == FeedLoadingAdapter.ERROR && !context.hasPlainTitle(error))
                LoadState.Error(LyricsLoadException(error))
            else this
    }
}
