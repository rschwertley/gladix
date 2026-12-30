package dev.brahmkshatriya.echo.ui.extensions

import android.app.Dialog
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.utils.AppUpdater
import dev.brahmkshatriya.echo.utils.Serializer.toData
import dev.brahmkshatriya.echo.utils.Serializer.toJson
import org.koin.androidx.viewmodel.ext.android.activityViewModel

/**
 * "Update available" for a Sideload app update (2026-10-30): the version, the release notes, Update /
 * Later. Shown by configureExtensionsUpdater from ExtensionsViewModel.appUpdatePrompt (`prompt = true`)
 * and by Settings -> App updates -> What's new (`prompt = false`: Update / Close, and Close answers
 * nothing).
 *   Update  ExtensionsViewModel.installAppNow - the same install path as Settings' Update row, which
 *           answers the tag only once the download starts.
 *           [CORRECTED 2026-12-19] Once the download has finished, so a failed download is not an answer (see
 *           ExtensionsViewModel.installAppNow).
 *   Later   ExtensionsViewModel.skipAppUpdate - answered at once.
 *   Back / outside tap  neither; an automatic offer returns on the next app open.
 *     [CORRECTED 2026-11-01] Returns at most once per ~24h, at the next daily check or app open after
 *     that - AppUpdater.promptedRecently. A newer release is offered at once.
 * A DialogFragment so it survives rotation. AlertDialog keeps the message in its own scroll view, so long
 * notes scroll; focus starts on Update so a TV remote lands on a button.
 *   [CORRECTED 2026-12-28] On Later when the dialog opened by itself (`byItself`, ExtensionsViewModel.AppUpdatePrompt), so an OK meant
 *   for the page behind it doesn't install. Still on Update after Check now or What's new.
 */
class AppUpdateDialogFragment : DialogFragment() {

    private val viewModel by activityViewModel<ExtensionsViewModel>()

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val args = requireArguments()
        val found = args.getString(ARG_FOUND)!!.toData<AppUpdater.AppLookup.Available>().getOrThrow()
        val prompt = args.getBoolean(ARG_PROMPT)
        val notes = AppUpdater.releaseNotesText(found.notes)
            .ifBlank { getString(R.string.no_release_notes) }
        val version = getString(R.string.app_update_version_x, getString(R.string.app_name), found.version)
        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.app_update_available_title)
            .setMessage("$version\n\n$notes")
            .setPositiveButton(R.string.update) { _, _ ->
                viewModel.installAppNow(requireActivity(), found)
            }
            .setNegativeButton(if (prompt) R.string.later else R.string.close) { _, _ ->
                if (prompt) viewModel.skipAppUpdate(found)
            }
            .create().apply {
                val first = if (args.getBoolean(ARG_BY_ITSELF)) AlertDialog.BUTTON_NEGATIVE else AlertDialog.BUTTON_POSITIVE
                setOnShowListener { getButton(first)?.requestFocus() }
            }
    }

    companion object {
        const val TAG = "app_update_dialog"
        private const val ARG_FOUND = "found"
        private const val ARG_PROMPT = "prompt"
        private const val ARG_BY_ITSELF = "byItself"

        fun newInstance(found: AppUpdater.AppLookup.Available, prompt: Boolean, byItself: Boolean = false) =
            AppUpdateDialogFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_FOUND, found.toJson())
                    putBoolean(ARG_PROMPT, prompt)
                    putBoolean(ARG_BY_ITSELF, byItself)
                }
            }
    }
}
