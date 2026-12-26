package dev.brahmkshatriya.echo.playback

import androidx.media3.common.MediaItem
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.extensions.MediaState
import dev.brahmkshatriya.echo.playback.MediaItemUtils.addedNext
import dev.brahmkshatriya.echo.playback.MediaItemUtils.context
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.playback.listener.PlayerRadio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [2026-12-25] THE QUEUE'S SONGS OF ONE STATION, for the page "Playing from <song> Radio" opens. When an extension's station has no
 * songs, Gladix fills the radio itself (PlayerRadio.play's rescue, PlayerRadio's bridges) and queues those songs under the
 * extension's station, or under the "<song> Radio" label when there is no station. The page asks the extension, which never had
 * them, so it was empty while the radio played (OpenGonic). These are what it shows instead.
 *
 * READ ONLY: it reads the queue and nothing else. It starts no search or radio, does not touch PlayerRadio's empty-seed memory, and
 * the result is never saved (it does not go through Cached.savingFeed).
 */
object StationSongs {

    /**
     * [songs]: the queue's songs under the asked station or label, in queue order, played ones first, starting with the song the
     * radio was started from when the queue still has it. After an app restart only what is left of the queue counts.
     * [seed]: that first song, for a label only. [station]: the extension's own station that follows a label's song, if any.
     */
    class Queued(val songs: List<Track>, val seed: Track?, val station: Radio?)

    /**
     * The context of a radio's FIRST song: MediaItemUtils.trackRadioPlaceholder, or the one PlayerCallback.trackRadio builds. It names
     * the song, not a station, and only Deezer can open it as one. Not a feed page or Library label.
     */
    fun EchoMediaItem.isSongRadioLabel(): Boolean = this is Radio &&
        extras[MediaItemUtils.FEED_PAGE_LABEL] != "true" &&
        (extras[MediaItemUtils.LABEL_ONLY_RADIO] == "true" || extras == mapOf("radio" to "track"))

    private class Row(val item: MediaItem, val radio: Radio?)

    suspend fun queued(state: PlayerState, extensionId: String, asked: Radio): Queued {
        // The player is read on its own thread; reading each song's context is JSON work, so it is done off it.
        val items = withContext(Dispatchers.Main.immediate) { state.playedThenQueue() }
        return withContext(Dispatchers.Default) {
            val rows = items.map { Row(it, it.context as? Radio) }
            fun Row.isOurs() = item.extensionId == extensionId
            val own = rows.indices.filter { rows[it].radio?.id == asked.id && rows[it].isOurs() }
            if (asked.isSongRadioLabel()) {
                val seedAt = own.firstOrNull { rows[it].item.track.id == asked.id }
                val seed = seedAt?.let { rows[it].item.track }
                val station = seedAt?.takeUnless { rows[it].item.addedNext }?.let { at ->
                    rows.drop(at + 1).firstOrNull { !it.item.addedNext }
                        ?.takeIf { it.isOurs() }?.radio?.takeIf { it.isStationOf(seed) }
                }
                Queued(own.songsOf(rows), seed, station)
            } else {
                // The first song sits right before its station's songs, under its label.
                val seedAt = own.firstOrNull()?.takeUnless { rows[it].radio!!.isSongRadioLabel() }
                    ?.let { at -> (at - 1 downTo 0).firstOrNull { !rows[it].item.addedNext } }
                    ?.takeIf { rows[it].radio?.isSongRadioLabel() == true && rows[it].isOurs() }
                    ?.takeIf { asked.isStationOf(rows[it].item.track) }
                Queued((listOfNotNull(seedAt) + own).songsOf(rows), null, null)
            }
        }
    }

    private fun List<Int>.songsOf(rows: List<Row>) = map { rows[it].item.track }.distinctBy { it.id }

    // A song added to the queue later also carries its own label, and another song's station can follow it. PlayerRadio knows what
    // each of this session's stations was started from; for one it does not know (a restored queue), the position decides.
    private fun Radio.isStationOf(seed: Track?): Boolean = seed != null && !isSongRadioLabel() &&
        extras[MediaItemUtils.FEED_PAGE_LABEL] != "true" && PlayerRadio.wasStartedFrom(id, seed) != false

    /** The page state of a radio the extension cannot open but the queue has songs of. In memory only. */
    fun pageState(extensionId: String, radio: Radio) = MediaState.Loaded<EchoMediaItem>(
        extensionId = extensionId, item = radio,
        isFollowed = null, followers = null, isSaved = null, isLiked = null, isHidden = null,
        showRadio = false, showShare = false,
    )
}
