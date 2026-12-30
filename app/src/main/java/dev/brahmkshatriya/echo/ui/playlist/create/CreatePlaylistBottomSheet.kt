package dev.brahmkshatriya.echo.ui.playlist.create

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.databinding.DialogPlaylistCreateBinding
import dev.brahmkshatriya.echo.utils.ContextUtils.observe
import dev.brahmkshatriya.echo.utils.Serializer.putSerialized
import dev.brahmkshatriya.echo.utils.ui.AutoClearedValue.Companion.autoCleared
import dev.brahmkshatriya.echo.utils.ui.TvSheetFocus.keepTvKeyboardClosed
import dev.brahmkshatriya.echo.utils.ui.TvSheetFocus.leaveWithUpAndDown
import dev.brahmkshatriya.echo.utils.ui.TvSheetFocus.openTvSheetOn
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import org.koin.androidx.viewmodel.ext.android.viewModel

class CreatePlaylistBottomSheet : BottomSheetDialogFragment() {

    var binding by autoCleared<DialogPlaylistCreateBinding>()
    val viewModel by viewModel<CreatePlaylistViewModel>()

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        binding = DialogPlaylistCreateBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.playlistName.setOnEditorActionListener { _, _, _ ->
            binding.playlistDesc.requestFocus()
            true
        }

        binding.playlistDesc.setOnEditorActionListener { _, _, _ ->
            createPlaylist()
            true
        }

        binding.playlistCreateButton.setOnClickListener { createPlaylist() }
        binding.topAppBar.setNavigationOnClickListener { dismiss() }

        // [2026-12-28] TV: the X and its ring were cut off at the top and left. The title bar is moved into the column's 24dp padding by its
        // negative margins, and this column, unlike the other sheets', still clipped to that padding. TV only: on the phone the X itself is
        // clear of the edge, so nothing there changes.
        if (requireContext().isTv()) (binding.topAppBar.parent as ViewGroup).clipToPadding = false
        keepTvKeyboardClosed()
        openTvSheetOn { binding.playlistName }
        binding.playlistName.leaveWithUpAndDown()
        binding.playlistDesc.leaveWithUpAndDown()

        observe(viewModel.createPlaylistStateFlow) {
            when (it) {
                CreateState.CreatePlaylist -> {
                    binding.nestedScrollView.isVisible = true
                    binding.saving.root.isVisible = false
                }

                CreateState.Creating -> {
                    binding.nestedScrollView.isVisible = false
                    binding.saving.root.isVisible = true
                    binding.saving.textView.text =
                        getString(R.string.creating_x, binding.playlistName.text)
                }

                is CreateState.PlaylistCreated -> {
                    if (it.playlist != null) parentFragmentManager.setFragmentResult(
                        "createPlaylist",
                        Bundle().apply {
                            putString("extensionId", it.extensionId)
                            putSerialized("playlist", it.playlist)
                        }
                    )
                    viewModel.createPlaylistStateFlow.value = CreateState.CreatePlaylist
                    dismiss()
                }
            }
        }
    }

    private fun createPlaylist() {
        val title = binding.playlistName.text.toString()
        if (title.isEmpty()) {
            binding.playlistName.error = getString(R.string.playlist_name_empty)
            binding.playlistName.requestFocus()
            return
        }
        val desc = binding.playlistDesc.text.toString().takeIf { it.isNotBlank() }
        viewModel.createPlaylist(title, desc)
    }
}