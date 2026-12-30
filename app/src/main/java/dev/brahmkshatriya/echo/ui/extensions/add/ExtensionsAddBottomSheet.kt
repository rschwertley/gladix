package dev.brahmkshatriya.echo.ui.extensions.add

import android.content.ActivityNotFoundException
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.databinding.DialogExtensionAddBinding
import dev.brahmkshatriya.echo.extensions.InstallationUtils.NoFileSelected
import dev.brahmkshatriya.echo.extensions.InstallationUtils.openFileSelector
import dev.brahmkshatriya.echo.ui.common.SnackBarHandler.Companion.createSnack
import dev.brahmkshatriya.echo.ui.extensions.ExtensionsViewModel
import dev.brahmkshatriya.echo.utils.ContextUtils.observe
import dev.brahmkshatriya.echo.utils.ui.AutoClearedValue.Companion.autoCleared
import dev.brahmkshatriya.echo.utils.ui.TvSheetFocus.leaveWithUpAndDown
import dev.brahmkshatriya.echo.utils.ui.TvSheetFocus.openTvSheetOn
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import org.koin.androidx.viewmodel.ext.android.viewModel

class ExtensionsAddBottomSheet : BottomSheetDialogFragment() {

    var binding by autoCleared<DialogExtensionAddBinding>()
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = DialogExtensionAddBinding.inflate(inflater)
        return binding.root
    }

    val viewModel by viewModel<AddViewModel>()
    private val extensionViewModel by activityViewModel<ExtensionsViewModel>()
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val context = requireActivity()
        binding.topAppBar.setNavigationOnClickListener { dismiss() }
        openTvSheetOn { binding.browseAdd }
        binding.editText.leaveWithUpAndDown()
        binding.installationTypeGroup.addOnButtonCheckedListener { group, _, _ ->
            val isLink = group.checkedButtonId == R.id.linkAdd
            binding.textInputLayout.isVisible = isLink
        }

        binding.editText.setOnEditorActionListener { _, _, _ ->
            binding.installButton.performClick()
            true
        }

        // ACT ON TAP (2026-12-06, user request): Browse and File do their thing when tapped; only Link shows anything
        // below the row. Click listeners, not the group's checked listener: MaterialButton.performClick (Material 1.14.0)
        // toggles the button and then calls the OnClickListener, so these run after the check; and a checked listener
        // would also fire when the toggle group restores its selection after a rotation, reopening the file browser.
        // Browse is the same path as typing the "extension" code into Link. Link is checked again first, so the row
        // never rests on Browse; the sheet closes when the list does, as it always has for the typed code.
        // [CORRECTED 2026-12-06] This used the code "extensions", read as the same shortcut. It is not: on v.gd,
        // "extensions" redirects to a gist pinned at one old commit (8 entries, old ids such as "lrclib" and
        // "youtube-music", so those installed extensions were not marked), while "extension" (and "/extension", as typed)
        // redirects to the maintained echo_extensions.json in the extensions repo. Checked by following both redirects.
        binding.browseAdd.setOnClickListener {
            binding.installationTypeGroup.check(R.id.linkAdd)
            viewModel.addFromLinkOrCode("extension")
        }
        binding.fileAdd.setOnClickListener { pickFile() }

        binding.installButton.setOnClickListener {
            val isLink = binding.installationTypeGroup.checkedButtonId == R.id.linkAdd
            if (!isLink) pickFile()
            else {
                val link = binding.editText.text.toString()
                if (link.isEmpty()) return@setOnClickListener
                viewModel.addFromLinkOrCode(link)
            }
        }

        observe(viewModel.addingFlow) {
            val loading = it != AddViewModel.AddState.Init
            binding.loading.root.isVisible = loading
            binding.nestedScrollView.isVisible = !loading
            when (it) {
                AddViewModel.AddState.Init -> {}
                AddViewModel.AddState.Loading -> {
                    binding.loading.textView.text = context.getString(R.string.loading)
                }

                is AddViewModel.AddState.AddList -> if (it.list != null) {
                    if (it.list.isEmpty()) {
                        createSnack(R.string.list_is_empty)
                        dismiss()
                    } else {
                        if (viewModel.opened) return@observe
                        viewModel.opened = true
                        ExtensionsAddListBottomSheet().show(childFragmentManager, null)
                    }
                } else dismiss()

                is AddViewModel.AddState.Downloading -> {
                    binding.loading.textView.text = context.getString(
                        R.string.downloading_x, it.item.name
                    )
                }

                is AddViewModel.AddState.Final -> {
                    viewModel.opened = false
                    viewModel.addingFlow.value = AddViewModel.AddState.Init
                    dismiss()
                }
            }
        }
    }

    private var pickJob: Job? = null

    /**
     * Opens the file browser, from a File tap or from Add while File is selected. One browser at a time ([pickJob]).
     * [2026-12-06] A back-out (NoFileSelected) now leaves the sheet open on File, with Add there to try again; it used to
     * close the sheet. Every other outcome closes it, as before.
     */
    private fun pickFile() {
        if (pickJob?.isActive == true) return
        pickJob = lifecycleScope.launch {
            val activity = requireActivity()
            // A device with no file picker (common on TV) used to close the sheet and do nothing: the
            // ActivityNotFoundException that ActivityResultRegistry.launch rethrows (androidx.activity
            // 1.13.0) was dropped here with every other failure. Say so instead; on the activity, because
            // this sheet is dismissed just below. A back-out (NoFileSelected) stays silent.
            val result = runCatching { activity.openFileSelector() }
            if (result.exceptionOrNull() is NoFileSelected) return@launch
            val file = result
                .onFailure {
                    if (it is ActivityNotFoundException)
                        activity.createSnack(getString(R.string.not_available_on_device))
                }
                .getOrNull()
            extensionViewModel.installWithPrompt(listOfNotNull(file))
            dismissAllowingStateLoss()
        }
    }
}