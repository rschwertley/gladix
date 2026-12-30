package dev.brahmkshatriya.echo.ui.main

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import androidx.activity.OnBackPressedCallback
import androidx.core.view.doOnLayout
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.addTextChangedListener
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.brahmkshatriya.echo.common.MusicExtension
import dev.brahmkshatriya.echo.common.clients.PlaylistEditClient
import dev.brahmkshatriya.echo.databinding.ItemLibraryHeaderBinding
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.isClient
import dev.brahmkshatriya.echo.ui.extensions.login.LoginUserListViewModel
import dev.brahmkshatriya.echo.ui.feed.FeedAdapter
import dev.brahmkshatriya.echo.ui.feed.FeedData
import dev.brahmkshatriya.echo.ui.feed.TabsAdapter
import dev.brahmkshatriya.echo.utils.ContextUtils.observe
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isLandscape
import org.koin.androidx.viewmodel.ext.android.activityViewModel

/**
 * [2026-12-30] The phone and tablet Library's header (item_library_header), pinned above the list. The icons are HeaderAdapter's own code,
 * the tabs the feed's own TabsAdapter in a one-row list, and the search and + are ButtonsAdapter's, which leaves both out here
 * (FeedAdapter.withLoading's pinnedHeader). TV keeps all of them as rows of its list.
 * It keeps showing what it last knew while a tab loads, so + and search do not blink on a tab switch.
 */
class LibraryHeader(
    private val fragment: Fragment,
    private val binding: ItemLibraryHeaderBinding,
    private val feedData: FeedData,
    private val list: RecyclerView,
    onCreatePlaylist: () -> Unit,
) : FeedAdapter.PinnedHeader {

    private val viewModel by fragment.activityViewModel<LoginUserListViewModel>()
    private val context = binding.root.context
    private val oneRow = context.isLandscape()

    private var extension: MusicExtension? = null
    private var canCreatePlaylist = false

    // The page on screen; null until it is known, and when it failed to load.
    private var page: FeedData.Buttons? = null

    // Back closes the search first. Only while Library itself is on screen: a page opened from it only hides it.
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeSearch()
    }

    // As ButtonsAdapter's search: typing filters after a pause. searchQuery is written only when it is applied, so it is always what the
    // list was last filtered by, and an unchanged text neither reloads the list nor moves it.
    private var settingText = false
    private var pending = false
    private val applyTyped = Runnable { applyQuery(binding.searchText.text?.toString()) }

    init {
        HeaderAdapter.setIconClicks(fragment, binding.extensionsCont, binding.accountsCont)
        binding.tabs.layoutManager = LinearLayoutManager(context)
        binding.tabs.itemAnimator = null
        if (oneRow) moveTabsIntoTitle()

        binding.createPlaylistButton.setOnClickListener { onCreatePlaylist() }
        binding.searchButton.setOnClickListener { openSearch() }
        binding.searchLayout.setStartIconOnClickListener { closeSearch() }
        binding.clearButton.setOnClickListener {
            setText(null)
            applyQuery(null)
        }
        binding.searchText.addTextChangedListener { text ->
            binding.clearButton.isEnabled = !text.isNullOrBlank()
            if (settingText) return@addTextChangedListener
            binding.searchText.removeCallbacks(applyTyped)
            pending = true
            binding.searchText.postDelayed(applyTyped, SEARCH_DELAY_MS)
        }
        binding.searchText.setOnEditorActionListener { view, _, _ ->
            applyQuery(view.text?.toString())
            hideKeyboard()
            true
        }
        binding.clearButton.isEnabled = false
        // A pause still pending when the view goes (a rotation) is applied, not dropped.
        binding.root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                if (pending) applyTyped.run()
            }
        })
        fragment.requireActivity().onBackPressedDispatcher.addCallback(fragment.viewLifecycleOwner, back)

        fragment.observe(viewModel.extensionLoader.current) {
            // Another extension: nothing is known about its page yet.
            if (it?.id != extension?.id) page = null
            viewModel.currentExtension.value = it
            extension = it
            binding.extensionName.text = it?.name
            binding.extensionName.isVisible = it != null
            bindIcons()
            canCreatePlaylist = it?.isClient<PlaylistEditClient>() == true
            render()
        }
        fragment.observe(viewModel.allUsersWithClient) { bindIcons() }
        fragment.observe(feedData.tabsFlow) {
            binding.tabs.isVisible = it.isNotEmpty()
            binding.titleBlock.isInvisible = oneRow && it.isNotEmpty()
        }
        fragment.observe(feedData.buttonsFlow) {
            page = it ?: return@observe
            render()
        }
        // Neither the saved nor the live page loaded (not signed in): the last page's buttons no longer describe anything.
        fragment.observe(feedData.dataFlow) { (cached, loaded) ->
            if (loaded == null || loaded.getOrNull() != null || cached?.getOrNull() != null) return@observe
            page = null
            render()
        }
        // To the top for another tab or extension. The page the list was last on is kept in FeedData, which outlives this view, so a
        // rotation, coming back, or a reload of the same tab leaves the list where it is. The rows on screen are still the old tab's
        // here: the new ones then come in at the top.
        fragment.observe(feedData.shownPageFlow) { shown ->
            val last = feedData.listShownFor
            if (shown == null || shown == last) return@observe
            feedData.listShownFor = shown
            if (last != null) toTop()
        }
    }

    override fun attach(tabs: TabsAdapter<FeedData.FeedTab>, onMicClick: () -> Unit) {
        binding.tabs.adapter = tabs
        binding.micButton.setOnClickListener { onMicClick() }
        fragment.observe(feedData.selectedTabIndexFlow) { index ->
            // After the row is laid out: it may only just have appeared.
            binding.tabs.post {
                binding.tabs.doOnLayout { tabs.parent?.let { slideIntoView(it, index) } }
            }
        }
    }

    override fun onVoiceResult(text: String) {
        feedData.searchToggled = true
        applyQuery(text)
        render()
    }

    fun onHiddenChanged() = updateBack()

    private fun bindIcons() = HeaderAdapter.bindIcons(
        fragment, viewModel, extension, viewModel.allUsersWithClient.value,
        binding.extensionsCont, binding.extensions, binding.accountsCont, binding.accounts,
    )

    private fun moveTabsIntoTitle() = binding.tabs.run {
        (parent as ViewGroup).removeView(this)
        updatePadding(left = 0, right = 0)
        binding.titleSlot.addView(
            this, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL
            )
        )
    }

    private fun render() {
        val page = page
        val showSearch = page?.buttons?.showSearch == true
        val open = showSearch && feedData.searchToggled
        binding.searchButton.isVisible = showSearch
        // Its place is kept on the other tabs, so search and the title do not move. None at all when it can never show.
        binding.createPlaylistButton.visibility = when {
            !canCreatePlaylist -> View.GONE
            page == null || page.playlistsTab == false -> View.INVISIBLE
            else -> View.VISIBLE
        }
        if (!open) {
            binding.searchText.removeCallbacks(applyTyped)
            pending = false
            if (binding.searchText.hasFocus()) hideKeyboard()
        }
        if (!pending) setText(feedData.searchQuery)
        binding.searchRow.isVisible = open
        binding.titleRow.isInvisible = open
        updateBack()
    }

    private fun updateBack() {
        back.isEnabled = binding.searchRow.isVisible && !fragment.isHidden
    }

    private fun setText(text: String?) {
        if (binding.searchText.text?.toString().orEmpty() == text.orEmpty()) return
        settingText = true
        binding.searchText.setText(text)
        settingText = false
        binding.searchText.setSelection(binding.searchText.length())
    }

    private fun applyQuery(text: String?) {
        binding.searchText.removeCallbacks(applyTyped)
        pending = false
        val query = text?.takeIf { it.isNotBlank() }
        if (query == feedData.searchQuery) return
        feedData.searchQuery = query
        toTop()
        feedData.onSearchClicked()
    }

    private fun openSearch() {
        feedData.searchToggled = true
        render()
        binding.searchText.requestFocus()
        binding.searchText.post { keyboard?.showSoftInput(binding.searchText, 0) }
    }

    private fun closeSearch() {
        feedData.searchToggled = false
        applyQuery(null)
        render()
    }

    private val keyboard get() = context.getSystemService(InputMethodManager::class.java)

    private fun hideKeyboard() {
        keyboard?.hideSoftInputFromWindow(binding.searchText.windowToken, 0)
        binding.searchText.clearFocus()
    }

    private fun toTop() {
        list.stopScroll()
        list.scrollToPosition(0)
    }

    // A tab chosen elsewhere ("Playing from Library") may be off the row's edge. 24dp: the row's own side padding.
    private fun slideIntoView(group: ViewGroup, index: Int) {
        val tab = group.getChildAt(index) ?: return
        val row = group.parent as? HorizontalScrollView ?: return
        val edge = 24.dpToPx(context)
        val left = group.left + tab.left - edge
        val right = group.left + tab.right + edge
        when {
            left < row.scrollX -> row.smoothScrollTo(left, 0)
            right > row.scrollX + row.width -> row.smoothScrollTo(right - row.width, 0)
        }
    }

    private companion object {
        // ButtonsAdapter's pause.
        const val SEARCH_DELAY_MS = 300L
    }
}
