package dev.brahmkshatriya.echo.ui.main

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import androidx.core.view.doOnLayout
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.brahmkshatriya.echo.common.MusicExtension
import dev.brahmkshatriya.echo.databinding.ItemLibraryHeaderBinding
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
 * the tabs the feed's own TabsAdapter in a one-row list (FeedAdapter.withLoading's pinnedHeader). TV keeps all of them as rows of its list.
 * [CORRECTED 2026-12-30, later] It also had its own search and + (1220). They act on the tab under it, so they are back in the list's
 * buttons row (ButtonsAdapter), as in 1219, and scroll away with it.
 */
class LibraryHeader(
    private val fragment: Fragment,
    private val binding: ItemLibraryHeaderBinding,
    private val feedData: FeedData,
    private val list: RecyclerView,
) : FeedAdapter.PinnedHeader {

    private val viewModel by fragment.activityViewModel<LoginUserListViewModel>()
    private val context = binding.root.context
    private val oneRow = context.isLandscape()

    private var extension: MusicExtension? = null

    // Another tab was chosen and its rows are not in yet: the list goes to the top when they are, so the old rows never move.
    private var topPending = false

    init {
        HeaderAdapter.setIconClicks(fragment, binding.extensionsCont, binding.accountsCont)
        binding.tabs.layoutManager = LinearLayoutManager(context)
        binding.tabs.itemAnimator = null
        if (oneRow) moveTabsIntoTitle()

        fragment.observe(viewModel.extensionLoader.current) {
            viewModel.currentExtension.value = it
            extension = it
            binding.extensionName.text = it?.name
            binding.extensionName.isVisible = it != null
            bindIcons()
        }
        fragment.observe(viewModel.allUsersWithClient) { bindIcons() }
        fragment.observe(feedData.tabsFlow) {
            binding.tabs.isVisible = it.isNotEmpty()
            binding.titleBlock.isInvisible = oneRow && it.isNotEmpty()
        }
        // To the top for another tab or extension. The page the list was last on is kept in FeedData, which outlives this view, so a
        // rotation, coming back, or a reload of the same tab leaves the list where it is. The rows on screen are still the old tab's
        // here: the new ones then come in at the top.
        // [CORRECTED 2026-12-30, later] Another tab's jump now waits for its rows ([topPending]). Jumping here moved the old tab's rows
        // to their own top first, seen on a scrolled list in a 1220 screen recording. Another extension still jumps here.
        fragment.observe(feedData.shownPageFlow) { shown ->
            val last = feedData.listShownFor
            if (shown == null || shown == last) return@observe
            feedData.listShownFor = shown
            when {
                last == null -> return@observe
                last.first == shown.first -> topPending = true
                else -> toTop()
            }
        }
        // Touching the list ends the wait, or a later page of it would pull it back up.
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) topPending = false
            }
        })
    }

    override fun attach(tabs: TabsAdapter<FeedData.FeedTab>) {
        binding.tabs.adapter = tabs
        fragment.observe(feedData.selectedTabIndexFlow) { index ->
            // After the row is laid out: it may only just have appeared.
            binding.tabs.post {
                binding.tabs.doOnLayout { tabs.parent?.let { slideIntoView(it, index) } }
            }
        }
    }

    override fun onListShown() {
        if (!topPending) return
        topPending = false
        toTop()
    }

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
}
