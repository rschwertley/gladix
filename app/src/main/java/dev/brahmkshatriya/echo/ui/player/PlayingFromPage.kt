package dev.brahmkshatriya.echo.ui.player

import android.os.Bundle
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.clients.RadioClient
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getAs
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtension
import dev.brahmkshatriya.echo.extensions.cache.Cached
import dev.brahmkshatriya.echo.playback.MediaItemUtils
import dev.brahmkshatriya.echo.playback.MediaItemUtils.context
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.playback.StationSongs
import dev.brahmkshatriya.echo.playback.StationSongs.isSongRadioLabel
import dev.brahmkshatriya.echo.ui.common.FragmentUtils.openFragment
import dev.brahmkshatriya.echo.ui.common.SnackBarHandler.Companion.createSnack
import dev.brahmkshatriya.echo.ui.common.UiViewModel
import dev.brahmkshatriya.echo.ui.feed.FeedFragment
import dev.brahmkshatriya.echo.ui.feed.FeedPageSlot
import dev.brahmkshatriya.echo.ui.main.LibraryFragment
import dev.brahmkshatriya.echo.ui.main.MainFragment
import dev.brahmkshatriya.echo.ui.media.MediaFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference

/**
 * [2026-12-25] The page "Playing from" opens, for both full-screen players. Moved here unchanged from PlayerFragment
 * (applyCurrent, openItem, openLibraryTab, openFeedPage, cachedPageHolds) when the TV player got the same tap.
 *
 * [beforeOpen] runs just before a page opens, never when there is nothing to open ("Couldn't load"). It gets a lookup for that
 * page's view, null until the page is there. TV uses it to put the focus on the page (MainActivity.landOnOpenedPage); the phone
 * passes nothing.
 */
class PlayingFromPage(
    private val fragment: Fragment,
    private val viewModel: PlayerViewModel,
    private val uiViewModel: UiViewModel,
    private val beforeOpen: (page: () -> View?) -> Unit = {},
) {
    /** What a tap on "Playing from" does for [item], or null when it has no page to open. */
    fun opener(item: MediaItem): (() -> Unit)? {
        val extId = item.extensionId
        val itemContext = item.context
        // [CORRECTED 2026-11-07] Was `is EchoMediaItem.Lists, is Artist` since a14a8bc7 (2026-05-11), which made a Radio
        // context tappable too, because Radio is an EchoMediaItem.Lists: "Playing from <song> Radio"
        // (MediaItemUtils.trackRadioPlaceholder) opened a radio page for an id that is a track's. Now album, playlist and
        // artist only, never Radio or Track, so the feed-page label (MediaItemUtils.feedPageLabel) is a label only as well.
        // Same Lists-captures-Radio trap as isReplayableContext.
        // [CORRECTED 2026-11-08] The correction above was a mistake and is reverted: Radio taps are a working feature
        // since May 13 (a14a8bc7). The first-song case was solved Jun 21 (radio=track on the SearchFragment placeholder) and
        // silently undone Jul 8 (542b094f), when MediaItemUtils.trackRadioPlaceholder replaced it without that extra; restored
        // 2026-11-08. 1174 removed Radio taps on the claude.ai assistant's Nov 7 recommendation (citing the May 13 intent,
        // not a device finding). Every Radio context taps as in 1173 again, real stations, the "<song> Radio" placeholder
        // and History-restored ones alike. The one exception is the feed-page label (MediaItemUtils.feedPageLabel), excluded
        // by its FEED_PAGE_LABEL marker: its id is "feed_page:<feedId>", which no extension can load as a radio.
        val navigableContext = when (itemContext) {
            is EchoMediaItem.Lists, is Artist -> itemContext.takeUnless {
                it.extras[MediaItemUtils.FEED_PAGE_LABEL] == "true"
            }
            else -> null
        }
        // [2026-11-08] The feed-page label is tappable now too: it reopens its folder or "see all" page (openFeedPage).
        return when {
            // [2026-12-25] A radio's first song: its context is a label only Deezer can open (it reads "radio" to "track"). Others took
            // the song's id for a station's and failed, or showed an empty page.
            itemContext is Radio && extId != ExtensionLoader.DEEZER_ID && itemContext.isSongRadioLabel() ->
                ({ openSongRadio(extId, itemContext, item.track) })
            navigableContext != null -> ({ openItem(extId, navigableContext) })
            // [2026-11-08] Before the feed-page arm: the Library label carries FEED_PAGE_LABEL too (MediaItemUtils.libraryTabLabel).
            itemContext is Radio && itemContext.extras[MediaItemUtils.LIBRARY_TAB] != null ->
                ({ openLibraryTab(itemContext) })
            itemContext is Radio && itemContext.extras[MediaItemUtils.FEED_PAGE_LABEL] == "true" ->
                ({ openFeedPage(extId, itemContext, item.track.id) })
            else -> null
        }
    }

    // The page openFragment is about to put on top. Weak, so the lookup does not keep the page before it alive.
    private fun newPage(): () -> View? {
        val manager = fragment.requireActivity().supportFragmentManager
        val before = WeakReference(manager.findFragmentById(R.id.navHostFragment))
        return { manager.findFragmentById(R.id.navHostFragment)?.takeIf { it !== before.get() }?.view }
    }

    fun openItem(extension: String, item: EchoMediaItem) {
        beforeOpen(newPage())
        fragment.requireActivity().openFragment<MediaFragment>(
            null, MediaFragment.getBundle(extension, item, false)
        )
    }

    private var songRadioOpen: Job? = null

    /**
     * [2026-12-25] "Playing from <song> Radio" on a radio's first song, any extension but Deezer. In order:
     * 1. The extension's station the queue already has songs from.
     * 2. The songs Gladix queued under the label itself, when the extension has no station (the page shows them, StationSongs).
     * 3. The station the extension gives for the song, asked directly: PlayerRadio.start would record it as one being played.
     * 4. Otherwise "Couldn't load <song> Radio", as openFeedPage.
     * 3 can take a moment, so the page opens only if the player is still as it was at the tap.
     */
    private fun openSongRadio(extId: String, label: Radio, tapped: Track) {
        if (songRadioOpen?.isActive == true) return
        val sheet = uiViewModel.playerSheetState.value
        songRadioOpen = fragment.lifecycleScope.launch {
            val state = viewModel.playerState
            val queued = StationSongs.queued(state, extId, label)
            val radio = queued.station
                ?: label.takeIf { queued.songs.size > 1 }
                ?: (queued.seed ?: tapped.takeIf { it.id == label.id })?.let { song ->
                    // [2026-12-26] PlayerRadio.start did not make this one, so its song is noted here, for the page's first row and cover.
                    stationFor(extId, song)?.also { StationSongs.rememberSeed(extId, it, song) }
                }
                // The queue may have been filled while the extension was asked.
                ?: label.takeIf { StationSongs.queued(state, extId, label).songs.size > 1 }
            if (uiViewModel.playerSheetState.value != sheet || fragment.parentFragmentManager.isStateSaved) return@launch
            if (radio != null) openItem(extId, radio)
            else fragment.createSnack(fragment.getString(R.string.could_not_load_x, label.title))
        }
    }

    private suspend fun stationFor(extId: String, song: Track): Radio? {
        if (!song.isRadioSupported) return null
        val extension = viewModel.extensions.music.getExtension(extId) ?: return null
        return withTimeoutOrNull(STATION_TIMEOUT_MS) {
            extension.getAs<RadioClient, Radio> { radio(song, null) }.getOrElse {
                if (it is CancellationException) throw it
                null
            }
        }
    }

    /**
     * [2026-11-08] "Playing from Library - <tab>": the Library screen on that tab, the way a bottom-nav tap reaches it (close
     * any page on top, then switch the nav). Nothing is loaded here, so it never ends in "Couldn't load". The tab goes as a
     * fragment result that LibraryFragment applies (FeedData.selectTabById); a Library not yet created gets it once it is.
     */
    private fun openLibraryTab(label: Radio) {
        val manager = fragment.requireActivity().supportFragmentManager
        beforeOpen {
            (manager.findFragmentById(R.id.navHostFragment) as? MainFragment)
                ?.childFragmentManager?.findFragmentByTag("library")?.takeIf { !it.isHidden }?.view
        }
        uiViewModel.collapsePlayer()
        if (!uiViewModel.isMainFragment.value)
            manager.popBackStack(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        uiViewModel.navigation.value = uiViewModel.navIds.indexOf(R.id.libraryFragment)
        val tabId = label.extras[MediaItemUtils.LIBRARY_TAB]?.takeIf { it.isNotEmpty() } ?: return
        manager.setFragmentResult(LibraryFragment.LIBRARY_TAB_RESULT, Bundle().apply {
            putString("tabId", tabId)
            putString("extensionId", label.extras[MediaItemUtils.FEED_PAGE_EXTENSION])
        })
    }

    private var feedPageOpen: Job? = null

    /**
     * [2026-11-08] "Playing from <page>": reopen that folder or "see all" page. In order:
     * 1. The live page, when the label's slot key matches FeedPageSlot's (the queue was set from that page in this process).
     * 2. Otherwise the cached copy, ONLY IF IT HOLDS THE PLAYING SONG ([cachedPageHolds]): feed ids are not unique (see
     *    FeedPageSlot), so the cache entry under this id can be another page of the same id.
     * 3. Otherwise "Couldn't load <page>", rather than a page whose Retry cannot work (FeedFragment's loader note).
     * The opener always sets all three of FeedFragment.VM's fields. FeedFragment.feedData copies vm.feed, which otherwise holds
     * whatever page openFeed opened last, and its loader would save that page under this feed id (Cached.savingFeed). With
     * null the loader throws Cached.NotFound before saving, and the cached copy renders, the process-death path FeedArgs
     * describes. The ids also go in the arguments, which win (FeedArgs.resolveFeedIds), and are the same values.
     */
    private fun openFeedPage(itemExtId: String, label: Radio, trackId: String) {
        if (feedPageOpen?.isActive == true) return
        val feedId = label.id.removePrefix(MediaItemUtils.FEED_PAGE_ID_PREFIX)
        val extId = label.extras[MediaItemUtils.FEED_PAGE_EXTENSION] ?: itemExtId
        val live = label.extras[MediaItemUtils.FEED_PAGE_SLOT]?.let { FeedPageSlot.get(it, extId, feedId) }
        feedPageOpen = fragment.lifecycleScope.launch {
            val found = feedId.isNotEmpty() &&
                (live != null || withContext(Dispatchers.IO) { cachedPageHolds(extId, feedId, trackId) })
            if (!found) {
                fragment.createSnack(fragment.getString(R.string.could_not_load_x, label.title))
                return@launch
            }
            val feedVm by fragment.activityViewModels<FeedFragment.VM>()
            feedVm.extensionId = extId
            feedVm.feedId = feedId
            feedVm.feed = live
            beforeOpen(newPage())
            fragment.requireActivity().openFragment<FeedFragment>(
                null, FeedFragment.getBundle(label.title, null, extId, feedId)
            )
        }
    }

    // The first tab's declared list when the page has one (Offline's folders, OpenGonic's), otherwise its first cached page.
    // A song further down a page with no declared list reads as absent, which gives the message, never a wrong page.
    private suspend fun cachedPageHolds(extId: String, feedId: String, trackId: String): Boolean = runCatching {
        val feed = Cached.getFeedShelf(viewModel.app, extId, feedId).getOrThrow()
        val data = feed.getPagedData(feed.notSortTabs.firstOrNull())
        data.buttons?.customTrackList?.let { list -> return@runCatching list.any { it.id == trackId } }
        data.pagedData.loadPage(null).data.any { shelf ->
            when (shelf) {
                is Shelf.Item -> shelf.media.id == trackId && shelf.media is Track
                is Shelf.Lists.Tracks -> shelf.list.any { it.id == trackId }
                is Shelf.Lists.Items -> shelf.list.any { it is Track && it.id == trackId }
                else -> false
            }
        }
    }.getOrElse {
        if (it is CancellationException) throw it
        false
    }

    private companion object {
        // How long a tap waits for the extension's station before "Couldn't load".
        const val STATION_TIMEOUT_MS = 10_000L
    }
}
