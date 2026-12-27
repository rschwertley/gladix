package dev.brahmkshatriya.echo.ui.media.more

import android.view.ViewTreeObserver
import dev.brahmkshatriya.echo.ui.player.sleep.SleepTimerBottomSheet.Companion.timeLeft
import android.os.Bundle
import android.view.View
import androidx.core.view.doOnLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.activity.viewModels
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.ViewModel
import androidx.paging.LoadState
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.clients.ExtensionClient
import dev.brahmkshatriya.echo.common.clients.FollowClient
import dev.brahmkshatriya.echo.common.clients.HideClient
import androidx.media3.session.SessionResult
import dev.brahmkshatriya.echo.common.clients.LikeClient
import dev.brahmkshatriya.echo.common.clients.PlaylistEditClient
import dev.brahmkshatriya.echo.common.clients.RadioClient
import dev.brahmkshatriya.echo.common.clients.SaveClient
import dev.brahmkshatriya.echo.common.clients.ShareClient
import dev.brahmkshatriya.echo.common.clients.TrackClient
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLiveStream
import dev.brahmkshatriya.echo.playback.listener.RadioFallback
import dev.brahmkshatriya.echo.history.HistoryRepository
import dev.brahmkshatriya.echo.databinding.DialogMediaMoreBinding
import dev.brahmkshatriya.echo.download.Downloader
import dev.brahmkshatriya.echo.extensions.MediaState
import dev.brahmkshatriya.echo.ui.media.shareWithChoice
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import dev.brahmkshatriya.echo.extensions.builtin.offline.OfflineExtension
import dev.brahmkshatriya.echo.extensions.builtin.unified.UnifiedExtension.Companion.EXTENSION_ID
import dev.brahmkshatriya.echo.ui.common.FragmentUtils.openFragment
import dev.brahmkshatriya.echo.ui.common.GridAdapter
import dev.brahmkshatriya.echo.ui.common.GridAdapter.Companion.configureGridLayout
import dev.brahmkshatriya.echo.ui.download.DownloadViewModel
import dev.brahmkshatriya.echo.ui.feed.FeedLoadingAdapter
import dev.brahmkshatriya.echo.ui.feed.FeedLoadingAdapter.Companion.createListener
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.icon
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.shownOwners
import dev.brahmkshatriya.echo.ui.media.MediaFragment
import dev.brahmkshatriya.echo.ui.media.MediaViewModel
import dev.brahmkshatriya.echo.ui.media.more.MoreButton.Companion.button
import dev.brahmkshatriya.echo.ui.player.PlayerViewModel
import dev.brahmkshatriya.echo.ui.player.PlayerTvFragment
import dev.brahmkshatriya.echo.ui.player.audiofx.AudioEffectsBottomSheet
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsItemAdapter
import dev.brahmkshatriya.echo.ui.player.quality.QualitySelectionBottomSheet
import dev.brahmkshatriya.echo.ui.player.sleep.SleepTimerBottomSheet
import dev.brahmkshatriya.echo.ui.playlist.delete.DeletePlaylistBottomSheet
import dev.brahmkshatriya.echo.ui.playlist.edit.EditPlaylistBottomSheet
import dev.brahmkshatriya.echo.ui.playlist.edit.EditPlaylistFragment
import dev.brahmkshatriya.echo.ui.playlist.save.SaveToPlaylistBottomSheet
import dev.brahmkshatriya.echo.utils.ContextUtils.observe
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.combine
import dev.brahmkshatriya.echo.ui.feed.GLADIX_PARENT_ID
import dev.brahmkshatriya.echo.ui.feed.GLADIX_PARENT_TITLE
import dev.brahmkshatriya.echo.ui.feed.openFolderPage
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import org.koin.androidx.viewmodel.ext.android.viewModel
import org.koin.core.parameter.parametersOf

class MediaMoreBottomSheet : BottomSheetDialogFragment(R.layout.dialog_media_more) {

    class Args : ViewModel() {
        var item: EchoMediaItem? = null
        var context: EchoMediaItem? = null
    }

    companion object {
    /**
     * Activity-hosted variant, for callers with no Fragment to hand - today the Gladix track-link
     * handler, which runs on the Activity from an intent.
     *
     * ⚠⚠ IT DIFFERS FROM THE Fragment OVERLOAD IN TWO LINES AND NOTHING ELSE: the Args
     * ViewModel and the FragmentManager both come from the ACTIVITY rather than the host fragment.
     * Args is activity-scoped in the Fragment overload too (host.activityViewModels), so the sheet
     * reads the same instance either way - this is a reachability change, not a scoping one.
     */
        fun show(
            activity: FragmentActivity,
            contId: Int,
            extensionId: String,
            item: EchoMediaItem,
            loaded: Boolean,
            context: EchoMediaItem? = null,
        ) {
            val argsVm by activity.viewModels<Args>()
            argsVm.item = item
            argsVm.context = context
            MediaMoreBottomSheet().apply {
                arguments = Bundle().apply {
                    putInt("contId", contId)
                    putString("extensionId", extensionId)
                    putBoolean("loaded", loaded)
                    putBoolean("fromPlayer", false)
                }
            }.show(activity.supportFragmentManager, null)
        }

        fun show(
            host: Fragment,
            manager: FragmentManager = host.parentFragmentManager,
            contId: Int,
            extensionId: String,
            item: EchoMediaItem,
            loaded: Boolean,
            fromPlayer: Boolean = false,
            context: EchoMediaItem? = null,
            tabId: String? = null,
            pos: Int? = null,
            fromHistory: Boolean = false,
        ) {
            val argsVm by host.activityViewModels<Args>()
            argsVm.item = item
            argsVm.context = context
            MediaMoreBottomSheet().apply {
                arguments = Bundle().apply {
                    putInt("contId", contId)
                    putString("extensionId", extensionId)
                    putBoolean("loaded", loaded)
                    putBoolean("fromPlayer", fromPlayer)
                    putString("tabId", tabId)
                    putInt("pos", pos ?: -1)
                    putBoolean("fromHistory", fromHistory)
                }
            }.show(manager, null)
        }
    }

    // [2026-12-26] TV: the page's background instead of the sheets', so the shaded groups stand out (GroupedSheetDialogTv).
    override fun getTheme() =
        if (requireContext().isTv()) R.style.GroupedSheetDialogTv else super.getTheme()

    private val argsVm by activityViewModels<Args>()
    private lateinit var item: EchoMediaItem
    private var itemContext: EchoMediaItem? = null

    private val args by lazy { requireArguments() }
    private val contId by lazy { args.getInt("contId", -1).takeIf { it != -1 }!! }
    private val extensionId by lazy { args.getString("extensionId")!! }
    private val loaded by lazy { args.getBoolean("loaded") }
    private val tabId by lazy { args.getString("tabId") }
    private val pos by lazy { args.getInt("pos") }
    private val fromPlayer by lazy { args.getBoolean("fromPlayer") }
    private val fromHistory by lazy { args.getBoolean("fromHistory") }
    private val delete by lazy { args.getBoolean("delete", false) }
    private val historyRepository by inject<HistoryRepository>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // argsVm.item is null only on process-death restoration; the sheet can't recover gracefully.
        item = argsVm.item ?: run { dismissAllowingStateLoss(); return }
        itemContext = argsVm.context
    }

    private val vm by viewModel<MediaViewModel> {
        parametersOf(false, extensionId, item, loaded, delete)
    }
    private val playerViewModel by activityViewModel<PlayerViewModel>()

    private val actionAdapter by lazy { MoreButtonAdapter() }
    private val headerAdapter by lazy {
        MoreHeaderAdapter {
            openItemFragment(extensionId, item, loaded)
            dismiss()
        }
    }

    private val loadingAdapter by lazy {
        FeedLoadingAdapter(createListener { vm.refresh() }) {
            val holder = LyricsItemAdapter.Loading(it)
            holder
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val binding = DialogMediaMoreBinding.bind(view)
        observe(playerViewModel.playerState.current) {
            headerAdapter.onCurrentChanged(it)
        }
        // sleepTimerEndsAt too, so the player ⋮ entry's "· N min left" appears and clears with the timer.
        val actionFlow = combine(
            vm.downloadsFlow, vm.uiResultFlow, vm.extensionFlow,
            playerViewModel.playerState.sleepTimerEndsAt,
        ) { _, _, _, _ -> }
        observe(actionFlow) {
            val client = vm.extensionFlow.value?.instance?.value()?.getOrNull()
            val result = vm.uiResultFlow.value?.getOrNull()
            val downloads = vm.downloadsFlow.value.filter { it.download.finalFile != null }
            val loaded = if (result != null) true else loaded
            if (vm.uiResultFlow.value == null) {
                actionAdapter.submitList(getButtons(client, null, loaded, downloads))
                headerAdapter.item = item
                return@observe
            }
            val list = getButtons(client, result, loaded, downloads)
            actionAdapter.submitList(list)
            headerAdapter.item = result?.item ?: item
        }
        // [2026-12-21] No loading row on phone, only the error / sign-in one. It sat under the menu's rows until the fresh load
        // (Cached.loadMedia, with its five like / save / follow checks) came back, while the rows were already there from the
        // cache, or as placeholders. It counted as the sheet's height, so dragging up showed it past the end of the menu.
        // Rows still waiting are the greyed ones. [CORRECTED 2026-12-26] TV kept it until now. It could never take focus, so the
        // first selected row there is as before: the header, or from the player the first action (below).
        val isTv = requireContext().isTv()
        observe(vm.itemResultFlow) { result ->
            loadingAdapter.loadState = result?.map { LoadState.NotLoading(false) }?.getOrElse {
                LoadState.Error(it)
            } ?: LoadState.NotLoading(false)
        }
        if (!isTv) binding.root.doOnLayout { it.keepSheetOnBottomEdge() }
        configureGridLayout(
            binding.root,
            GridAdapter.Concat(
                headerAdapter,
                actionAdapter,
                loadingAdapter
            )
        )
        // ⚠️ TV, FROM THE PLAYER'S ⋮: OPEN ON THE FIRST MENU ROW (2026-10-31), not on the dialog's default first
        // focusable, the header card - OK there opens the track's page and closes the player. Position 1 is the
        // first action (the header adapter has exactly one item). Waits across layouts because the rows arrive
        // from actionFlow and start as disabled placeholders, which cannot take focus; stops once that row has
        // focus, or as soon as focus is on any other row (the user has moved).
        if (fromPlayer && requireContext().isTv()) {
            val list = binding.root
            list.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    val focusedRow = list.findFocus()?.let { list.findContainingItemView(it) }
                        ?.let { list.getChildAdapterPosition(it) }
                    if (focusedRow != null && focusedRow > 0) {
                        list.viewTreeObserver.removeOnGlobalLayoutListener(this)
                        return
                    }
                    val first = list.layoutManager?.findViewByPosition(1) ?: return
                    if (first.requestFocus()) list.viewTreeObserver.removeOnGlobalLayoutListener(this)
                }
            })
        }
    }

    /**
     * [2026-12-21] Keeps the sheet's bottom edge from rising above the screen's. BottomSheetBehavior limits a drag to the
     * sheet's height, but when a row goes away during a drag or a settle, its onLayoutChild (Material 1.14.0, decompiled)
     * keeps the sheet's top where it is, which leaves a gap under the shorter sheet until it is let go. At rest, hiding or
     * collapsed the bottom edge is never above the screen's, so this does nothing then. The layout check is on the sheet's
     * parent, because the behavior moves the sheet after the sheet's own layout.
     */
    private fun View.keepSheetOnBottomEdge() {
        val sheet = parent as? View ?: return
        val container = sheet.parent as? View ?: return
        fun closeGap() {
            val gap = container.height - sheet.bottom
            if (gap > 0) sheet.offsetTopAndBottom(gap)
        }
        container.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> closeGap() }
        BottomSheetBehavior.from(sheet).addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {}
            override fun onSlide(bottomSheet: View, slideOffset: Float) = closeGap()
        })
    }

    private fun placeholderButton(id: String, title: Int, icon: Int) =
        MoreButton(id, getString(title), icon, enabled = false)

    private fun getButtons(
        client: ExtensionClient?,
        state: MediaState.Loaded<*>?,
        loaded: Boolean,
        downloads: List<Downloader.Info>
    ): List<MoreButton> {
        // [2026-12-06] ONE ORDER FOR EVERY ITEM TYPE (the user's design): play rows, Radio, Like/Follow/Save, Go-to rows,
        // Share, Save to playlist/Download/Edit, then the removing rows last. From the player's ⋮, Audio FX, Sleep timer and
        // Quality come first, and the play rows are left out for the song already loaded in the player (playing or paused).
        // The builders below still decide each row and its placeholder on unchanged conditions; this only places them, by id,
        // so a row a builder did not return is simply absent.
        val shown = state?.item ?: item
        val actions = getActionButtons(client, state)
        val playlistEdit = getPlaylistEditButtons(client, state, loaded)
        val download = getDownloadButtons(client, state, downloads)
        val history = getHistoryButtons()
        fun List<MoreButton>.pick(vararg ids: String) = ids.mapNotNull { id -> firstOrNull { it.id == id } }
        val isCurrentSong = fromPlayer && shown is Track &&
                playerViewModel.playerState.current.value?.track?.id == shown.id
        return getPlayerButtons() +
                (if (isCurrentSong) listOf() else getPlayButtons(client, shown, loaded)) +
                getRadioButton(client, state) +
                actions.pick("like", "follow", "save_to_library") +
                (if (shown is Track) playlistEdit.pick("save_to_playlist") else listOf()) +
                getItemButtons(shown) +
                getFolderButtons(state) +
                history.pick("go_to_context") +
                getShareButton(client, state) +
                (if (shown is EchoMediaItem.Lists) playlistEdit.pick("save_to_playlist") else listOf()) +
                download.pick("download", "delete_download") +
                playlistEdit.pick("edit_playlist") +
                actions.pick("hide") +
                playlistEdit.pick("remove_from_playlist") +
                history.pick("remove_from_history") +
                playlistEdit.pick("delete_playlist")
    }

    private fun getHistoryButtons(): List<MoreButton> {
        if (!fromHistory || item !is Track) return listOf()
        val buttons = mutableListOf<MoreButton>()
        buttons.add(button("remove_from_history", R.string.remove_from_history, R.drawable.ic_cancel) {
            lifecycleScope.launch { historyRepository.delete((item as Track).id, extensionId) }
        })
        val ctx = itemContext
        if (ctx != null && ctx !is Radio && ctx !is Track) {
            buttons.add(button("go_to_context", "Go to ${ctx.title}", ctx.icon) {
                openItemFragment(extensionId, ctx, false)
            })
        }
        return buttons
    }

    // The like action. Every NON-player surface (feed, history, item page) keeps calling vm.likeItem
    // unchanged - the whole change is behind fromPlayer, which was already plumbed and previously ignored.
    //
    // WHY THE PLAYER PATH IS DIFFERENT: vm.likeItem calls LikeClient and then refresh()es THIS sheet's own
    // itemResultFlow. That is correct everywhere else, because the sheet is the only surface showing the
    // liked state. From the player it is not: PlayerFragment's trackHeart (and PlayerTvFragment's
    // tvTrackHeart) read MediaItem.isLiked, i.e. the userRating on the player's own metadata, which
    // vm.likeItem never writes. The heart therefore stayed stale until something else rebuilt the item.
    //
    // The player path routes through setRating(mediaId), which lands in PlayerCallback.applyRating and does
    // the LikeClient call AND the metadata write as one operation - so there is exactly one like per tap
    // and one write path, not a duplicated buildUpon/replaceMediaItem.
    //
    // The refresh() is NOT optional: the sheet's own button label and icon come from state.isLiked, which
    // only moves when itemResultFlow re-emits. Dropping it would fix the heart and break the sheet, trading
    // one desync for another. Extension-call count is unchanged from before: one likeItem plus one refresh,
    // exactly as vm.likeItem did.
    //
    // The BAD_VALUE fallback covers a target that is not in the player's timeline. applyRating cannot like
    // it - it needs the Track from the MediaItem - so the extension-only path takes over and the like still
    // happens. The two paths are mutually exclusive: BAD_VALUE is returned BEFORE applyRating runs, so no
    // double like is possible.
    private fun likeFromSheet(liked: Boolean) {
        if (!fromPlayer) {
            vm.likeItem(liked)
            return
        }
        playerViewModel.likeById(item.id, liked) { resultCode ->
            if (resultCode == SessionResult.RESULT_ERROR_BAD_VALUE) vm.likeItem(liked)
            else vm.refresh()
        }
    }

    private fun getPlayerButtons() = if (fromPlayer) listOfNotNull(
        // [2026-12-26] TV only: the phone has its Up Next, Lyrics and Info tabs under the player.
        panelButton("up_next", R.string.up_next, R.drawable.ic_queue_music, PlayerTvFragment.Panel.UP_NEXT),
        panelButton("lyrics", R.string.lyrics, R.drawable.ic_lyrics, PlayerTvFragment.Panel.LYRICS),
        panelButton("info", R.string.info, R.drawable.ic_info, PlayerTvFragment.Panel.INFO),
        button("audio_fx", R.string.audio_fx, R.drawable.ic_equalizer) {
            AudioEffectsBottomSheet().show(parentFragmentManager, null)
        },
        // "Sleep Timer · 14 min left" while one runs (2026-10-31); nothing showed a running timer before.
        button("sleep_timer", sleepTimerTitle(), R.drawable.ic_snooze) {
            SleepTimerBottomSheet().show(parentFragmentManager, null)
        },
        button("quality_selection", R.string.quality_selection, R.drawable.ic_high_quality) {
            QualitySelectionBottomSheet().show(parentFragmentManager, null)
        }
    ) else listOf()

    private fun panelButton(id: String, title: Int, icon: Int, panel: PlayerTvFragment.Panel) =
        if (!requireContext().isTv()) null else button(id, title, icon) {
            PlayerTvFragment.requestPanel(requireActivity().supportFragmentManager, panel)
        }

    private fun sleepTimerTitle(): String {
        val title = getString(R.string.sleep_timer)
        val endsAt = playerViewModel.playerState.sleepTimerEndsAt.value ?: return title
        // [2026-11-15] An end-of-track timer gets no minutes (1181 report; see SleepTimerBottomSheet.onDismiss).
        if (playerViewModel.playerState.sleepAtEndOfSong) return getString(R.string.sleep_timer_with_end_of_song, title)
        val left = requireContext().timeLeft(endsAt) ?: return title
        return getString(R.string.sleep_timer_with_left, title, left)
    }

    private fun getPlayButtons(
        client: ExtensionClient?, item: EchoMediaItem, loaded: Boolean
    ) = if (client is TrackClient) listOfNotNull(
        button("play", R.string.play, R.drawable.ic_play) {
            playerViewModel.play(extensionId, item, loaded)
        },
        if (item is EchoMediaItem.Lists) button(
            "shuffle_play", R.string.shuffle, R.drawable.ic_shuffle
        ) {
            playerViewModel.shuffle(extensionId, item, loaded)
        } else null,
        if (playerViewModel.queue.isNotEmpty())
            button("next", R.string.add_to_next, R.drawable.ic_playlist_play) {
                playerViewModel.addToNext(extensionId, item, loaded)
            }
        else null,
        if (playerViewModel.queue.size > 1)
            button("queue", R.string.add_to_queue, R.drawable.ic_playlist_add) {
                playerViewModel.addToQueue(extensionId, item, loaded)
            }
        else null
    ) else listOf()

    fun getPlaylistEditButtons(
        client: ExtensionClient?, state: MediaState<*>?, loaded: Boolean
    ) = run {
        if (client !is PlaylistEditClient) return@run listOf()
        val item = state?.item ?: item
        // No "Save to playlist" for a podcast episode (2026-11-02): :common has no flag for it (unlike isSaveable and
        // isLikeable, which gate the rows below), and Deezer's playlist endpoint takes song ids, so the row could only
        // fail. Keyed on Track.Type.Podcast, so it applies to any extension's episodes.
        // [2026-11-30] Nor for a live stream (MediaItemUtils.isLiveStream): a playlist holds songs, not a live stream.
        if (item is Track && (item.type == Track.Type.Podcast || item.isLiveStream)) return@run listOf()
        val isEditable = item is Playlist && item.isEditable
        listOfNotNull(
            when {
                loaded -> button(
                    "save_to_playlist", R.string.save_to_playlist, R.drawable.ic_library_music
                ) {
                    SaveToPlaylistBottomSheet.newInstance(extensionId, item)
                        .show(parentFragmentManager, null)
                }
                state == null -> placeholderButton(
                    "save_to_playlist", R.string.save_to_playlist, R.drawable.ic_library_music
                )
                else -> null
            },
            if (isEditable) button(
                "edit_playlist", R.string.edit_playlist, R.drawable.ic_edit_note
            ) {
                openFragment<EditPlaylistFragment>(
                    EditPlaylistFragment.getBundle(extensionId, item, loaded)
                )
            } else null,
            if (isEditable) button(
                "delete_playlist", R.string.delete_playlist, R.drawable.ic_delete
            ) {
                DeletePlaylistBottomSheet.show(requireActivity(), extensionId, item, loaded)
            } else null,
            // ⚠⚠ pos != -1 IS A REACHABILITY GUARD, NOT A NULL CHECK - AND -1 IS A VALUE HERE,
            // NOT AN ABSENCE. show()'s `pos: Int? = null` is written as putInt("pos", pos ?: -1), and
            // `pos` below reads args.getInt("pos"), so EVERY caller that omits a position supplies -1
            // indistinguishably from one that meant it. HistoryAdapter does exactly that: it passes
            // `context = listItem.entity.context` with no pos, because a history entry records WHICH
            // playlist a track was played from and not WHERE in it. So this button used to be offered
            // on a history row and then crash.
            // ⚠️ THE CRASH WAS BUILD 860's FATAL: NullPointerException at
            // EditPlaylistBottomSheet.removeIndex, whose lazy is
            // `args.getInt("removeIndex", -1).takeIf { it != -1 }!!` - reached from the vm delegate in
            // onViewCreated. It was read at the time as the sheet being recreated without its
            // arguments. IT IS NOT: Fragment arguments are written into FragmentState and survive
            // rotation and process death, so requireArguments() is safe for anything built via
            // newInstance. What it needed was simply a caller with no position.
            // ⚠️ AND -1 CANNOT BE DERIVED AWAY: a playlist may contain the same track twice, so
            // from history or the player there is no correct index to pass. Hiding an action that
            // cannot be performed is the honest fix; the playlist page itself still offers it, because
            // FeedClickListener passes `pos = index`.
            //
            // ⚠⚠ DO NOT "FIX" THIS BY SOFTENING removeIndex's !! INSTEAD - IT LOOKS SAFER AND
            // PRODUCES A SHEET THAT HANGS FOREVER. EditPlaylistViewModel's init already accepts -1
            // (`if (removeIndex == -1) return@launch`), so the !! was the ONLY thing rejecting it - but
            // that early return also means saveFlow never emits, so saveState stays SaveState.Initial,
            // whose toText is R.string.loading, and EditPlaylistBottomSheet only dismisses on
            // SaveState.Saved. Drop the !! and the user gets a "Loading" sheet that never closes and
            // never removes anything - a worse failure than the crash, because it reads as progress.
            // ⚠️ -1 IS ALSO RecyclerView.NO_POSITION, so this guard additionally covers a
            // supplying caller whose row was detached when the position was read.
            if ((itemContext as? Playlist)?.isEditable == true && item is Track && pos != -1) button(
                "remove_from_playlist", R.string.remove_from_playlist, R.drawable.ic_cancel
            ) {
                EditPlaylistBottomSheet.newInstance(
                    extensionId, itemContext as Playlist, tabId, pos
                ).show(parentFragmentManager, null)
            } else null
        )
    }

    fun getDownloadButtons(
        client: ExtensionClient?, state: MediaState<*>?, downloads: List<Downloader.Info>
    ) = run {
        val item = state?.item ?: item
        val shouldShowDelete = when (item) {
            is Track -> downloads.any { it.download.trackId == item.id }
            else -> downloads.any { it.context?.itemId == item.id }
        }
        val downloadable =
            state != null && client is TrackClient && state.item.extras[EXTENSION_ID] != OfflineExtension.metadata.id
        // [2026-11-28] No Download for a live stream (MediaItemUtils.isLiveStream): it never ends. Keyed on the track's marker,
        // since its sources are not known until it loads. Songs never carry it.
        val live = (item as? Track)?.isLiveStream == true || (state?.item as? Track)?.isLiveStream == true
        // [2026-12-06] Nor for an artist (the user's call). Delete download stays, so an artist download made before this is
        // still removable.

        listOfNotNull(
            if (live || item is Artist) null else when {
                downloadable -> button(
                    "download", R.string.download, R.drawable.ic_download_for_offline
                ) {
                    val downloadViewModel by activityViewModel<DownloadViewModel>()
                    downloadViewModel.addToDownload(requireActivity(), extensionId, item, itemContext)
                }
                state == null && client is TrackClient -> placeholderButton(
                    "download", R.string.download, R.drawable.ic_download_for_offline
                )
                else -> null
            },
            if (shouldShowDelete) button(
                "delete_download", R.string.delete_download, R.drawable.ic_scan_delete
            ) {
                val downloadViewModel by activityViewModel<DownloadViewModel>()
                downloadViewModel.deleteDownload(item)
            } else null
        )

    }

    private fun getRadioButton(client: ExtensionClient?, state: MediaState.Loaded<*>?) = listOfNotNull(
        when {
            state?.showRadio == true -> button(
                "radio", R.string.start_radio, R.drawable.ic_sensors
            ) { playerViewModel.radio(extensionId, state.item, true) }
            state == null && client is RadioClient && item.isRadioSupported -> placeholderButton(
                "radio", R.string.start_radio, R.drawable.ic_sensors
            )
            // [2026-12-06] And for a song whose extension has no radio (Cached's showRadio, RadioFallback.hasNoRadio), so the
            // row does not appear only once the song loads. Direct play only: under Unified, Unified itself is the
            // RadioClient and the sub-extension cannot be looked up here, so there the row comes with the load.
            state == null && client != null && client !is RadioClient && item is Track &&
                    RadioFallback.isNoStationSeed(extensionId, item as Track) -> placeholderButton(
                "radio", R.string.start_radio, R.drawable.ic_sensors
            )
            else -> null
        }
    )

    // ⚠⚠ ONE ROW, AND THE PLACEHOLDER IS ON IDENTICAL CONDITIONS TO THE REAL ONE. That is
    // what keeps this sheet's single-pass rendering honest: nothing here depends on the loaded
    // item's EXTENSION_ID stamp, so the row cannot appear or vanish when the load lands. A brief
    // second row keyed on gladixLinkFor did exactly that and is gone - the Gladix/extension choice
    // is now made AFTER the tap, inside shareWithChoice, where the loaded item is available.
    private fun getShareButton(client: ExtensionClient?, state: MediaState.Loaded<*>?) = listOfNotNull(
        when {
            // ⚠⚠ NOTHING TO SHARE TO ON TV, SO THE ROW IS NOT OFFERED AT ALL. Android TV
            // ships no share targets, so every branch below would end at a chooser with nothing in
            // it. Gated FIRST and on ONE condition so the real row and the placeholder disappear
            // together - splitting it across the two arms would let a placeholder render and then
            // vanish, which is the single-pass jump this sheet's rendering exists to avoid.
            // ⚠️ THIS IS THE ONLY SHARE PATH ON TV. PlayerTvFragment's overflow opens this
            // same sheet with fromPlayer=true, and the header icon is hidden there anyway, so this
            // one line removes share from the TV player as well as TV media pages.
            requireContext().isTv() -> null
            // requireActivity(), not requireContext(): button() dismisses this sheet right after
            // onClick, so the dialog must not hold a context that is being torn down.
            state?.showShare == true -> button(
                "share", R.string.share, R.drawable.ic_share
            ) { vm.shareWithChoice(requireActivity()) }
            state == null && client is ShareClient && item.isShareable -> placeholderButton(
                "share", R.string.share, R.drawable.ic_share
            )
            else -> null
        }
    )

    fun getActionButtons(
        client: ExtensionClient?,
        state: MediaState.Loaded<*>?,
    ) = listOfNotNull(
        when {
            state?.isFollowed != null -> button(
                "follow", if (state.isFollowed) R.string.unfollow else R.string.follow,
                if (state.isFollowed) R.drawable.ic_check_circle_filled else R.drawable.ic_check_circle
            ) { vm.followItem(!state.isFollowed) }
            state == null && client is FollowClient && item.isFollowable -> placeholderButton(
                "follow", R.string.follow, R.drawable.ic_check_circle
            )
            else -> null
        },
        when {
            state?.isSaved != null && !(state.item is Playlist && state.item.isEditable) -> button(
                "save_to_library",
                if (state.isSaved) R.string.remove_from_library else R.string.save_to_library,
                if (state.isSaved) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark_outline,
                dismissOnClick = !(state.isSaved && state.item is Playlist)
            ) {
                // [2026-11-26] Not reached by Deezer playlists any more: their Like row below has no confirm, by decision (see
                // MediaHeaderAdapter's onSavedClicked note).
                if (state.isSaved && state.item is Playlist) {
                    MaterialAlertDialogBuilder(requireContext())
                        .setMessage(getString(R.string.remove_from_library_confirm, state.item.title))
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.remove) { _, _ -> vm.saveToLibrary(false) }
                        .show()
                } else {
                    vm.saveToLibrary(!state.isSaved)
                }
            }
            state == null && client is SaveClient && run {
                val i = item; i.isSaveable && !(i is Playlist && i.isEditable)
            } -> placeholderButton(
                "save_to_library", R.string.save_to_library, R.drawable.ic_bookmark_outline
            )
            else -> null
        },
        when {
            state?.isLiked != null -> button(
                "like", if (state.isLiked) R.string.unlike else R.string.like,
                if (state.isLiked) R.drawable.ic_heart_filled_40dp else R.drawable.ic_heart_outline_40dp
            ) { likeFromSheet(!state.isLiked) }
            state == null && client is LikeClient && item.isLikeable -> placeholderButton(
                "like", R.string.like, R.drawable.ic_heart_outline_40dp
            )
            else -> null
        },
        when {
            state?.isHidden != null -> button(
                "hide", if (state.isHidden) R.string.unhide else R.string.hide,
                if (state.isHidden) R.drawable.ic_unhide else R.drawable.ic_hide
            ) { vm.hideItem(!state.isHidden) }
            state == null && client is HideClient && item.isHideable -> placeholderButton(
                "hide", R.string.hide, R.drawable.ic_hide
            )
            else -> null
        }
    )

    private fun getItemButtons(item: EchoMediaItem) = when (item) {
        is Track -> item.artists + listOfNotNull(item.album)
        // [DECIDED 2026-12-07] No owner anywhere in a playlist's menu, anyone's (the user's decision; mainstream apps' playlist
        // menus carry none): no owner row here, and no owner in the sheet's header line (MoreHeaderAdapter.ViewHolder.bind,
        // "Playlist" alone). Every playlist menu is this sheet (long-press, the player's ⋮ on phone and TV), so this covers
        // them all. The owner is still shown everywhere else: the playlist page header, list subtitles, and the
        // "N songs + owner if not yours" line (MediaViewHolder.shownOwners). Albums keep their artist rows below.
        is Playlist -> listOf()
        // [2026-12-06] No owner button on your own playlist (MediaViewHolder.shownOwners, the 1189 rule).
        is EchoMediaItem.Lists -> item.shownOwners()
        is Artist -> listOf()
    }.map {
        button(it.id, it.title, it.icon) {
            openItemFragment(extensionId, it)
        }
    }

    /**
     * [2026-11-15] "FOLDER: <title>" AND "GO TO FOLDER" (the user's design, for OpenGonic's TracksOnTap.GLADIX_PARENT_ID and
     * GLADIX_PARENT_TITLE). Every song menu is this sheet, the player's ⋮ on phone and TV included, so this covers them all.
     * The keys are read from the loaded song first, then from the song passed in, so the rows show at once, before any load;
     * from History and a restored queue they are there because toSlimKeepingRoutingKeys keeps them. No GLADIX_PARENT_ID: no
     * rows, so every other song is unchanged. No title: "Go to folder" only. The Folder line is an information row
     * (MoreButton.info), not greyed and not clickable.
     * [CORRECTED 2026-12-12] MoreButton.info was removed on 2026-12-12; the Folder row is a normal tappable button (see the
     * note below).
     * [2026-12-12] ONE ROW NOW (the user's decision): "Folder: <title>" is tappable and does what "Go to folder" did
     * (goToFolder), and the separate "Go to folder" row is gone. Same place in the menu (group 4, "Go to"), phone and TV;
     * it is an ordinary button, so it is focusable on TV like the rest. With no title the row reads "Go to folder", as the
     * menu showed in that case before.
     */
    private fun getFolderButtons(state: MediaState.Loaded<*>?): List<MoreButton> {
        val song = item as? Track ?: return listOf()
        val loadedExtras = (state?.item as? Track)?.extras.orEmpty()
        fun key(name: String) = (loadedExtras[name] ?: song.extras[name])?.takeIf { it.isNotBlank() }
        val parentId = key(GLADIX_PARENT_ID) ?: return listOf()
        val title = key(GLADIX_PARENT_TITLE)
        val routing = key(EXTENSION_ID)
        val label = title?.let { getString(R.string.folder_x, it) } ?: getString(R.string.go_to_folder)
        return listOf(
            button("folder", label, R.drawable.ic_folder) {
                goToFolder(parentId, title, routing)
            }
        )
    }

    /**
     * [2026-11-15] Opens the song's folder as a folder page: the extension's AlbumClient.loadFeed(Album("dir:<id>")), which
     * OpenGonic answers with the same builder its folder rows use (the user's record, OpenGonic Code, Nov 15), shown in
     * FeedFragment exactly as FeedClickListener.openFeed shows a folder row.
     * ⚠️ NOT THROUGH Cached OR MediaFragment: a folder is not an album, and its id must not land in the album memo or store
     * (the TracksOnTap note).
     * The Album carries the song's EXTENSION_ID when it has one: under Unified, UnifiedExtension.loadFeed(album) routes on it,
     * and without it throws ExtensionNotFoundException. It also carries GLADIX_TRACKS_ON_TAP, and the page gets those extras
     * as its tracks-on-tap row, so its Play and Shuffle load every song under the folder (OpenGonic's loadTracks walks a dir:
     * folder's whole tree since Nov 11, the user's record), as on a folder page opened from its row.
     * Loaded on PlayerViewModel's scope, because the sheet closes on the tap; a failure goes to throwFlow, as a feed load error
     * does. If the activity has stopped by the time the page is loaded, it is not opened (a fragment commit then would throw).
     */
    // [2026-11-27] The body moved, unchanged, to TracksOnTap.openFolderPage, shared with a folder card's tap.
    private fun goToFolder(parentId: String, title: String?, routing: String?) =
        openFolderPage(requireActivity(), playerViewModel, extensionId, parentId, title, routing, contId)

    private inline fun <reified T : Fragment> openFragment(bundle: Bundle) {
        requireActivity().openFragment<T>(null, bundle, contId)
    }

    private fun openItemFragment(
        extensionId: String?, item: EchoMediaItem?, loaded: Boolean = false
    ) {
        extensionId ?: return
        item ?: return
        openFragment<MediaFragment>(MediaFragment.getBundle(extensionId, item, loaded))
        dismiss()
    }
}