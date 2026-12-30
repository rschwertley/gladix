package dev.brahmkshatriya.echo.ui.feed

import android.os.Parcelable
import androidx.paging.LoadState
import androidx.paging.LoadStates
import androidx.paging.PagingData
import androidx.paging.cachedIn
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.utils.CrashKeys
import dev.brahmkshatriya.echo.utils.BoundedLoadAll.loadAllBounded
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.ExtensionType
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Tab
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Metadata
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtensionOrThrow
import dev.brahmkshatriya.echo.extensions.cache.Cached
import dev.brahmkshatriya.echo.extensions.builtin.offline.MediaStoreUtils.searchBy
import dev.brahmkshatriya.echo.ui.common.PagedSource
import dev.brahmkshatriya.echo.ui.feed.FeedType.Companion.toFeedType
import dev.brahmkshatriya.echo.ui.feed.viewholders.HorizontalListViewHolder
import dev.brahmkshatriya.echo.utils.CacheUtils.cacheDir
import dev.brahmkshatriya.echo.utils.CacheUtils.getFromCache
import dev.brahmkshatriya.echo.utils.CacheUtils.saveToCache
import dev.brahmkshatriya.echo.utils.CoroutineUtils.combineTransformLatest
import dev.brahmkshatriya.echo.utils.image.FinishedCover
import dev.brahmkshatriya.echo.utils.image.FinishedCover.Companion.playlists
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadDrawable
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted.Companion.Lazily
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.ref.WeakReference

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
data class FeedData(
    private val feedId: String,
    private val scope: CoroutineScope,
    private val app: App,
    private val extensionLoader: ExtensionLoader,
    private val cached: suspend ExtensionLoader.() -> State<Feed<Shelf>>?,
    private val load: suspend ExtensionLoader.() -> State<Feed<Shelf>>?,
    private val defaultButtons: Feed.Buttons,
    private val noVideos: Boolean,
    private val extraLoadFlow: Flow<*>,
    // [2026-11-18] Non-null for a page opened from a marked folder row (CategoryViewHolder): all such pages of one extension share
    // ONE saved sort, "$extensionId-$sortScope", instead of one per folder. See sortKey and sharedSortState.
    private val sortScope: String? = null,
    // [2026-12-28] The TV player's Info panel: see FeedType.asRow.
    private val oneColumn: Boolean = false,
) {
    // ══ PREFETCH ══ Warm the track lists of playlists the user is looking at, so a tap that follows is a
    // cache hit rather than a fresh round trip. FeedFragment owns the trigger (scroll-settle + debounce and
    // which rows are visible); this half owns the gates, the extension lookup and the cap.
    //
    // PLAYLISTS ONLY. Every playlist loadTracks implementation read - Deezer, Offline, Unified, plus
    // Spotify and Tidal - uses only the id and routing extras, all set when the item is parsed into a
    // shelf. Albums are excluded because that is where both known failure shapes live: Tidal's album
    // loadTracks does album.extras["json"]!! on a field written by loadAlbum, so an unloaded item throws;
    // Spotify's passes the album object into toTrack, so an unloaded item silently degrades every track's
    // metadata. Albums get their speed from the durable cache and the Deezer results() handoff instead.
    //
    // NOT WHILE PLAYING is doing real work, not defensive boilerplate: the 2026-05-27 per-track
    // api.track() lookup was reverted because a speculative network call competing with playback caused
    // battery drain and cellular playback problems. This is the same shape, so it carries the same guard.
    // UNMETERED covers the cellular half.
    //
    // PROCESS-WIDE CAP, not per feed or per tab: a per-tab reset would let a user defeat it by cycling
    // tabs. The durable cache means an item is warmed at most once per TTL, so the cap is rarely
    // approached. When it is, prefetch silently stops and the user gets exactly today's behaviour - a
    // degradation to the status quo rather than a failure, which is the right trade for something
    // speculative, but silent, so it is written down here rather than left to be discovered in a profiler.
    fun warmTracks(items: List<FeedType>, isPlaying: Boolean) {
        if (isPlaying || !app.isUnmetered) return
        scope.launch {
            for (feedItem in items) {
                if (warmsIssued.get() >= MAX_WARMS_PER_PROCESS) return@launch
                val playlist = when (feedItem) {
                    is FeedType.Media -> feedItem.item
                    is FeedType.MediaGrid -> feedItem.item
                    else -> null
                } as? Playlist ?: continue
                warmsIssued.incrementAndGet()
                // getExtension throws for an unknown id; a warm must never surface anything.
                runCatching {
                    Cached.warmPlaylistTracks(app, getExtension(feedItem.extensionId), playlist)
                }
            }
        }
    }

    val current = extensionLoader.current
    val usersFlow = extensionLoader.db.currentUsersFlow
    suspend fun getExtension(id: String) =
        extensionLoader.getFlow(ExtensionType.MUSIC).getExtensionOrThrow(id)

    val layoutManagerStates = hashMapOf<Int, Parcelable?>()
    val visibleScrollableViews = hashMapOf<Int, WeakReference<HorizontalListViewHolder>>()

    // Surface flag for FeedType.toFeedType — drops the category preview's expand arrow on TV only.
    private val isTv = app.context.isTv()

    private val refreshFlow = MutableSharedFlow<Unit>(1)
    private val cachedState = MutableStateFlow<Result<State<Feed<Shelf>>?>?>(null)
    private val loadedState = MutableStateFlow<Result<State<Feed<Shelf>>?>?>(null)
    private val selectedTabFlow = MutableStateFlow<Tab?>(null)

    val loadedShelves = MutableStateFlow<List<Shelf>?>(null)
    var searchToggled: Boolean = false
    var searchQuery: String? = null
    // [2026-11-25] The extension the open search belongs to; dataFlow clears the search when it changes.
    private var searchExtensionId: String? = null
    val feedSortState = MutableStateFlow<FeedSort.State?>(null)

    /**
     * ⚠⚠ WHAT THE LAST RENDER APPLIED, WHICH IS NOT WHAT [feedSortState] AND [searchQuery] SAY NOW.
     * GitHub #4 follow-up (2026-10-29): with "Reversed" on, a tap in Library -> Tracks queued the rows
     * ABOVE it, because the tap sliced Feed.Buttons.customTrackList in the EXTENSION'S order while the
     * screen showed the sorted one. FeedAdapter.inDisplayOrder reads this to queue what is on screen.
     * ⚠️ WHY A RECORD AND NOT A READ OF THE STATE: searchQuery is written on every keystroke
     * (ButtonsAdapter's text listener) but the feed re-renders only on submit, so "a query is set" is
     * true while the rows are still unfiltered - and, with no sort, still PAGED, which would queue a
     * ~100-item window. Written by [getFeedSourceData] alongside the data it describes.
     * [CORRECTED 2026-11-25] "the feed re-renders only on submit" is no longer true: typing now re-filters after a
     * 300 ms pause (ButtonsAdapter's text listener). The record is still needed: within that pause, and while the
     * re-render runs, searchQuery is ahead of what is on screen.
     * [2026-12-30] The phone Library's header (LibraryHeader) writes searchQuery only as it applies it; the re-render still takes time.
     *   [DisplayOrder.Rebuilt]  - a sort field or a search: the shelves were flattened, and the rendered
     *                             PagedData.Single IS the whole processed list (up to MAX_SORT_SEARCH_ITEMS).
     *   [DisplayOrder.Reversed] - "Reversed" alone: shelves NOT flattened, so a carousel (Library -> All)
     *                             keeps its own order and only the sections move.
     *   [DisplayOrder.Source]   - the extension's order; everything else.
     */
    enum class DisplayOrder { Source, Reversed, Rebuilt }

    @Volatile
    var displayOrder = DisplayOrder.Source
        private set

    // The (extensionId, tabId) the CURRENT feedSortState was loaded for. Captured at the disk read below,
    // in the same block and from the same source, so persistSortState can never pair a fresh tab with a
    // stale state — the defect this whole change exists to remove. feedId is a constructor property and
    // needs no capture.
    private var sortStateExtensionId: String? = null
    private var sortStateTabId: String? = null

    // [2026-11-27] The sort key whose state feedSortState now holds (dataFlow), for extSortFor.
    @Volatile
    private var sortLoadedKey: String? = null

    /**
     * [2026-11-27] What the last live render of a tab that sorts itself sent (ExtSortedTab.kt), with that tab's id: Play and
     * Shuffle on it (tabTracksOnTap) load in the order on screen, as displayOrder is the record for every other tab. A record and
     * not a read of feedSortState / searchQuery, for displayOrder's reason: within a search pause the query is ahead of the screen.
     */
    private class ExtShown(val tabId: String, val params: Map<String, String>)

    @Volatile
    private var extShown: ExtShown? = null

    // [2026-11-18] The saved-sort key. A scoped page (sortScope) drops the page and tab ids, so every folder page of one extension
    // reads and writes the same entry. Every other page keeps "$extensionId-$feedId-$tabId" exactly as before.
    private fun sortKey(extensionId: String?, tabId: String?) =
        if (sortScope != null) "$extensionId-$sortScope" else "$extensionId-$feedId-$tabId"

    // [2026-11-18] The scoped key this page last loaded, for the shared-sort collector in init. Null on unscoped pages.
    private val sortKeyFlow = MutableStateFlow<String?>(null)
    private val pageToken = pageTokens.incrementAndGet()

    /**
     * [2026-11-18] The sort field actually applied on the last render, for the header chip (ButtonsAdapter.configure). Set only on
     * a scoped page, where it can differ from the saved one: a saved field this page does not offer (FeedSort.shouldBeVisible)
     * renders as Title, and the saved choice is left as it is. Null everywhere else, so the chip shows the saved field as before.
     * [CORRECTED 2026-11-26] Also set on an unscoped page when FeedSort.resolveFor changed the field (a saved Subtitle sorting as
     * Artists or Creator); still null there otherwise.
     * [2026-11-26] Stored with the saved field and tab it was worked out for (AppliedSort); buttonsFlow shows it only while both
     * still match, otherwise the saved name. Before, the previous value showed after picking a new sort or switching tab, until
     * the next render replaced it. Render-time only: nothing here is written to disk and it starts no render pass.
     */
    private val appliedSortFlow = MutableStateFlow<AppliedSort?>(null)

    // [2026-11-26] label: the applied sort's title for these rows (FeedSort.titleFor), so Date reads "Release date" on an album list.
    private data class AppliedSort(val tabId: String?, val saved: FeedSort?, val label: Int?)

    /**
     * Persist (or remove) the CURRENT [feedSortState] under the key it was loaded for.
     *
     * ⚠️ CALL THIS FROM USER ACTIONS ONLY. Saving a sort is something a person asks for; it is not a
     * property of having rendered the feed. Until 2026-09-06 the write lived inside getFeedSourceData and
     * fired on EVERY pass through the sort branch, pairing `selectedTabFlow.value` (already advanced by a
     * tab switch) with `feedSortState.value` (not yet re-read for the new tab, because that read lives in
     * a SEPARATE collector — see dataFlow). A saved sort on one tab was therefore written to a different
     * tab's key, silently and permanently.
     *
     * WHY THAT MATTERED MORE THAN IT LOOKS. The gate it arms is not cosmetic: getFeedSourceData's sort
     * branch runs data.loadTill(shelfLimit = 2000, itemLimit = MAX_SORT_SEARCH_ITEMS) BEFORE the flatMap,
     * materialising up to 2000 raw Shelf objects each still holding its full track list. That is the shape
     * that OOM'd on Combine's feed; MAX_SORT_SEARCH_ITEMS exists as a CAP added in response (015428a5,
     * 2026-07-19), sized on the assumption that the branch is user-requested. A spurious write breaks that
     * assumption — it arms an eager load on a feed nobody chose to sort.
     *
     * ⚠️ WHO WAS AFFECTED: everyone who has ever applied a saved sort on ANY tab of a MULTI-TAB feed.
     * Library and Home both qualify. The damaged tab is not the sorted one — it is whichever tab the user
     * switched TO while the previous tab's state was still loaded, and because the entry is on disk it
     * survived restarts. It went unnoticed on flat tabs (Library's Playlists/Albums/Tracks/Artists), where
     * every shelf is already a Shelf.Item and the flatMap is a no-op; it is glaring on a tab of carousels.
     *
     * ⚠️ save == false MEANS DELETE, NOT SKIP. Applying with the checkbox unticked, or resetting from the
     * sheet's toolbar, must REMOVE any existing entry. Skipping the write instead (what the old code did)
     * left the previous entry on disk to be restored on the next feed load — which is why the reset action
     * appeared to work and then silently un-did itself.
     *
     * The delete is a direct File.delete() HERE rather than a CacheUtils API, matching
     * Cached.bustTracksCache: CacheUtils states a deliberate no-delete policy in getFromCache's comment,
     * and this keeps that intact. Deliberately NOT saveToCache(key, null) — that writes the JSON literal
     * `null`, which getFromCache then fails to decode into a non-nullable State and logs as
     * "getFromCache unreadable: folder=sort" on EVERY feed load, forever.
     *
     * [2026-11-19] Except on a scoped page (sortScope), where an unsaved Apply (unsavedApply = true, from FeedSortBottomSheet)
     * writes NOTHING: it sorts this page only, and the shared "$extensionId-folders" entry, on disk and in sharedSortState, is
     * left as it is for every other folder page. There only a saved Apply, Reset or a chip clear changes the shared entry.
     */
    fun persistSortState(unsavedApply: Boolean = false) = scope.launch(Dispatchers.IO) {
        if (sortScope != null && unsavedApply) return@launch
        val extensionId = sortStateExtensionId ?: return@launch
        val key = sortKey(extensionId, sortStateTabId)
        val state = feedSortState.value
        if (state?.save == true) app.context.saveToCache(key, state, "sort")
        else runCatching { File(cacheDir(app.context, "sort"), key.hashCode().toString()).delete() }
        // [2026-11-18] And to every folder page already open: they collect this flow (init). Published as what disk now holds
        // (null after a delete), tagged with this page so its own collector skips it.
        if (sortScope != null) sharedSortState(key).value = SharedSort(state?.takeIf { it.save }, pageToken)
    }

    /**
     * [2026-11-18] One flow per scoped key, process-wide, seeded from disk the first time the key is seen. Needed because a page
     * stays in memory on the back stack: each FeedFragment owns its FeedViewModel (Koin's fragment-scoped viewModel()), whose
     * feedDataMap keeps this FeedData alive, and dataFlow re-reads the saved sort only when the feed reloads. Without it, a sort
     * changed on folder B was not shown on folder A on the way back.
     */
    private suspend fun sharedSortState(key: String): MutableStateFlow<SharedSort> = sharedSorts[key]
        ?: withContext(Dispatchers.IO) { app.context.getFromCache<FeedSort.State>(key, "sort") }
            .let { disk -> sharedSorts.getOrPut(key) { MutableStateFlow(SharedSort(disk, 0L)) } }

    private data class SharedSort(val state: FeedSort.State?, val by: Long)
    // ⚠️ NO INITIAL VALUE, AND cached/loadedFeedTypeFlow COMBINE IT - so pagingFlow emits nothing until this has
    // emitted once (2026-11-01). On every feed screen that first emission is ButtonsAdapter's first bind (see
    // FeedAdapter.withLoading's searchPrimed note). A screen that leaves the buttons row out must emit it itself.
    // [CORRECTED 2026-12-30] "Every feed screen" but the phone's Library, whose search is in its pinned header: same note.
    val searchClickedFlow = MutableSharedFlow<Unit>()

    private val stateFlow = cachedState.combine(loadedState) { a, b -> a to b }
        .stateIn(scope, Lazily, null to null)

    private val cachedDataFlow = cachedState.combineTransformLatest(selectedTabFlow) { feed, tab ->
        emit(null)
        if (feed == null) return@combineTransformLatest
        emit(getData(feed, tab))
    }.stateIn(scope, Lazily, null)

    // [2026-12-28] The tab loadedDataFlow last ran for, and the update loadedFeedTypeFlow last rendered (see State.isUpdate).
    private var loadedTab: Tab? = null
    private var renderedUpdate: State<*>? = null

    private val loadedDataFlow = loadedState.combineTransformLatest(selectedTabFlow) { feed, tab ->
        val inPlace = feed?.getOrNull()?.isUpdate == true && tab == loadedTab
        loadedTab = tab
        if (!inPlace) emit(null)
        if (feed == null) return@combineTransformLatest
        emit(getData(feed, tab).map { it?.copy(isUpdate = inPlace) })
    }.stateIn(scope, Lazily, null)

    private suspend fun getData(
        state: Result<State<Feed<Shelf>>?>, tab: Tab?
    ) = withContext(Dispatchers.IO) {
        runCatching {
            val (extensionId, item, feed) = state.getOrThrow() ?: return@runCatching null
            // [2026-11-27] A tab that sorts itself gets its default load here, marked GLADIX_EXT_V (no sort or query, so it is saved
            // as usual); a sort or search reloads it in extSourceData. Every other tab: exactly as before.
            val sent = tab?.extListing()?.let { tab.copy(extras = tab.extras + it.extParams(null, null)) } ?: tab
            State(extensionId, item, feed.getPagedData(sent), tab, feed)
        }
    }

    // stateIn: the combine — and its side effects, including the "sort" disk read — runs ONCE per emission
    // instead of once per downstream collector (shouldShowEmpty + buttonsFlow + imageFlow = 3x before).
    // withContext(IO): the read is off the main thread. The read stays INSIDE the combine so feedSortState
    // is set before the emission propagates; moving it out would let buttonsFlow/feedTypeFlow render the
    // previous feed's sort for a frame (wrong-sort flash).
    val dataFlow = cachedDataFlow.combine(loadedDataFlow) { cached, loaded ->
        // [2026-12-28] An update in place (State.isUpdate) keeps the sort and search on screen: a sort chosen but not saved would be lost.
        if (loaded?.getOrNull()?.isUpdate == true) return@combine cached to loaded
        val extensionId = (loaded?.getOrNull() ?: cached?.getOrNull())?.extensionId
        val tabId = selectedTabFlow.value?.id
        // [2026-11-25] THE PAGE SEARCH RESETS ONLY WHEN THE EXTENSION CHANGES. Inherited from upstream Echo (f6f35c18,
        // 2025-07-25, no reason recorded), it reset on EVERY emission here - and a tab switch emits (loadedDataFlow
        // re-runs on selectedTabFlow), as do the cached -> loaded handover and a refresh - so switching Library tabs
        // closed the search and cleared its text. Now it stays open and applies to the new tab (Spotify's Library does
        // the same), and getFeedSourceData applies it only on tabs that show search.
        // A null extensionId is a tab switch or reload in progress (both data flows emit null first): not a change.
        // Untouched: ButtonsAdapter still binds isChecked = searchToggled, so a fresh screen (searchToggled false) still
        // flips the toggle and starts the feed (FeedAdapter's 1160 note). [2026-12-30] Not in the phone's Library, same note.
        if (extensionId != null && extensionId != searchExtensionId) {
            searchQuery = null
            searchToggled = false
            searchExtensionId = extensionId
        }
        val id = sortKey(extensionId, tabId)
        // Captured HERE, with the value, from the same locals — see persistSortState. Any later write uses
        // these rather than re-reading selectedTabFlow, which is what makes a stale pairing impossible
        // rather than merely unlikely.
        sortStateExtensionId = extensionId
        sortStateTabId = tabId
        // ⚠️ NO persistSortState() HERE, and that is not an oversight — this assignment is the LOAD. It
        // writes what disk already holds, so persisting it would be a pure write-back, and it is not a
        // user action. Every OTHER writer of feedSortState either calls persistSortState (the sheet's
        // Apply and reset, the two header chip clears) or carries a comment saying why it must not
        // (FeedClickListener's arm-on-open). Keep that invariant: one writer, one explicit answer.
        feedSortState.value = extensionId?.let {
            if (sortScope != null) sharedSortState(id).value.state
            else withContext(Dispatchers.IO) { app.context.getFromCache(id, "sort") }
        }
        // [2026-11-27] Written AFTER the assignment above, so a reader that sees this key knows feedSortState holds that key's
        // state (or a later user change to it). sortStateTabId cannot say that: it is set before the disk read. See extSortFor.
        sortLoadedKey = extensionId?.let { id }
        if (sortScope != null) sortKeyFlow.value = extensionId?.let { id }
        loadedShelves.value = null
        cached to loaded
    }.stateIn(scope, Lazily, null to null)

    val shouldShowEmpty = dataFlow.map { (cached, loaded) ->
        val data = loaded?.getOrNull() ?: cached?.getOrNull()
        data != null
    }.stateIn(scope, Lazily, false)

    // The (null, null) pair is a reload in progress - the load collector in init clears both states before
    // re-pulling - not a feed without tabs. Skipped (2026-10-31) so the tab row is not emptied, hidden and
    // rebuilt on every reload: on TV that dropped focus from the chosen tab (the Library bounce, see chosenTabId).
    // A feed that really has no tabs still arrives as a non-null state with an empty list.
    // [CORRECTED 2026-10-31, same day] "on TV that dropped focus from the chosen tab (the Library bounce)" rests on
    // the superseded reload theory (see chosenTabId's correction): selecting a tab was found not to re-emit
    // stateFlow, and the bounce shows no loading flash. This skip is not the bounce fix; the cause is open (TabsProbe).
    // [CORRECTED 2026-11-02] No longer open: the bounce was the OK key itself (focus jumped to tab 0 ~30 ms after OK
    // DOWN), fixed by TabsAdapter's OK-down/OK-up handling and confirmed on the device 2026-11-02. TabsProbe is removed.
    val tabsFlow = stateFlow.filter { (cached, loaded) -> cached != null || loaded != null }.map { (cached, loaded) ->
        val state = (loaded?.getOrNull() ?: cached?.getOrNull()) ?: return@map listOf()
        state.feed.tabs.map {
            FeedTab(feedId, state.extensionId, it)
        }
    }

    val selectedTabIndexFlow = tabsFlow.combine(selectedTabFlow) { tabs, tab ->
        tabs.indexOfFirst { it.tab.id == tab?.id }
    }

    // [2026-12-30] The extension and tab whose page is on screen (tab null for a feed without tabs), or null while it is not known: a
    // reload, a failed load, or a selection from before the tabs changed. For LibraryHeader's go-to-top, with the page the list was
    // last on, kept here because it must outlive the view.
    val shownPageFlow = stateFlow.combine(selectedTabFlow) { (cached, loaded), tab ->
        val state = loaded?.getOrNull() ?: cached?.getOrNull() ?: return@combine null
        val tabs = state.feed.tabs
        if (tabs.isEmpty()) state.extensionId to null
        else tabs.find { it.id == tab?.id }?.let { state.extensionId to it.id }
    }
    var listShownFor: Pair<String, String?>? = null

    data class FeedTab(
        val feedId: String,
        val extensionId: String,
        val tab: Tab
    )

    data class Buttons(
        val feedId: String,
        val extensionId: String,
        val buttons: Feed.Buttons,
        val item: EchoMediaItem? = null,
        val sortState: FeedSort.State? = null,
        // [2026-11-18] The chip's label when it differs from sortState.feedSort (see appliedSortFlow). Label only: the chips'
        // clear actions still copy sortState, so clearing Reversed on a Title-fallback page cannot save Title.
        // [2026-11-26] Now the label itself (string resource), not the field: also carries Date's "Release date" (AppliedSort).
        val appliedLabel: Int? = null,
        // [2026-11-27] False on a tab that sorts itself without gladix_ext_sort_reversible (ExtSortedTab.kt): Reversed is not sent
        // there, so a saved Reversed gets no chip (the 1190 stale-label rule). Chip only: the saved entry is left as it is.
        val showReversed: Boolean = true,
        // [2026-12-30] Whether this is the Playlists tab (PlaylistsTab), null when that cannot be told: for the Create Playlist button.
        val playlistsTab: Boolean? = null,
    )

    val buttonsFlow = combine(dataFlow, feedSortState, appliedSortFlow) { data, state, applied ->
        val feed = data.run { second?.getOrNull() ?: first?.getOrNull() } ?: return@combine null
        Buttons(
            feedId,
            feed.extensionId,
            feed.feed.buttons ?: defaultButtons,
            feed.item,
            state,
            applied?.takeIf { state?.feedSort != null && it.saved == state.feedSort && it.tabId == sortStateTabId }?.label,
            // From the tab this emission was loaded for (State.tab), not selectedTabFlow.
            feed.tab.extListing()?.reversible ?: true,
            PlaylistsTab.isIt(feed.source?.tabs.orEmpty(), feed.tab, playlistNames),
        )
    }

    private val playlistNames get() = listOf(R.string.playlist, R.string.playlists).map { app.context.getString(it) }

    private val imageFlow = dataFlow.map { (cached, loaded) ->
        (loaded?.getOrNull() ?: cached?.getOrNull())?.feed?.background
    }.stateIn(scope, Lazily, null)

    val backgroundImageFlow = imageFlow.mapLatest { image ->
        image?.loadDrawable(app.context)
    }.flowOn(Dispatchers.IO).stateIn(scope, Lazily, null)

    val cachedFeedTypeFlow =
        combineTransformLatest(cachedDataFlow, feedSortState, searchClickedFlow) { _ ->
            emit(null)
            val cached = cachedDataFlow.value ?: return@combineTransformLatest
            emit(getFeedSourceData(cached, live = false))
        }.stateIn(scope, Lazily, null)

    val loadedFeedTypeFlow =
        combineTransformLatest(loadedDataFlow, feedSortState, searchClickedFlow) { _ ->
            // [2026-12-28] An update in place is not a reload, the first time it is rendered. A sort or search on it later is one, as before.
            val update = loadedDataFlow.value?.getOrNull()?.takeIf { it.isUpdate }
            val inPlace = update != null && update !== renderedUpdate
            renderedUpdate = update
            if (!inPlace) emit(null)
            val loaded = loadedDataFlow.value ?: return@combineTransformLatest
            emit(getFeedSourceData(loaded, live = true).map { if (inPlace) it.copy(inPlace = true) else it })
        }.stateIn(scope, Lazily, null)

    // ⚠️ KNOWN, SEPARATE DEFECT — the Library double-render flash. This rebuilds a PagedSource on every
    // upstream emission with no equality gate, so identical cache-then-network content renders twice. It
    // shares a CAUSE FAMILY with the sort-write race fixed on 2026-09-06 — combineTransformLatest is
    // combine(*flows).transformLatest(…), which re-runs its transform on every emission and does not
    // coordinate the independent collectors of the same upstreams — but it is NOT the same defect: the
    // flash is redundant work with CORRECT inputs, while that race was single work with MISMATCHED inputs
    // (a fresh tabId against a stale sortState, from two separate collectors).
    // Moving the sort write out of the render path does NOT fix the flash. What it does is make an extra
    // render pass HARMLESS: an extra pass is no longer an extra chance to persist a wrong sort. A previous
    // fix for the flash was reverted over stale-content risk and it remains open.
    val pagingFlow =
        cachedFeedTypeFlow.combineTransformLatest(loadedFeedTypeFlow) { cached, loaded ->
            // Taken from whichever Result actually carries data - loaded first, cached as fallback -
            // so it always describes the PagedData being wrapped. It travels WITH the data (see
            // getFeedSourceData); it is not looked up here.
            val metadata = (loaded?.getOrNull() ?: cached?.getOrNull())?.metadata
            // [2026-12-28] An update in place is handed over as a finished list, never as a new load: Paging then compares it with the rows
            // on screen (FeedAdapter.DiffCallback) and moves, adds, removes or renumbers only what differs. A list with a next page
            // cannot be handed over whole, so it takes the usual way.
            val update = loaded?.getOrNull()?.takeIf { it.inPlace }?.let {
                withContext(Dispatchers.IO) { it.data.loadPage(null) }
            }
            if (update != null && update.continuation == null) emit(PagingData.from(update.data, ALL_LOADED))
            else emitAll(
                PagedSource(
                    loaded?.map { it.data }, cached?.map { it.data }, metadata
                ).flow
            )
        }.cachedIn(scope)

    /**
     * ⚠⚠ RETURNS THE Metadata PAIRED WITH THE PagedData IT DESCRIBES, AND THE PAIRING IS THE
     * POINT - DO NOT REPLACE IT WITH A READ FROM A SIBLING FLOW. PagedSource needs the extension's
     * Metadata to convert a load failure into an AppException (see the note at PagedSource.transform;
     * a wrong one names the wrong extension in the message AND opens the wrong login screen).
     * The obvious cheaper alternative is to read the id at the pagingFlow site from
     * loadedDataFlow/cachedDataFlow - a THIRD flow, not one of the two being combined there. That is
     * the shape the sort-write race was: "a fresh tabId against a stale sortState, FROM TWO SEPARATE
     * COLLECTORS", named in the comment above pagingFlow and fixed on 2026-09-06. Resolving it here,
     * from the same `result` the PagedData is built from, makes the mismatch unrepresentable.
     * ⚠️ NOT AN ARGUMENT FROM THE DOUBLE-RENDER FLASH. That defect is in the same comment and
     * does NOT support this: it is explicitly "redundant work with CORRECT INPUTS". It was cited for
     * this once, wrongly. The sort-write race is the half that applies.
     * (Same lesson as SearchViewModel.quickFeed pairing ids with items rather than holding them in a
     * separate field.)
     */
    data class Source(val metadata: Metadata?, val data: PagedData<FeedType>, val inPlace: Boolean = false)

    // See Source.
    private suspend fun getFeedSourceData(
        result: Result<State<Feed.Data<Shelf>>?>,
        // [2026-11-27] true from loadedFeedTypeFlow, false from cachedFeedTypeFlow. Read only by extSourceData.
        live: Boolean,
    ): Result<Source> = withContext(Dispatchers.IO) {
        val tabId = selectedTabFlow.value?.id
        // [2026-11-27] A tab that sorts itself (ExtSortedTab.kt), from the tab this data was loaded for: none of the branches below.
        val ext = result.getOrNull()?.tab.extListing()
        // [2026-11-25] The query applies only on a tab that shows search (its Feed.Buttons, read as buttonsFlow does). The
        // search now stays open across tab switches (see the reset in dataFlow), so a tab without a search button would
        // otherwise be filtered - and flattened - with nothing on screen to say why. The query is kept, not cleared, so it
        // applies again on a tab that shows search.
        val query = searchQuery?.takeIf { (result.getOrNull()?.feed?.buttons ?: defaultButtons).showSearch }
        val data = if (ext != null) extSourceData(result, ext, live)
        else if (feedSortState.value != null || query != null) {
            result.mapCatching { state ->
                state ?: return@mapCatching PagedData.empty()
                val extensionId = state.extensionId
                val data = state.feed.pagedData

                val sortState = feedSortState.value
                // [2026-11-26] The tab this sortState was loaded for (dataFlow sets both), stored with appliedSortFlow.
                val sortTabId = sortStateTabId
                var shelves = data.loadTill(
                    shelfLimit = 2000, itemLimit = MAX_SORT_SEARCH_ITEMS,
                ) { shelf -> if (shelf is Shelf.Lists<*>) shelf.list.size.coerceAtLeast(1) else 1 }
                // [2026-11-24] STAND-ALONE HEADINGS ARE DROPPED once the list is re-ordered (a sort field, Reversed or a search): a
                // Shelf.Category with no feed, which toFeedType draws as a heading (DeezerArtistClient's "Top", an extension's genre
                // page). They mean nothing in a re-ordered list: Title sorted them among the songs, other sorts put them last, a
                // search matched their text, and Reversed put them below their own section. Matches the 2026-09-06 drop of section
                // titles in the flatMap below. A row marked tracks-on-tap is kept. The truncated notice is added after this, so stays.
                if (sortState?.feedSort != null || sortState?.reversed == true || query != null)
                    shelves = shelves.filterNot { it is Shelf.Category && it.feed == null && !it.hasTracksOnTap() }
                // ⚠️ THIS flatMap DESTROYS SECTION STRUCTURE, AND THAT IS THE INTENDED BEHAVIOUR — but it
                // is invisible from the outside and cost several rounds of investigation on 2026-09-06.
                // Read this before chasing "my carousels turned into a flat list" again.
                //
                // WHAT IT DOES: every Shelf.Lists.* is exploded into its contents (Shelf.Lists.Items ->
                // shelf.list.map { it.toShelf() }), because sorting or searching only means anything over
                // individual items, not over container shelves. FeedType then maps each resulting
                // Shelf.Item to a full-width Media row and emits NO Header — headers come only from
                // Shelf.Lists. So a feed whose shelves ARE its organisation (Library -> All, Home) turns
                // into one flat, headerless, mixed list the moment a sort or a search is active.
                //
                // ⚠️ AND THE TRIGGER IS INVISIBLE AND STICKY. The outer gate above is
                // `feedSortState.value != null || searchQuery != null`; feedSortState is restored FROM
                // DISK on every dataFlow emission (see the read near the top of this file, key
                // "$extensionId-$feedId-$tabId") and written back below when sortState.save is set. So a
                // sort applied once — possibly on a DIFFERENT tab, since the key is per-tab but the state
                // flow is shared — survives process death and re-arms itself on the next feed load, with
                // nothing on screen at rest to say why the sections vanished except the sort chip in the
                // header.
                // [CORRECTED 2026-11-25] The gate is now `feedSortState.value != null || query != null`, where query is
                // searchQuery only on a tab that shows search (see the note above the gate).
                // [CORRECTED 2026-10-29] "written back below when sortState.save is set" is stale: that
                // write was removed by the 2026-09-06 fix (see the NO PERSISTENCE HERE note below). Saved
                // state is now written only by FeedData.persistSortState, from user actions — the sheet's
                // Apply and Reset (FeedSortBottomSheet) and the header chips (ButtonsAdapter.configure).
                // The restore half of this paragraph still holds.
                //
                // 2026-09-06 field case: Library -> All rendered as one flat mixed list of playlists,
                // albums, tracks and artists with no section titles, on Deezer, surviving force-stop.
                // DeezerLibraryClient.loadAll was correct throughout — it returns four
                // Shelf.Lists.Items(type = Linear) and nothing between it and FeedType alters them. The
                // whole effect was produced here.
                //
                // ⚠️ THE RESET MENU ITEM DOES NOT CLEAR THE SAVED ENTRY. FeedSortBottomSheet's toolbar
                // action sets FeedSort.State(), i.e. save = false, so the `if (sortState.save)` write
                // below is skipped and the OLD saved entry stays on disk — the next restore re-arms it.
                // Nothing in this file ever deletes a saved sort. The header chip path
                // (ButtonsAdapter.configure -> state.copy(feedSort = null)) does persist a cleared state,
                // because it keeps save = true and therefore rewrites the entry.
                // [CORRECTED 2026-10-29] Stale since the 2026-09-06 fix; both claims above are now false.
                // Reset DOES clear the saved entry: FeedSortBottomSheet's Reset sets FeedSort.State()
                // (save = false) and calls FeedData.persistSortState, which DELETES the entry when save is
                // false — as does Apply with Save unticked. The `if (sortState.save)` write it describes no
                // longer exists. The header-chip half is still right: the chips keep save = true and rewrite.
                shelves = if (sortState?.feedSort != null || query != null)
                    shelves.flatMap { shelf ->
                        when (shelf) {
                            is Shelf.Category -> listOf(shelf)
                            is Shelf.Item -> listOf(shelf)
                            is Shelf.Lists.Categories -> shelf.list
                            is Shelf.Lists.Items -> shelf.list.map { it.toShelf() }
                            is Shelf.Lists.Tracks -> shelf.list.map { it.toShelf() }
                        }
                    }
                else shelves
                // Post-explosion item cap: guards the single-huge-shelf case and the Combine aggregate.
                // `truncated` drives the leading "first N" indicator appended below.
                val truncated = shelves.size > MAX_SORT_SEARCH_ITEMS
                if (truncated) shelves = shelves.take(MAX_SORT_SEARCH_ITEMS)
                loadedShelves.value = shelves
                if (sortState != null) {
                    // With a sort field, "Reversed" is applied INSIDE the sorter (see
                    // FeedSort.sortedMissingLast) so rows with no value stay last in both directions.
                    // With no sort field there is nothing missing, and the whole list is reversed here.
                    // [2026-11-18] On a scoped page, a saved field these rows do not offer sorts by Title instead; the saved
                    // state is not touched, so the next folder that has the field uses it again. See appliedSortFlow.
                    // [2026-11-26] resolveFor: a saved Subtitle sorts as Artists or Creator where the list's second line is the
                    // artist or the owner (FeedSort.resolveFor). On an unscoped page appliedSortFlow is set only when that changed
                    // the field, so the chip names what actually sorted; otherwise it stays null as before (no stale label
                    // between picking a new sort and this re-running).
                    // [CORRECTED 2026-11-26] "No stale label" was wrong once a remap had set it: the old value showed until this
                    // re-ran. buttonsFlow now uses it only for the saved field and tab it was worked out for (appliedSortFlow).
                    val feedSort = sortState.feedSort?.resolveFor(shelves)?.let { saved ->
                        if (sortScope == null || saved.shouldBeVisible(shelves) != null) saved else FeedSort.Title
                    }
                    // [2026-11-26] Also set when the label differs from the field's own title (Date as "Release date").
                    val label = feedSort?.titleFor(shelves)
                    appliedSortFlow.value =
                        if (sortScope != null || feedSort != sortState.feedSort || label != feedSort?.title)
                            AppliedSort(sortTabId, sortState.feedSort, label)
                        else null
                    fun List<Shelf>.applySort(sort: FeedSort?) = when {
                        sort != null -> sort.sorter.invoke(app.context, this, sortState.reversed)
                        sortState.reversed -> reversed()
                        else -> this
                    }
                    // [2026-11-08] GROUPED FOR MARKED FOLDER ROWS (isMarkedFolder): folders first, sorted by title; the
                    // rest by the chosen sort; Reversed applies within each group, never across them. With no
                    // marked row the split finds nothing and the list is sorted exactly as before.
                    // [2026-11-11] And a tracks-on-tap row that is not a folder (OpenGonic's "All songs") goes above the folders,
                    // in the order it came (TracksOnTap.keptFirst). No such row: the same split as before.
                    val (onTap, others) = shelves.partition { it.isTracksOnTapOnly() }
                    val (folders, rest) = others.partition { it.isMarkedFolder() }
                    shelves = if (onTap.isEmpty() && folders.isEmpty()) shelves.applySort(feedSort)
                    else onTap + folders.applySort(feedSort?.let { FeedSort.Title }) + rest.applySort(feedSort)
                    // ⚠️ NO PERSISTENCE HERE. Until 2026-09-06 this block ended with
                    //     if (sortState.save) app.context.saveToCache("$extensionId-$feedId-$tabId", …)
                    // which fired on every render pass and paired a fresh tabId with a stale sortState.
                    // Saving now happens only from user actions — see FeedData.persistSortState for the
                    // mechanism, the blast radius and why the branch above is worth protecting.
                    // ⚠️ `extensionId` and `tabId` remain in scope and are still correct for RENDERING;
                    // they are simply not a safe key to WRITE with from here, because the state they would
                    // be paired with belongs to whichever tab was selected when it was read.
                }
                if (query != null) {
                    // ⚠️ WITH A SORT OR "Reversed" ACTIVE, SEARCH ONLY FILTERS (2026-10-29). searchBy ends
                    // by re-sorting its hits by match score, which threw away the order the user had just
                    // chosen. The original index is carried through and restored, so the hits keep the
                    // sorted order. With no sort active, results stay in relevance order, as before.
                    // searchBy itself is untouched: the Offline extension's own search relies on its ranking.
                    val keepOrder = sortState?.feedSort != null || sortState?.reversed == true
                    val hits = shelves.withIndex().toList().searchBy(query) {
                        listOf(it.value.title)
                    }.map { it.second }
                    shelves = (if (keepOrder) hits.sortedBy { it.index } else hits).map { it.value }
                    // [2026-11-08] Marked folders first in a plain search too, by relevance within each group (a stable
                    // partition). With a sort active the sort above has already grouped them; with no marked row the
                    // partition leaves the order as it was.
                    // [2026-11-11] A tracks-on-tap row that is not a folder ("All songs") above them, as under a sort.
                    if (!keepOrder) shelves = shelves.keptFirst()
                }
                // Truncated (would-OOM aggregate / huge playlist): tell the user up front that sort/search
                // only covered the first N. LEADING so it's seen on load, not after scrolling 15k items.
                // Added AFTER sort+search so it isn't reordered/filtered; null feed => inert header row.
                if (truncated) shelves = listOf(
                    Shelf.Category(
                        id = "feed-truncated-indicator",
                        title = app.context.getString(R.string.feed_truncated, MAX_SORT_SEARCH_ITEMS),
                        feed = null,
                    )
                ) + shelves
                displayOrder = when {
                    sortState?.feedSort != null || query != null -> DisplayOrder.Rebuilt
                    sortState?.reversed == true -> DisplayOrder.Reversed
                    else -> DisplayOrder.Source
                }
                PagedData.Single {
                    shelves.toFeedType(
                        feedId,
                        extensionId,
                        state.item,
                        tabId,
                        noVideos,
                        isTv = isTv,
                        rowAsList = state.canShowRowAsList(feedId),
                        ownRowPages = live,
                        declared = state.declaredIds(),
                        oneColumn = oneColumn,
                    )
                }
            }
        } else result.mapCatching { state ->
            state ?: return@mapCatching PagedData.empty()
            displayOrder = DisplayOrder.Source
            val extId = state.extensionId
            val data = state.feed.pagedData
            data.loadPage(null)
            // [2026-12-26] Decided here, before any row is shown, for the saved and the live copy alike (PagedData.isOnePlainRow).
            val rowAsList = state.canShowRowAsList(feedId) && data.isOnePlainRow()
            val declared = state.declaredIds()
            var start = 0L
            data.map { result ->
                result.onSuccess { findLateCovers(extId, state.tab?.id, it, live) }.map {
                    val list = it.toFeedType(feedId, extId, state.item, tabId, noVideos, start, isTv, rowAsList, live, declared, oneColumn)
                    start += list.size
                    list
                }.getOrThrow()
            }
        }
        // Resolved from the SAME `result` the data above was built from. runCatching because
        // getExtension throws on an unknown id (getExtensionOrThrow) and is MUSIC-typed - a feed from
        // another extension type resolves to null, which simply leaves the error untransformed, i.e.
        // exactly today's behaviour. Never let this throw: it would turn a renderable feed into a
        // failed one over a diagnostic detail.
        val metadata = result.getOrNull()?.extensionId
            ?.let { id -> runCatching { getExtension(id).metadata }.getOrNull() }
        data.map { Source(metadata, it) }
    }

    // [2026-12-26] The songs this data's extension declares as one list, for Shelf.Lists.ownRowPage.
    private fun State<Feed.Data<Shelf>>.declaredIds() =
        (feed.buttons ?: defaultButtons).customTrackList?.mapTo(HashSet()) { it.id }

    /**
     * [2026-11-27] THE ROWS OF A TAB THAT SORTS AND SEARCHES ITSELF (ExtSortedTab.kt): the extension's own pages, in its order.
     * - No sort, Reversed or query to send: the tab's default load from getData, saved and read back as usual, on both sides.
     * - Otherwise the LIVE side reloads from page one through State.source (the loader's feed, so Cached.savingFeed sees the
     *   params and does not save it). The CACHED side has nothing in that order (the saved pages are the default list) and fails
     *   with PagedSource.LoadingException, i.e. "not loaded yet": showing the default list first would put taps and Play on rows
     *   in the wrong order. So a sort or search change shows the loading row until the extension answers (on a tab switch, only
     *   after FeedAdapter's TAB_SWITCH_GRACE_MS).
     * - Each 300 ms search pause and each sort change re-runs this (loaded/cachedFeedTypeFlow); combineTransformLatest cancels a
     *   reload still running, so the extension must tolerate a load cancelled mid-page.
     * - Shown as it comes (DisplayOrder.Source), so FeedAdapter.inDisplayOrder and a song tap (FeedClickListener.queueFromPage)
     *   read the screen's own list. loadedShelves is left null: the sort sheet takes this tab's sorts from its extras.
     */
    private suspend fun extSourceData(
        result: Result<State<Feed.Data<Shelf>>?>, ext: ExtListing, live: Boolean,
    ): Result<PagedData<FeedType>> = result.mapCatching { state ->
        state ?: return@mapCatching PagedData.empty()
        val tab = state.tab ?: throw IllegalStateException("No tab")
        displayOrder = DisplayOrder.Source
        val sort = extSortFor(state.extensionId, tab.id)
        // [2026-11-27] A saved field the tab does not declare (e.g. saved here before it opted in) is not sent, so the list is in
        // the extension's default order, which is its first declared sort (ExtSortedTab.kt). The chip says so: the default's name,
        // not the saved one (the 1190 stale-label rule), through appliedSortFlow as on a scoped page, so buttonsFlow shows it only
        // while that saved field and this tab still match. The saved entry is left as it is. Null otherwise: the saved name shows.
        appliedSortFlow.value = sort?.feedSort?.takeIf { it !in ext.sorts }?.let { saved ->
            ext.sorts.firstOrNull()?.let { AppliedSort(tab.id, saved, it.title) }
        }
        val query = searchQuery?.takeIf { (state.feed.buttons ?: defaultButtons).showSearch }
        val params = ext.extParams(sort, query)
        val data = when {
            !params.isExtParamLoad() -> state.feed.pagedData
            !live -> throw PagedSource.LoadingException()
            else -> (state.source ?: throw PagedSource.LoadingException())
                .getPagedData(tab.copy(extras = tab.extras + params)).pagedData
        }
        data.loadPage(null)
        // [2026-12-26] As in getFeedSourceData.
        val rowAsList = state.canShowRowAsList(feedId) && data.isOnePlainRow()
        val declared = state.declaredIds()
        if (live) extShown = ExtShown(tab.id, params)
        var start = 0L
        data.map { page ->
            page.map {
                val list = it.toFeedType(
                    feedId, state.extensionId, state.item, tab.id, noVideos, start, isTv, rowAsList, live, declared, oneColumn
                )
                start += list.size
                list
            }.getOrThrow()
        }
    }

    /**
     * [2026-11-27] THE SORT TO SEND FOR [tabId], paired with it. feedSortState is only trusted once dataFlow has loaded it for this
     * tab (sortLoadedKey, written after the assignment); before that - a tab switch, where this can run first - it may still be
     * the previous tab's, the mismatched-tab shape the 2026-09-06 fix removed. Then the tab's own saved entry is read, which is what
     * dataFlow is about to load. A read, never a write (persistSortState's user-actions-only rule).
     */
    private suspend fun extSortFor(extensionId: String, tabId: String): FeedSort.State? {
        val key = sortKey(extensionId, tabId)
        if (sortLoadedKey == key) return feedSortState.value
        return if (sortScope != null) sharedSortState(key).value.state
        else withContext(Dispatchers.IO) { app.context.getFromCache(key, "sort") }
    }

    // [2026-11-27] The selected tab's sorting contract, for FeedSortBottomSheet (its chips and the Reversed switch). Display only.
    val shownExtListing: ExtListing? get() = selectedTabFlow.value.extListing()

    // [2026-11-27] The list a tab that sorts itself shows, as FeedFragment.pageList picks it (loaded, else cached), for a song tap
    // there (FeedClickListener.queueFromPage). Null on every other tab, which keeps today's tap paths.
    val extTabList: PagedData<FeedType>?
        get() = if (selectedTabFlow.value.extListing() == null) null
        else (loadedFeedTypeFlow.value?.getOrNull() ?: cachedFeedTypeFlow.value?.getOrNull())?.data

    class TabTracksOnTap(val id: String, val title: String, val extras: Map<String, String>)

    /**
     * [2026-11-27] PLAY AND SHUFFLE ON A TAB THAT SORTS ITSELF AND DECLARES ITS LIST (GLADIX_TRACKS_ON_TAP with GLADIX_TAB_TRACKS_ID):
     * the list's id, the tab's title and the extras loadTracksOnTap sends - the tab's own plus what the screen was last loaded with
     * (extShown), so Play is in the order shown. Before the first live render of this tab, the default. Null otherwise.
     */
    fun tabTracksOnTap(): TabTracksOnTap? {
        val tab = selectedTabFlow.value ?: return null
        val ext = tab.extListing() ?: return null
        if (tab.extras[GLADIX_TRACKS_ON_TAP] != "1") return null
        val id = tab.extras[GLADIX_TAB_TRACKS_ID]?.takeIf { it.isNotBlank() } ?: return null
        val params = extShown?.takeIf { it.tabId == tab.id }?.params ?: ext.extParams(null, null)
        return TabTracksOnTap(id, tab.title, tab.extras + params)
    }

    private companion object {
        private val ALL_LOADED = LoadStates(
            LoadState.NotLoading(true), LoadState.NotLoading(true), LoadState.NotLoading(true)
        )

        // [2026-11-18] See FeedData.sharedSortState. Process lifetime; one small entry per scoped key.
        private val sharedSorts = ConcurrentHashMap<String, MutableStateFlow<SharedSort>>()
        private val pageTokens = AtomicLong()

        // The marks pass's extras (see playableMarks), by literal: app code cannot see the Deezer module. Keep the strings in
        // step with DeezerPlaylistClient's MARKS_TAB_EXTRA, AVAILABILITY_AWAIT_EXTRA and AVAILABILITY_RECHECK_EXTRA.
        const val MARKS_TAB_EXTRA = "gladix_marks_tab"
        const val AVAILABILITY_AWAIT_EXTRA = "gladix_availability_await"
        const val AVAILABILITY_RECHECK_EXTRA = "gladix_availability_recheck"

        // See warmTracks. Process-wide by construction: a companion val outlives every FeedData instance.
        const val MAX_WARMS_PER_PROCESS = 20
        val warmsIssued = AtomicInteger(0)

        // [CORRECTED 2026-11-09] PagedSource's maxSize = 100 is gone (see the note there); this bound stands on its own.
        // Sort/search materialization bound — the non-paged analog of PagedSource maxSize=100. Bounds the
        // sources×shelves×items explosion (Combine can reach 100k–400k+ items → ~1 GB → OOM). Set well above
        // any legit feed (large playlists/libraries top out ~10–15k), so it only bites on would-OOM feeds;
        // when it does, the feed shows a "first N" indicator (never silent). Objects cost ~2–4 KB each; the
        // sort/search copies are shallow reference arrays, so ~15k ≈ 30–60 MB, safe under the 256 MB heap.
        const val MAX_SORT_SEARCH_ITEMS = 15_000

        // [2026-12-22] See loadTill. The same number as PagedData.Continuous.loadAllInternal's.
        const val MAX_EMPTY_PAGES = 10
    }

    // Item-aware: stop once cumulative item weight hits itemLimit, not just element count — one raw
    // Shelf.Lists already holds its whole track list, so counting shelves alone doesn't bound memory.
    // [2026-12-22] Also stops on a continuation already used and after 10 empty pages in a row, keeping what was loaded, as
    // PagedData.Continuous.loadAllInternal does. Empty pages add nothing to either limit, so repeating ones never ended.
    private suspend fun <T : Any> PagedData<T>.loadTill(
        shelfLimit: Int, itemLimit: Int, weight: (T) -> Int,
    ): List<T> {
        val list = mutableListOf<T>()
        var items = 0
        var page = loadPage(null)
        fun add(data: List<T>): Boolean {
            for (e in data) { list.add(e); items += weight(e); if (items >= itemLimit) return true }
            return false
        }
        if (add(page.data)) return list
        val used = hashSetOf<String>()
        var emptyPages = if (page.data.isEmpty()) 1 else 0
        while (list.size < shelfLimit && emptyPages < MAX_EMPTY_PAGES) {
            val next = page.continuation ?: break
            if (!used.add(next)) break
            page = loadPage(next)
            if (add(page.data)) return list
            emptyPages = if (page.data.isEmpty()) emptyPages + 1 else 0
        }
        return list
    }

    val isRefreshingFlow = loadedFeedTypeFlow.map {
        loadedFeedTypeFlow.value == null
    }.stateIn(scope, Lazily, true)

    private var saveTabJob: Job? = null

    /**
     * ⚠⚠ THE TAB THE USER CHOSE, HELD IN MEMORY AND AUTHORITATIVE OVER THE SAVED ONE (2026-10-31). Every feed reload
     * (stateFlow re-emitting) runs the selection collector in init, which used to re-read cache["selected_tab"]
     * - written ASYNCHRONOUSLY by [saveTabJob] - and so could put the selection back to the previous or first tab
     * while the user's choice was still on its way to disk. On TV that was the Library bounce: OK on Playlists
     * pulsed the tab, then selection and focus jumped back to All (1156 and 1158; first diagnosed in August,
     * when this fix was recommended and never landed). Set synchronously here; the cache is now only the
     * cold-start answer, read when nothing has been chosen in this FeedData's life.
     * ⚠️ THE RELOAD ITSELF IS NOT FIXED HERE, and its trigger on a tab select is still not found statically. One
     * route that would do it: ExtensionLoader.current re-emits whenever ExtensionLoader.music re-emits, because
     * mapped() wraps each client in a new Injectable, so the MusicExtension data class never compares equal;
     * this FeedData reloads on every `current` emission. This field makes any such reload harmless to the
     * selection.
     * [CORRECTED 2026-10-31, same day] "On TV that was the Library bounce ... first diagnosed in August" presents
     * a THEORY as a diagnosis. The August entry was a mechanism proposed in the July/August session (re-emit ->
     * collector re-reads the async-saved tab -> tabsFlow re-emits -> row rebinds -> focus anchors to All) and set
     * aside then, because the content never changes, not even a loading flash (a selectedTabFlow change makes
     * cachedDataFlow/loadedDataFlow emit null first), and because selecting a tab was found not to re-emit
     * stateFlow. It is recorded as superseded. The field stays as a correct guard against that race, not as the
     * bounce fix; the bounce cause is open (TabsProbe).
     * [CORRECTED 2026-11-02] Closed: the cause was the OK key (see TabsAdapter's OK-down/OK-up note), confirmed fixed
     * on the device 2026-11-02; TabsProbe is removed.
     */
    @Volatile
    private var chosenTabId: String? = null

    fun selectTab(extensionId: String?, pos: Int) {
        val state = stateFlow.value.run { second?.getOrNull() ?: first?.getOrNull() }
        val tab = state?.feed?.tabs?.getOrNull(pos)
            ?.takeIf { state.extensionId == extensionId }
        if (tab != null) chosenTabId = tab.id
        selectedTabFlow.value = tab
        // Off Main + single-flight: cancel any pending save and persist the CURRENT selection (read at
        // write time), so a fast second tap can't let the first tap's write land last and store a stale tab.
        saveTabJob?.cancel()
        saveTabJob = scope.launch(Dispatchers.IO) {
            app.context.saveToCache(feedId, selectedTabFlow.value?.id, "selected_tab")
        }
    }

    // [2026-11-08] For Library's "Playing from Library - <tab>" label (LibraryFragment.libraryLabel): the tab on screen and
    // the extension whose feed it is.
    val selectedTab: Tab? get() = selectedTabFlow.value
    val shownExtensionId: String?
        get() = stateFlow.value.run { second?.getOrNull() ?: first?.getOrNull() }?.extensionId
    val shownTabs: List<Tab>
        get() = stateFlow.value.run { second?.getOrNull() ?: first?.getOrNull() }?.feed?.notSortTabs.orEmpty()

    // [2026-11-08] A tap on that label (PlayingFromPage.openLibraryTab) shows the tab again. Before the feed has loaded (Library
    // never opened in this process) the id becomes the choice the load picks up, as a tap's would (chosenTabId). A tab
    // that is gone, or another extension's feed, leaves the selection as it is.
    fun selectTabById(extensionId: String?, tabId: String) {
        val state = stateFlow.value.run { second?.getOrNull() ?: first?.getOrNull() }
        if (state == null) {
            chosenTabId = tabId
            return
        }
        // selectTab sets the selection to null for another extension's feed, so that case never reaches it.
        if (state.extensionId != extensionId) return
        val pos = state.feed.tabs.indexOfFirst { it.id == tabId }
        if (pos >= 0) selectTab(extensionId, pos)
    }

    fun refresh() = scope.launch { refreshFlow.emit(Unit) }

    /**
     * ⚠⚠ DEAD-SONG MARKS FOR A TAB THAT ASKS FOR THEM (2026-11-07), applied in place by FeedAdapter.playableMarks - the
     * playlist page's marks pass (Cached.launchMarksPass) for a tabbed feed. OPT-IN BY THE TAB: only a tab carrying
     * [MARKS_TAB_EXTRA] runs it (today Deezer's Library All and Tracks), so no other extension or feed gets a request. The
     * extra names the tab whose rows are the list; that tab is asked again with [AVAILABILITY_AWAIT_EXTRA], which waits for
     * the extension's background check and returns the same rows marked (DeezerLibraryClient.likedMarksPass).
     * Runs after each load of such a tab and on every visit (LibraryFragment), never in front of the page: the rows show as
     * loaded and the marks land when the answer does. The answer goes through the loaded feed, so Cached.savingFeed keeps it
     * as that tab's rows and the next open paints them marked.
     * Why: on 1172/1173 dead liked songs showed as playable across visits and pulls - a bottom-nav return does not reload,
     * and the liked list applied verdicts only at load time, so the screen never updated after the check.
     */
    val playableMarks = MutableStateFlow<Map<String, Track.Playable>>(emptyMap())
    private val marksPassSeq = AtomicInteger()

    /**
     * [2026-12-30] Covers for the playlists whose rows arrived without theirs (FinishedCover's PENDING), applied in place by FeedAdapter
     * as the marks above are. The saved page's covers go in first, so a mix that was shown with its cover keeps it while the live one
     * is on its way. Failures swallowed: the row keeps the picture it has.
     */
    val lateCovers = MutableStateFlow<Map<String, Playlist>>(emptyMap())

    private fun findLateCovers(extensionId: String, tabId: String?, shelves: List<Shelf>, live: Boolean) {
        val playlists = shelves.playlists()
        if (!live) {
            val saved = playlists.filter { FinishedCover.of(it) != null }.associateBy { it.id }
            if (saved.isNotEmpty()) lateCovers.update { saved + it }
            return
        }
        val pending = playlists.filter { FinishedCover.isPending(it) }.distinctBy { it.id }
        if (pending.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val extension = getExtension(extensionId)
                val found = pending.map {
                    async { Cached.loadItem(extension, it.copy(extras = it.extras + (FinishedCover.AWAIT to "1"))).getOrNull() }
                }.awaitAll().filterNotNull().filter { FinishedCover.of(it) != null }.associateBy { it.id }
                if (found.isEmpty()) return@runCatching
                lateCovers.update { it + found }
                Cached.keepLateCovers(app, extensionId, feedId, tabId, found)
            }
        }
    }

    @Volatile
    private var recheckOnNextPass = false

    // A pull-to-refresh: the next marks pass asks the extension to re-check every row, whatever its verdict's age.
    fun requestRecheck() {
        recheckOnNextPass = true
    }

    fun runMarksPass() {
        val state = loadedState.value?.getOrNull() ?: return
        val askId = selectedTabFlow.value?.extras?.get(MARKS_TAB_EXTRA) ?: return
        val askTab = state.feed.tabs.find { it.id == askId } ?: return
        val recheck = recheckOnNextPass
        recheckOnNextPass = false
        val seq = marksPassSeq.incrementAndGet()
        val extras = askTab.extras + (AVAILABILITY_AWAIT_EXTRA to "1") +
            (if (recheck) mapOf(AVAILABILITY_RECHECK_EXTRA to "1") else emptyMap())
        scope.launch(Dispatchers.IO) {
            // Failures swallowed: a missed pass costs only the dimming, and a dead song still skips at play.
            runCatching {
                // [2026-11-13] Bounded (BoundedLoadAll): no unbounded loadAll left in the app (Crashlytics 700db7c5).
                val tracks = state.feed.getPagedData(askTab.copy(extras = extras)).pagedData.loadAllBounded()
                    .flatMap { shelf ->
                        when (shelf) {
                            is Shelf.Item -> listOfNotNull(shelf.media as? Track)
                            is Shelf.Lists.Items -> shelf.list.filterIsInstance<Track>()
                            is Shelf.Lists.Tracks -> shelf.list
                            else -> emptyList<Track>()
                        }
                    }
                Cached.rememberMarks(app, state.extensionId, tracks)
                // The latest pass wins: an older one finishing late must not put back marks a newer one dropped.
                if (marksPassSeq.get() == seq) playableMarks.value = tracks
                    .filter { it.isPlayable != Track.Playable.Yes }.associate { it.id to it.isPlayable }
            }
        }
    }

    init {
        scope.launch(Dispatchers.IO) {
            listOfNotNull(current, refreshFlow, usersFlow, extraLoadFlow)
                .merge().debounce(100L).collectLatest { signal ->
                    if (isUpdateOfShown(signal)) {
                        loadedState.value = runCatching { load(extensionLoader) }
                        return@collectLatest
                    }
                    cachedState.value = null
                    loadedState.value = null
                    // A reload brings rows with the extension's stored verdicts already on them (DeezerApi.markKnown), and
                    // its own marks pass follows; marks from another extension or account must not carry over.
                    playableMarks.value = emptyMap()
                    lateCovers.value = emptyMap()
                    extensionLoader.current.value ?: return@collectLatest
                    CrashKeys.onFeedLoad()   // feed_load_count (debounced 100ms + collectLatest — not hot)
                    cachedState.value = runCatching { cached(extensionLoader) }
                    // [2026-12-28] A full load is never an update, whatever its source last sent.
                    loadedState.value = runCatching { load(extensionLoader)?.copy(isUpdate = false) }
                }
        }
        // The marks pass after each load of a tab that asks for one (see playableMarks). The tab's loader has returned by
        // now (getData calls getPagedData), so the extension's background check is already running and the pass joins it.
        scope.launch {
            loadedDataFlow.collect { if (it?.getOrNull() != null) runMarksPass() }
        }
        // [2026-11-18] A scoped page follows its shared sort while it stays in memory (see sharedSortState). This is a LOAD, like
        // dataFlow's read, so it does not call persistSortState; its own publishes are skipped by pageToken.
        if (sortScope != null) scope.launch {
            sortKeyFlow.filterNotNull().flatMapLatest { sharedSortState(it) }.collect {
                if (it.by != pageToken) feedSortState.value = it.state
            }
        }
        scope.launch {
            stateFlow.collect { result ->
                // A reload in progress (both states cleared) keeps the current selection rather than nulling it -
                // the same transient tabsFlow skips (2026-10-31).
                if (result.first == null && result.second == null) return@collect
                val feed = result.run { second?.getOrNull() ?: first?.getOrNull() }?.feed?.tabs
                selectedTabFlow.value = if (feed == null) null else {
                    // The user's choice first (see chosenTabId); the saved tab only when nothing was chosen yet.
                    val last = chosenTabId ?: withContext(Dispatchers.IO) {
                        app.context.getFromCache<String>(feedId, "selected_tab")
                    }
                    feed.find { it.id == last } ?: feed.firstOrNull()
                }
            }
        }
    }

    /**
     * [2026-12-28] SAME SUBJECT, NEW ORDER OR SONGS: whether what extraLoadFlow sent is an update ([State.isUpdate]) of the item whose
     * live rows are showing. Those are replaced in place, with no blank and no jump. Anything else, or an update that arrives while
     * the page is still loading, is a full load as before. Only an open radio page sends one (MediaDetailsViewModel.tracksLoadedFlow).
     */
    private fun isUpdateOfShown(signal: Any?): Boolean {
        val update = (signal as? Result<*>)?.getOrNull() as? State<*> ?: return false
        val shown = loadedState.value?.getOrNull() ?: return false
        return update.isUpdate && update.extensionId == shown.extensionId && update.item?.id == shown.item?.id
    }

    data class State<T>(
        val extensionId: String,
        val item: EchoMediaItem?,
        val feed: T,
        // [2026-11-27] Set by getData only: the tab this data was loaded for and the feed it came from, so a tab that sorts itself
        // (ExtSortedTab.kt) can be reloaded with its sort and search from the SAME emission (extSourceData), never from a sibling
        // flow (the pairing rule at getFeedSourceData). Null everywhere else.
        val tab: Tab? = null,
        val source: Feed<Shelf>? = null,
        // [2026-12-28] The rows on screen with songs moved, added or removed, to be shown in place (isUpdateOfShown).
        val isUpdate: Boolean = false,
    )

    // [2026-12-30] The first [searchClickedFlow] emission for a screen without the buttons row's search, unless the feed already runs.
    // It waits for both feed type flows to be listening, because an emission nobody hears is lost and the list would stay empty.
    fun start() {
        if (loadedFeedTypeFlow.value != null || cachedFeedTypeFlow.value != null) return
        scope.launch {
            searchClickedFlow.subscriptionCount.first { it >= 2 }
            searchClickedFlow.emit(Unit)
        }
    }

    fun onSearchClicked() = scope.launch { searchClickedFlow.emit(Unit) }
}