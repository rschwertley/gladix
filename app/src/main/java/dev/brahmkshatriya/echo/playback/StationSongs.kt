package dev.brahmkshatriya.echo.playback

import androidx.media3.common.MediaItem
import dev.brahmkshatriya.echo.common.helpers.Page
import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.extensions.MediaState
import dev.brahmkshatriya.echo.playback.MediaItemUtils.addedNext
import dev.brahmkshatriya.echo.playback.MediaItemUtils.context
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.playback.listener.PlayerRadio
import dev.brahmkshatriya.echo.playback.listener.RadioCovers
import dev.brahmkshatriya.echo.playback.listener.RadioVersions.isStandIn
import dev.brahmkshatriya.echo.playback.listener.RadioVersions.withoutStandIns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * [2026-12-25] THE QUEUE'S SONGS OF ONE STATION, for the page "Playing from <song> Radio" opens. When an extension's station has no
 * songs, Gladix fills the radio itself (PlayerRadio.play's rescue, PlayerRadio's bridges) and queues those songs under the
 * extension's station, or under the "<song> Radio" label when there is no station. The page asks the extension, which never had
 * them, so it was empty while the radio played (OpenGonic). These are what it shows instead.
 *
 * READ ONLY: it reads the queue and nothing else. It starts no search or radio, does not touch PlayerRadio's empty-seed memory, and
 * the result is never saved (it does not go through Cached.savingFeed).
 * [CORRECTED 2026-12-26] It also remembers which song a station was started from ([recordSeed]), for the page alone: nothing that
 * plays or fills a radio reads it. PlayerRadio.stationSeeds, the duplicate-seed guard, is separate and unchanged.
 * [CORRECTED 2026-12-30] The radio reads it now ([knownSeed]), to keep that song sung by others away from the start (RadioCovers).
 * [CORRECTED 2026-12-28] They are now what the page of ANY radio in the queue shows ([inQueueOrder]), not only one whose station has
 * no songs of its own.
 */
object StationSongs {

    // [2026-12-26] The song each station was started from, by extension and station, most recently used last. In memory only: after a
    // restart [queued] finds it from the queue, or it is not known. The number is a choice, not measured.
    private const val SEED_CAP = 20
    private val seeds = LinkedHashMap<String, Track>()

    // The title too, because the id is not enough: Deezer gives a playlist or album radio the id of one of its songs, and a top-up made
    // from that song (PlayerRadio.reseedFanOut) would then name it as the playlist radio's own.
    private fun seedKey(extensionId: String, radio: Radio) = "$extensionId\u0000${radio.id}\u0000${radio.title}"

    fun rememberSeed(extensionId: String, radio: Radio, song: Track): Unit = synchronized(seeds) {
        val key = seedKey(extensionId, radio)
        seeds.remove(key)
        seeds[key] = song
        while (seeds.size > SEED_CAP) seeds.remove(seeds.keys.first())
    }

    /**
     * [2026-12-26] From PlayerRadio.start, for every station made: [radio] was made from [item], with [context].
     * - A SONG'S RADIO is a station made from a song with no context, a "<song> Radio" label, or another station.
     * - SAME STATION BACK (its context's own id): the extension carried it on from a later song (OpenGonic on Gonic, Deezer's artist,
     *   playlist and Flow stations), so what is known of it stays.
     * - ANYTHING ELSE is an artist, album or playlist radio, and has no seed song. What was known under it is dropped, because R9
     *   gives an album or playlist radio the id and title of its last song's own radio.
     */
    fun recordSeed(extensionId: String, radio: Radio, item: EchoMediaItem, context: EchoMediaItem?) {
        val station = (context as? Radio)?.takeUnless { it.isSongRadioLabel() }
        when {
            station != null && station.id == radio.id -> return
            item is Track && (context == null || context is Radio) -> rememberSeed(extensionId, radio, item)
            else -> synchronized(seeds) { seeds.remove(seedKey(extensionId, radio)) }
        }
    }

    /**
     * [2026-12-30] [seedOf] without a look at the queue, for the radio itself (PlayerRadio.startingTitle, RadioCovers) and for a station's
     * list played as a whole. So the memory is no longer for the page alone (recordSeed's note). Null when it is not known.
     */
    fun knownSeed(extensionId: String, radio: Radio): Track? = synchronized(seeds) { seeds[seedKey(extensionId, radio)] }

    /** [2026-12-26] The song [radio] was started from, for its page's first row and its cover, or null when that is not known. */
    suspend fun seedOf(state: PlayerState, extensionId: String, radio: Radio): Track? =
        synchronized(seeds) {
            val key = seedKey(extensionId, radio)
            seeds.remove(key)?.also { seeds[key] = it }
        } ?: queued(state, extensionId, radio).seed

    /**
     * [2026-12-26] This station's songs with [seed] first, for its page only. Extensions leave it out so that it does not play twice.
     * Another copy of the song goes, by the same keys that keep it out of the queue (PlayerRadio.isSameSong). An empty station
     * stays empty. The numbers on the rows count from the seed.
     * [2026-12-30] The song sung by others comes further down, as the radio plays it (RadioCovers).
     */
    fun Feed<Track>.withSeedFirst(seed: Track): Feed<Track> = Feed(tabs) { tab ->
        val data = getPagedData(tab)
        val covers = CoversLater(seed, seedShown = true)
        fun List<Track>.others() = filterNot { PlayerRadio.isSameSong(it, seed) }
        data.copy(
            pagedData = PagedData.Continuous { key ->
                val page = data.pagedData.loadPage(key)
                val isStart = key == null && (page.data.isNotEmpty() || page.continuation != null)
                val songs = covers.page(key, page.data.others(), page.continuation)
                Page(if (isStart) listOf(seed) + songs else songs, page.continuation)
            },
            buttons = data.buttons?.let { buttons ->
                buttons.copy(customTrackList = buttons.customTrackList?.let { listOf(seed) + covers.whole(it.others()) })
            },
        )
    }

    /** [2026-12-30] A station's list without its seed in front (Android Auto): covers of the seed further down. [seed] null: unchanged. */
    fun Feed<Track>.withCoversLater(seed: Track?): Feed<Track> = if (seed == null) this else Feed(tabs) { tab ->
        val data = getPagedData(tab)
        val covers = CoversLater(seed, seedShown = false)
        data.copy(pagedData = PagedData.Continuous { key ->
            val page = data.pagedData.loadPage(key)
            Page(covers.page(key, page.data, page.continuation), page.continuation)
        })
    }

    /** RadioCovers for a list that comes page by page. A page not reached from the one before it counts as far enough down. */
    private class CoversLater(seed: Track, seedShown: Boolean) {
        private val pages = RadioCovers.Pages(seed)
        private val start = pages.start(seedShown)
        private val seen = ConcurrentHashMap<String, RadioCovers.Pages.Seen>()

        fun whole(songs: List<Track>): List<Track> = pages.next(songs, start).first

        fun page(key: String?, songs: List<Track>, next: String?): List<Track> {
            val before = if (key == null) start else seen[key] ?: RadioCovers.Pages.Seen(RadioCovers.AFTER, false)
            val (out, after) = pages.next(songs, before)
            if (next != null) seen[next] = after
            return out
        }
    }

    /**
     * [2026-12-27] A station's songs as its radio plays them, for its page and its Android Auto list: without the versions radio skips
     * (RadioVersions), so the list matches Up Next. One that [queued] (the queue's songs of this station) has was played after all,
     * so it stays. A first page of nothing else shows what the queue got instead, or is left whole, as the radio plays it then.
     */
    fun Feed<Track>.asRadioPlays(queued: suspend () -> List<Track> = { emptyList() }): Feed<Track> = Feed(tabs) { tab ->
        val data = getPagedData(tab)
        data.copy(
            pagedData = PagedData.Continuous { key ->
                val page = data.pagedData.loadPage(key)
                if (page.data.none { it.isStandIn() }) return@Continuous page
                val songs = queued()
                val played = songs.mapTo(HashSet()) { it.id }
                val kept = page.data.filter { it.id in played || !it.isStandIn() }
                // One queued song is only the one the radio started from.
                Page(if (kept.isEmpty() && key == null) songs.takeIf { it.size > 1 } ?: page.data else kept, page.continuation)
            },
            buttons = data.buttons?.let { buttons ->
                buttons.copy(customTrackList = buttons.customTrackList?.withoutStandIns())
            },
        )
    }

    /**
     * [2026-12-28] THE PAGE OF A RADIO THAT IS IN THE QUEUE: the queue's own songs of it, in the queue's order. The queue is the one
     * source. PlayerRadio.appendDeduped decides what is dropped and spaces the artists (RadioShaping.space), and the page repeats
     * none of that. Before, the page showed the station's reply as it came, so a song the spacing had moved back stood earlier on
     * the page than in Up Next (1218: Sweet Caroline's radio, Burning Love 3rd against 5th).
     * Null when the queue has no more than the song the radio started from: the station's reply is shown then.
     * [reply] only lends its copies of the songs: a queued copy can have lost its artist when it was loaded (PlayerRadio.resolveSeed).
     * [seed] goes first when the queue no longer has it, and is not moved when it does.
     */
    internal fun queueRows(reply: List<Track>, songs: List<Track>, seed: Track?): List<Track>? {
        if (songs.size < 2) return null
        val copies = reply.associateBy { it.id }
        val rows = songs.map { copies[it.id] ?: it }
        return if (seed == null || songs.any { PlayerRadio.isSameSong(it, seed) }) rows else listOf(seed) + rows
    }

    /** [2026-12-28] [queueRows] as the page's whole list, or this feed unchanged. [queued] is read each time the page loads. */
    fun Feed<Track>.inQueueOrder(seed: Track?, queued: suspend () -> List<Track>): Feed<Track> = Feed(tabs) { tab ->
        val data = getPagedData(tab)
        data.copy(
            pagedData = PagedData.Continuous { key ->
                val page = data.pagedData.loadPage(key)
                // No next page: what the station has left joins the page when the radio tops up with it.
                val rows = if (key == null) queueRows(page.data, queued(), seed) else null
                if (rows != null) Page(rows, null) else page
            },
            buttons = data.buttons?.let { buttons ->
                buttons.copy(customTrackList = buttons.customTrackList?.let { queueRows(it, queued(), seed) ?: it })
            },
        )
    }

    /**
     * [songs]: the queue's songs under the asked station or label, in queue order, played ones first, starting with the song the
     * radio was started from when the queue still has it. After an app restart only what is left of the queue counts.
     * [seed]: that first song. [CORRECTED 2026-12-26] For a station too now; it was for a label only.
     * [station]: the extension's own station that follows a label's song, if any.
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
                // [2026-12-26] Or under the station's own id, where the extension gives a station its song's id (OpenGonic, Deezer).
                // The titles must match too, as in seedKey.
                val first = seedAt ?: own.firstOrNull()?.takeIf {
                    rows[it].radio!!.isSongRadioLabel() && rows[it].item.track.id == asked.id &&
                        rows[it].radio!!.title == asked.title
                }
                Queued((listOfNotNull(seedAt) + own).songsOf(rows), first?.let { rows[it].item.track }, null)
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
