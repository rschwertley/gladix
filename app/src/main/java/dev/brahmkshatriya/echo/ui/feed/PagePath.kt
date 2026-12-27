package dev.brahmkshatriya.echo.ui.feed

import android.os.Bundle
import android.view.View
import androidx.appcompat.widget.Toolbar
import androidx.core.view.allViews
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.databinding.DialogMediaMoreBinding
import dev.brahmkshatriya.echo.ui.common.GridAdapter.Companion.configureGridLayout
import dev.brahmkshatriya.echo.ui.common.UiViewModel
import dev.brahmkshatriya.echo.ui.main.MainFragment
import dev.brahmkshatriya.echo.ui.media.MediaFragment
import dev.brahmkshatriya.echo.ui.media.more.MoreButton
import dev.brahmkshatriya.echo.ui.media.more.MoreButton.Companion.button
import dev.brahmkshatriya.echo.ui.media.more.MoreButtonAdapter
import dev.brahmkshatriya.echo.utils.ContextUtils.observe
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx

/**
 * [2026-12-27] WHERE A CATEGORY, SEE ALL OR FOLDER PAGE IS, READ FROM THE PAGES REALLY BEHIND IT. Nothing is recorded when a page opens
 * and no parent is worked out from the data: FragmentUtils.openFragment hides the page under a new one and adds the new one, with one
 * back stack entry each, so the pages of this container before this one, in the order they were added, ARE what Back goes
 * through. Android saves and restores that list itself, so it is right after a rotation and after the app was closed by the system, and
 * a page opened from a link, the player or History shows only what was on screen when it opened.
 *
 * The first is the screen with the tabs (MainFragment), or the search screen when songs are being added to a playlist
 * (EditPlaylistSearchFragment holds its own stack).
 */
fun Fragment.pagesBehind(): List<Fragment> =
    parentFragmentManager.fragments.filter { it.id == id }.takeWhile { it !== this }

/** A page's name as its own header shows it, or null while it has none (a link that carries no name, until the page loads). */
fun Fragment.pageName(): String? = when (this) {
    is FeedFragment -> pageTitle
    is MediaFragment -> (viewModel.itemResultFlow.value?.getOrNull()?.item ?: item).title
    // Settings, Downloads and the others: whatever their toolbar says.
    else -> view?.allViews?.filterIsInstance<Toolbar>()?.firstNotNullOfOrNull { toolbar ->
        toolbar.title?.toString()?.takeIf { it.isNotBlank() }
    }
}?.trim()?.takeIf { it.isNotEmpty() }

/**
 * Goes back to the page at [index] of [pagesBehind], as that many presses of Back: those pages were only hidden, so each returns
 * where it was scrolled to. The pops run together, so the pages in between are never drawn.
 */
fun Fragment.goBackToPage(index: Int) {
    val manager = parentFragmentManager
    if (manager.isStateSaved) return
    val steps = pagesBehind().size - index
    if (steps <= 0) return
    // As a nav-tab tap: an extension's page opened from the player and passed on the way must not open the player again over the page
    // that was picked (ExtensionInfoFragment.expandPlayerOnPop). Cleared when the pop is reported, by the activity's stack only.
    if (manager === requireActivity().supportFragmentManager) {
        val uiViewModel by activityViewModels<UiViewModel>()
        uiViewModel.poppingToRoot = true
    }
    repeat(steps) { manager.popBackStack() }
}

/**
 * [2026-12-27] The full path of the page it is shown from, phone only: the extension, the tab, then each page, this one marked. The extension
 * is a heading: Back never leads to it, so it cannot be tapped. Built from the live pages each time, so it needs no arguments and is
 * right again after a rotation.
 */
class PagePathBottomSheet : BottomSheetDialogFragment(R.layout.dialog_media_more) {

    private val page get() = requireParentFragment() as FeedFragment
    private val adapter by lazy { MoreButtonAdapter() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val list = DialogMediaMoreBinding.bind(view).root
        list.updatePadding(top = 12.dpToPx(view.context))
        configureGridLayout(list, adapter)
        observe(page.pathChanges) { extensionName -> adapter.submitList(rows(extensionName)) }
    }

    private fun rows(extensionName: String?): List<MoreButton> {
        val page = page
        return listOfNotNull(
            extensionName?.let { MoreButton("extension", it, R.drawable.ic_extension, enabled = false) }
        ) + page.pagesBehind().mapIndexedNotNull { index, behind ->
            val (name, icon) = if (index == 0) root(behind)
            else (behind.pageName() ?: return@mapIndexedNotNull null) to behind.pageIcon()
            // The sheet belongs to the page being left, so it closes before the page goes.
            button("page_$index", name, icon, dismissOnClick = false) {
                dismiss()
                page.goBackToPage(index)
            }
        } + listOfNotNull(
            page.pageName()?.let { button("this_page", it, R.drawable.ic_check_circle_filled) {} }
        )
    }

    private fun root(behind: Fragment): Pair<String, Int> {
        val uiViewModel by activityViewModels<UiViewModel>()
        val (name, icon) = if (behind !is MainFragment) R.string.search to R.drawable.ic_search_outline
        // The order of UiViewModel.navIds, as MainFragment shows them.
        else when (uiViewModel.navigation.value) {
            1 -> R.string.search to R.drawable.ic_search_outline
            2 -> R.string.library to R.drawable.ic_bookmark_outline
            3 -> R.string.history to R.drawable.ic_history
            else -> R.string.home to R.drawable.ic_home_outline
        }
        return getString(name) to icon
    }

    private fun Fragment.pageIcon() = when ((this as? MediaFragment)?.item) {
        is Artist -> R.drawable.ic_artist
        is Album -> R.drawable.ic_album
        is Playlist -> R.drawable.ic_queue_music
        is Radio -> R.drawable.ic_sensors
        else -> R.drawable.ic_chevron_forward
    }

    companion object {
        private const val TAG = "page_path"

        fun show(page: FeedFragment) {
            val manager = page.childFragmentManager
            if (manager.isStateSaved || manager.findFragmentByTag(TAG) != null) return
            PagePathBottomSheet().show(manager, TAG)
        }
    }
}
