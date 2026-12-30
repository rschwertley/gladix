package dev.brahmkshatriya.echo.ui.media

import kotlinx.coroutines.flow.StateFlow
import android.content.Context
import android.content.Intent
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.core.app.ShareCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.MusicExtension
import dev.brahmkshatriya.echo.common.clients.FollowClient
import dev.brahmkshatriya.echo.common.clients.HideClient
import dev.brahmkshatriya.echo.common.clients.LikeClient
import dev.brahmkshatriya.echo.common.clients.SaveClient
import dev.brahmkshatriya.echo.common.clients.ShareClient
import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Date
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeedData
import dev.brahmkshatriya.echo.common.models.Message
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.download.Downloader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getIf
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.MediaState
import dev.brahmkshatriya.echo.extensions.cache.Cached.bustAlbumTracksCache
import dev.brahmkshatriya.echo.extensions.cache.Cached.bustPlaylistTracksCache
import dev.brahmkshatriya.echo.extensions.cache.Cached.getFeed
import dev.brahmkshatriya.echo.extensions.cache.Cached.getTracks
import dev.brahmkshatriya.echo.extensions.cache.Cached.tracksMarkedFlow
import dev.brahmkshatriya.echo.extensions.cache.Cached.tracksRevalidatedFlow
import dev.brahmkshatriya.echo.extensions.cache.Cached.loadFeed
import dev.brahmkshatriya.echo.extensions.cache.Cached.loadItem
import dev.brahmkshatriya.echo.extensions.cache.Cached.loadTracks
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension
import dev.brahmkshatriya.echo.playback.StationSongs.asRadioPlays
import dev.brahmkshatriya.echo.playback.StationSongs.inQueueOrder
import dev.brahmkshatriya.echo.playback.StationSongs.isSongRadioLabel
import dev.brahmkshatriya.echo.playback.StationSongs.withSeedFirst
import dev.brahmkshatriya.echo.playback.listener.RadioFallback
import dev.brahmkshatriya.echo.ui.common.FragmentUtils.gladixLinkFor
import dev.brahmkshatriya.echo.ui.common.SignInReload.canFix
import dev.brahmkshatriya.echo.ui.common.SignInReload.signIns
import dev.brahmkshatriya.echo.ui.feed.FeedData
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted.Companion.Eagerly
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
abstract class MediaDetailsViewModel(
    downloader: Downloader,
    private val app: App,
    private val loadFeeds: Boolean,
    extension: Flow<MusicExtension?>,
    // Only ever used to turn an EXTENSION_ID stamp into a display name - see
    // sourceExtensionName. Both subclasses already receive it, so this costs one argument each.
    private val extensionLoader: ExtensionLoader,
    // ⚠️ false = the subclass draws the album/artists section itself through [fixedTrackRows], so
    // [trackCachedFlow] and [tracksLoadedFlow] do no work (2026-10-31, the player's Info tab only). A
    // CONSTRUCTOR parameter, not an open val, because those flows are stateIn(Eagerly) and start inside this
    // constructor, before a subclass's overriding property would be initialised. Media pages keep the default.
    val loadTrackSection: Boolean = true,
) : ViewModel() {
    val extensionFlow = extension.stateIn(viewModelScope, Eagerly, null)

    /**
     * The album/artists section as a FIXED list, for a subclass that passes loadTrackSection = false; null for
     * every other page, which keeps the paged track feed. Read only by MediaDetailsFragment, never during this
     * class's construction, so overriding it is safe.
     */
    open val fixedTrackRows: StateFlow<List<EchoMediaItem>?>? get() = null

    // One album load for a track's page (2026-11-04): the album row and [trackAlbumDate] share it, so the date costs no
    // request. One slot, replaced when the album changes, and emptied by a refresh. A failed load stays null until then.
    private var albumLoad: Pair<String, Deferred<Album?>>? = null

    protected fun sharedAlbumLoad(extension: Extension<*>, album: Album): Deferred<Album?> = synchronized(this) {
        val key = extension.id + ":" + album.id
        albumLoad?.takeIf { it.first == key }?.second
            ?: viewModelScope.async(Dispatchers.IO) { loadItem(extension, album).getOrNull() }
                .also { albumLoad = key to it }
    }

    val downloadsFlow = downloader.flow

    val refreshFlow = MutableSharedFlow<Unit>()

    // ⚠⚠ THE SWAP-IN TICK, AND IT IS NOT A REFRESH. Cached paints a playlist from the
    // durable store and revalidates in the background; when that finds a DIFFERENT track list it
    // writes the store and emits the playlist id. Bumping this re-runs [tracksLoadedFlow] ONLY -
    // which re-reads the store and returns instantly - instead of going through refreshFlow, which
    // would re-run loadMedia and fetch the item (and its pagePlaylist) all over again.
    // ⚠️ THE REVALIDATION ALREADY FILTERS, so this fires at most once per open and
    // only when the ids actually changed. Do not relax Cached's id-sequence comparison to compensate
    // for anything here: the re-run blanks the feed for a frame, which is correct for a list that
    // really changed and visible churn for one that did not.
    // ⚠⚠ [CHECKED 2026-10-15] THE BLANK CANNOT BE AVOIDED FROM THIS FILE, SO DO NOT
    // TRY. The obvious optimisation is to skip [tracksLoadedFlow]'s leading emit(null) on a swap,
    // since it re-reads the durable store and returns instantly. It would change nothing: this flow
    // is passed to FeedViewModel.getFeedData as an extraLoadFlow (MediaDetailsFragment's
    // trackFeedData), and FeedData's init collects
    // merge(current, refreshFlow, usersFlow, extraLoadFlow).debounce(100).collectLatest and sets
    // cachedState = null and loadedState = null UNCONDITIONALLY before re-pulling. The blank is
    // produced there, driven by the EMISSION and not by its value, so removing the null here is
    // invisible. Avoiding it would mean teaching FeedData to tell "new subject" from "same
    // subject, new content" - the shared engine behind every feed in the app, debounced and
    // collectLatest'd precisely so intermediate torn-down states never render. That is its own
    // investigation, not a side effect of a playlist fix.
    // [CORRECTED 2026-12-28] FeedData can tell them apart now (FeedData.State.isUpdate), for a list that arrives whole. Only an open
    // radio page uses it; a playlist swap still reloads, because its rows come in pages.
    private val tracksSwappedIn = MutableStateFlow(0)
    val cacheResultFlow = MutableStateFlow<Result<MediaState.Loaded<*>>?>(null)
    val itemResultFlow = MutableStateFlow<Result<MediaState.Loaded<*>>?>(null)

    val uiResultFlow = itemResultFlow.combine(cacheResultFlow) { item, cache ->
        item ?: cache
    }.stateIn(viewModelScope, Eagerly, null)

    val cacheExtensionItemFlow = uiResultFlow.map {
        extensionFlow.value to it?.getOrNull()?.item
    }.stateIn(viewModelScope, Eagerly, null to null)

    val extensionItemFlow = itemResultFlow.map { result ->
        extensionFlow.value to result?.getOrNull()?.item
    }.stateIn(viewModelScope, Eagerly, null to null)

    private fun trackFeed(item: EchoMediaItem, extension: Extension<*>) : Result<Feed<Shelf>>? =
        if (item is Track) runCatching {
            PagedData.Concat<Shelf>(
                PagedData.Single {
                    val album = item.album?.let { sharedAlbumLoad(extension, it).await() ?: it }
                    listOfNotNull(album?.toShelf())
                },
                PagedData.Single {
                    if (item.artists.isEmpty()) return@Single emptyList()
                    item.artists.map { artist ->
                        (loadItem(extension, artist).getOrNull() ?: artist).toShelf()
                    }
                },
            ).toFeed(Feed.Buttons.EMPTY)
        } else null

    // The loaded album's release date for this page's track; null while loading, on failure and on other pages. Read by
    // MediaHeaderAdapter.trackHeaderDate. Keyed on the ids, so the loaded state replacing the first one does not restart it.
    val trackAlbumDate: StateFlow<Date?> = cacheExtensionItemFlow
        .map { (extension, item) -> extension to (item as? Track) }
        .distinctUntilChanged { old, new ->
            old.first?.id == new.first?.id && old.second?.id == new.second?.id &&
                old.second?.album?.id == new.second?.album?.id
        }
        .transformLatest { (extension, track) ->
            emit(null)
            val album = track?.album ?: return@transformLatest
            extension ?: return@transformLatest
            emit(sharedAlbumLoad(extension, album).await()?.releaseDate)
        }.stateIn(viewModelScope, Eagerly, null)

    /**
     * [2026-12-25] The current queue's songs of this station (StationSongs.queued), for a radio page whose station has none of its own.
     * Empty on pages that cannot show a radio.
     */
    protected open suspend fun queuedStationSongs(extensionId: String, radio: Radio): List<Track> = emptyList()

    /** [2026-12-26] The song this radio was started from (StationSongs.seedOf), null when not known or on pages without a radio. */
    protected open suspend fun radioSeed(extensionId: String, radio: Radio): Track? = null

    /** [2026-12-28] Emits when the queue's songs or their order change, not when the next one starts. Never on pages without a radio. */
    protected open fun queueChanges(): Flow<*> = emptyFlow<Unit>()

    // [2026-12-26] A radio page's songs with its seed song first. After Cached.savingFeed (loadTracks) and on the saved copy alike, so the
    // seed is never saved with the page and the two copies start with the same row.
    private suspend fun Result<Feed<Track>?>.seedFirst(extensionId: String, item: EchoMediaItem): Result<Feed<Track>?> {
        val radio = item as? Radio ?: return this
        // [2026-12-27] Without the versions radio skips, before the seed goes on, which is never skipped (StationSongs.asRadioPlays).
        val feed = getOrNull()?.asRadioPlays { queuedStationSongs(extensionId, radio) } ?: return this
        val seed = radioSeed(extensionId, radio)
        // [2026-12-28] Last, because it replaces the two above while the queue has this radio's songs: the page is then the queue's.
        return Result.success((if (seed == null) feed else feed.withSeedFirst(seed))
            .inQueueOrder(seed) { queuedStationSongs(extensionId, radio) })
    }

    // A "<song> Radio" label with songs in the queue: outside Deezer no extension has a station by that id, so it is not asked.
    protected suspend fun hasOnlyQueuedSongs(extensionId: String, radio: Radio) =
        extensionId != ExtensionLoader.DEEZER_ID && radio.isSongRadioLabel() &&
            queuedStationSongs(extensionId, radio).isNotEmpty()

    // The failures that make PlayerRadio pick the songs itself because there is no station. A network or sign-in failure is not
    // one: it keeps its error and Retry.
    protected fun isStationRefusal(failure: Throwable) =
        RadioFallback.isNotSupported(failure) || RadioFallback.isRefusal(failure)

    /**
     * [2026-12-25] loadTracks, and for a radio whose station has no songs, the ones Gladix queued for it. The extension's own songs
     * always win and come back untouched. The queued ones are added after Cached.savingFeed, so they are never saved as its answer.
     * [CORRECTED 2026-12-28] They win here only. [seedFirst] then shows the queue's songs whenever the queue has this radio
     * (StationSongs.inQueueOrder), so the page matches Up Next.
     */
    private suspend fun loadTracksOrQueued(extension: Extension<*>, item: EchoMediaItem): Result<Feed<Track>?> {
        if (item !is Radio) return loadTracks(app, extension, item)
        if (hasOnlyQueuedSongs(extension.id, item))
            return Result.success(queuedStationSongs(extension.id, item).toFeed())
        val own = loadTracks(app, extension, item)
        val failure = own.exceptionOrNull() ?: return own.map { it?.orQueued(extension.id, item) }
        if (!isStationRefusal(failure)) return own
        return queuedStationSongs(extension.id, item).takeIf { it.isNotEmpty() }
            ?.let { Result.success(it.toFeed()) } ?: own
    }

    private fun Feed<Track>.orQueued(extensionId: String, radio: Radio): Feed<Track> = Feed(tabs) { tab ->
        val own = runCatching {
            val data = getPagedData(tab)
            // FeedData loads this page next anyway; savingFeed's PagedData keeps it, so it is one request.
            val first = data.pagedData.loadPage(null)
            data to (first.data.isEmpty() && first.continuation == null)
        }
        val failure = own.exceptionOrNull()
        if (failure != null && !isStationRefusal(failure)) throw failure
        val data = own.getOrNull()?.first
        if (data != null && !own.getOrThrow().second) return@Feed data
        val songs = queuedStationSongs(extensionId, radio)
        if (songs.isNotEmpty()) songs.toFeedData(data?.buttons, data?.background)
        else data ?: throw failure!!
    }

    val trackCachedFlow = cacheExtensionItemFlow.transformLatest { (extension, item) ->
        emit(null)
        if (!loadFeeds || !loadTrackSection) return@transformLatest
        extension ?: return@transformLatest
        val item = item ?: cacheResultFlow.value?.getOrNull()?.item ?: return@transformLatest
        val feed : Result<Feed<Shelf>?> = trackFeed(item, extension)
            ?: getTracks(app, extension.id, item).seedFirst(extension.id, item).map { it?.map { t -> t.toShelf() } }
        emit(feed.map {
            it ?: return@map null
            FeedData.State(extension.id, item, it)
        })
    }.stateIn(viewModelScope, Eagerly, null)

    val tracksLoadedFlow = extensionItemFlow
        .combine(tracksSwappedIn) { pair, _ -> pair }
        .transformLatest { (extension, item) ->
            emit(null)
            if (!loadFeeds || !loadTrackSection) return@transformLatest
            extension ?: return@transformLatest
            item ?: return@transformLatest
            fun Result<Feed<Shelf>?>.asState() = map {
                it ?: return@map null
                FeedData.State(extension.id, item, it)
            }
            val trackFeed = trackFeed(item, extension)
            if (trackFeed != null) {
                emit(trackFeed.asState())
                return@transformLatest
            }
            val own = loadTracksOrQueued(extension, item)
            suspend fun rows() = own.seedFirst(extension.id, item).map { it?.map { t -> t.toShelf() } }.asState()
            val radio = item as? Radio
            if (radio == null) {
                emit(rows())
                return@transformLatest
            }
            // [2026-12-28] An open radio page follows Up Next: moved, removed and topped-up songs. The station is not loaded again
            // ([own] is reused). When the queue moves on to something else the page stays as it is, so a tapped row does not jump.
            // Sent as an update, so FeedData changes only the rows that differ and the page keeps its place.
            var shown = queuedStationSongs(extension.id, radio).map { it.id }
            emit(rows())
            queueChanges().collect {
                val now = queuedStationSongs(extension.id, radio).map { it.id }
                if (now.size > 1 && now != shown) {
                    shown = now
                    emit(rows().map { it?.copy(isUpdate = true) })
                }
            }
        }.stateIn(viewModelScope, Eagerly, null)

    val feedCachedFlow = cacheExtensionItemFlow.transformLatest { (extension, item) ->
        emit(null)
        if (!loadFeeds) return@transformLatest
        extension ?: return@transformLatest
        val item = item ?: cacheResultFlow.value?.getOrNull()?.item ?: return@transformLatest
        val feed = getFeed(app, extension.id, item) ?: return@transformLatest
        emit(feed.map {
            FeedData.State(extension.id, item, it)
        })
    }.stateIn(viewModelScope, Eagerly, null)

    val feedLoadedFlow = extensionItemFlow.transformLatest { (extension, item) ->
        emit(null)
        if (!loadFeeds) return@transformLatest
        extension ?: return@transformLatest
        item ?: return@transformLatest
        val feed = loadFeed(app, extension, item)
        emit(feed.map {
            it ?: return@map null
            FeedData.State(extension.id, item, it)
        })
    }.stateIn(viewModelScope, Eagerly, null)

    // Dead-song marks for this page's rows, by track id, from Cached's marks pass (2026-11-02). Applied in place by
    // FeedAdapter.playableMarks - never through tracksSwappedIn, which would reload the feed.
    val playableMarks = MutableStateFlow<Map<String, Track.Playable>>(emptyMap())

    init {
        viewModelScope.launch {
            refreshFlow.collect { synchronized(this@MediaDetailsViewModel) { albumLoad = null } }
        }
        viewModelScope.launch {
            tracksMarkedFlow.collect { (id, marks) ->
                if (id == itemResultFlow.value?.getOrNull()?.item?.id) playableMarks.value = marks
            }
        }
        viewModelScope.launch {
            tracksRevalidatedFlow.collect { id ->
                // Id match only: one instance of this ViewModel exists per open page, and a
                // revalidation for some other playlist must not rebuild this one's feed.
                if (id == itemResultFlow.value?.getOrNull()?.item?.id) tracksSwappedIn.value++
            }
        }
        // [2026-12-25] Reload once after a sign-in or account switch if something on this page had failed. FeedData.usersFlow
        // only re-read the failure stored in the flows above. Renewals and cold start: see SignInReload.
        viewModelScope.launch {
            extensionLoader.db.signIns().collect { accounts ->
                val failures = listOfNotNull(itemResultFlow.value, tracksLoadedFlow.value, feedLoadedFlow.value)
                    .mapNotNull { it.exceptionOrNull() }
                if (accounts.canFix(extensionFlow.value?.metadata, failures)) refresh()
            }
        }
    }

    fun refresh() = viewModelScope.launch {
        refreshFlow.emit(Unit)
    }

    // Force a fresh canonical re-fetch: bust the durable playlist-tracks entry (so loadTracks skips its
    // 24h short-circuit) then refresh. Gated to pull-to-refresh + edit "reload" — NOT like/save/follow/hide,
    // which call refresh() and must keep serving the cached tracks. No-op for non-playlist items.
    fun refreshTracks() = viewModelScope.launch {
        when (val i = getItem()?.second) {
            is Playlist -> bustPlaylistTracksCache(app, i.id)
            // Albums are cached durably too as of this change, so pull-to-refresh has to bust theirs or the
            // gesture does nothing for 24h on an album page.
            // [2026-12-25] Not a podcast's: it reloads on every open anyway (Cached.loadAlbumTracksCached), and deleting its
            // stored copy first would leave an error page if the reload fails.
            is Album -> if (i.type != Album.Type.Show) bustAlbumTracksCache(app, i.id)
            else -> {}
        }
        refreshFlow.emit(Unit)
    }

    abstract fun getItem(): Triple<String, EchoMediaItem, Boolean>?

    fun likeItem(liked: Boolean) = app.scope.launch {
        val item = itemResultFlow.value?.getOrNull()?.item ?: return@launch
        val extension = extensionFlow.value
        like(app, extension, item, liked)
        refresh()
    }

    fun hideItem(hidden: Boolean) = app.scope.launch {
        val item = itemResultFlow.value?.getOrNull()?.item ?: return@launch
        val extension = extensionFlow.value
        hide(app, extension, item, hidden)
        refresh()
    }

    fun followItem(followed: Boolean) = app.scope.launch {
        val item = itemResultFlow.value?.getOrNull()?.item ?: return@launch
        val extension = extensionFlow.value
        follow(app, extension, item, followed)
        refresh()
    }

    fun saveToLibrary(saved: Boolean) = app.scope.launch {
        val item = itemResultFlow.value?.getOrNull()?.item ?: return@launch
        val extension = extensionFlow.value
        save(app, extension, item, saved)
        refresh()
    }

    /**
     * The name of the extension the item actually CAME FROM, for anything a user reads.
     *
     * ⚠⚠ extensionFlow.value.name IS THE WRONG ANSWER UNDER UNIFIED AND HAS CONFUSED
     * USERS TWICE. Browsing through Unified makes that name "Unified" while the URL being shared is
     * the sub-extension's - UnifiedExtension.onShare proxies straight through to it. So the stamp
     * wins here for the same reason it wins in gladixLinkFor: it names the thing that can resolve
     * the item.
     * Falls back to the browsed extension only when there is no stamp, which is the non-Unified
     * case where the two agree anyway.
     */
    fun sourceExtensionName(item: EchoMediaItem): String {
        val stamp = item.extras[UnifiedExtension.EXTENSION_ID]
        val stamped = stamp?.let { id -> extensionLoader.music.value.find { it.id == id } }
        return stamped?.name ?: extensionFlow.value?.name.orEmpty()
    }

    fun onShare() = app.scope.launch(Dispatchers.IO) {
        val item = itemResultFlow.value?.getOrNull()?.item ?: return@launch
        val extension = extensionFlow.value
        share(app, extension, item, sourceExtensionName(item))
    }

    // ⚠⚠ READS THE LOADED ITEM, NOT THE PAGE'S STUB, AND THAT IS WHAT MAKES THE STAMP
    // RELIABLE. UnifiedExtension's loadTrack/loadAlbum/loadArtist/loadPlaylist all end in
    // .withExtensionId(id, this), so a successfully loaded Unified item carries its sub-extension
    // id by construction. Building this from the unloaded item would reintroduce exactly the
    // missing-stamp case gladixLinkFor exists to refuse.
    fun onShareGladixLink() = app.scope.launch(Dispatchers.IO) {
        val item = itemResultFlow.value?.getOrNull()?.item ?: return@launch
        val extensionId = extensionFlow.value?.id ?: return@launch
        val link = gladixLinkFor(extensionId, item) ?: return@launch
        shareGladixLink(app, item, link)
    }

    val isRefreshing get() = itemResultFlow.value == null
    val isRefreshingFlow = itemResultFlow.map {
        isRefreshing
    }

    companion object {

        suspend fun notFound(app: App, id: Int) {
            val notFound = app.context.run { getString(R.string.no_x_found, getString(id)) }
            app.messageFlow.emit(Message(notFound))
        }

        suspend fun createMessage(app: App, message: Context.() -> String) {
            app.messageFlow.emit(Message(app.context.message()))
        }

        suspend fun like(
            app: App, extension: Extension<*>?, item: EchoMediaItem, like: Boolean,
        ) {
            val extension = extension ?: return notFound(app, R.string.extension)
            createMessage(app) {
                getString(
                    if (like) R.string.liking_x else R.string.unliking_x,
                    item.title
                )
            }
            // R = Any? (not Unit): the return value is unused (only null-checked for success below), and
            // an extension whose likeItem was built against a divergent signature can return a non-Unit
            // value (e.g. a String) at runtime. Constraining R to Unit forced a `checkcast kotlin/Unit`
            // on that value → fatal "String cannot be cast to Unit". Any? accepts whatever it returns.
            val result = extension.getIf<LikeClient, Any?>(app.throwFlow) {
                likeItem(item, like)
            }
            if (result != null) createMessage(app) {
                getString(
                    if (like) R.string.liked_x else R.string.unliked_x, item.title
                )
            }
        }

        suspend fun hide(
            app: App, extension: Extension<*>?, item: EchoMediaItem, hide: Boolean,
        ) {
            val extension = extension ?: return notFound(app, R.string.extension)
            createMessage(app) {
                getString(
                    if (hide) R.string.hiding_x else R.string.unhiding_x,
                    item.title
                )
            }
            // R = Any?, same crash-safety as like(): the result is only null-checked, never used.
            val result = extension.getIf<HideClient, Any?>(app.throwFlow) {
                hideItem(item, hide)
            }
            if (result != null) createMessage(app) {
                getString(
                    if (hide) R.string.hidden_x else R.string.unhidden_x,
                    item.title
                )
            }
        }

        suspend fun follow(
            app: App, extension: Extension<*>?, item: EchoMediaItem, follow: Boolean,
        ) {
            val extension = extension ?: return notFound(app, R.string.extension)
            createMessage(app) {
                getString(
                    if (follow) R.string.following_x else R.string.unfollowing_x,
                    item.title
                )
            }
            // R = Any?, same crash-safety as like(): the result is only null-checked, never used.
            val result = extension.getIf<FollowClient, Any?>(app.throwFlow) {
                followItem(item, follow)
            }
            if (result != null) createMessage(app) {
                getString(
                    if (follow) R.string.followed_x else R.string.unfollowed_x,
                    item.title
                )
            }
        }

        suspend fun save(
            app: App, extension: Extension<*>?, item: EchoMediaItem, save: Boolean,
        ) {
            val extension = extension ?: return notFound(app, R.string.extension)
            createMessage(app) {
                getString(
                    if (save) R.string.saving_x else R.string.removing_x,
                    item.title
                )
            }
            // R = Any?, same crash-safety as like(): the result is only null-checked, never used.
            val result = extension.getIf<SaveClient, Any?>(app.throwFlow) {
                saveToLibrary(item, save)
            }
            if (result != null) createMessage(app) {
                getString(
                    if (save) R.string.saved_x_to_library else R.string.removed_x_from_library,
                    item.title
                )
            }
        }

        /**
         * ⚠⚠ PREREQUISITE FOR THE PLANNED "SHARE GLADIX LINK" SIBLING OF THIS FUNCTION:
         * IT MUST PREFER item.extras[EXTENSION_ID] OVER extension.id WHEN BUILDING THE LINK.
         * A Gladix link is `.../gladix/o/?e=<ext>&t=<type>&i=<id>&n=<title>&s=<name>` and the
         * recipient's app rebuilds a STUB - Track(id, name) - with NO extras. UnifiedExtension
         * routes by extras[EXTENSION_ID] (loadStreamableMedia proxies through it), so a link that
         * says `e=unified` is DEAD ON ARRIVAL: Map.extensionId throws
         * ExtensionNotFoundException(null) before anything can resolve.
         * ⚠️ NOT HYPOTHETICAL - THE SHAPE WAS INVESTIGATED IN JULY 2026 as
         * "getExtensionId 'Extension id not found' during backfillQueue -> loadRadio", diagnosed
         * as an item reaching Unified without its EXTENSION_ID stamp. A share link constructs
         * exactly such an item.
         * The loaded item DOES carry the stamp (UnifiedExtension.withExtensionId sets it), so
         * reading it costs nothing - and it is also what the recipient wants, since they may not
         * use Unified at all.
         *
         * ⚠⚠ THE OTHER REQUIREMENT: CONDITION IT THE SAME AS showShare - i.e. REQUIRE
         * ShareClient - AND THE OBVIOUS SHORTCUT IS WRONG. An earlier version of this note said to
         * give it its OWN condition (item.isShareable alone), so extensions with no ShareClient could
         * be shared at all. That is right for a NETWORK extension with no share support and WRONG for
         * OfflineExtension, which is local files on one device and resolvable by nobody - and whose
         * items leave isShareable at its `true` default, because there is no chokepoint to set it at
         * (see the note on that class). isShareable alone would silently admit every Offline item.
         * ⚠️ SO THE GAP IS DELIBERATELY LEFT OPEN: an extension with no ShareClient still
         * cannot be shared, even by a Gladix link that needs no URL from it. CLOSING IT NEEDS A
         * CAPABILITY THAT DOES NOT EXIST - one meaning "my items are resolvable by id", distinct
         * from "I can mint a URL"; see the note on ShareClient for why those are different claims.
         * That is a common-module ABI change plus per-extension adoption, declined. Do not close the
         * gap with the nearest available proxy; it is the proxy that is wrong, not the gap.
         * Add the entry to MediaMoreBottomSheet's button list rather than as a second header icon.
         */
        suspend fun share(
            app: App, extension: Extension<*>?, item: EchoMediaItem, sourceName: String,
        ) {
            val extension = extension ?: return notFound(app, R.string.extension)
            createMessage(app) { getString(R.string.sharing_x, item.title) }
            val url = extension.getIf<ShareClient, String>(app.throwFlow) {
                onShare(item)
            } ?: return notFound(app, R.string.extension)
            val intent = ShareCompat.IntentBuilder(app.context)
                .setType("text/plain")
                // sourceName, NOT extension.name: under Unified the latter says "Unified" while the
                // URL below is the sub-extension's. Same source as the share dialog's label.
                .setChooserTitle("$sourceName - ${item.title}")
                .setText(url)
                .createChooserIntent()
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.context.startActivity(intent)
        }

        // No createMessage("Sharing X") here, unlike share() above: that message exists because
        // onShare makes a NETWORK call (ShareClient.onShare) and the chooser can lag behind the tap.
        // This mints the URL locally, so the chooser is immediate and a toast would arrive with it.
        fun shareGladixLink(app: App, item: EchoMediaItem, link: String) {
            val intent = ShareCompat.IntentBuilder(app.context)
                .setType("text/plain")
                .setChooserTitle(item.title)
                .setText(link)
                .createChooserIntent()
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.context.startActivity(intent)
        }

        private fun <T : Any> Feed<T>.map(transform: (T) -> Shelf) = Feed(tabs) { tab ->
            val data = getPagedData.invoke(tab)
            Feed.Data(
                data.pagedData.map {
                    val list = it.getOrThrow()
                    list.map(transform)
                },
                data.buttons,
                data.background
            )
        }
    }
}

/**
 * [2026-11-23] ITEM-EXTRAS FLAG, SET BY AN EXTENSION: "1" means the extension cannot make a share link for this item, while a
 * Gladix link still opens it. [shareWithChoice] then shares the Gladix link directly, with no dialog. Read on the LOADED item
 * at tap time, as the gladixLinkFor check is. When no Gladix link can be built (a null gladixLinkFor), the flag is ignored and
 * the extension's own share runs as before. An item without the flag is unchanged.
 */
const val GLADIX_SHARE_LINK_ONLY = "gladix_share_link_only"

/**
 * The single share entry point for every surface.
 *
 * ⚠⚠ ONE ACTION, NOT TWO BUTTONS. The header icon and the More sheet both land here, so
 * there is exactly one place that decides what a share means. Before this the header shared the
 * extension link while a separate More row shared a Gladix link, and which one a user got depended
 * on which affordance they happened to tap.
 *
 * ⚠⚠ THE gladixLinkFor CHECK HAPPENS AT TAP TIME, ON THE LOADED ITEM, AND THAT IS LOAD-
 * BEARING. The stamp it needs is only reliable after UnifiedExtension's loadX has re-applied it;
 * deciding at BIND time would both read an unstamped stub and make the row's own visibility depend
 * on a value that changes when the load lands - the appear-then-vanish this collapse removes.
 * A null link is not an error: it means no correct Gladix link exists (unified with no stamp, an
 * unsupported type, a blank id), so the dialog is skipped entirely and the extension link is shared
 * directly. The user is never offered a choice with one dead option.
 *
 * ⚠️ IT REPORTS NOTHING BACK, DELIBERATELY. An earlier version took an onSelected callback so
 * the header icon could disable itself on a real choice. Both the callback and the disable are gone:
 * share mutates no state, so nothing ever re-binds the header to re-enable it, and the icon stayed
 * greyed out for good. See the note at MediaHeaderAdapter's shareButton click listener.
 *
 * ⚠️ PASS AN ACTIVITY CONTEXT FROM THE SHEET. MoreButton.button dismisses the bottom sheet
 * immediately after onClick, so a fragment-scoped context would be torn down under the dialog.
 */
fun MediaDetailsViewModel.shareWithChoice(context: Context) {
    val item = itemResultFlow.value?.getOrNull()?.item ?: return
    val extensionId = extensionFlow.value?.id
    val gladix = extensionId?.let { gladixLinkFor(it, item) }
    if (gladix == null) {
        onShare()
        return
    }
    // [2026-11-23] See GLADIX_SHARE_LINK_ONLY: the extension cannot make a share link of its own, so there is no choice to offer.
    if (item.extras[GLADIX_SHARE_LINK_ONLY] == "1") {
        onShareGladixLink()
        return
    }
    val sourceName = sourceExtensionName(item)
    val options = arrayOf<CharSequence>(
        context.getString(R.string.share_link_gladix),
        context.getString(R.string.share_link_x, sourceName)
    )
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.share)
        .setItems(options) { _, which ->
            if (which == 0) onShareGladixLink() else onShare()
        }
        .show()
}
