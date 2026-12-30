package dev.brahmkshatriya.echo.ui.extensions.add

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.children
import androidx.recyclerview.widget.ConcatAdapter
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.databinding.DialogExtensionsAddListBinding
import dev.brahmkshatriya.echo.ui.common.ShadedGroupDecoration.Companion.shadeGroups
import dev.brahmkshatriya.echo.ui.common.ShadedGroupDecoration.Companion.wrappedOrNull
import dev.brahmkshatriya.echo.ui.extensions.ExtensionsViewModel
import dev.brahmkshatriya.echo.utils.ContextUtils.observe
import dev.brahmkshatriya.echo.utils.ui.AutoClearedValue.Companion.autoCleared
import dev.brahmkshatriya.echo.utils.ui.TvSheetFocus.firstFocusable
import dev.brahmkshatriya.echo.utils.ui.TvSheetFocus.openTvSheetOn
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import org.koin.androidx.viewmodel.ext.android.viewModel

class ExtensionsAddListBottomSheet : BottomSheetDialogFragment() {

    // [2026-12-26] TV: the page's background instead of the sheets', so the shaded groups stand out (GroupedSheetDialogTv).
    override fun getTheme() =
        if (requireContext().isTv()) R.style.GroupedSheetDialogTv else super.getTheme()

    var binding by autoCleared<DialogExtensionsAddListBinding>()
    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        binding = DialogExtensionsAddListBinding.inflate(inflater, container, false)
        return binding.root
    }

    private var clicked = false
    private val viewModel by lazy {
        requireParentFragment().viewModel<AddViewModel>().value
    }
    private val extensionsViewModel by activityViewModel<ExtensionsViewModel>()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val extensionListAdapter = ExtensionsAddListAdapter { item, isChecked ->
            viewModel.toggleItem(item, isChecked)
        }

        val headerAdapter = ExtensionsAddListAdapter.Header(
            object : ExtensionsAddListAdapter.Header.Listener {
                override fun onClose() = dismiss()
                override fun onSelectAllChanged(select: Boolean) {
                    viewModel.selectAll(select)
                }
            }
        )

        val footerAdapter = ExtensionsAddListAdapter.Footer {
            clicked = true
            dismiss()
        }
        val concat = ConcatAdapter(headerAdapter, extensionListAdapter, footerAdapter)
        binding.root.adapter = concat
        // The first extension that can be ticked, else the Add button.
        openTvSheetOn {
            binding.root.children.filter { binding.root.getChildViewHolder(it) !is ExtensionsAddListAdapter.Header.ViewHolder }
                .firstNotNullOfOrNull { it.firstFocusable() }
        }
        // [2026-12-20] Shaded groups, TV too since 2026-12-26 (ShadedGroupDecoration): extensions to add, then the installed ones, which
        // AddViewModel sorts to the bottom (sortedBy isInstalled) and the adapter greys out (2026-12-06). The key is
        // isInstalled, so the two are separate groups. Header and footer are not shaded.
        // getWrappedAdapterAndPosition returns android.util.Pair (recyclerview 1.4.0), which has no componentN, so it is
        // read through its fields rather than destructured.
        binding.root.shadeGroups { pos ->
            val wrapped = concat.wrappedOrNull(pos)
            if (wrapped != null && wrapped.first === extensionListAdapter)
                extensionListAdapter.currentList.getOrNull(wrapped.second)?.isInstalled
            else null
        }
        observe(viewModel.addingFlow) {
            val list = viewModel.getList()
            extensionListAdapter.submitList(list)
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        viewModel.download(clicked, extensionsViewModel)
        super.onDismiss(dialog)
    }
}
