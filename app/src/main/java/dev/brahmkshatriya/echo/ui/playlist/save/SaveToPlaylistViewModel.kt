package dev.brahmkshatriya.echo.ui.playlist.save

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.clients.AlbumClient
import dev.brahmkshatriya.echo.common.clients.PlaylistClient
import dev.brahmkshatriya.echo.common.clients.PlaylistEditClient
import dev.brahmkshatriya.echo.common.clients.PlaylistEditorListenerClient
import dev.brahmkshatriya.echo.common.clients.RadioClient
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.utils.BoundedLoadAll.loadAllBounded
import dev.brahmkshatriya.echo.common.models.Message
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getAs
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtensionOrThrow
import dev.brahmkshatriya.echo.extensions.cache.Cached.bustPlaylistTracksCache
import dev.brahmkshatriya.echo.extensions.exceptions.ExtensionNotFoundException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class SaveToPlaylistViewModel(
    private val extensionId: String,
    private val item: EchoMediaItem,
    private val app: App,
    extensionLoader: ExtensionLoader,
) : ViewModel() {

    private val extensions = extensionLoader.music

    sealed class SaveState {
        data object Initial : SaveState()
        data object LoadingTracks : SaveState()
        data class LoadingPlaylist(val playlist: Playlist) : SaveState()
        data class Saving(val playlist: Playlist, val tracks: List<Track>) : SaveState()
        data class Saved(val success: Boolean) : SaveState()
    }

    val saveFlow = MutableStateFlow<SaveState>(SaveState.Initial)
    fun saveTracks() = viewModelScope.launch(Dispatchers.IO) {
        saveFlow.value = SaveState.LoadingTracks
        val result = runCatching {
            // [2026-12-01] Read at save time, as loadPlaylists does (was extensionFlow.value!!, kept by an init collector,
            // which went null if the extension left the list while the sheet was open). If it is gone now, the user gets
            // a message, not a report: see this function's outer getOrElse.
            val extension = extensions.getExtensionOrThrow(extensionId)
            val playlists = when (val state = playlistsFlow.value) {
                is PlaylistState.Loaded -> state.list!!.mapNotNull { if (it.second) it.first else null }
                // [2026-12-01] Kept on purpose as an internal-invariant check (kept in July when the isEditable check
                // was relaxed). Crashlytics d8f0d27f (build 1186) was Save tapped before the list loaded; since then
                // SaveToPlaylistBottomSheet enables Save only when the list is Loaded with a playlist ticked and no save
                // is running. If this fires again, a new route to Save exists.
                else -> throw IllegalStateException("Playlists not loaded")
            }
            if (playlists.isEmpty()) return@runCatching false
            saveFlow.value = SaveState.LoadingTracks
            val tracks = when (item) {
                is Album ->
                    // [2026-11-13] Bounded (BoundedLoadAll): no unbounded loadAll left in the app (Crashlytics 700db7c5).
                    extension.getAs<AlbumClient, List<Track>> { loadTracks(item)?.loadAllBounded().orEmpty() }

                is Playlist ->
                    extension.getAs<PlaylistClient, List<Track>> { loadTracks(item).loadAllBounded() }

                is Radio ->
                    extension.getAs<RadioClient, List<Track>> { loadTracks(item).loadAllBounded() }

                is Track -> Result.success(listOf(item))
                else -> null
            }?.getOrThrow().orEmpty()
            if (tracks.isEmpty()) return@runCatching false

            // Per-playlist outcome instead of all-or-nothing. A playlist can be advertised as editable by
            // listEditablePlaylists yet reload with isEditable == false — a legit third-party/aggregator
            // listing-vs-detail inconsistency (e.g. Combine). Previously check(loaded.isEditable) threw and
            // aborted the whole loop: earlier playlists were already committed, the rest silently skipped,
            // and the UI reported a misleading Saved(false). Now: skip a non-editable playlist gracefully
            // (no write, no throw), surface genuine errors per playlist, and keep going.
            val saved = mutableListOf<Playlist>()
            val skipped = mutableListOf<Playlist>()
            playlists.forEach { playlist ->
                val outcome = extension.getAs<PlaylistEditClient, Boolean> {
                    saveFlow.value = SaveState.LoadingPlaylist(playlist)
                    val loaded = loadPlaylist(playlist)
                    if (!loaded.isEditable) return@getAs false
                    val playlistTracks = loadTracks(loaded).loadAllBounded()
                    saveFlow.value = SaveState.Saving(loaded, tracks)
                    val listener = this as? PlaylistEditorListenerClient
                    listener?.onEnterPlaylistEditor(loaded, playlistTracks)
                    addTracksToPlaylist(loaded, playlistTracks, playlistTracks.size, tracks)
                    listener?.onExitPlaylistEditor(loaded, playlistTracks + tracks)
                    // The durable playlist-tracks entry for THIS playlist is now stale. Nothing else will
                    // clear it: bustPlaylistTracksCache had exactly one caller before this
                    // (MediaDetailsViewModel.refreshTracks), reachable only from pull-to-refresh and the
                    // editor's "reload" fragment result - and that result is keyed to the page you are
                    // LOOKING AT, which is never the playlist you just saved into from here. So without
                    // this line the added tracks stayed invisible for the full 24h TTL, on a change the
                    // user made deliberately and would expect to see immediately.
                    bustPlaylistTracksCache(app, loaded.id)
                    true
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    app.throwFlow.emit(e)   // genuine error for THIS playlist — surface, don't abort
                    null
                }
                when (outcome) {
                    true -> saved.add(playlist)
                    false -> skipped.add(playlist)
                    null -> {}              // errored; already surfaced above
                }
            }
            if (saved.isNotEmpty()) {
                val message =
                    if (saved.size == 1) app.context.getString(R.string.saved_to_x, saved.first().title)
                    else app.context.getString(R.string.saved_to_playlists)
                app.messageFlow.emit(Message(message))
            }
            if (skipped.isNotEmpty())
                app.messageFlow.emit(
                    Message(app.context.getString(R.string.couldnt_save_not_editable, skipped.size))
                )
            saved.isNotEmpty()
        }.getOrElse {
            if (it is CancellationException) throw it
            // An extension removed while the sheet was open is not an app error: say so, do not report it.
            if (it is ExtensionNotFoundException) app.messageFlow.emit(
                Message(app.context.getString(R.string.extension_x_not_found, extensionId))
            ) else app.throwFlow.emit(it)
            false
        }
        saveFlow.value = SaveState.Saved(result)
    }

    sealed class PlaylistState {
        data object Initial : PlaylistState()
        data object Loading : PlaylistState()
        data class Loaded(val list: List<Pair<Playlist, Boolean>>?) : PlaylistState()
    }

    val playlistsFlow = MutableStateFlow<PlaylistState>(PlaylistState.Initial)
    private suspend fun loadPlaylists(): List<Pair<Playlist, Boolean>> {
        val extension = extensions.getExtensionOrThrow(extensionId)
        val track = item as? Track
        return extension.getAs<PlaylistEditClient, List<Pair<Playlist, Boolean>>> {
            listEditablePlaylists(track)
        }.getOrThrow()
    }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            playlistsFlow.value = PlaylistState.Loading
            // [2026-12-01] Cancellation is rethrown, never reported. Without this, closing the sheet mid-load (the
            // ViewModel cleared) sent the load's CancellationException to throwFlow, whose emit never suspends, so it
            // landed as a Crashlytics non-fatal: d677c91f (build 1186), the same second as d8f0d27f, whose failed save
            // closed the sheet while this first load was still running.
            val result = runCatching { loadPlaylists() }.getOrElse {
                if (it is CancellationException) throw it
                app.throwFlow.emit(it)
                null
            }
            playlistsFlow.value = PlaylistState.Loaded(result)
        }
    }

    fun togglePlaylist(playlist: Playlist) {
        val state = playlistsFlow.value
        if (state !is PlaylistState.Loaded) return
        val newList = state.list?.toMutableList() ?: return
        val index = newList.indexOfFirst { it.first.id == playlist.id }
        if (index == -1) return
        newList[index] = newList[index].copy(second = !newList[index].second)
        playlistsFlow.value = PlaylistState.Loaded(newList)
    }

    fun toggleAll(selected: Boolean) {
        val state = playlistsFlow.value
        if (state !is PlaylistState.Loaded) return
        val newList = state.list?.map { it.copy(second = selected) } ?: return
        playlistsFlow.value = PlaylistState.Loaded(newList)
    }

    init {
        viewModelScope.launch(Dispatchers.IO) {
            refresh()
        }
    }
}