package dev.brahmkshatriya.echo.ui.feed

import android.content.Context
import androidx.activity.viewModels
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.Message
import dev.brahmkshatriya.echo.ui.common.FragmentUtils.openFragment
import dev.brahmkshatriya.echo.ui.player.PlayerViewModel
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import dev.brahmkshatriya.echo.common.clients.AlbumClient
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.cache.Cached
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getAs
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtensionOrThrow
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension.Companion.EXTENSION_ID
import dev.brahmkshatriya.echo.playback.MediaItemUtils
import dev.brahmkshatriya.echo.playback.MediaItemUtils.droppingUnplayable
import dev.brahmkshatriya.echo.utils.BoundedLoadAll.forEachPageBounded
import dev.brahmkshatriya.echo.utils.BoundedLoadAll.loadAllBounded
import dev.brahmkshatriya.echo.utils.CacheUtils.getFromCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * [2026-11-11] THE "TRACKS ON TAP" MARKER: a Shelf.Category whose extras carry GLADIX_TRACKS_ON_TAP = "1" asks for its songs to
 * be loaded when Play, Shuffle, Play next or Add to queue is tapped, from AlbumClient.loadTracks with the row as an Album,
 * every page read. Set by OpenGonic: "dir:<id>" answers every song under the folder (depth-first), "library:all" the whole
 * library. Read by FolderMoreBottomSheet (the long-press menu) and FeedClickListener.onPlayClicked (the folder page's Play and
 * Shuffle, which knows its row through FeedFragment's "tracksOnTap" argument). A row without it is unchanged. No cap: the
 * user's decision for Play and Shuffle (Oct 27-30, Nov 7-8).
 * ⚠️ NOT THROUGH Cached: a folder is not an album, and its id must not land in the album memo or store.
 */
const val GLADIX_TRACKS_ON_TAP = "gladix_tracks_on_tap"

fun Shelf.hasTracksOnTap() = this is Shelf.Category && extras[GLADIX_TRACKS_ON_TAP] == "1"

/**
 * [2026-11-24] UNCAPPED TRACKS-ON-TAP ROW (the user's standing decision): liked lists and playlists are never capped; the 2,000
 * cap (QueueSampler, DECLARED_QUEUE_CAP) is only for folder trees and All songs. A tracks-on-tap row whose extras also carry
 * GLADIX_TRACKS_UNCAPPED = "1" takes the existing uncapped paths instead: FolderMoreBottomSheet.play and .withTracks, and
 * FeedClickListener.onPlayClicked on the row's page, so Play queues and Shuffle shuffles the whole list. A row without it is
 * unchanged. The row-tap cap (a song tapped on the page) is not affected. Generic: no extension is named here.
 */
const val GLADIX_TRACKS_UNCAPPED = "gladix_tracks_uncapped"

fun Map<String, String>.isTracksUncapped() = this[GLADIX_TRACKS_UNCAPPED] == "1"

/**
 * [2026-11-13] THE SHUFFLE INTENT (the user's decision): loadTracksOnTap adds GLADIX_SHUFFLE = "1" to the Album's extras when the
 * list is loaded for Shuffle; Play, Play next and Add to queue send none. For an extension that can answer a load-on-tap list
 * already shuffled (OpenGonic, planned), so a Shuffle of a big folder can start without reading it all. An extension that does
 * not know the key ignores it, and UnifiedExtension.loadTracks passes the Album through whole. Nothing here changes with it:
 * QueueSampler still takes its fair 2,000, so a list of 2,000 or fewer random songs is kept as the extension returned it.
 * [CORRECTED 2026-11-15] "(OpenGonic, planned)" is out of date: OpenGonic handles it for library:all ("All songs"), returning
 * 2,000 random songs via getRandomSongs (OpenGonic eapk 20261113.2309, Nov 13; OpenGonic itself not yet committed).
 */
const val GLADIX_SHUFFLE = "gladix_shuffle"

/**
 * [2026-11-15] A SONG'S FOLDER (the user's design): OpenGonic sets GLADIX_PARENT_ID ("dir:<id>") and GLADIX_PARENT_TITLE on its
 * songs (not on Navidrome). Read by MediaMoreBottomSheet.getFolderButtons ("Folder: <title>" and "Go to folder"), and kept
 * through History and the saved queue by HistoryEntity.toSlimKeepingRoutingKeys. A song without GLADIX_PARENT_ID is unchanged.
 * [2026-12-12] getFolderButtons now shows one tappable row, "Folder: <title>" (or "Go to folder" with no title), that opens
 * the folder.
 */
const val GLADIX_PARENT_ID = "gladix_parent_id"
const val GLADIX_PARENT_TITLE = "gladix_parent_title"

// The row's extras go along (they carry the marker, and under Unified the routing stamp) so the extension can tell the row apart.
// [CORRECTED 2026-11-15] Under Unified they did NOT carry the stamp: UnifiedExtension's Shelf.Category.withExtensionId stamped only
// the row's feed, so UnifiedExtension.loadTracks threw on the missing EXTENSION_ID. It stamps the row now (OpenGonic-through-Unified
// review), and the stamp and GLADIX_SHUFFLE both reach the sub-extension in the Album's extras.
// [2026-11-13] PAGE BY PAGE, not as one list (Crashlytics 63ec9068, the user's decision): [onPage] gets each page as it is read
// and returns false to stop reading (BoundedLoadAll.forEachPageBounded), so a caller that keeps a 2,000-song sample never holds
// the whole folder. An extension that returns its whole list at once (OpenGonic today) arrives as one page.
// [CORRECTED 2026-11-22] "OpenGonic today" no longer holds for All songs: OpenGonic confirms its Play pages are 2,000 songs, each
// four search3 requests of 500 sent at once (OpenGonic's FolderTracks, per the user). A Play of All songs reads one such page
// (QueueSampler stops on the 2,000th song kept). What other folder lists return was not part of that confirmation.
// [CORRECTED 2026-11-22] Those 2,000-song pages are the PLAY list only, the one this function reads. The All songs SCREEN pages
// through a different list, 50 songs a page and now 500 (the user, 2026-11-22); a song tap walks that one
// (FeedClickListener.queueFromPage), so it reads up to about 4 more pages, one after another, not one.
suspend fun loadTracksOnTap(
    extensions: ExtensionLoader, extensionId: String, id: String, title: String, extras: Map<String, String>,
    shuffle: Boolean = false,
    onPage: suspend (List<Track>) -> Boolean,
) = loadTracksOnTap(extensions.music.getExtensionOrThrow(extensionId), id, title, extras, shuffle, onPage)

// [2026-11-27] The same, given the extension itself: Android Auto holds a MusicExtension list, not an ExtensionLoader
// (AndroidAutoCallback's folder-card Shuffle tile). The body moved here unchanged.
suspend fun loadTracksOnTap(
    extension: Extension<*>, id: String, title: String, extras: Map<String, String>,
    shuffle: Boolean = false,
    onPage: suspend (List<Track>) -> Boolean,
) {
    // [2026-11-13] See GLADIX_SHUFFLE.
    val sent = if (shuffle) extras + (GLADIX_SHUFFLE to "1") else extras
    val feed = extension.getAs<AlbumClient, Feed<Track>?> {
        loadTracks(Album(id = id, title = title, extras = sent))
    }.getOrThrow() ?: return
    feed.forEachPageBounded(onPage)
}

/**
 * [2026-11-19] A FOLDER OPENED BY ITS ID: the Album that OpenGonic's AlbumClient.loadFeed answers with a folder page ("dir:<id>").
 * Shared by MediaMoreBottomSheet.goToFolder and Cached.categoryFeed, for restored rows with no cached page. It carries
 * GLADIX_TRACKS_ON_TAP, so the page's Play and Shuffle load every song under the folder, and the row's or song's EXTENSION_ID,
 * which UnifiedExtension.loadFeed(album) routes on.
 * ⚠️ NOT THROUGH Cached, as above: a folder is not an album.
 */
fun folderAlbum(id: String, title: String?, routing: String?) = Album(
    id = id, title = title.orEmpty(),
    extras = buildMap {
        put(GLADIX_TRACKS_ON_TAP, "1")
        if (routing != null) put(EXTENSION_ID, routing)
    }
)

suspend fun loadFolderFeed(extensions: ExtensionLoader, extensionId: String?, album: Album): Feed<Shelf>? =
    extensions.music.getExtensionOrThrow(extensionId)
        .getAs<AlbumClient, Feed<Shelf>?> { loadFeed(album) }.getOrThrow()

/**
 * [2026-11-27] OPENS A FOLDER PAGE BY ITS ID: Go to folder's whole path, moved here unchanged from MediaMoreBottomSheet.goToFolder
 * (whose note says why it is built this way) so a folder card's tap (FeedClickListener.onMediaClicked, isFolderCard) opens the
 * page exactly as Go to folder does: a fresh folderAlbum, loaded by loadFolderFeed on PlayerViewModel's scope, shown in
 * FeedFragment with the album's extras as its tracks-on-tap row and no sortScope (as Go to folder has none).
 */
fun openFolderPage(
    activity: FragmentActivity, pvm: PlayerViewModel, extensionId: String, folderId: String, title: String?, routing: String?,
    cont: Int,
) {
    val pageTitle = title ?: activity.getString(R.string.folder)
    val notFound = activity.getString(R.string.no_x_found, activity.getString(R.string.folder))
    // [2026-11-19] Built and loaded by TracksOnTap's folderAlbum and loadFolderFeed, shared with Cached.getFeedShelf.
    val album = folderAlbum(folderId, title, routing)
    val folderExtras = album.extras
    pvm.viewModelScope.launch {
        val feed = runCatching {
            loadFolderFeed(pvm.extensions, extensionId, album)
        }.getOrElse {
            if (it is CancellationException) throw it
            pvm.app.throwFlow.emit(it)
            return@launch
        }
        if (feed == null) {
            pvm.app.messageFlow.emit(Message(notFound))
            return@launch
        }
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
        val feedVm by activity.viewModels<FeedFragment.VM>()
        feedVm.extensionId = extensionId
        feedVm.feedId = folderId
        feedVm.feed = feed
        activity.openFragment<FeedFragment>(
            null, FeedFragment.getBundle(pageTitle, null, extensionId, folderId, folderExtras), cont
        )
    }
}

/**
 * [2026-11-27] AN ALBUM CARD THAT IS A FOLDER: an Album carrying GLADIX_TRACKS_ON_TAP = "1", the marks folderAlbum puts on Go to
 * folder's album (its id is the folder's, e.g. OpenGonic's "dir:<id>"). Generic: no extension or id format is read. Its tap opens
 * the folder page (openFolderPage), its long-press and Play go through FolderMoreBottomSheet's folder paths (asFolderRow), never
 * MediaFragment or MediaMoreBottomSheet, which would load it as an album through Cached (the note on GLADIX_TRACKS_ON_TAP).
 */
fun EchoMediaItem.isFolderCard() = this is Album && extras[GLADIX_TRACKS_ON_TAP] == "1"

/**
 * [2026-11-27] A SONG TAPPED INSIDE A FOLDER CARD IN ANDROID AUTO (AndroidAutoCallback.onSetMediaItems' context branch): from the
 * tapped song, at most [cap], read page by page (forEachPageBounded) so a folder of tens of thousands is never held whole, which
 * the album path's loadAllBounded (up to BoundedLoadAll.ITEM_CEILING) would do. The tapped song first whatever its verdict, then
 * playable ones only, as droppingUnplayable(keepFirst = true). Not found: from the top, capped the same way, as the album path
 * starts at 0 on a miss. The phone's equivalent is FeedClickListener.queueFromPage.
 */
suspend fun PagedData<Track>.folderUpcoming(tappedId: String, cap: Int): List<Track> {
    val upcoming = ArrayList<Track>()
    val fromTop = ArrayList<Track>()
    forEachPageBounded { page ->
        for (track in page) {
            val playable = track.isPlayable == Track.Playable.Yes
            if (upcoming.isEmpty()) {
                if (track.id == tappedId) upcoming += track
                else if (fromTop.size < cap && (fromTop.isEmpty() || playable)) fromTop += track
            } else if (playable) upcoming += track
            if (upcoming.size >= cap) return@forEachPageBounded false
        }
        true
    }
    return upcoming.ifEmpty { fromTop }
}

// The card as the row FolderMoreBottomSheet takes.
// [CORRECTED 2026-11-27, same day] It had no feed and no GLADIX_FOLDER, so it was not isMarkedFolder and the sheet offered no Like
// (liked folders, Nov 6-8), no "Folder" word, and a "Playing from" label with no page to reopen. Now it is a marked folder row:
// - GLADIX_FOLDER = "1" is added to the row's extras (the card carries only folderAlbum's marks). LikeClient then gets the folder
//   with the same marker a folder row sends (FolderMoreBottomSheet.folderAlbum is built from these extras).
// - Its feed is the folder page, loaded only when something reads it (Play's "Playing from" tap reopening it through
//   FeedPageSlot), as Cached.categoryFeed gives a restored tracks-on-tap row: openFolderPage's folderAlbum and loadFolderFeed,
//   first tab only. Opening the sheet loads nothing. The same lambda as categoryFeed's, kept apart so Cached is not touched.
// Play, Shuffle and the queue actions still load by the folder's id (FolderMoreBottomSheet.folderTracks checks hasTracksOnTap
// first), so the feed never changes what is queued.
fun Album.asFolderRow(extensions: ExtensionLoader, extensionId: String): Shelf.Category {
    val album = folderAlbum(id, title, extras[EXTENSION_ID])
    return Shelf.Category(
        id = id, title = title, subtitle = subtitle, image = cover, extras = extras + (GLADIX_FOLDER to "1"),
        feed = Feed(listOf()) { _ ->
            val live = loadFolderFeed(extensions, extensionId, album) ?: throw Cached.NotFound("feed-$extensionId-$id")
            live.getPagedData(live.tabs.firstOrNull())
        },
    )
}

/**
 * [2026-11-21] A HISTORY ROW THAT CAN RELOAD ITS FOLDER: the folder id, when [this] (the row's context) is the "Playing from <folder>"
 * label of the song's OWN folder page; null for everything else. Three tests, all needed:
 * - a feed page label (MediaItemUtils.FEED_PAGE_LABEL) and not Library's (LIBRARY_TAB), which carries the same marker;
 * - the song names its folder (GLADIX_PARENT_ID, OpenGonic only; History keeps it, HistoryEntity.toSlimKeepingRoutingKeys);
 * - the label's id is "feed_page:" + that folder id. A page opened from a folder row or by Go to folder takes the folder id as its
 *   feedId (CategoryViewHolder's openFeed, MediaMoreBottomSheet.goToFolder), and MediaItemUtils.feedPageLabel prefixes it.
 * So the folder is the one Go to folder opens, by the same loader, and no extension's id format is read here.
 * NOT MATCHED, AND LEFT ON TODAY'S SEED PATH (HistoryFragment): Offline folders (their songs carry no GLADIX_PARENT_ID, and their
 * ids cannot be opened, Cached.categoryFeed), see-all pages, Library labels, and a song played from an ANCESTOR folder's Play or
 * menu, whose label names that ancestor instead.
 */
fun EchoMediaItem?.reloadableFolderOf(song: Track): String? {
    val label = this as? Radio ?: return null
    if (label.extras[MediaItemUtils.FEED_PAGE_LABEL] != "true" || label.extras.containsKey(MediaItemUtils.LIBRARY_TAB)) return null
    val parentId = song.extras[GLADIX_PARENT_ID]?.takeIf { it.isNotBlank() } ?: return null
    return parentId.takeIf { label.id == MediaItemUtils.FEED_PAGE_ID_PREFIX + it }
}

/**
 * [2026-11-21] THE FOLDER PAGE'S OWN SONGS, FOR A HISTORY REPLAY (PlayerCallback.backfillQueue): the songs a tap on that page
 * queues, not the tracks-on-tap walk Play uses (the user's decision; OpenGonic declared the same list as customTrackList on
 * Nov 7-8). Loaded as Go to folder loads the page (folderAlbum, loadFolderFeed), first tab only as Cached.categoryFeed does, every
 * page read under BoundedLoadAll's ceiling. Subfolder rows are skipped. Null when the extension has no page for it.
 * IN THE SAVED FOLDER SORT when one is saved: the shared "$extensionId-$FOLDER_SORT_SCOPE" entry, applied as
 * FeedData.getFeedSourceData applies it on a scoped page (lists flattened, a field these rows do not offer falls back to Title,
 * folders and "All songs" set apart, so the songs are sorted among themselves). No saved sort: page order.
 * ⚠️ TWO KNOWN GAPS, both cosmetic: a page opened by Go to folder has no sortScope (MediaMoreBottomSheet.goToFolder), so it was
 * sorted by its own per-page key, and an unsaved Apply sorts one page only (FeedData.persistSortState); either way the original
 * queue's order may differ from the shared sort's. And the disk entry is read, not FeedData's in-process sharedSorts, which
 * matches it after every saved write.
 */
suspend fun loadFolderSongs(
    context: Context, extensions: ExtensionLoader, extensionId: String, folderId: String, title: String?, routing: String?,
): List<Track>? {
    val feed = loadFolderFeed(extensions, extensionId, folderAlbum(folderId, title, routing)) ?: return null
    val shelves = feed.getPagedData(feed.tabs.firstOrNull()).pagedData.loadAllBounded().flatMap { shelf ->
        when (shelf) {
            is Shelf.Category, is Shelf.Item -> listOf(shelf)
            is Shelf.Lists.Categories -> shelf.list
            is Shelf.Lists.Items -> shelf.list.map { it.toShelf() }
            is Shelf.Lists.Tracks -> shelf.list.map { it.toShelf() }
        }
    }
    val saved = withContext(Dispatchers.IO) {
        context.getFromCache<FeedSort.State>("$extensionId-$FOLDER_SORT_SCOPE", "sort")
    }
    val songs = shelves.filterNot { it.isTracksOnTapOnly() || it.isMarkedFolder() }
    val ordered = if (saved == null) songs else {
        val sort = saved.feedSort?.let { if (it.shouldBeVisible(shelves) != null) it else FeedSort.Title }
        when {
            sort != null -> sort.sorter.invoke(context, songs, saved.reversed)
            saved.reversed -> songs.reversed()
            else -> songs
        }
    }
    return ordered.mapNotNull { (it as? Shelf.Item)?.media as? Track }
}

/**
 * [2026-11-12] A LOAD-ON-TAP QUEUE IS AT MOST FeedClickListener.DECLARED_QUEUE_CAP (2,000) SONGS, BY A FAIR SAMPLE (the user's
 * decision of 2026-11-12, like Roon; it replaces "no cap" for load-on-tap folders and "All songs" only). Why: every queued song is
 * a ~20-30 KB MediaItem (MediaItemUtils' parked memory note), so an uncapped folder Shuffle built 10k+ of them and ran a 256 MB
 * heap out (two fatal OOMs on 1178). 2,000 is the existing figure: the saved queue keeps 2,000 upcoming anyway
 * (ResumptionUtils.QUEUE_CAP_UPCOMING), and the liked list already queues 2,000.
 * - SHUFFLE: the whole list shuffled fairly and the first 2,000 kept, then put back in SOURCE order. The player is given that
 *   in-order sample with shuffle on (setQueue's shuffleList, the liked list's header Shuffle path), so the first song is random
 *   and turning shuffle off shows the sample in folder order.
 * - PLAY: the first 2,000 in source order.
 * At or under the cap the list is returned as it is: exactly today's queue.
 */
// [2026-11-13] [stoppedEarly]: Play stopped reading at the cap, so [total] is not the list's size (see QueueSampler).
// [CORRECTED 2026-11-22] "is not" is now "may not be": Play stops on the cap-th song, so a list of exactly cap songs also reports
// stoppedEarly, with total equal to its size. Nothing reads it today (isSample has no caller).
class QueueSample(val tracks: List<Track>, val total: Int, val stoppedEarly: Boolean = false) {
    val isSample get() = stoppedEarly || tracks.size < total
}

/**
 * [2026-11-13] THE SAME SAMPLE, TAKEN WHILE READING (Crashlytics 63ec9068, the user's decision): [offer] each page as it arrives
 * (loadTracksOnTap's onPage) and only the kept songs are held, never the whole list. It replaces sampleForQueue, which sampled a
 * list already loaded whole.
 * - SHUFFLE: a reservoir of [cap] (Algorithm R: song number i, counted from 0, replaces a random kept one with chance cap/(i+1)),
 *   which is a uniform sample of the whole list like the shuffled-indices one it replaces. Each song is kept with its position
 *   and the sample is put back in SOURCE order at the end, so the rule above holds. Every page is read, so [QueueSample.total]
 *   is exact: "Shuffling 2,000 of N songs".
 * [CORRECTED 2026-11-13] Neither message is shown any more (PlayerViewModel.playTracksOnTap): the cap is silent. The total is
 *   still counted, and stoppedEarly still set, for any later use.
 * - PLAY: the first [cap] in source order, then false, which stops the reading. The total is unknown ("Playing the first 2,000
 *   songs"): counting it would mean reading the rest.
 * [dropUnplayable]: the songs counted and kept are the playable ones (MediaItemUtils.droppingUnplayable, per page), as Play and
 * Shuffle filtered the whole list before. Play next and Add to queue pass false: they did not filter, and still do not.
 */
class QueueSampler(
    private val shuffle: Boolean,
    private val dropUnplayable: Boolean = true,
    private val cap: Int = FeedClickListener.DECLARED_QUEUE_CAP,
) {
    private val kept = ArrayList<Pair<Int, Track>>()
    private var total = 0
    private var stoppedEarly = false

    fun offer(page: List<Track>): Boolean {
        for (track in if (dropUnplayable) page.droppingUnplayable() else page) {
            val position = total
            if (kept.size < cap) kept.add(position to track)
            else if (!shuffle) {
                stoppedEarly = true
                return false
            } else {
                val slot = Random.nextInt(position + 1)
                if (slot < cap) kept[slot] = position to track
            }
            total++
            // [2026-11-22] PLAY STOPS ON THE CAP-TH SONG KEPT, not on the next one. The branch above stopped only when song
            // cap + 1 arrived, so a page ending exactly at the cap returned true and the walk read one more whole page to throw
            // away: with OpenGonic's 2,000-song All songs pages (the user, 2026-11-22), every Play read 4,000 songs to keep 2,000.
            // That branch stays for an offer made after this one returned false. Shuffle still reads every page.
            if (!shuffle && kept.size >= cap) {
                stoppedEarly = true
                return false
            }
        }
        return true
    }

    fun result() = QueueSample(kept.sortedBy { it.first }.map { it.second }, total, stoppedEarly)
}

// A tracks-on-tap row that is not a folder: OpenGonic's "All songs". Folder rows carry the marker too.
fun Shelf.isTracksOnTapOnly() = hasTracksOnTap() && !isMarkedFolder()

// The order kept first under a sort or a search (FeedData.getFeedSourceData): "All songs", then marked folders, then the rest,
// each group in the order it came. Nothing marked: the list as it was.
fun List<Shelf>.keptFirst(): List<Shelf> {
    val (onTap, others) = partition { it.isTracksOnTapOnly() }
    val (folders, rest) = others.partition { it.isMarkedFolder() }
    return onTap + folders + rest
}
