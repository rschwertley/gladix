package dev.brahmkshatriya.echo.ui.feed

import android.content.DialogInterface
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePaddingRelative
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.databinding.DialogSortBinding
import dev.brahmkshatriya.echo.ui.common.ShadedGroupDecoration.Companion.shadeAsSingleRow
import dev.brahmkshatriya.echo.utils.ContextUtils.observe
import dev.brahmkshatriya.echo.utils.ui.AutoClearedValue.Companion.autoCleared
import dev.brahmkshatriya.echo.utils.ui.TvSheetFocus.firstFocusable
import dev.brahmkshatriya.echo.utils.ui.TvSheetFocus.openTvSheetOn
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import org.koin.androidx.viewmodel.ext.android.viewModel

class FeedSortBottomSheet : BottomSheetDialogFragment() {

    // [2026-12-26] TV: the page's background instead of the sheets', so the shaded groups stand out (GroupedSheetDialogTv).
    override fun getTheme() =
        if (requireContext().isTv()) R.style.GroupedSheetDialogTv else super.getTheme()

    private val feedData by lazy {
        val vm by requireParentFragment().viewModel<FeedViewModel>()
        val id = requireArguments().getString("id")!!
        vm.feedDataMap[id]!!
    }
    private val loadedShelves by lazy { feedData.loadedShelves }
    private val sortState by lazy { feedData.feedSortState }

    private var binding by autoCleared<DialogSortBinding>()
    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        binding = DialogSortBinding.inflate(inflater, container, false)
        return binding.root
    }

    private var selectedFeedSort: FeedSort? = null
    private fun applySorts() {
        val list = loadedShelves.value ?: listOf()
        val state = sortState.value
        selectedFeedSort = state?.feedSort
        // [2026-11-27] A tab that sorts itself (ExtSortedTab.kt) offers what it declares, in its order, and nothing is worked out
        // from rows (it has none loaded for this: FeedData.extSourceData leaves loadedShelves null).
        val ext = feedData.shownExtListing
        val available = ext?.sorts ?: getSorts(list)
        // [2026-11-26] resolveFor: a Subtitle saved before 2026-11-26 checks the chip it now sorts as (Artists or Creator).
        val checked = available.indexOf(if (ext != null) state?.feedSort else state?.feedSort?.resolveFor(list))
        binding.sortChipGroup.run {
            removeAllViews()
            available.forEachIndexed { index, t ->
                val chip = Chip(context)
                chip.id = index
                // [2026-11-26] titleFor: Date reads "Release date" on an album list.
                chip.text = getString(if (ext != null) t.title else t.titleFor(list))
                chip.ellipsize = TextUtils.TruncateAt.MIDDLE
                chip.isCheckable = true
                addView(chip)
                if (index == checked) check(chip.id)
            }
            setOnCheckedStateChangeListener { _, checkedIds ->
                selectedFeedSort = available.getOrNull(checkedIds.firstOrNull() ?: -1)
            }
        }
        binding.filter.isVisible = false
        binding.filterGroup.isVisible = false
        // [2026-11-27] Reversed only where such a tab says it can reverse; every other sheet unchanged.
        binding.reversedContainer.isVisible = ext == null || ext.reversible
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // [2026-12-20] Reversed and Save are each a one-row shaded group (ShadedGroupDecoration.shadeAsSingleRow), 16dp
        // from the sheet's edges (dialog_sort's -24dp margins against its 24dp padding become -8dp), with 8dp between Save
        // and Apply. The sort chips are not rows and are unchanged.
        // [CORRECTED 2026-12-26] On TV too, which kept dialog_sort as it was; text sizes are the same on both.
        // [2026-12-21] Save is laid out like Reversed: its label at the start, 24dp in. The end padding is 8dp because the
        // checkbox is a 48dp box with its square centred (about 15dp of its own space), so the square ends where the switch does.
        binding.saveLabel.gravity = Gravity.START
        binding.saveContainer.updatePaddingRelative(start = 24.dpToPx(view.context), end = 8.dpToPx(view.context))
        listOf(binding.reversedContainer, binding.saveContainer).forEach { row ->
            row.shadeAsSingleRow()
            row.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                marginStart = (-8).dpToPx(view.context)
                marginEnd = (-8).dpToPx(view.context)
                if (row === binding.saveContainer) bottomMargin = 8.dpToPx(view.context)
            }
        }
        openTvSheetOn {
            // Reversed is the first row. Where a tab has none, the choices are: the one in use.
            val chips = binding.sortChipGroup
            if (binding.reversedContainer.isVisible) binding.reversedContainer
            else chips.findViewById(chips.checkedChipId) ?: chips.firstFocusable()
        }
        observe(loadedShelves) {
            binding.progressIndicator.isVisible = it == null && feedData.shownExtListing == null
            applySorts()
        }
        observe(sortState) {
            applySorts()
            binding.saveCheckbox.isChecked = it?.save ?: false
            binding.reversedSwitch.isChecked = it?.reversed ?: false
        }
        binding.saveContainer.setOnClickListener {
            binding.saveCheckbox.isChecked = !binding.saveCheckbox.isChecked
        }
        binding.reversedContainer.setOnClickListener {
            binding.reversedSwitch.isChecked = !binding.reversedSwitch.isChecked
        }
        binding.apply.setOnClickListener {
            sortState.value = FeedSort.State(
                feedSort = selectedFeedSort,
                reversed = binding.reversedSwitch.isChecked,
                save = binding.saveCheckbox.isChecked
            )
            // The ONLY moment a sort is deliberately saved. Persisting from here rather than from the feed
            // render path is the 2026-09-06 fix — see FeedData.persistSortState for why. Note this is also
            // strictly MORE reliable than the old behaviour: applying with the checkbox ticked and then
            // navigating away used to lose the save if no further render pass happened to run.
            // An UNTICKED checkbox reaches the same call and REMOVES any existing entry; it does not
            // simply skip the write, or unticking would leave the previous sort armed on disk.
            // [2026-11-19] Except on a folder page (FeedData.sortScope), where unticked sorts this page only; see persistSortState.
            feedData.persistSortState(unsavedApply = !binding.saveCheckbox.isChecked)
            dismiss()
        }
        binding.topAppBar.setNavigationOnClickListener {
            dismiss()
        }
        binding.topAppBar.setOnMenuItemClickListener {
            // RESET. FeedSort.State() is save = false, which persistSortState treats as DELETE — the whole
            // point. Before 2026-09-06 this cleared only the in-memory state: the `if (sortState.save)`
            // write in the render path was skipped, the old entry stayed on disk, and the next feed load
            // restored it. That is why a saved sort looked impossible to clear from the sheet.
            sortState.value = FeedSort.State()
            feedData.persistSortState()
            dismiss()
            true
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        parentFragmentManager.setFragmentResult("shelfSort", Bundle().apply {
            putBoolean("changed", true)
        })
    }

    companion object {
        fun newInstance(id: String) = FeedSortBottomSheet().apply {
            arguments = Bundle().apply { putString("id", id) }
        }
    }
}