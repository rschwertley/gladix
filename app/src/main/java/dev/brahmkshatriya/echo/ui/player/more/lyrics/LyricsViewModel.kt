package dev.brahmkshatriya.echo.ui.player.more.lyrics

import androidx.core.content.edit
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.paging.cachedIn
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.clients.LyricsClient
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.common.models.Metadata
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtension
import dev.brahmkshatriya.echo.extensions.cache.Cached
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLoaded
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.playback.PlayerState
import dev.brahmkshatriya.echo.ui.common.PagedSource
import dev.brahmkshatriya.echo.ui.common.SignInReload.canFix
import dev.brahmkshatriya.echo.ui.common.SignInReload.signIns
import dev.brahmkshatriya.echo.ui.extensions.list.ExtensionListViewModel
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsResult.afterPicking
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsResult.mayLoad
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsResult.onlyFor
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsResult.toState
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsResult.tryAgain
import dev.brahmkshatriya.echo.utils.CacheUtils.getFromCache
import dev.brahmkshatriya.echo.utils.BoundedLoadAll.loadAllBounded
import dev.brahmkshatriya.echo.utils.CacheUtils.saveToCache
import dev.brahmkshatriya.echo.utils.CoroutineUtils.combineTransformLatest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted.Companion.Eagerly
import kotlinx.coroutines.flow.SharingStarted.Companion.Lazily
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

class LyricsViewModel(
    private val app: App,
    extensionLoader: ExtensionLoader,
    playerState: PlayerState,
) : ExtensionListViewModel<Extension<*>>() {

    private val refreshFlow = MutableSharedFlow<Unit>()
    override val currentSelectionFlow = MutableStateFlow<Extension<*>?>(null)

    val queryFlow = MutableStateFlow("")
    val selectedTabIndexFlow = MutableStateFlow(-1)
    val lyricsState = MutableStateFlow<State>(State.Initial)

    // [2026-12-28] The load onLyricsSelected started, cancelled by the next song. It used to run on and could put the song before's lyrics,
    // or its error, on the new song. Declared above extensionsFlow, which can run while this class is still being built.
    private var showJob: Job? = null

    private val mediaFlow = playerState.current.map { current ->
        current?.mediaItem?.takeIf { it.isLoaded }
    }.distinctUntilChanged().stateIn(viewModelScope, Eagerly, null)

    override val extensionsFlow = extensionLoader.lyrics.combine(mediaFlow) { lyrics, mediaItem ->
        val trackExtension = mediaItem?.extensionId?.let { id ->
            // [2026-12-28] An extension that could not start yet stays in the list, so its load is tried again and then shows why. isClient
            // is false for it too, which read as "has no lyrics".
            extensionLoader.music.getExtension(id)
                ?.takeIf { it.instance.value().fold({ client -> client is LyricsClient }, { true }) }
        }
        listOfNotNull(trackExtension) + lyrics
    }.onEach { extensions ->
        showJob?.cancel()
        currentSelectionFlow.value = null
        lyricsState.value = State.Initial
        queryFlow.value = ""
        val media = mediaFlow.value?.track?.id
        currentSelectionFlow.value = media?.let {
            val id = app.context.getFromCache<String>(media, "lyrics_ext")
                ?: app.settings.getString(LAST_LYRICS_KEY, null)
            extensions.find { it.id == id } ?: extensions.firstOrNull()
        }
        // [2026-12-28] A song with nowhere to get lyrics from (Offline, and no lyrics extension installed) has none. The circle stayed up.
        if (media != null && extensions.isEmpty()) lyricsState.value = State.Empty
        refreshFlow.emit(Unit)
    }.stateIn(viewModelScope, Eagerly, emptyList())

    override fun onExtensionSelected(extension: Extension<*>) {
        app.settings.edit { putString(LAST_LYRICS_KEY, extension.id) }
        val media = mediaFlow.value?.track?.id ?: return
        app.context.saveToCache<String>(media, extension.id, "lyrics_ext")
    }

    // [2026-12-28] Another source shows its lyrics at once, on TV and phone (the picker, and a long press on the source icon). It only
    // changed the search page's list: the page itself loads from Initial, and lyrics were already up. Before super, which starts the load.
    override fun selectExtension(index: Int) {
        val current = currentSelectionFlow.value?.id
        val picked = extensionsFlow.value.getOrNull(index)?.id ?: return
        val search = queryFlow.value
        if (picked != current) {
            showJob?.cancel()
            lyricsState.value = lyricsState.value.afterPicking(picked, current)
        }
        super.selectExtension(index)
        // The song's lyrics, not the last source's search.
        if (picked != current && search.isNotEmpty()) queryFlow.value = ""
    }

    fun reloadCurrent() = viewModelScope.launch { refreshFlow.emit(Unit) }

    // [2026-12-28] The Refresh button: the source asks its server at once, even if it was leaving it alone for a while (DeezerApi's
    // PipeTokens). For the one load it starts.
    private val byUser = AtomicBoolean(false)
    fun refresh() {
        byUser.set(true)
        reloadCurrent()
    }

    private val cachedFeed = combineTransformLatest(
        currentSelectionFlow, mediaFlow, queryFlow, refreshFlow
    ) {
        emit(null)
        val extension = it[0] as Extension<*>? ?: return@combineTransformLatest
        val item = it[1] as MediaItem? ?: return@combineTransformLatest
        val query = it[2] as String
        val result = Cached.getLyricsFeed(app, extension.id, item.extensionId, item.track, query)
        // ⚠⚠ THE Metadata IS PAIRED WITH THE Feed HERE, AT THE ONLY POINT IN THE CHAIN WHERE
        // BOTH EXIST. PagedSource needs it to convert a load failure into an AppException (a raw
        // ClientException.LoginRequired from a lyrics paging lambda otherwise renders a RETRY button
        // that cannot work - see the note at PagedSource.transform). Downstream, `getData` receives a
        // Feed<Lyrics>, WHICH CARRIES NO EXTENSION IDENTITY OF ITS OWN, so anything below this line
        // could only recover it by reading currentSelectionFlow - a SEPARATE COLLECTOR of the same
        // upstream that the data was derived from.
        // ⚠⚠ THAT IS NOT A THEORETICAL HAZARD - IT SHIPPED ONCE AND CORRUPTED DISK STATE.
        // Verified against the sort-write race recorded at FeedData.persistSortState, which is
        // explicit about the mechanism: it paired "selectedTabFlow.value (ALREADY ADVANCED by a tab
        // switch)" with "feedSortState.value (NOT YET RE-READ for the new tab, because that read
        // lives in a SEPARATE collector)", and "a saved sort on one tab was therefore written to a
        // different tab's key, silently and permanently". It survived restarts and affected everyone
        // who had applied a saved sort on any tab of a multi-tab feed. Fixed 2026-09-06 by capturing
        // the key IN THE SAME BLOCK, FROM THE SAME SOURCE - which is what this pairing does too.
        // ⚠️ PAIR OF DISTINCTLY-TYPED COMPONENTS, DELIBERATELY - NOT A DATA CLASS WITH TWO
        // SAME-TYPED FIELDS. Metadata and Feed<Lyrics> are unrelated types, so a .first/.second
        // mix-up anywhere downstream is a COMPILE ERROR rather than a silent wrong-extension bug.
        // That property is load-bearing here: this file is on the Inspect Code exclusion list
        // (reified-generic/@OptIn inference complexity), so the compiler and the device are the only
        // checks this change gets. Do not "tidy" this into a holder whose fields could be swapped.
        // [2026-12-28] A Triple now: the song's id travels with its lyrics for the same reason, see `init`. Still three different types.
        emit(result.map { Triple(extension.metadata, it, item.track.id) })
    }.stateIn(viewModelScope, Eagerly, null)

    private val loadedFeed = combineTransformLatest(
        currentSelectionFlow, mediaFlow, queryFlow, refreshFlow
    ) {
        emit(null)
        val extension = it[0] as Extension<*>? ?: return@combineTransformLatest
        val item = it[1] as MediaItem? ?: return@combineTransformLatest
        val query = it[2] as String
        val asked = byUser.getAndSet(false)
        val result = tryAgain { Cached.loadLyricsFeed(app, extension, item.extensionId, item.track, query, asked) }
        // Paired for the same reason as cachedFeed above - see that note.
        emit(result.map { Triple(extension.metadata, it, item.track.id) })
    }.stateIn(viewModelScope, Eagerly, null)

    private val feedFlow = loadedFeed.combine(cachedFeed) { loaded, cache ->
        cache to loaded
    }.stateIn(viewModelScope, Eagerly, null to null)

    val tabsFlow = feedFlow.map { (cached, loaded) ->
        val state = (loaded?.getOrNull() ?: cached?.getOrNull()) ?: return@map listOf()
        state.second.tabs
    }

    /**
     * ⚠️ CARRIES THE Metadata STRAIGHT THROUGH. It is not used here - it exists so that
     * pagingFlow can hand it to PagedSource without re-deriving it from a sibling flow. The FeedData
     * equivalent (getFeedSourceData) could resolve identity from its OWN input because State carries
     * extensionId; this one cannot, because Feed<Lyrics> carries none - which is why the pairing has
     * to start two hops earlier, at cachedFeed/loadedFeed.
     */
    // ⚠️ `feedValue`, NOT `loadedFeed` - THE OBVIOUS NAME SHADOWS THE PROPERTY DECLARED ABOVE.
    // Caught in review before it shipped, and worth a line because SHADOWING HAS ALREADY PRODUCED A
    // SILENT NEVER-EXECUTES BUG IN THIS CODEBASE: a type-hierarchy shadow meant code written for the
    // radio path had never run at all, and MediaItemUtils.toMetaData carries a nearest-receiver
    // shadowing note with a sibling at buildForSource deliberately left alone. Kotlin compiles a
    // shadow happily; nothing warns at the call site. Prefer a distinct name over a tidy one.
    private suspend fun getData(
        feed: Result<Triple<Metadata, Feed<Lyrics>, String>>, index: Int,
    ) = withContext(Dispatchers.IO) {
        feed.mapCatching { (metadata, feedValue, song) ->
            val paged = feedValue.getPagedData(
                feedValue.tabs.run { getOrNull(index) ?: firstOrNull() }
            ).pagedData
            Triple(metadata, paged, song)
        }
    }

    private val cachedDataFlow =
        cachedFeed.combineTransformLatest(selectedTabIndexFlow) { feed, tab ->
            emit(null)
            if (feed == null) return@combineTransformLatest
            emit(getData(feed, tab))
        }.stateIn(viewModelScope, Lazily, null)

    private val loadedDataFlow =
        loadedFeed.combineTransformLatest(selectedTabIndexFlow) { feed, tab ->
            emit(null)
            if (feed == null) return@combineTransformLatest
            // A feed that failed was tried again already (loadedFeed).
            emit(if (feed.isFailure) getData(feed, tab) else tryAgain { getData(feed, tab) })
        }.stateIn(viewModelScope, Lazily, null)

    private val dataFlow = loadedDataFlow.combine(cachedDataFlow) { loaded, cache ->
        cache to loaded
    }.stateIn(viewModelScope, Lazily, null to null)

    val shouldShowEmpty = dataFlow.map { (cached, loaded) ->
        val data = loaded?.getOrNull() ?: cached?.getOrNull()
        data != null
    }.stateIn(viewModelScope, Lazily, false)

    @OptIn(ExperimentalCoroutinesApi::class)
    val pagingFlow = dataFlow.transformLatest { (cached, loaded) ->
        // From whichever Result actually carries data - loaded first, cached as fallback - so it
        // always describes the PagedData being wrapped. It TRAVELLED here with the data; it is not
        // looked up. See the pairing note at cachedFeed.
        val metadata = (loaded?.getOrNull() ?: cached?.getOrNull())?.first
        emitAll(
            PagedSource(
                loaded?.map { it.second }, cached?.map { it.second }, metadata
            ).flow
        )
    }.flowOn(Dispatchers.IO).cachedIn(viewModelScope)

    sealed interface State {
        data object Initial : State
        data object Loading : State
        data object Empty : State
        data class Loaded(val result: Result<Lyrics>) : State
    }

    // [2026-12-28] On the main thread, as every write of lyricsState now: extensionsFlow resets it there for a new song, so an answer for
    // the song before cannot land in between.
    fun onLyricsSelected(lyricsItem: Lyrics?) {
        showJob?.cancel()
        if (lyricsItem == null) {
            lyricsState.value = State.Empty
            return
        }
        val extension = currentSelectionFlow.value ?: return
        lyricsState.value = State.Loading
        showJob = viewModelScope.launch {
            lyricsState.value = withContext(Dispatchers.IO) {
                tryAgain { Cached.loadLyrics(app, extension, lyricsItem).map { it.fillGaps() } }
            }.toState()
        }
    }

    private fun Lyrics.fillGaps(): Lyrics {
        val lyrics = this.lyrics as? Lyrics.Timed
        return if (lyrics != null && lyrics.fillTimeGaps) {
            val new = mutableListOf<Lyrics.Item>()
            var last = 0L
            lyrics.list.forEach {
                if (it.startTime > last) {
                    new.add(Lyrics.Item("", last, it.startTime))
                }
                new.add(it)
                last = it.endTime
            }
            this.copy(lyrics = Lyrics.Timed(new))
        } else this
    }

    init {
        reloadCurrent()
        // [2026-12-25] Reload once after a sign-in or account switch if the lyrics had failed. extensionsFlow does not re-emit for
        // one (the extension objects stay the same). Renewals and cold start: see SignInReload.
        viewModelScope.launch {
            extensionLoader.db.signIns().collect { accounts ->
                val failures = listOfNotNull(
                    (lyricsState.value as? State.Loaded)?.result?.exceptionOrNull(), loadedFeed.value?.exceptionOrNull()
                )
                if (accounts.canFix(currentSelectionFlow.value?.metadata, failures)) reloadCurrent()
            }
        }
        viewModelScope.launch {
            dataFlow.collectLatest { (cachedNow, loadedNow) ->
                val song = mediaFlow.value?.track?.id
                val source = currentSelectionFlow.value?.id
                val cached = cachedNow?.onlyFor(source, song)
                val request = loadedNow?.onlyFor(source, song)
                // [2026-12-23] A failed load may be tried again: Retry only re-emits the flows, so stopping at anything but
                // Initial made it do nothing. Not while a search is typed, whose results are the user's to pick from.
                val state = lyricsState.value
                val failed = (state as? State.Loaded)?.result?.isFailure == true
                if (!state.mayLoad(searching = queryFlow.value.isNotEmpty())) return@collectLatest
                // [2026-11-13] Bounded (BoundedLoadAll): no unbounded loadAll left in the app (Crashlytics 700db7c5).
                // [2026-12-25] A saved copy that can't be read counts as none; its throw left the circle up for good.
                val cachedLyrics = withContext(Dispatchers.IO) {
                    runCatching { cached?.getOrNull()?.second?.loadAllBounded()?.firstOrNull() }.getOrNull()
                }
                // [2026-12-28] Another source was picked meanwhile: its own load follows.
                if (currentSelectionFlow.value?.id != source) return@collectLatest
                // [2026-12-25] The request itself failed: its error with Retry, instead of the circle for good. Only once the
                // saved copy has answered too (cached is null until then) and there is none. While a reload runs, the circle.
                val requestError = request?.exceptionOrNull()
                if (request == null && failed && cachedLyrics == null) lyricsState.value = State.Initial
                val loaded = request?.getOrNull()?.second
                if (loaded != null) {
                    lyricsState.value = State.Loading
                    // [2026-12-23] A failed request falls back to the saved lyrics, else shows its error with Retry. The
                    // throw used to end in the runCatching around this and leave the screen loading for good. When a newer
                    // emission cancelled us (the saved copy arriving second), Initial lets that emission load.
                    // [2026-12-28] Tried again by itself first (tryAgain). Being cancelled is not a failure and shows nothing.
                    val page = try {
                        withContext(Dispatchers.IO) { tryAgain { runCatching { loaded.loadPage(null) } } }
                    } catch (e: CancellationException) {
                        lyricsState.compareAndSet(State.Loading, State.Initial)
                        throw e
                    }
                    if (currentSelectionFlow.value?.id != source) return@collectLatest
                    page.fold({ onLyricsSelected(it.data.firstOrNull()) }, {
                        if (cachedLyrics != null) onLyricsSelected(cachedLyrics)
                        else lyricsState.value = Result.failure<Lyrics>(it).toState()
                    })
                } else if (cachedLyrics != null) {
                    onLyricsSelected(cachedLyrics)
                } else if (requestError != null && cached != null) {
                    lyricsState.value = Result.failure<Lyrics>(requestError).toState()
                }
            }
        }
    }

    companion object {
        const val LAST_LYRICS_KEY = "last_lyrics_client"
    }
}