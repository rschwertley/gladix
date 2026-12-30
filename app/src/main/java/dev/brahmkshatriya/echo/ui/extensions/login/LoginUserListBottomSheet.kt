package dev.brahmkshatriya.echo.ui.extensions.login

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.children
import androidx.core.view.isVisible
import android.widget.PopupMenu
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.databinding.DialogLoginUserListBinding
import dev.brahmkshatriya.echo.databinding.ItemAccountRowBinding
import dev.brahmkshatriya.echo.extensions.db.models.CurrentUser
import dev.brahmkshatriya.echo.extensions.db.models.UserEntity.Companion.toEntity
import dev.brahmkshatriya.echo.ui.common.FragmentUtils.openFragment
import dev.brahmkshatriya.echo.ui.extensions.login.AccountEdit.canEdit
import dev.brahmkshatriya.echo.ui.extensions.login.AccountLabel.accountLabel
import dev.brahmkshatriya.echo.ui.extensions.login.AccountLabel.accountLabelInline
import dev.brahmkshatriya.echo.ui.settings.SettingsBottomSheet
import dev.brahmkshatriya.echo.utils.ContextUtils.observe
import dev.brahmkshatriya.echo.utils.ui.TvSheetFocus.openTvSheetOn
import dev.brahmkshatriya.echo.utils.ui.UiUtils.setTvRowButtons
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadAsCircle
import dev.brahmkshatriya.echo.utils.ui.AutoClearedValue.Companion.autoCleared
import org.koin.androidx.viewmodel.ext.android.activityViewModel

class LoginUserListBottomSheet : BottomSheetDialogFragment() {

    var binding by autoCleared<DialogLoginUserListBinding>()
    val viewModel by activityViewModel<LoginUserListViewModel>()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = DialogLoginUserListBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.title.setNavigationOnClickListener { dismiss() }
        // The account in use, once the list has loaded.
        openTvSheetOn {
            val rows = binding.accountList.children.map { it.findViewById<MaterialButton>(R.id.account) }
            rows.firstOrNull { it.isChecked } ?: rows.firstOrNull()
        }
        // [2026-11-13] PHONE ONLY, TV UNCHANGED (the user's decision, audit items 1-5): the labelled "Use without an
        // account" row in place of the toolbar icon, the Settings entry, subtitles for every extension and the confirmation
        // on Remove account. A TV keeps the toolbar icon and the sheet as it was.
        // [CORRECTED 2026-11-29] "The user's decision" was wrong: there is no record of the user deciding this. Phone only
        // was a scope choice made during the Nov 13 account work, not a ruling to cite. Since 2026-11-29 Remove account
        // asks on TV too (the user's request).
        // [CORRECTED 2026-11-29] TV now matches the phone, at the user's request: one layout on both. Title "Accounts";
        // one row per saved account (tap switches, a check marks the current one, the ⋮ holds Edit account when canEdit
        // and Remove account, which asks first); then Use without an account where the extension allows it (the same label
        // on TV, no more toolbar icon); then Add account; then Settings. The shared Remove account / Add buttons are gone.
        // On TV, Right moves from a row to its ⋮ (UiUtils.setTvRowButtons). Account subtitles show on TV too.
        // [CORRECTED 2026-11-30] "a check marks the current one": no check now, the current row's checked fill marks it
        // (item_account_row's note). On TV that fill stays distinct from focus, which is TvFocusRing's ring around the row.
        // [CORRECTED 2026-11-14] The header avatar no longer opens this sheet (HeaderAdapter, reverted). The Settings entry stays
        // because the sheet is still reached from outside Settings: an extension's page (Switch account), opened from the
        // player's extension icon or from the extension switcher's info action.
        // [2026-11-30] Settings is a row of item_account_row too, styled like the others; no ⋮ and never checked.
        binding.openSettings.run {
            account.setText(R.string.settings)
            account.setIconResource(R.drawable.ic_settings_outline)
            account.isCheckable = false
            more.isVisible = false
            account.setOnClickListener {
                dismiss()
                SettingsBottomSheet().show(parentFragmentManager, null)
            }
        }

        observe(viewModel.allUsers) { (ext, list) ->
            binding.accountListLoading.root.isVisible = ext == null
            binding.accountList.isVisible = ext != null
            binding.accountList.removeAllViews()

            ext ?: return@observe

            val selectedUser = viewModel.currentUser.value

            // One row of item_account_row. With no [onMore] the ⋮ is kept INVISIBLE, not gone, so the checks line up.
            // [CORRECTED 2026-11-30] The ⋮ is inside the row now and there is no check, so with no [onMore] it is simply
            // gone. The current row is marked by its checked fill, and announced through the state description.
            fun addRow(
                text: CharSequence, checked: Boolean, checkable: Boolean, onClick: () -> Unit,
                onMore: ((View) -> Unit)? = null,
            ): ItemAccountRowBinding {
                val row = ItemAccountRowBinding.inflate(layoutInflater, binding.accountList, false)
                val button = row.account
                button.text = text
                button.isCheckable = checkable
                button.isChecked = checked
                if (checked) ViewCompat.setStateDescription(button, getString(R.string.current_account))
                button.setOnClickListener {
                    // A tap must not toggle the check; the list redraws from the database after a switch.
                    if (checkable) button.isChecked = checked
                    onClick()
                }
                if (onMore == null) row.more.isVisible = false
                else {
                    row.more.setOnClickListener { onMore(it) }
                    button.setTvRowButtons(listOf(row.more))
                }
                binding.accountList.addView(row.root)
                return row
            }

            // [2026-11-13] One row per saved account: tap selects it, as the toggle group did (a tap on the current one does
            // nothing, as selectionRequired did); the ⋮ removes it after a confirmation.
            list.forEach { (user, selected) ->
                val row = addRow(
                    user.accountLabel(requireContext(), ext.id, detail = true), selected, checkable = true,
                    onClick = {
                        if (!selected) {
                            viewModel.setLoginUser(user.toEntity(ext.type, ext.id))
                            dismiss()
                        }
                    },
                    onMore = { anchor ->
                        PopupMenu(requireContext(), anchor).apply {
                            // [2026-11-28] Edit, only for an account its extension declared editable (AccountEdit).
                            if (user.canEdit(ext.id)) menu.add(R.string.edit_account).setOnMenuItemClickListener {
                                // [2026-11-29] The SHEET's dismiss, qualified: a bare dismiss() inside PopupMenu.apply is the
                                // popup's own, which left this sheet open over the edit form until a tap outside it.
                                this@LoginUserListBottomSheet.dismiss()
                                requireActivity().openFragment<LoginFragment>(
                                    null,
                                    LoginFragment.getEditBundle(ext.id, ext.name, ext.type, user.id)
                                )
                                true
                            }
                            // Removes it and, when it was current, selects the next saved one (LoginUserListViewModel.remove).
                            // The sheet stays open, so the switch shows in the list.
                            menu.add(R.string.remove_account).setOnMenuItemClickListener {
                                confirmRemove(user.accountLabelInline()) { viewModel.remove(ext.type, ext.id, user.id) }
                                true
                            }
                        }.show()
                    },
                )
                val button = row.account
                user.cover.loadAsCircle(button) {
                    if (it != null) {
                        button.icon = it
                        button.iconTint = null
                    } else button.setIconResource(R.drawable.ic_account_circle)
                }
            }

            // [2026-11-14] Not for an extension that needs an account (AccountLabel.requiresAccount).
            if (!AccountLabel.requiresAccount(ext.id)) addRow(
                getString(R.string.use_without_account), selectedUser == null, checkable = true,
                onClick = {
                    if (selectedUser != null) {
                        viewModel.setLoginUser(CurrentUser(ext.type, ext.id, null))
                        dismiss()
                    }
                },
            ).account.setIconResource(R.drawable.ic_incognito)

            addRow(
                getString(R.string.add_account), checked = false, checkable = false,
                onClick = {
                    dismiss()
                    requireActivity().openFragment<LoginFragment>(
                        null,
                        LoginFragment.getBundle(ext.id, ext.name, ext.type)
                    )
                },
            ).account.setIconResource(R.drawable.ic_add_circle)
        }
    }

    // [2026-11-13] "Remove (account)?" before an account is deleted: the ⋮ row action and, on a phone, the Remove account button.
    // [CORRECTED 2026-11-29] The Remove account button is gone; the ⋮ row action asks, on phone and TV.
    private fun confirmRemove(label: String, remove: () -> Unit) {
        MaterialAlertDialogBuilder(requireContext())
            .setMessage(getString(R.string.remove_account_x, label))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.remove) { _, _ -> remove() }
            .show()
    }
}