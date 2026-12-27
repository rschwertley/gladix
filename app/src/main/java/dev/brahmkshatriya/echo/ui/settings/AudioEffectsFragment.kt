package dev.brahmkshatriya.echo.ui.settings

import dev.brahmkshatriya.echo.ui.common.FragmentUtils.focusFirstRowOnTv
import android.graphics.Rect
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import com.google.android.material.appbar.AppBarLayout
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.databinding.FragmentAudioFxBinding
import dev.brahmkshatriya.echo.databinding.FragmentGenericCollapsableBinding
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.applyContentInsets
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.applyInsets
import dev.brahmkshatriya.echo.ui.extensions.login.LoginFragment.Companion.bind
import dev.brahmkshatriya.echo.ui.player.audiofx.AudioEffectsBottomSheet.Companion.setupAudioFx
import dev.brahmkshatriya.echo.utils.ui.AutoClearedValue.Companion.autoCleared
import dev.brahmkshatriya.echo.utils.ui.FastScrollerHelper
import dev.brahmkshatriya.echo.utils.ui.FastScrollerHelper.applyInsets

class AudioEffectsFragment : Fragment() {

    private var binding: FragmentGenericCollapsableBinding by autoCleared()
    private val fragment = AudioFxFragment()

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = FragmentGenericCollapsableBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // applyInsets = false (2026-10-31): AudioFxFragment pads its own root from the same combined insets (with
        // the fast-scroller handle), so padding this container too applied the rail, nav and mini-player insets
        // TWICE. Same split as BaseSettingsFragment, whose container is unpadded and whose list pads itself.
        binding.bind(this, applyInsets = false)
        binding.extensionIcon.isVisible = false
        binding.toolBar.title = getString(R.string.audio_fx)
        childFragmentManager.beginTransaction().replace(R.id.genericFragmentContainer, fragment)
            .commit()
        // TV: focus the first row on open, restore the row left on return - see FragmentUtils.focusFirstRowOnTv.
        focusFirstRowOnTv(binding.genericFragmentContainer)
        // The refresh icon is gone (2026-11-01): reset is the labelled last row of the shared content, with a
        // confirmation - AudioEffectsBottomSheet.setupAudioFx.
    }

    class AudioFxFragment : Fragment() {
        var binding by autoCleared<FragmentAudioFxBinding>()

        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?
        ): View {
            binding = FragmentAudioFxBinding.inflate(inflater, container, false)
            return binding.root
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            // The same content, bind, reset and casting state as the player's sheet (2026-11-01, one screen).
            setupAudioFx(binding)
            binding.root.apply {
                clipToPadding = false
                // Handle kept and re-padded in the same inset block that pads the list, rather than left
                // on applyTo's flat 8dp.
                // [2026-12-27] The header is passed so the thumb's end closes it (FastScrollerHelper.applyTo).
                val appBar = parentFragment?.view?.findViewById<AppBarLayout>(R.id.appBarLayout)
                val scroller = FastScrollerHelper.applyTo(this, appBar)
                applyInsets {
                    applyContentInsets(it)
                    // [2026-11-25] top = 0: this view sits below fragment_generic_collapsable's AppBarLayout, which
                    // carries the status bar; applyContentInsets gives it none (FastScrollerHelper.applyInsets' test).
                    scroller.applyInsets(context, it, top = 0)
                }
                isVerticalScrollBarEnabled = false
            }
            if (requireContext().isTv()) keepFocusAboveBottomInset(binding.root)
        }

        /**
         * ⚠️ TV: A FOCUSED ROW SCROLLS CLEAR OF THE BOTTOM PADDING (2026-10-31). That padding is the combined
         * insets, mini-bar reserve included, so the area behind it is covered. NestedScrollView's focus scroll
         * (computeScrollDeltaToGetChildRectOnScreen, androidx.core 1.19.1) measures against getHeight() and caps
         * the scroll at the child's bottom, ignoring padding, so the last rows stopped behind the mini bar. The
         * preference list on every other Settings page is a RecyclerView, whose focus scroll respects padding,
         * which is why Settings -> Player passes and this page did not. Runs after that scroll (global focus
         * fires once requestChildFocus has scrolled) and tops it up; NestedScrollView.scrollTo clamps to the
         * padding-aware range, so it can never over-scroll. Phone: not registered.
         */
        private fun keepFocusAboveBottomInset(scroll: ViewGroup) {
            val rect = Rect()
            val listener = ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
                if (newFocus == null || newFocus === scroll) return@OnGlobalFocusChangeListener
                if (generateSequence(newFocus.parent) { it.parent }.none { it === scroll })
                    return@OnGlobalFocusChangeListener
                newFocus.getDrawingRect(rect)
                scroll.offsetDescendantRectToMyCoords(newFocus, rect)
                val visibleBottom = scroll.scrollY + scroll.height - scroll.paddingBottom
                if (rect.bottom > visibleBottom) scroll.scrollBy(0, rect.bottom - visibleBottom)
            }
            scroll.viewTreeObserver.addOnGlobalFocusChangeListener(listener)
            viewLifecycleOwner.lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) {
                    scroll.viewTreeObserver.run { if (isAlive) removeOnGlobalFocusChangeListener(listener) }
                }
            })
        }
    }

    companion object {
        const val AUDIO_FX = "audio_fx"
    }
}