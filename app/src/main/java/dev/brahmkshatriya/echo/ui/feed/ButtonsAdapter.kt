package dev.brahmkshatriya.echo.ui.feed

import android.graphics.drawable.InsetDrawable
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.widget.addTextChangedListener
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.databinding.ItemFeedButtonsBinding
import dev.brahmkshatriya.echo.ui.common.GridAdapter
import dev.brahmkshatriya.echo.utils.ui.AnimationUtils.animateVisibility
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimRecyclerAdapter
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimViewHolder

// [2026-11-25] The pause after the last keystroke before the page search filters (ButtonsAdapter.ViewHolder's text listener).
private const val SEARCH_DELAY_MS = 300L

class ButtonsAdapter(
    private val viewModel: FeedData,
    private val listener: FeedClickListener,
    private val getAllLoaded: () -> List<Track>,
    private val isComplete: () -> Boolean,
    private val onCreatePlaylistClick: (() -> Unit)? = null,
    private val onEditPlaylistClick: (() -> Unit)? = null,
    private val focusTabs: () -> Unit = {},
    // [2026-12-30] The phone Library: its tabs are in a header above the list (LibraryHeader), so this row keeps one height across tabs.
    private val pinnedTabs: Boolean = false,
    private val onMicClick: () -> Unit,
) : ScrollAnimRecyclerAdapter<ButtonsAdapter.ViewHolder>(), GridAdapter {
    override fun getItemCount() = 1
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        ViewHolder(parent, viewModel, listener, getAllLoaded, isComplete, onCreatePlaylistClick, onEditPlaylistClick, focusTabs, pinnedTabs, onMicClick)

    var buttons: FeedData.Buttons? = null
        set(value) {
            val old = field
            field = value
            // [2026-12-28] The same row with another song list behind it (an update in place, FeedData.State.isUpdate): no animation.
            val sameRow = old != null && value != null &&
                old == value.copy(buttons = value.buttons.copy(customTrackList = old.buttons.customTrackList))
            if (sameRow) notifyItemChanged(0, SONGS_ONLY) else notifyItemChanged(0)
        }

    // See FeedAdapter.withLoading's editPlaylistVisible.
    var showEditPlaylist = true
        set(value) {
            if (field == value) return
            field = value
            notifyItemChanged(0)
        }

    // See FeedAdapter.withLoading's canCreatePlaylist.
    var canCreatePlaylist = true
        set(value) {
            if (field == value) return
            field = value
            notifyItemChanged(0)
        }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        super.onBindViewHolder(holder, position)
        holder.bind(buttons, showEditPlaylist, canCreatePlaylist)
    }

    // [2026-12-04] Re-measures only the gap under the row (see FeedAdapter.withLoading's buttons-row gap note): the
    // payload marks the row's decoration offsets dirty and the bind below skips everything, scroll-in animation included.
    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it === DECOR_ONLY }) return
        if (payloads.isNotEmpty() && payloads.all { it === DECOR_ONLY || it === SONGS_ONLY })
            return holder.bind(buttons, showEditPlaylist, canCreatePlaylist)
        super.onBindViewHolder(holder, position, payloads)
    }

    fun refreshDecor() = notifyItemChanged(0, DECOR_ONLY)

    companion object {
        private val DECOR_ONLY = Any()
        private val SONGS_ONLY = Any()
    }

    override fun onViewDetachedFromWindow(holder: ViewHolder) {
        holder.onViewDetached()
    }

    override val adapter = this
    override fun getSpanSize(position: Int, width: Int, count: Int) = count

    class ViewHolder(
        parent: ViewGroup,
        private val viewModel: FeedData,
        private val listener: FeedClickListener,
        private val getAllLoaded: () -> List<Track>,
        private val isComplete: () -> Boolean,
        private val onCreatePlaylistClick: (() -> Unit)? = null,
        private val onEditPlaylistClick: (() -> Unit)? = null,
        private val focusTabs: () -> Unit,
        private val pinnedTabs: Boolean,
        private val onMicClick: () -> Unit,
        private val binding: ItemFeedButtonsBinding = ItemFeedButtonsBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
    ) : ScrollAnimViewHolder(binding.root) {

        private var feed: FeedData.Buttons? = null
        private var wasShowingButtons = false

        // [2026-11-25] The as-you-type search (see the text listener in init): applySearch runs after SEARCH_DELAY_MS of no
        // typing; settingText marks bind's own setText, which must not schedule one.
        private var searchPending = false
        private val applySearch = Runnable { searchPending = false; viewModel.onSearchClicked() }
        private var settingText = false

        // [2026-12-30] True while the first bind sets the search button, which is inflated checked. Under a pinned header that must not
        // count as closing the search: it reloads the list, which lost its place on rotation. FeedData.start starts the feed there.
        private var settingToggle = pinnedTabs

        init {
            binding.micButton.setOnClickListener { onMicClick() }
            binding.createPlaylistButton.setOnClickListener { onCreatePlaylistClick?.invoke() }
            binding.editPlaylistButton.setOnClickListener { onEditPlaylistClick?.invoke() }
            binding.searchToggleButton.addOnCheckedChangeListener { _, isChecked ->
                if (settingToggle) return@addOnCheckedChangeListener
                viewModel.searchToggled = isChecked
                if (!isChecked) {
                    binding.searchLayout.clearFocus()
                    viewModel.searchQuery = null
                    viewModel.onSearchClicked()
                }
                binding.searchBarContainer.animateVisibility(isChecked)
            }
            // [2026-11-25] FILTER AS YOU TYPE, after a 300 ms pause, on every page with this bar (History's search filters
            // on each keystroke too). Until now typing only stored searchQuery and the feed re-filtered on Enter, voice,
            // the clear button or closing the toggle - checked on the phone (OpenGonic, Library -> Albums): typing alone
            // changed nothing. Cheap after the first search: getFeedSourceData's loadTill re-reads the same PagedData
            // instance (loadedDataFlow holds one per tab load), and Single, Continuous and Suspend all keep what they
            // loaded (PagedData's own caches), so a pause re-filters in memory instead of re-fetching up to
            // MAX_SORT_SEARCH_ITEMS. Text set by bind (a rebind, voice) does not schedule: that path applies it itself.
            binding.searchBarText.addTextChangedListener { text ->
                viewModel.searchQuery = text?.toString()?.takeIf { it.isNotBlank() }
                binding.searchClose.isEnabled = !text.isNullOrBlank()
                binding.searchBarText.removeCallbacks(applySearch)
                searchPending = !settingText
                if (searchPending) binding.searchBarText.postDelayed(applySearch, SEARCH_DELAY_MS)
            }
            binding.searchClose.setOnClickListener {
                binding.searchBarText.setText("")
                binding.searchBarText.removeCallbacks(applySearch)
                searchPending = false
                viewModel.searchQuery = null
                viewModel.onSearchClicked()
            }
            // [2026-11-25] Enter applies at once (the pending pause is dropped) and closes the keyboard.
            binding.searchBarText.setOnEditorActionListener { v, _, _ ->
                v.removeCallbacks(applySearch)
                searchPending = false
                viewModel.onSearchClicked()
                v.context.getSystemService(InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(v.windowToken, 0)
                true
            }
            binding.sortToggleButton.setOnClickListener {
                listener.onSortClicked(it, feed?.feedId)
            }
            // ⚠️ THE SAME LIST A TAP QUEUES, IN SCREEN ORDER (GitHub #4 follow-up, 2026-10-29).
            // listener.declaredTracks is customTrackList passed through FeedAdapter.inDisplayOrder, so a
            // sort, "Reversed" or a search is honoured here as well; it is the RETAINED list, which only
            // differs from feed?.buttons during a reload (see FeedAdapter's retainedButtons note).
            // An album or playlist page (feed.item != null) used to ALWAYS hand the item to vm.play,
            // which reloads in the source's order - so with a sort applied it now queues the rows as
            // shown, still with the item as the queue's context. Unsorted pages keep the item path.
            // ⚠⚠ [2026-11-02] AN UNSORTED PAGE NOW QUEUES ITS ROWS TOO, ONCE THEY ARE THE WHOLE LIST (isComplete:
            // the last page loaded, no next one). It handed the item to vm.play instead, which re-fetched the list
            // in the service - on Deezer a second getSongs plus, until this build, the full dead-song check before
            // the first song (a ~1,500-song playlist waited ~10 s or more). The item path stays for a partial window
            // (rows still paging in), where it loads the rest. Same context: feed?.item goes to vm.setQueue as the
            // queue's context exactly as it went to vm.play (Playing from, History's Go to, isOrderedCollection).
            // Shuffle goes through the 1151 fresh-list path (setQueue shuffleList -> ShufflePlayer.setMediaItems),
            // as Library and sorted pages already did. Rows carry no TRACK_TOKEN when painted from the store; the
            // first song's DeezerTrackClient.loadTrack re-fetches one (hasUsableToken), one extra lookup.
            binding.playButton.setOnClickListener {
                val list = if (rowsAreTheList()) listener.declaredTracks() ?: getAllLoaded() else null
                listener.onPlayClicked(it, feed?.extensionId, feed?.item, list, false)
            }
            binding.shuffleButton.setOnClickListener {
                val feed = feed
                val list = if (rowsAreTheList()) listener.declaredTracks() ?: getAllLoaded() else null
                listener.onPlayClicked(it, feed?.extensionId, feed?.item, list, true)
            }
            // TV only (phone: isTv() == false → no-op, layout unchanged).
            // [CORRECTED 2026-11-02] These eight buttons no longer get a tv_focus_pill foreground: all are Expressive
            // buttons whose shape changes with state (pressed, and checked for the search toggle), which the fixed
            // pill did not follow. TvFocusRing now draws their focus as each button's own stroke.
            // [CORRECTED 2026-11-02, later] The search toggle no longer changes shape when checked on TV: it uses
            // ToggleIconButton, a full pill in every state on TV, like the Library tabs. The others still go CornerSmall
            // while OK is held.
            // [CORRECTED 2026-11-04] Two more claims here were wrong or are gone. "All are Expressive buttons whose shape
            // changes" was never true of Shuffle: its replaced background makes getShapeAppearance throw, so it always
            // took TvFocusRing's overlay. And the rest now take that overlay too, as a two-tone ring, with no corner
            // change while OK is held (FilledButton and the icon button styles in values-television).
            if (binding.root.context.isTv()) {
                // Shuffle: the cookie's points reach ~2dp from the view's edge, inside the ring's 6dp, so it is inset to
                // sit clear of the circular ring. Its tint carries over (AppCompat re-applies it to a new background).
                // Padding restored because an InsetDrawable's insets otherwise replace the view's padding (View.setBackground).
                binding.shuffleButton.run {
                    val start = paddingStart
                    val top = paddingTop
                    val end = paddingEnd
                    val bottom = paddingBottom
                    background = InsetDrawable(background, 4.dpToPx(context))
                    setPaddingRelative(start, top, end, bottom)
                }
                // playButton is the only text button here — bump its 10-foot text size.
                binding.playButton.setTextSize(
                    TypedValue.COMPLEX_UNIT_PX, binding.root.resources.getDimension(R.dimen.tv_text_second)
                )
            }
        }

        // Sorted or item-less pages as before (1155), plus an unsorted page whose rows are the whole, non-empty list.
        // An empty one keeps the item path and its "list is empty" message.
        private fun rowsAreTheList() = feed?.item == null ||
            viewModel.displayOrder != FeedData.DisplayOrder.Source ||
            // [2026-12-26] A radio page plays its rows even with more pages to come: the item path asks the extension again and would
            // start without the seed song (StationSongs.withSeedFirst). What follows the rows is the radio's own top-up. No
            // difference for Deezer, OpenGonic, Offline or R9, whose stations are one page.
            ((isComplete() || feed?.item is Radio) && getAllLoaded().isNotEmpty())

        fun bind(feed: FeedData.Buttons?, showEditPlaylist: Boolean, canCreatePlaylist: Boolean) {
            // [2026-11-11] On a tracks-on-tap row's page, Play and Shuffle always show (FeedClickListener.forcesPlayAndShuffle):
            // they load the row's whole list, songs in subfolders included, so they work even where the extension hid them.
            // Only once the feed is known (feed != null): during a reload the row stays as the rule below has it.
            // Display only: FeedAdapter.isPlayButtonShown, which decides what a song tap queues, still reads the extension.
            val declared = feed?.buttons ?: Feed.Buttons.EMPTY
            val buttons = if (feed != null && listener.forcesPlayAndShuffle) declared.copy(showPlayAndShuffle = true) else declared
            this.feed = feed
            // [2026-12-30] The + is on the Playlists tab only, or on every tab when that one cannot be told (PlaylistsTab). From the same
            // emission as the row's other buttons, so they change together. On the Playlists tab it also shows the row by itself.
            val showCreate = onCreatePlaylistClick != null && canCreatePlaylist && feed?.playlistsTab != false
            val showButtons = buttons.run { showPlayAndShuffle || showSort || showSearch } ||
                (showCreate && feed?.playlistsTab == true)
            // On TV the focus goes to the tab before the + does (a reload hides the whole row), or it would land anywhere.
            if ((!showButtons || !showCreate) && binding.createPlaylistButton.run { hasFocus() && context.isTv() }) focusTabs()
            binding.searchToggleButton.isChecked = viewModel.searchToggled
            settingToggle = false
            // [2026-11-25] Set only when it differs, cursor at the end. The search now survives tab switches (FeedData's
            // dataFlow), so this rebinds mid-typing; an unconditional setText put the cursor back at the start.
            if (binding.searchBarText.text?.toString().orEmpty() != viewModel.searchQuery.orEmpty()) {
                settingText = true
                binding.searchBarText.setText(viewModel.searchQuery)
                settingText = false
                binding.searchBarText.setSelection(binding.searchBarText.length())
            }
            // [2026-12-30] Under the phone Library's pinned header the chips keep their place during a reload, as the buttons below do.
            if (feed == null && pinnedTabs) {
                if (binding.chipGroup.isVisible) binding.chipGroup.isInvisible = true
            } else binding.chipGroup.configure(feed?.sortState, feed?.appliedLabel, feed?.showReversed ?: true)
            // A null feed is a reload or tab switch in progress (FeedData's dataFlow emits null first). The row keeps
            // its height then, INVISIBLE rather than GONE (2026-11-02, Library tab-switch flash; Jun 13 precedent:
            // initialButtons). Invisible also means not tappable: with a null feed, Play would queue the PREVIOUS
            // tab's rows (getAllLoaded) and Sort would open with no feed id. Only a row that was showing keeps its
            // height, so a feed without buttons still starts and stays GONE.
            binding.buttonGroup.visibility = when {
                showButtons -> View.VISIBLE
                feed == null && wasShowingButtons -> View.INVISIBLE
                else -> View.GONE
            }
            if (feed != null) wasShowingButtons = showButtons
            // [2026-11-25] The open search bar follows the tab's search button. It sits OUTSIDE buttonGroup, and its visibility
            // was only ever changed by the toggle's listener; now that the search survives a tab switch, a tab without
            // search (whose query FeedData.getFeedSourceData ignores) would otherwise keep showing the bar with no toggle.
            // Only once the feed is known: during a switch (feed == null) it stays as it was, like buttonGroup above.
            if (feed != null) binding.searchBarContainer.isVisible = buttons.showSearch && viewModel.searchToggled
            if (!showButtons) return
            // [2026-12-30] Under the phone Library's pinned header Play keeps its height on a tab without it: it is 3dp taller than Sort, so
            // the list moved by that much between Tracks and the others.
            binding.playButton.visibility = when {
                buttons.showPlayAndShuffle -> View.VISIBLE
                pinnedTabs -> View.INVISIBLE
                else -> View.GONE
            }
            binding.shuffleButton.isVisible = buttons.showPlayAndShuffle
            binding.searchToggleButton.isVisible = buttons.showSearch
            binding.sortToggleButton.isVisible = buttons.showSort
            binding.createPlaylistButton.isVisible = showCreate
            binding.editPlaylistButton.isVisible = onEditPlaylistClick != null && showEditPlaylist
        }

        fun onViewDetached() {
            binding.searchLayout.clearFocus()
            // [2026-11-25] A pause still pending when the row leaves the screen is applied now, not dropped.
            binding.searchBarText.removeCallbacks(applySearch)
            if (searchPending) applySearch.run()
        }

        // [2026-11-18] applied: the field actually used on a folder page (FeedData.appliedSortFlow), shown instead of the saved one.
        // [2026-11-26] Now the label (FeedData.Buttons.appliedLabel), which also carries Date's "Release date" on an album list.
        // [2026-11-27] showReversed: FeedData.Buttons.showReversed (false only on a self-sorting tab that cannot reverse).
        private fun ChipGroup.configure(state: FeedSort.State?, appliedLabel: Int?, showReversed: Boolean) {
            removeAllViews()
            var visible = false
            if (state?.feedSort != null) {
                visible = true
                val chip = Chip(context)
                chip.text = context.getString(appliedLabel ?: state.feedSort.title)
                chip.isCheckable = true
                chip.isChecked = true
                addView(chip)
                chip.setOnClickListener {
                    // ⚠️ persistSortState() IS LOAD-BEARING HERE, NOT TIDINESS. This clear used to persist
                    // only as a SIDE EFFECT of the feed re-rendering afterwards (the removed write in
                    // FeedData.getFeedSourceData). With that gone, omitting this call would clear the sort
                    // on screen and leave it on disk — it would come back on the next feed load, which is
                    // exactly the failure the 2026-09-06 change exists to remove. `state.copy` keeps
                    // save = true, so this writes a cleared state rather than deleting the entry.
                    viewModel.feedSortState.value = state.copy(feedSort = null)
                    viewModel.persistSortState()
                }
            }
            if (state?.reversed == true && showReversed) {
                visible = true
                val chip = Chip(context)
                chip.text = context.getString(R.string.reversed)
                chip.isCheckable = true
                chip.isChecked = true
                addView(chip)
                chip.setOnClickListener {
                    // Same as the sort chip above — see that comment. Without this call the "reversed"
                    // clear survives only until the next feed load.
                    viewModel.feedSortState.value = state.copy(reversed = false)
                    viewModel.persistSortState()
                }
            }
            isVisible = visible
        }
    }
}