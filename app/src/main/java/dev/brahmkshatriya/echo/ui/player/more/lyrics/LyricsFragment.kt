@file:Suppress("ASSIGNED_BUT_NEVER_ACCESSED_VARIABLE")

package dev.brahmkshatriya.echo.ui.player.more.lyrics

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat.CONSUMED
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.paging.LoadState
import androidx.paging.LoadState.Error
import androidx.paging.LoadState.NotLoading
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import com.bosphere.fadingedgelayout.FadingEdgeLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.button.MaterialButton
import com.google.android.material.transition.MaterialSharedAxis
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.clients.LyricsSearchClient
import dev.brahmkshatriya.echo.common.models.ExtensionType
import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.databinding.FragmentPlayerLyricsBinding
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.isClient
import dev.brahmkshatriya.echo.ui.common.GridAdapter
import dev.brahmkshatriya.echo.ui.common.UiViewModel
import dev.brahmkshatriya.echo.ui.extensions.list.ExtensionsListBottomSheet
import dev.brahmkshatriya.echo.ui.feed.FeedLoadingAdapter
import dev.brahmkshatriya.echo.ui.feed.FeedLoadingAdapter.Companion.createListener
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsLoadException.Companion.forLyrics
import dev.brahmkshatriya.echo.ui.player.PlayerColors.Companion.defaultPlayerColors
import dev.brahmkshatriya.echo.ui.player.PlayerViewModel
import dev.brahmkshatriya.echo.utils.ContextUtils.observe
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadAsCircle
import dev.brahmkshatriya.echo.utils.ui.AnimationUtils.setupTransition
import dev.brahmkshatriya.echo.utils.ui.AutoClearedValue.Companion.autoCleared
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import kotlin.math.ceil


class LyricsFragment : Fragment() {

    private var binding by autoCleared<FragmentPlayerLyricsBinding>()
    private val viewModel by activityViewModel<LyricsViewModel>()
    private val playerVM by activityViewModel<PlayerViewModel>()
    private val uiViewModel by activityViewModel<UiViewModel>()

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?,
    ): View {
        binding = FragmentPlayerLyricsBinding.inflate(inflater, container, false)
        return binding.root
    }

    private var currentLyricsPos = -1
    private var currentLyrics: Lyrics.Lyric? = null

    // [2026-12-26] The rows as shown, "♪" on top included. Not the adapter's currentList: that is still the last song's for a moment
    // after a change, and a paused song has no later progress to correct it.
    private val currentRows = MutableStateFlow(emptyList<Lyrics.Item>())

    // [2026-12-26] The phone's Lyrics tab is the one shown. PlayerMoreFragment hides the other tabs and keeps them.
    private val tabShown = MutableStateFlow(true)

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        tabShown.value = !hidden
    }

    // The controller's own position, worked out at each read (Media3 1.11.2 MediaUtils.getUpdatedCurrentPositionMs), so never a tick
    // old. Not playing, the progress shown: only that has the saved position after a cold start (PlayerViewModel.restoreSeedMs).
    private fun position() = playerVM.browser.value?.takeIf { playerVM.isPlaying.value }?.currentPosition
        ?: playerVM.progress.value.first

    /**
     * [2026-12-26] ONE TIMER, FOR THE NEXT LINE'S START, so a line lights up when it is sung. Lines used to change only when
     * PlayerUiListener.updateProgress ran, every 500 ms and at most 600 apart, so a line could be up to 600 ms late. That rate is
     * unchanged and still calls updateLyrics (it takes up following again after a scroll).
     * Runs only while playing with the lyrics open: see the observe that calls it, which cancels it and starts it again on a progress
     * update (every one, and so every seek and song change), pause or play, a new speed, new lyrics, and opening or closing.
     * A wait that ends early (a seek back to the position already shown emits nothing) finds no new line and waits again.
     */
    private suspend fun followLines(rows: List<Lyrics.Item>) {
        if (remote == null && currentLyrics !is Lyrics.Timed) return
        while (true) {
            val player = playerVM.browser.value ?: return
            val position = player.currentPosition
            val next = LyricAdapter.nextStart(rows, position) ?: return
            val speed = player.playbackParameters.speed
            delay(ceil((next - position) / speed.toDouble()).toLong().coerceAtLeast(10))
            updateLyrics(player.currentPosition)
        }
    }

    private val lyricAdapter by lazy {
        LyricAdapter(uiViewModel) { adapter, lyric ->
            if (adapter.itemCount <= 1) return@LyricAdapter
            currentLyricsPos = -1
            playerVM.seekTo(lyric.startTime)
            updateLyrics(lyric.startTime)
            remote?.stopBrowsing()
        }
    }

    // [2026-12-26] TV: this page in the player's panel. The remote's keys and the scrolling are TvLyricsRemote's, null on the phone.
    private var remote: TvLyricsRemote? = null

    /** The TV player, whose panel has the button for the lyrics source in its title row. */
    interface TvHost {
        val lyricsSource: MaterialButton?
    }

    /** Back on TV: false when no line was being browsed. */
    fun stopBrowsing() = remote?.stopBrowsing() == true

    private val lyricsErrorAdapter by lazy {
        FeedLoadingAdapter(createListener {
            viewModel.refresh()
        }) { LyricAdapter.Loading(it) }
    }

    private var shouldAutoScroll = true
    private var scroller: CenterSmoothScroller? = null
    val layoutManager by lazy {
        binding.lyricsRecyclerView.layoutManager as LinearLayoutManager
    }

    private fun updateLyrics(current: Long) {
        remote?.let {
            it.progress(current)
            return
        }
        if (currentLyrics !is Lyrics.Timed) return
        val currentTime = currentRows.value.getOrNull(currentLyricsPos)?.endTime ?: -1
        if (currentTime < current || current <= 0) {
            val currentIndex = LyricAdapter.rowAt(currentRows.value, current)
            lyricAdapter.updateCurrent(currentIndex)
            if (!shouldAutoScroll) return
            binding.appBarLayout.setExpanded(false)
            if (currentIndex < 0 || currentIndex >= lyricAdapter.itemCount) return
            if (currentIndex == 0) {
                layoutManager.scrollToPositionWithOffset(0, 0)
            } else {
                // [2026-12-26] Already on its way there: starting again at every progress update made it slow down twice.
                if (scroller?.run { isRunning && targetPosition == currentIndex } == true) return
                val smoothScroller = CenterSmoothScroller(requireContext())
                scroller = smoothScroller
                smoothScroller.targetPosition = currentIndex
                layoutManager.startSmoothScroll(smoothScroller)
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        setupTransition(view, false, axis = MaterialSharedAxis.Y)
        binding.lyricsRecyclerView.setPadding(0, 16.dpToPx(), 0, (resources.displayMetrics.heightPixels * 0.5f).toInt())
        binding.lyricsRecyclerView.clipToPadding = false
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, _ -> CONSUMED }
        observe(uiViewModel.moreSheetState) {
            // [2026-12-26] TV: on for as long as the panel is open, as the phone's open sheet.
            binding.root.keepScreenOn = remote != null || it == BottomSheetBehavior.STATE_EXPANDED
        }
        binding.searchBarText.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_lyrics -> ExtensionsListBottomSheet.newInstance(ExtensionType.LYRICS)
                    .show(parentFragmentManager, null)
            }
            true
        }
        val menu = binding.searchBarText.menu
        val extMenu = binding.searchBarText.findViewById<View>(R.id.menu_lyrics)
        extMenu.setOnLongClickListener {
            val ext = viewModel.currentSelectionFlow.value ?: return@setOnLongClickListener false
            val all = viewModel.extensionsFlow.value
            val index = all.indexOf(ext)
            val nextIndex = (index + 1) % all.size
            if (nextIndex == index) return@setOnLongClickListener false
            viewModel.selectExtension(nextIndex)
            true
        }
        val lyricsItemAdapter = LyricsItemAdapter { lyrics ->
            viewModel.onLyricsSelected(lyrics)
            binding.searchView.hide()
        }
        GridAdapter.configureGridLayout(
            binding.searchRecyclerView,
            lyricsItemAdapter.withLoaders(this, viewModel),
        )
        observe(viewModel.currentSelectionFlow) { current ->
            binding.searchBarText.hint = current?.name
            current?.metadata?.icon.loadAsCircle(extMenu, R.drawable.ic_extension_32dp) {
                menu.findItem(R.id.menu_lyrics).icon = it
            }
            val isSearchable = current?.isClient<LyricsSearchClient>() ?: false
            binding.searchBarText.setNavigationIcon(
                when (isSearchable) {
                    true -> R.drawable.ic_search_outline
                    false -> R.drawable.ic_queue_music
                }
            )
            binding.searchView.editText.isEnabled = isSearchable
            binding.searchView.hint = if (isSearchable)
                getString(R.string.search_x, current.name)
            else current?.name
        }

        binding.searchView.editText.setOnEditorActionListener { v, _, _ ->
            viewModel.queryFlow.value = v.text.toString().trim()
            true
        }

        observe(viewModel.queryFlow) {
            binding.searchView.editText.setText(it)
        }

        observe(viewModel.pagingFlow) {
            lyricsItemAdapter.submitData(it)
        }

        var job: Job? = null
        binding.lyricsRecyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0) return
                shouldAutoScroll = false
                job?.cancel()
                job = lifecycleScope.launch {
                    delay(3500)
                    shouldAutoScroll = true
                }
            }
        })

        observe(uiViewModel.playerColors) {
            lyricAdapter.updateColors()
            val colors = it ?: requireContext().defaultPlayerColors()
            // [2026-12-26] TV: the panel is the theme's background, not the cover's.
            binding.noLyrics.setTextColor(
                if (remote != null) requireContext().defaultPlayerColors().onBackground else colors.onBackground
            )
        }

        binding.lyricsRecyclerView.adapter = ConcatAdapter(lyricsErrorAdapter, lyricAdapter)
        binding.lyricsRecyclerView.itemAnimator = null
        if (requireContext().isTv()) setUpForTv()
        observe(viewModel.lyricsState) { state ->
            binding.noLyrics.isVisible = state == LyricsViewModel.State.Empty
            lyricsErrorAdapter.loadState = when (state) {
                LyricsViewModel.State.Initial -> LoadState.Loading
                LyricsViewModel.State.Empty -> NotLoading(true)
                LyricsViewModel.State.Loading -> LoadState.Loading
                is LyricsViewModel.State.Loaded -> state.result.fold({
                    NotLoading(true)
                }, {
                    Error(it).forLyrics(requireContext(), lyricsErrorAdapter)
                })

            }
            val lyricsItem = (state as? LyricsViewModel.State.Loaded)?.result?.getOrNull()
            // binding.lyricsItem.bind(lyricsItem)
            currentLyricsPos = -1
            currentLyrics = lyricsItem?.lyrics
            val list = when (val lyrics = currentLyrics) {
                is Lyrics.Simple -> listOf(Lyrics.Item(lyrics.text, 0, 0))
                is Lyrics.Timed -> {
                    val first = lyrics.list.firstOrNull()
                    if (first != null && first.startTime > 2000) {
                        listOf(Lyrics.Item("♪", 0, first.startTime)) + lyrics.list
                    } else lyrics.list
                }

                is Lyrics.WordByWord -> lyrics.list.flatten()
                null -> emptyList()
            }
            currentRows.value = list
            val remote = remote
            if (remote == null) lyricAdapter.submitList(list)
            else {
                // Lines without times come as one text, or all at 0.
                val timed = currentLyrics !is Lyrics.Simple && list.size > 1 && list.any { it.startTime > 0 }
                val failed = (state as? LyricsViewModel.State.Loaded)?.result?.isFailure == true
                remote.show(timed, state == LyricsViewModel.State.Empty, failed)
                lyricAdapter.submitList(list) { this.remote?.shown(position()) }
            }
        }

        observe(playerVM.progress) { updateLyrics(position()) }

        // observe cancels the last run on every new value, and in the background; so there is never a second timer.
        tabShown.value = !isHidden
        val open = combine(uiViewModel.moreSheetState, tabShown) { sheet, shown ->
            // On TV this page exists only while its panel is open.
            remote != null || (shown && sheet != BottomSheetBehavior.STATE_COLLAPSED && sheet != BottomSheetBehavior.STATE_HIDDEN)
        }
        observe(
            combine(playerVM.progress, playerVM.isPlaying, playerVM.playbackSpeed, currentRows, open) { _, playing, _, rows, isOpen ->
                rows.takeIf { playing && isOpen }
            }
        ) { rows -> rows?.let { followLines(it) } }
    }

    /**
     * [2026-12-26] TV: no search bar and no search page (left out by the user's decision). The source picker behind the bar's icon is the
     * same sheet, opened from the panel's title row. The fades are shorter, so the first and last lines are not dimmed.
     */
    private fun setUpForTv() {
        val source = (parentFragment as? TvHost)?.lyricsSource ?: return
        binding.searchBarText.isVisible = false
        binding.appBarLayout.isVisible = false
        binding.searchView.isVisible = false
        (binding.lyricsRecyclerView.parent as FadingEdgeLayout).setFadeSizes(32.dpToPx(), 0, 64.dpToPx(), 0)
        remote = TvLyricsRemote(binding.lyricsRecyclerView, lyricAdapter, source)
        source.setOnClickListener {
            ExtensionsListBottomSheet.newInstance(ExtensionType.LYRICS).show(parentFragmentManager, null)
        }
        val tint = source.iconTint
        observe(viewModel.currentSelectionFlow) { current ->
            source.text = current?.name ?: getString(R.string.extensions)
            source.setIconResource(R.drawable.ic_extension_32dp)
            source.iconTint = tint
            current?.metadata?.icon.loadAsCircle(source) {
                if (it == null) return@loadAsCircle
                source.icon = it
                source.iconTint = null
            }
        }
    }

    override fun onDestroyView() {
        remote?.release()
        remote = null
        super.onDestroyView()
    }

    /*
    fun ItemLyricsItemBinding.bind(lyrics: Lyrics?) = root.run {
        if (lyrics == null) {
            isVisible = false
            return
        }
        isVisible = true
        setTitle(lyrics.title)
        setSubtitle(lyrics.subtitle)
        setBackgroundResource(R.color.amoled_bg)
    }
    */

    private fun Int.dpToPx() = (this * resources.displayMetrics.density).toInt()

    class CenterSmoothScroller(context: Context) : LinearSmoothScroller(context) {
        override fun calculateDtToFit(
            viewStart: Int, viewEnd: Int, boxStart: Int, boxEnd: Int, snapPreference: Int,
        ): Int {
            val targetOffset = (boxEnd * 0.30f).toInt()
            return targetOffset - viewStart
        }

        override fun getVerticalSnapPreference() = SNAP_TO_START

        // [2026-12-26] Was 650. The line is lit at once (followLines) and the scroll catches up.
        override fun calculateTimeForDeceleration(dx: Int) = 300
    }

}