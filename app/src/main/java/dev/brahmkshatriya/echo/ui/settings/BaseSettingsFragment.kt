package dev.brahmkshatriya.echo.ui.settings

import dev.brahmkshatriya.echo.ui.common.FragmentUtils.focusFirstRowOnTv
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.CallSuper
import androidx.fragment.app.Fragment
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.appbar.AppBarLayout
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.ImageHolder
import dev.brahmkshatriya.echo.databinding.FragmentGenericCollapsableBinding
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.applyAppBarRailInset
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.applyBackPressCallback
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.applyContentInsets
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.applyInsets
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadAsCircle
import dev.brahmkshatriya.echo.utils.ui.AnimationUtils.setupTransition
import dev.brahmkshatriya.echo.utils.ui.AutoClearedValue.Companion.autoCleared
import dev.brahmkshatriya.echo.utils.ui.FastScrollerHelper
import dev.brahmkshatriya.echo.utils.ui.FastScrollerHelper.applyInsets
import dev.brahmkshatriya.echo.utils.ui.UiUtils.configureAppBar

abstract class BaseSettingsFragment : Fragment() {

    abstract val title: String
    abstract val icon: ImageHolder?
    abstract val creator: () -> Fragment

    // [2026-11-08] The toolbar's back arrow. It pops this page directly, not through the Back dispatcher, so a page that
    // returns somewhere else on Back overrides this as well (ExtensionInfoFragment, opened from the player).
    open fun onNavigateUp() {
        parentFragmentManager.popBackStack()
    }

    var binding: FragmentGenericCollapsableBinding by autoCleared()

    final override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = FragmentGenericCollapsableBinding.inflate(inflater, container, false)
        return binding.root
    }

    @CallSuper
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        setupTransition(view)

        applyBackPressCallback()
        binding.appBarLayout.configureAppBar { offset ->
            binding.toolbarOutline.alpha = offset
            binding.extensionIcon.alpha = 1 - offset
        }
        applyAppBarRailInset(binding.appBarLayout)
        binding.toolBar.setNavigationOnClickListener { onNavigateUp() }

        binding.toolBar.title = title
        icon.loadAsCircle(binding.extensionIcon, R.drawable.ic_extension_32dp) {
            binding.extensionIcon.setImageDrawable(it)
        }

        childFragmentManager.beginTransaction().replace(R.id.genericFragmentContainer, creator())
            .commit()
        // Covers every BaseSettingsFragment page (Look, Player, Other, extension settings) in one place.
        // TV: focus the first row on open, restore the row left on return - see FragmentUtils.focusFirstRowOnTv.
        focusFirstRowOnTv(binding.genericFragmentContainer)
    }

    companion object {
        fun PreferenceFragmentCompat.configure() {
            listView?.apply {
                clipToPadding = false
                // Handle kept and re-padded in the same inset block that pads the list, rather than left
                // on applyTo's flat 8dp.
                // [2026-12-27] The header is passed so a thumb jump closes it (FastScrollerHelper.applyTo).
                val appBar = parentFragment?.view?.findViewById<AppBarLayout>(R.id.appBarLayout)
                val scroller = FastScrollerHelper.applyTo(this, appBar)
                applyInsets {
                    applyContentInsets(it)
                    // [2026-11-25] top = 0: the list sits below fragment_generic_collapsable's AppBarLayout, which
                    // carries the status bar; applyContentInsets gives it none (FastScrollerHelper.applyInsets' test).
                    scroller.applyInsets(context, it, top = 0)
                }
                isVerticalScrollBarEnabled = false
            }
        }
    }
}