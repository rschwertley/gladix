package dev.brahmkshatriya.echo.ui.extensions

import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import android.view.ViewGroup
import androidx.core.view.updatePaddingRelative
import androidx.core.view.updateLayoutParams
import android.annotation.SuppressLint
import android.app.UiModeManager
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.models.ExtensionType
import dev.brahmkshatriya.echo.databinding.ItemLoginUserBinding
import dev.brahmkshatriya.echo.databinding.PreferenceExtensionInfoBinding
import dev.brahmkshatriya.echo.extensions.db.models.CurrentUser
import dev.brahmkshatriya.echo.ui.common.FragmentUtils.openFragment
import dev.brahmkshatriya.echo.ui.extensions.ExtensionInfoFragment.Companion.openLink
import dev.brahmkshatriya.echo.ui.extensions.login.LoginFragment
import dev.brahmkshatriya.echo.ui.settings.TvPairingFragment
import dev.brahmkshatriya.echo.ui.extensions.login.LoginUserListBottomSheet
import dev.brahmkshatriya.echo.ui.extensions.login.LoginUserListViewModel
import dev.brahmkshatriya.echo.ui.extensions.login.AccountLabel
import dev.brahmkshatriya.echo.ui.extensions.login.AccountLabel.accountLabelInline
import dev.brahmkshatriya.echo.ui.extensions.login.AccountEdit.canEdit
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.brahmkshatriya.echo.utils.ContextUtils.observe
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadInto
import dev.brahmkshatriya.echo.utils.ui.AutoClearedValue.Companion.addOnDestroyObserver
import dev.brahmkshatriya.echo.utils.ui.SimpleItemSpan
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import dev.brahmkshatriya.echo.utils.ui.UiUtils.setTvRowRing

class ExtensionInfoPreference(
    private val fragment: Fragment,
    private val extension: Extension<*>,
    private val isLoginClient: Boolean,
) : Preference(fragment.requireContext()) {

    private val viewModel by fragment.activityViewModel<ExtensionsViewModel>()
    private val loginViewModel by fragment.activityViewModel<LoginUserListViewModel>()

    init {
        layoutResource = R.layout.preference_extension_info
        if (isLoginClient) {
            loginViewModel.currentExtension.value = extension
            fragment.addOnDestroyObserver {
                loginViewModel.currentExtension.value = viewModel.extensionLoader.current.value
            }
        }
    }

    @SuppressLint("SetTextI18n")
    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        val binding = PreferenceExtensionInfoBinding.bind(holder.itemView)
        val metadata = extension.metadata
        binding.extensionDetails.text =
            "${metadata.version} • ${metadata.importType.name}"

        val byAuthor = fragment.getString(R.string.by_x, metadata.author)
        val type = getType(extension.type)
        val typeString = fragment.getString(R.string.x_extension, fragment.getString(type))
        val span = SpannableString("$typeString\n\n${metadata.description}\n\n$byAuthor")
        val authUrl = metadata.authorUrl
        if (authUrl != null) {
            val itemSpan = SimpleItemSpan(context) {
                fragment.requireActivity().openLink(authUrl)
            }
            val start = span.length - metadata.author.length
            span.setSpan(itemSpan, start, span.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        binding.extensionDescription.text = span
        binding.extensionDescription.movementMethod = LinkMovementMethod.getInstance()
        // [2026-12-21] TV: the Enabled row showed only a faint wash when focused - see UiUtils.setTvRowRing.
        binding.extensionEnabled.setTvRowRing()
        // TV: room for the focus ring (2026-11-04), as MediaHeaderAdapter's description. This one has no padding of its
        // own, so the ring would run through the text; the margins keep the text where it was.
        if (context.isTv()) binding.extensionDescription.run {
            textSize = 18f // [2026-12-21] As the other TV descriptions (MediaDescriptionText); was the 14sp default.
            updatePaddingRelative(
                start = 16.dpToPx(context), end = 16.dpToPx(context),
                top = 8.dpToPx(context), bottom = 8.dpToPx(context),
            )
            updateLayoutParams<ViewGroup.MarginLayoutParams> {
                marginStart = (-16).dpToPx(context)
                marginEnd = (-16).dpToPx(context)
            }
            (parent as? ViewGroup)?.clipChildren = false
        }

        fun updateText(enabled: Boolean) {
            binding.extensionEnabledText.text = fragment.getString(
                if (enabled) R.string.enabled else R.string.disabled
            )
        }
        binding.extensionEnabledSwitch.apply {
            updateText(metadata.isEnabled)
            isChecked = metadata.isEnabled
            setOnCheckedChangeListener { _, isChecked ->
                updateText(isChecked)
                viewModel.setExtensionEnabled(extension.type, metadata.id, isChecked)
            }
            binding.extensionEnabled.setOnClickListener { toggle() }
        }
        // [2026-12-21] Phone: no line above the first shaded group (PreferenceGroupDecoration), which marks the start by
        // itself. Invisible, not gone, so the space above the group stays. TV has no shaded groups and keeps the line.
        binding.toolbarOutline.isInvisible = !context.isTv()
        if (isLoginClient) binding.extensionLoginUser.bind(fragment)
        else binding.extensionLoginUser.root.isVisible = false
    }

    companion object {
        fun getType(type: ExtensionType) = when (type) {
            ExtensionType.MUSIC -> R.string.music
            ExtensionType.TRACKER -> R.string.tracker
            ExtensionType.LYRICS -> R.string.lyrics
            ExtensionType.MISC -> R.string.misc
        }

        private fun ItemLoginUserBinding.bind(fragment: Fragment) = with(fragment) {
            val viewModel by activityViewModel<LoginUserListViewModel>()
            val binding = this@bind

            binding.switchAccount.setOnClickListener {
                LoginUserListBottomSheet().show(parentFragmentManager, null)
            }
            observe(viewModel.currentUser) { user ->
                binding.login.isVisible = user == null
                binding.notLoggedInContainer.isVisible = user == null

                binding.logout.isVisible = user != null
                binding.userContainer.isVisible = user != null

                val ext = viewModel.currentExtension.value
                binding.login.setOnClickListener {
                    ext ?: return@setOnClickListener
                    requireActivity().openFragment<LoginFragment>(
                        null,
                        LoginFragment.getBundle(ext.id, ext.name, ext.type)
                    )
                }

                // [2026-11-13] "Remove account": removes the current account and selects the next saved one, or none
                // (LoginUserListViewModel.remove).
                // [2026-11-13] On a phone, after "Remove (account)?" (audit item 1); a TV removes at once, as before.
                // [CORRECTED 2026-11-29] A TV asks first too (the user's decision): a removal cannot be undone.
                binding.logout.setOnClickListener {
                    ext ?: return@setOnClickListener
                    val current = user ?: return@setOnClickListener
                    MaterialAlertDialogBuilder(requireContext())
                        .setMessage(getString(R.string.remove_account_x, current.accountLabelInline()))
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.remove) { _, _ -> viewModel.removeCurrent(ext.type, ext.id) }
                        .show()
                }

                // [2026-11-29] The account sheet's Edit account, for the current account: the same canEdit check and the
                // same edit screen (LoginFragment.getEditBundle). Placed before Remove account, as in the sheet's ⋮ menu.
                binding.editAccount.isVisible = user != null && user.canEdit(ext?.id)
                binding.editAccount.setOnClickListener {
                    ext ?: return@setOnClickListener
                    val current = user ?: return@setOnClickListener
                    requireActivity().openFragment<LoginFragment>(
                        null, LoginFragment.getEditBundle(ext.id, ext.name, ext.type, current.id)
                    )
                }

                // [2026-11-15] The same action as the account sheet's "Use without an account" row
                // (LoginUserListBottomSheet's withoutAccount: setLoginUser with a null user), so on a phone it carries the
                // same words and the same Nov 14 AccountLabel.requiresAccount decision: hidden for Deezer and OpenGonic,
                // which do nothing without an account. A TV keeps the button as before, labelled Incognito, like the
                // sheet's TV toolbar icon.
                val phone = !requireContext().isTv()
                binding.incognito.isVisible = !phone || !AccountLabel.requiresAccount(ext?.id)
                binding.incognito.setText(if (phone) R.string.use_without_account else R.string.incognito)
                binding.incognito.setOnClickListener {
                    ext ?: return@setOnClickListener
                    viewModel.setLoginUser(CurrentUser(ext.type, ext.id, null))
                }

                val isTV = context?.let {
                    (it.getSystemService(android.content.Context.UI_MODE_SERVICE) as UiModeManager)
                        .currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
                        it.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
                } ?: false
                binding.linkTv.isVisible = user != null && ext?.id == "deezer" && !isTV
                binding.linkTv.setOnClickListener {
                    requireActivity().openFragment<TvPairingFragment>()
                }

                binding.currentUserName.text = user?.name
                binding.currentUserSubTitle.text = user?.subtitle ?: ext?.name
                user?.cover.loadInto(binding.currentUserAvatar, R.drawable.ic_account_circle)
            }
        }
    }
}