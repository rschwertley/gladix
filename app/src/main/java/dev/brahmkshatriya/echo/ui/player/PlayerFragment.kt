@file:Suppress("ASSIGNED_BUT_NEVER_ACCESSED_VARIABLE")

package dev.brahmkshatriya.echo.ui.player

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedVectorDrawable
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.view.Display
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ProgressBar
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import androidx.core.view.doOnLayout
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Player.REPEAT_MODE_ALL
import androidx.media3.common.Player.REPEAT_MODE_OFF
import androidx.media3.common.Player.REPEAT_MODE_ONE
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
import androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_COLLAPSED
import com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
import com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_HIDDEN
import com.google.android.material.color.MaterialColors
import com.google.android.material.slider.Slider
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.extensions.cache.Cached
import dev.brahmkshatriya.echo.ui.common.SnackBarHandler.Companion.createSnack
import dev.brahmkshatriya.echo.ui.feed.FeedFragment
import dev.brahmkshatriya.echo.ui.feed.FeedPageSlot
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.FragmentManager
import dev.brahmkshatriya.echo.ui.main.LibraryFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import dev.brahmkshatriya.echo.databinding.FragmentPlayerBinding
import dev.brahmkshatriya.echo.playback.MediaItemUtils
import dev.brahmkshatriya.echo.playback.MediaItemUtils.background
import dev.brahmkshatriya.echo.playback.MediaItemUtils.context
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLiked
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLoaded
import dev.brahmkshatriya.echo.playback.MediaItemUtils.showBackground
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.playback.MediaItemUtils.unloadedCover
import dev.brahmkshatriya.echo.ui.common.FragmentUtils.openFragment
import dev.brahmkshatriya.echo.ui.common.UiViewModel
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.applyHorizontalInsets
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.applyInsets
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.isFinalState
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.setupPlayerMoreBehavior
import dev.brahmkshatriya.echo.ui.media.MediaFragment
import dev.brahmkshatriya.echo.ui.extensions.ExtensionInfoFragment
import dev.brahmkshatriya.echo.ui.media.more.MediaMoreBottomSheet
import dev.brahmkshatriya.echo.ui.player.PlayerColors.Companion.defaultPlayerColors
import dev.brahmkshatriya.echo.ui.player.PlayerColors.Companion.getColorsFrom
import dev.brahmkshatriya.echo.ui.player.PlayerTrackAdapter.Companion.configureClicking
import dev.brahmkshatriya.echo.ui.player.quality.FormatUtils.getPillDetails
import dev.brahmkshatriya.echo.ui.player.quality.QualitySelectionBottomSheet
import dev.brahmkshatriya.echo.utils.ContextUtils.emit
import dev.brahmkshatriya.echo.utils.ContextUtils.getSettings
import dev.brahmkshatriya.echo.utils.ContextUtils.observe
import dev.brahmkshatriya.echo.utils.image.ImageUtils.findInMemory
import dev.brahmkshatriya.echo.utils.image.ImageUtils.getCachedDrawable
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadAsCircle
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadBlurred
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadWithThumb
import dev.brahmkshatriya.echo.utils.image.ImageUtils.playerCoverPx
import dev.brahmkshatriya.echo.utils.image.ImageUtils.warmMemoryCache
import dev.brahmkshatriya.echo.utils.ui.AnimationUtils.animateVisibility
import dev.brahmkshatriya.echo.utils.ui.AutoClearedValue.Companion.autoClearedNullable
import dev.brahmkshatriya.echo.utils.ui.CheckBoxListener
import dev.brahmkshatriya.echo.utils.ui.SimpleItemSpan
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.hideSystemUi
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isLandscape
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isRTL
import dev.brahmkshatriya.echo.utils.ui.UiUtils.setMarqueeText
import android.widget.TextView
import androidx.core.view.children
import dev.brahmkshatriya.echo.utils.ui.UiUtils.toTimeString
import dev.brahmkshatriya.echo.utils.ui.ViewPager2Utils.onFirstPageBackSwipe
import dev.brahmkshatriya.echo.utils.ui.ViewPager2Utils.registerOnUserPageChangeCallback
import dev.brahmkshatriya.echo.utils.ui.ViewPager2Utils.supportBottomSheetBehavior
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.activityViewModel

// The fraction of the player-sheet drag that each chrome fade occupies. The collapsed mini-bar fades
// OUT over the first CHROME_FADE_FRACTION of the drag; the expanded toolbar and controls fade IN over
// the last CHROME_FADE_FRACTION. At 1/3 that leaves a chrome-free middle third carried by the cover
// morph alone (PlayerTrackAdapter.updateCollapsed scales the cover linearly across the whole drag) —
// the shared element owns the handoff and the chrome clears at both ends.
//
// RETUNE HERE AND ONLY HERE. All THREE curves derive from this one value:
//   collapsed bar   : min(1, max(0, (collapsedOffset - (1 - F)) / F))   -> 1 at p=0,   0 from p=F
//   expanded chrome : 1 - min(1, collapsedOffset / F)                   -> 0 until p=1-F, 1 at p=1
//   page cover      : min(1, (1 - collapsedOffset) / (F / 2))           -> 0 at p=0,   1 from p=F/2
//                     [CORRECTED 2026-12-21] right-to-left only; otherwise see COVER_SWAP_FRACTION below.
// where p = playerSheetOffset (0 collapsed .. 1 expanded) and collapsedOffset = 1 - p in the drag arm.
// The third lives in PlayerTrackAdapter.updateCollapsed (the per-page cover is the adapter's to
// animate) and is why this constant is no longer private. It fades IN over the first HALF of the
// bar's fade-out window, deliberately faster than the bar fades out: the two cover images sit at
// the same place and the same size at p=0, so their alphas must sum to >= 1 through the overlap or
// the artwork goes briefly translucent. By p = F/2 the bar is still at ~0.5 and the page cover is
// already opaque, which is the state the rest of the drag has always been in.
// [CORRECTED 2026-12-21] "The same place and the same size" is true at p=0 ONLY. On the way there the page cover is larger and
// lower and the bar's cover sits above its slot, so this fade (Oct 19, 14d62917) showed the art twice, both see-through, for the
// last sixth of the collapse. See COVER_SWAP_FRACTION.
// Larger F = longer fades and a smaller gap; F = 1/2 closes the gap and the curves cross at p = 0.5.
// Avoid that: the two layouts put their text in different places, so blending both at 50% is
// double-exposure — the same artefact this replaced.
//
// WHAT THIS FIXED: the outgoing curve was `collapsedOffset * 2`, which fades over the WRONG HALF. The
// bar held FULL opacity for p in [0, 0.5] while the sheet and cover travelled half their distance, then
// overlapped the incoming toolbar over p in [2/3, 1]. Both directions ran it — the drag-down fix in
// e0a3e5df/f2b661b0 put collapse onto the same arm expand already used — which is why the morph read as
// the collapsed bar OVERLAYING the expanded player rather than morphing into it, in BOTH directions.
//
// ⚠️ DO NOT "fix" the `* 2` translation parallax that accompanies these fades. It is deliberate and
// consistent across all four animated groups (bar, bgCollapsed, toolbar, controls): the outgoing element
// clears its slot faster than the container moves. It looks like a retuning candidate now that the alpha
// has changed, and it is not — the old artefact (an opaque bar sitting ~64dp above its slot at mid-drag)
// was an ALPHA problem wearing a translation costume. With the fade ending at p = F the bar is never
// seen further than 2 * collapseHeight * F from its slot and reads as a normal slide-and-fade exit.
// Retune F, not the 2.
internal const val CHROME_FADE_FRACTION = 1f / 3f

// [2026-12-21] ONE COVER AT A TIME: below this share of the drag the bar's cover is on and the page cover fades over it; above it
// only the page cover shows, solid. At 2% the two differ by a few dp, so the change does not read as two covers.
// ⚠️ THE PAGE COVER MUST STILL REACH 0 AT p=0: that is the Oct 19 fix (14d62917), which keeps the pager's other songs from
// flashing through the collapsed bar.
// Used by PlayerFragment's updateCollapsed (the bar's cover) and PlayerTrackAdapter's (the page cover): change them together.
// The curve has no direction, so expanding uses it too.
// RIGHT-TO-LEFT KEEPS THE OLD CURVE: there the page cover lands on the left and the bar's cover is on the right (read from the
// layout, not seen on a device), so a quick swap would jump across the bar.
internal const val COVER_SWAP_FRACTION = 0.02f

class PlayerFragment : Fragment() {
    // ⚠⚠ `binding != null` IS NOT AN ATTACHMENT PROXY. READ THIS BEFORE WRITING ANOTHER
    // `binding?.foo ?: return` GUARD — the shape is used widely in this file and it is weaker than it looks.
    // PROVEN BY A CRASH, not argued: the build-1084 fatal in configurePlayerControls' submitList callback
    // reached Fragment.requireContext() and threw "Fragment not attached to a context" — which it could
    // only do AFTER passing `val viewPager = binding?.viewPager ?: return@submitList` on the line above.
    // So binding was NON-NULL while the fragment was DETACHED.
    // WHAT THE GUARD ACTUALLY BUYS: it proves the VIEW still exists (autoClearedNullable clears it at
    // onDestroyView), which is enough to touch views and to read View.getContext(). IT PROVES NOTHING ABOUT
    // THE FRAGMENT being attached, so it does not make requireContext(), requireActivity(),
    // getViewLifecycleOwner() or any other require*/Fragment-host call safe. If you need a Context in a
    // callback that may run late, take it from a VIEW you have already null-checked.
    private var binding by autoClearedNullable<FragmentPlayerBinding>()
    private val viewModel by activityViewModel<PlayerViewModel>()
    private val uiViewModel by activityViewModel<UiViewModel>()
    private val adapter by lazy {
        PlayerTrackAdapter(uiViewModel, viewModel.playerState.current, adapterListener)
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?,
    ): View {
        binding = FragmentPlayerBinding.inflate(inflater, container, false)
        return binding!!.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val binding = binding!!
        binding.viewPager.supportBottomSheetBehavior()
        setupPlayerMoreBehavior(uiViewModel, binding.playerMoreContainer)
        configureOutline(binding.root)
        configureCollapsing(binding)
        configureColors()
        configurePlayerControls()
        configureBackgroundPlayerView()
    }

    // Wave motion follows the SAME discipline as the Ken Burns background below: a lifecycle pair plus the
    // playerSheetState observer, with a third condition (isPlaying) that Ken Burns does not have.
    // The "on" values are captured from the inflated view rather than duplicated as constants here, so the
    // style stays the single source of truth for amplitude and speed.
    private var waveSpeedPx = -1
    private var waveAmplitudePx = -1
    // NOT Fragment.isResumed: that reports mState and its value during onPause is an ordering detail
    // of FragmentStateManager. This is our own flag, set explicitly either side.
    private var waveResumed = false

    // [2026-12-22] The wave is flat while a finger drags the seek bar, as on the Android lock screen's media bar.
    // seekDragOrigin is null when no finger is on the bar, NaN from touch-down until the first value it sets, then
    // that value. seekDragging turns true once the thumb has moved more than the system touch slop from there, so a
    // tap (one jump, then lift) never flattens the wave. Set only between the Slider's onStartTrackingTouch and
    // onStopTrackingTouch, which the Slider calls for touch alone (Material 1.14.0, BaseSlider.onTouchEvent): D-pad
    // and accessibility seeks change the value without them and leave the wave as it is.
    private var seekDragOrigin: Float? = null
    private var seekDragging = false

    private fun onSeekTouchValue(slider: Slider, value: Float) {
        val origin = seekDragOrigin ?: return
        if (seekDragging) return
        if (origin.isNaN()) {
            seekDragOrigin = value
            return
        }
        val movedPx = abs(value - origin) / (slider.valueTo - slider.valueFrom) * slider.trackWidth
        if (movedPx <= ViewConfiguration.get(slider.context).scaledTouchSlop) return
        seekDragging = true
        updateWaveMotion()
    }

    private fun endSeekDrag() {
        seekDragOrigin = null
        if (!seekDragging) return
        seekDragging = false
        updateWaveMotion()
    }

    // Read the gating note in styles.xml (EchoLinearProgressIndicator.Wavy) before changing this.
    // Short version: the phase animator is never cancelled and does not need to be. setWaveSpeed(0)
    // stops every invalidation, and setWaveAmplitude(0) trips the hasWavyEffect gate so flattening on
    // pause IS the stop. Do not "fix" this by reaching for the animator.
    private fun updateWaveMotion() {
        val wave = binding?.playerControls?.seekWaveBar ?: return
        if (waveSpeedPx < 0) {
            waveSpeedPx = wave.waveSpeed
            waveAmplitudePx = wave.waveAmplitude
        }
        // playWhenReady, NOT Current.isPlaying. isPlaying is `player.isPlaying && state == READY`, and
        // Media3's own isPlaying additionally requires playbackSuppressionReason == NONE — so it goes
        // FALSE on buffering, on any seek that rebuffers, and on every track transition. Gating on it
        // flattened the wave on all of those and left it flat until an unrelated event happened to run
        // this again. playWhenReady tracks the player's INTENT and only changes on a real pause.
        // MainActivity:109 picked the same signal for keepScreenOn, with the same reasoning.
        val playing = viewModel.playWhenReady.value
        val expanded = uiViewModel.playerSheetState.value == STATE_EXPANDED
        // Amplitude tracks PLAYING only: a paused player shows a flat line, which is what the system
        // media notification does. Speed additionally requires the wave to be on screen and the fragment
        // resumed — collapsed is the one state the library does not handle for us, because the sheet's
        // views stay attached and window-visible when it slides down.
        // [2026-12-22] A drag flattens and stops it the same way a pause does (seekDragging).
        val waving = playing && !seekDragging
        wave.waveAmplitude = if (waving) waveAmplitudePx else 0
        wave.waveSpeed = if (waving && expanded && waveResumed) waveSpeedPx else 0
    }

    override fun onPause() {
        super.onPause()
        waveResumed = false
        // [2026-12-22] The view can go away mid-drag without an onStopTrackingTouch, which would leave the wave flat.
        endSeekDrag()
        updateWaveMotion()
        binding?.bgImage?.pause()
    }

    override fun onResume() {
        super.onResume()
        waveResumed = true
        updateWaveMotion()
        if (uiViewModel.playerSheetState.value == STATE_EXPANDED)
            binding?.bgImage?.resume()
    }

    private val collapseHeight by lazy {
        resources.getDimension(R.dimen.collapsed_cover_size).toInt()
    }

    private fun configureOutline(view: View) {
        val padding = 8.dpToPx(requireContext())
        var currHeight = collapseHeight
        var currRound = padding.toFloat()
        var currRight = 0
        var currLeft = 0
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(
                    currLeft, 0, currRight, currHeight, currRound
                )
            }
        }
        view.clipToOutline = true

        var leftPadding = 0
        var rightPadding = 0

        val maxElevation = 4.dpToPx(requireContext()).toFloat()
        fun updateOutline() {
            val offset = max(0f, uiViewModel.playerSheetOffset.value)
            val inv = 1 - offset
            view.elevation = maxElevation * inv
            currHeight = collapseHeight + ((view.height - collapseHeight) * offset).toInt()
            // Full-width collapsed mini-bar minus the 8dp card inset, but still respecting the
            // start/end insets — flush to the screen edge in portrait, and flush to the nav-rail's
            // right edge in landscape (combined.start carries the rail width). Corner radius
            // (currRound) is intentionally left untouched.
            currLeft = (leftPadding * inv).toInt()
            currRight = view.width - (rightPadding * inv).toInt()
            currRound = max(padding * inv, padding * uiViewModel.playerBackProgress.value * 2)
            view.invalidateOutline()
        }
        observe(uiViewModel.combined) {
            leftPadding = if (view.context.isRTL()) it.end else it.start
            rightPadding = if (view.context.isRTL()) it.start else it.end
            updateOutline()
        }
        observe(uiViewModel.playerBackProgress) { updateOutline() }
        observe(uiViewModel.playerSheetOffset) { updateOutline() }
        view.doOnLayout { updateOutline() }
    }

    private fun configureCollapsing(binding: FragmentPlayerBinding) {
        binding.playerCollapsedContainer.root.clipToOutline = true

        val collapsedTopPadding = 8.dpToPx(requireContext())
        var currRound = collapsedTopPadding.toFloat()
        var currTop = 0
        var currBottom = collapseHeight
        var currRight = 0
        var currLeft = 0

        val view = binding.viewPager
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(
                    currLeft, currTop, currRight, currBottom, currRound
                )
            }
        }
        view.clipToOutline = true

        val extraEndPadding = 108.dpToPx(requireContext())
        var leftPadding = 0
        var rightPadding = 0
        val isLandscape = requireContext().isLandscape()
        val isRtl = requireContext().isRTL()
        fun updateCollapsed() {
            // The `playerSheetOffset >= 1f` conjunct is the TWIN of the one in
            // PlayerTrackAdapter.updateCollapsed - see the long note there for the full reasoning.
            // Short version: playerSheetState is a SETTLED-STATES-ONLY signal (UiViewModel gates its write
            // with `if (!isFinalState(newState)) return`), so it still reads EXPANDED for the whole of a
            // collapse drag. Keying on state alone sent every frame into the EXPANDED arm, where `offset`
            // comes from moreSheetOffset - 0 with Up Next closed - so alphaInv stayed 1 and the expanded
            // header ("Playing From", the context title, the extension icon) slid down with the sheet at
            // FULL OPACITY instead of fading out, while the cover morphed correctly.
            // ⚠️ THERE ARE TWO updateCollapsed() FUNCTIONS. The adapter's animates the per-page cover; this
            // one animates the real collapsed bar, bgCollapsed, the toolbar and playerControls. Fixing one
            // fixes half the morph - that is exactly what happened on 2026-08-26, and why the cover
            // morphed while the header did not. Change them together.
            // Hoisted so the branch below and currTop at the bottom of this function test the SAME value.
            // Reading playerSheetOffset separately at each site would let them disagree: `observe` collects
            // a CONFLATED StateFlow off a coroutine resumption, not synchronously inside onSlide's frame.
            val playerFullyExpanded = uiViewModel.playerSheetOffset.value >= 1f
            val (collapsedY, offset, collapsedOffset) = uiViewModel.run {
                if (playerSheetState.value == STATE_EXPANDED && playerFullyExpanded) {
                    val offset = moreSheetOffset.value
                    Triple(systemInsets.value.top, offset, if (isLandscape) 0f else offset)
                } else {
                    val offset = 1 - max(0f, playerSheetOffset.value)
                    Triple(-collapsedTopPadding, offset, offset)
                }
            }
            val collapsedInv = 1 - collapsedOffset
            // Outgoing chrome. collapsedOffset counts DOWN from 1 as the sheet expands, so the drag-space
            // window [0, F] maps to [1, 1 - F] here. Derived from CHROME_FADE_FRACTION - retune there.
            val collapsedAlpha = min(
                1f, max(0f, (collapsedOffset - (1f - CHROME_FADE_FRACTION)) / CHROME_FADE_FRACTION)
            )
            binding.playerCollapsedContainer.root.run {
                // The `* 2` parallax is deliberate and is NOT a retuning candidate now that the alpha
                // curve has moved - see the warning on CHROME_FADE_FRACTION before touching it.
                translationY = collapsedY - collapseHeight * collapsedInv * 2
                alpha = collapsedAlpha
                // Mirrors the `isVisible = offset < 1` on the expanded chrome below. Without it the bar
                // keeps translating (invisibly) for the remaining 1 - F of the drag after its fade ends.
                isVisible = collapsedAlpha > 0f
                translationZ = -1f * collapsedInv
            }
            // [2026-12-21] The bar's cover only, not its text: see COVER_SWAP_FRACTION.
            binding.playerCollapsedContainer.collapsedTrackCover.alpha =
                if (isRtl || collapsedInv < COVER_SWAP_FRACTION) 1f else 0f
            binding.bgCollapsed.run {
                translationY = collapsedY - collapseHeight * collapsedInv * 2
                // Scrim ceiling stays 0.5 (was `min(1f, collapsedOffset * 2) - 0.5f`, which clamped its
                // negative tail to 0). Only the window moves, so the scrim cannot outlive the bar above it.
                alpha = 0.5f * collapsedAlpha
            }
            // Incoming chrome - the mirror of collapsedAlpha, fading in over the LAST CHROME_FADE_FRACTION.
            val alphaInv = 1 - min(1f, offset / CHROME_FADE_FRACTION)
            binding.expandedToolbar.run {
                translationY = collapseHeight * offset * 2
                alpha = alphaInv
                isVisible = offset < 1
                translationZ = -1f * offset
            }
            binding.playerControls.root.run {
                translationY = collapseHeight * offset * 2
                alpha = alphaInv
                isVisible = offset < 1
            }
            currTop = uiViewModel.run {
                // Same conjunct as the branch above, same reason: on a collapse drag playerSheetState still
                // reads EXPANDED for the whole gesture, so keying on state alone fed the ramp below the
                // EXPANDED inset for the last quarter of the drag and then SNAPPED it to 0 when the flow
                // finally settled to COLLAPSED. Drag-up, starting from COLLAPSED, always read 0 - the jump
                // was collapse-only.
                //
                // ⚠️ NOT DEAD CODE. Keying reachability on the player sheet alone concludes this arm is
                // unused, because the ramp is non-zero only for collapsedOffset > 0.75 while the conjunct
                // needs playerSheetOffset >= 1f (collapsedOffset -> 0). It is reachable via UP NEXT: in the
                // EXPANDED arm collapsedOffset is moreSheetOffset, so dragging Up Next past 75% open over a
                // fully expanded player lands here. Portrait only - the EXPANDED arm pins collapsedOffset to
                // 0f in landscape. Do not collapse this to a constant 0.
                val top = if (playerSheetState.value != STATE_EXPANDED || !playerFullyExpanded) 0
                else collapsedTopPadding + systemInsets.value.top
                (top * max(0f, (collapsedOffset - 0.75f) * 4)).toInt()
            }
            val bot = currTop + collapseHeight
            currBottom = bot + ((view.height - bot) * collapsedInv).toInt()
            currLeft = (leftPadding * collapsedOffset).toInt()
            currRight = view.width - (rightPadding * collapsedOffset).toInt()
            currRound = collapsedTopPadding * collapsedOffset
            view.invalidateOutline()
        }

        view.doOnLayout { updateCollapsed() }
        observe(uiViewModel.combined) {
            val system = uiViewModel.systemInsets.value
            binding.constraintLayout.applyInsets(system, 64, 0)
            binding.expandedToolbar.applyInsets(system)
            val insets = uiViewModel.run {
                if (playerSheetState.value == STATE_EXPANDED) system
                else getCombined()
            }
            // Collapsed mini-player always uses getCombined() (rail included), NOT the STATE_EXPANDED-
            // gated `insets`: on rotate-while-expanded → collapse, `combined` last emits while EXPANDED
            // (gate picks rail-less `system`) and collapsing never re-emits it, so the bar kept a zero
            // rail inset and overlapped the rail. The container is alpha=0 whenever landscape+expanded
            // (configureCollapsing's updateCollapsed pins collapsedOffset to 0f in landscape, so
            // collapsedAlpha is 0), so carrying the rail inset while expanded is inert. The gate stays for
            // the playerControls.root.applyHorizontalInsets call just below, which needs `system` for its
            // expanded end-inset.
            binding.playerCollapsedContainer.root.applyHorizontalInsets(uiViewModel.getCombined())
            binding.playerControls.root.applyHorizontalInsets(
                insets,
                requireActivity().isLandscape()
            )
            val left = if (requireContext().isRTL()) system.end + extraEndPadding else system.start
            // [2026-12-21] No collapsedTopPadding on the left: it was the old inset card's margin, left behind when the bar went full
            // width (4be12e0d, Jul 1), and it cut 8dp off the landing page cover. The bar's cover underneath hid that until
            // COVER_SWAP_FRACTION. The right side has no cover to cut and is unchanged, as is right-to-left.
            leftPadding = if (isRtl) collapsedTopPadding + left else left
            val right = if (requireContext().isRTL()) system.start else system.end + extraEndPadding
            rightPadding = collapsedTopPadding + right
            // Landscape/rail: after rotation the viewPager cover isn't settled to its landscape
            // geometry when this fires, so a synchronous updateCollapsed() would read stale
            // cover.left/height and land the morph wrong (art/title overlap). Defer to the next
            // layout so it reads settled geometry. (Gate is isLandscape — NOT it.bottom, because
            // here `it` is uiViewModel.combined, whose bottom carries playerInsets and is never 0
            // in landscape.) Portrait keeps the synchronous path unchanged.
            if (isLandscape) {
                binding.viewPager.doOnNextLayout { updateCollapsed(); adapter.insetsUpdated() }
            } else {
                updateCollapsed()
                adapter.insetsUpdated()
            }
        }

        observe(uiViewModel.moreSheetOffset) {
            updateCollapsed()
            adapter.moreOffsetUpdated()
        }
        observe(uiViewModel.playerSheetOffset) {
            updateCollapsed()
            adapter.playerOffsetUpdated()

            viewModel.browser.value?.volume = 1 + min(0f, it)
            if (it < 1)
                requireActivity().hideSystemUi(false)
            else if (uiViewModel.playerBgVisible.value)
                requireActivity().hideSystemUi(true)
        }

        observe(uiViewModel.playerSheetState) {
            updateCollapsed()
            if (isFinalState(it)) adapter.playerSheetStateUpdated()
            if (it == STATE_COLLAPSED) emit(uiViewModel.playerBgVisible, false)
            when (it) {
                STATE_EXPANDED -> binding.bgImage.resume()
                else -> binding.bgImage.pause()
            }
            updateWaveMotion()
            // Canvas/video is fullscreen-only — re-run applyPlayer() for the new sheet state: on collapse it
            // DETACHES the video surface (playerView.player = null) so the Canvas/video stops rendering in the
            // mini-bar (surface-only — audio keeps playing via the service player); on expand it re-attaches
            // and shows it. Same transition as the KenBurns pause above. playerSheetState only emits final
            // states (HIDDEN/COLLAPSED/EXPANDED), so this fires once per settle — no mid-drag churn.
            applyPlayer()
        }
        binding.playerControls.root.doOnLayout {
            uiViewModel.playerControlsHeight.value = it.height
            adapter.playerControlsHeightUpdated()
        }
        var bgBackCallback: OnBackPressedCallback? = null
        observe(uiViewModel.playerBgVisible) { visible ->
            binding.viewPager.isUserInputEnabled = !visible
            binding.fgContainer.animateVisibility(!visible)
            binding.playerMoreContainer.animateVisibility(!visible)
            bgBackCallback?.remove()
            bgBackCallback = null
            if (visible) {
                // [2026-11-15] PREDICTIVE BACK: the controls fade back in with the swipe; release hides the background as
                // before, and a cancelled swipe fades them out again. On release, the observer above calls animateVisibility
                // (true) on views this already made visible, so it only sets alpha to 1 (AnimationUtils.animateVisibility's
                // else branch). A TV remote's Back gets no started/progressed calls (inference), so the usual fade runs.
                // UiViewModel.backPressCallback's playerBgVisible return keeps the player sheet still meanwhile.
                bgBackCallback = object : OnBackPressedCallback(true) {
                    private val controls get() = listOf(binding.fgContainer, binding.playerMoreContainer)
                    override fun handleOnBackStarted(backEvent: BackEventCompat) {
                        controls.forEach {
                            it.animate().cancel()
                            it.alpha = 0f
                            it.isVisible = true
                        }
                    }

                    override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                        controls.forEach { it.alpha = backEvent.progress }
                    }

                    override fun handleOnBackCancelled() {
                        controls.forEach { view ->
                            view.animate().alpha(0f).withEndAction {
                                if (uiViewModel.playerBgVisible.value) view.isVisible = false
                            }
                        }
                    }

                    override fun handleOnBackPressed() {
                        uiViewModel.changeBgVisible(false)
                    }
                }.also {
                    requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, it)
                }
            }
        }
        binding.bgPanel.configureClicking(adapterListener, uiViewModel)
        binding.expandedToolbar.setNavigationOnClickListener {
            uiViewModel.collapsePlayer()
        }
    }

    private val adapterListener = object : PlayerTrackAdapter.Listener {
        override fun onClick(): Unit = uiViewModel.run {
            if (playerSheetState.value != STATE_EXPANDED) changePlayerState(STATE_EXPANDED)
            else {
                if (moreSheetState.value == STATE_EXPANDED) {
                    changeMoreState(STATE_COLLAPSED)
                    return
                }
                val shouldBeVisible = !playerBgVisible.value
                if (shouldBeVisible) {
                    val binding = binding ?: return@run
                    if (binding.bgImage.drawable == null && !binding.playerView.player.hasVideo())
                        return
                    changeMoreState(STATE_COLLAPSED)
                }
                changeBgVisible(shouldBeVisible)
            }
        }

        override fun onStartDoubleClick() {
            viewModel.seekToAdd(-10000)
        }

        override fun onEndDoubleClick() {
            viewModel.seekToAdd(10000)
        }
    }

    private var isInitialLoad = true
    private var pendingPageScroll: Runnable? = null
    private fun configurePlayerControls() {
        val viewPager = binding!!.viewPager
        viewPager.adapter = adapter
        (viewPager.getChildAt(0) as? RecyclerView)?.itemAnimator = null
        // Backward swipe on page 0 - the one gesture ViewPager2 cannot report. Routed to the
        // always-previous command rather than to viewModel.previous(), and it never touches the page
        // position. See ViewPager2Utils.onFirstPageBackSwipe.
        viewPager.onFirstPageBackSwipe { viewModel.previousTrack() }
        viewPager.registerOnUserPageChangeCallback { pos, isUser ->
            val curr = viewModel.playerState.current.value
            val index = curr?.let { c -> viewModel.queue.indexOfFirst { it.mediaId == c.mediaItem.mediaId } } ?: -1
            if (index != pos && isUser) viewModel.seek(pos)
        }

        // ⚠⚠ TWO KNOWN DEFECTS IN HERE, BOTH PARKED ON PURPOSE 2026-10-19, AND NEITHER
        // IS VISIBLE TODAY. They were diagnosed chasing a mini-bar flash on tapping an EARLIER track
        // in the playing playlist; that flash was fixed STRUCTURALLY instead, by taking the per-page
        // cover out of the collapsed bar (PlayerTrackAdapter.updateCollapsed's cover alpha). Both
        // defects survive, and both are now page-position bookkeeping with nothing painting from it
        // while collapsed. Read both before "fixing" either, because each one's obvious fix is
        // wrong in the presence of the other.
        //
        // 1. THE `abs(index - current) <= 1` GATE CAN COMPARE AGAINST A STALE PAGE. Read from
        //    ViewPager2 1.1.0-beta02 (identical in 1.0.0): its adapter observer funnels
        //    onItemRangeInserted/Removed/Changed into onChanged() (ViewPager2.java:1617+), which does
        //    only `mCurrentItemDirty = true` plus a scroll-adapter notify (:141-144); and
        //    updateCurrentItem() (:544-561) NEVER WRITES mCurrentItem - it dispatches
        //    onPageSelected(snapPosition) and clears the flag. So after a DiffUtil insert at the
        //    front, RecyclerView keeps the anchored view on screen (the rendered page moves by the
        //    insert size) while getCurrentItem() still returns the old number. `current` below is
        //    that number, so the gate can read a distance of 0 when the rendered distance is N, let
        //    smooth=true through, and smoothScrollToPosition then animates from the RENDERED
        //    position across every page in between (:665-670 even pre-jumps to +-3 first).
        //    A front REMOVAL is harmless for the opposite reason: it moves the anchor TOWARD the
        //    number mCurrentItem already holds, so the gate happens to be honest.
        // 2. THE TWO SOURCES BELOW ARE DIFFERENTLY TIMED, SO A SUBMIT CAN STRADDLE A GENERATION.
        //    `capturedCurrent` is fresh; `viewModel.queue` is written 50 ms after the last timeline
        //    change (PlayerEventListener.emitFullQueue) and lags it. The current collector calls
        //    submit() on EVERY Current change (transition, isLoaded, isPlaying), so several submits
        //    land inside that window. On a replacement whose new list CONTAINS the old current -
        //    which is exactly a tap earlier in the same playlist - indexOfFirst finds that old
        //    current at a far index and the pager is committed there, then committed back to 0 when
        //    Current catches up. The [CORRECTED 2026-10-16] note below fixed the second derivation
        //    inside the posted runnable; the straddle between these two lines is still here.
        // ⚠️ WHAT WOULD REOPEN THEM: anything that paints from the ViewPager while the
        // player is collapsed. That is the structural condition the fix removed, and it is also what
        // the 2026-08-24/29 record asked for after this per-page structure had caused three bugs
        // (index, bookkeeping, paint). If a fourth painter is added, fix 1 and 2 first.
        fun submit() {
            val capturedCurrent = viewModel.playerState.current.value
            // `submitted` is the EXACT instance handed to submitList, so the index computed below and
            // the list the adapter receives provably come from one generation. Do not re-read
            // viewModel.queue inside the callback: it can advance a generation (emitFullQueue writes 50ms
            // after a timeline change) while the adapter still holds this one, and an index from one
            // generation applied to another is off by however many tracks were removed in between.
            val submitted = viewModel.queue
            val capturedIndex = capturedCurrent?.let { c ->
                submitted.indexOfFirst { it.mediaId == c.mediaItem.mediaId }.takeIf { it != -1 }
            }
            adapter.submitList(submitted) {
                val index = capturedIndex ?: return@submitList
                val viewPager = binding?.viewPager ?: return@submitList
                val current = viewPager.currentItem
                // Only smooth-scroll when frames will actually be delivered to THIS window. A smooth
                // scroll is driven by Choreographer frames; a NON-smooth setCurrentItem commits via the
                // LayoutManager's pending scroll (scrollToPosition when laid out, mPendingCurrentItem when
                // not), applied on the next layout pass — no frames needed — so the correct page renders
                // with no stale frame. Visible advances keep the animated ±1 behavior.
                //
                // TWO CONDITIONS, AND THE SECOND WAS MISSING UNTIL 2026-09-03.
                //   displayOn  — the screen is producing frames at all. DOZE / DOZE_SUSPEND / OFF all
                //                correctly read as "no frames". DisplayManager rather than
                //                Context.getDisplay, which is API 30+ and we ship 24.
                //   isResumed  — frames are being delivered to US. A BACKGROUNDED app with the display
                //                fully on is the case displayOn alone gets wrong: the display is on and
                //                frames flow — to the foreground app. This window gets none.
                //
                // ⚠️ THE DISPLAY-ONLY GATE WAS VALIDATED FOR SCREEN-OFF ONLY. The 2026-08-24 measurement
                // cited below ran over eight consecutive SCREEN-OFF auto-advances. It never exercised
                // backgrounded-with-display-on, and that is the door it left open. Do not cite it as
                // general validation of this gate. (It is also recorded ONLY in comments — both Aug 24
                // commits, b33c4207 and 172f1edb, have empty message bodies. Treat accordingly.)
                //
                // What goes wrong without isResumed, READ FROM ViewPager2 1.1.0-beta02 SOURCE (identical
                // in 1.0.0 — setCurrentItemInternal and updateCurrentItem are byte-identical across both,
                // so the transitive version does not matter):
                //   1. ViewPager2.java:649 sets `mCurrentItem = item` IMMEDIATELY, before any scrolling.
                //      getCurrentItem() returns the target whether or not a frame is ever drawn.
                //   2. ScrollEventAdapter.notifyProgrammaticScroll sets STATE_IN_PROGRESS_SMOOTH_SCROLL and
                //      dispatches SCROLL_STATE_SETTLING. Only resetState() clears that, and it is reached
                //      solely from onScrolled/onScrollStateChanged — i.e. only if the scroll progresses.
                //   3. The ONLY layout-time reconciler is ViewPager2.java:538 `if (mCurrentItemDirty)
                //      updateCurrentItem()`. It runs the WRONG WAY (:543-561 pushes the RENDERED snap
                //      position into mCurrentItem; it never scrolls toward mCurrentItem), and it is gated
                //      on `getScrollState() == SCROLL_STATE_IDLE` at :555 — false while SETTLING. It then
                //      clears mCurrentItemDirty at :560 REGARDLESS, consuming its own trigger.
                //   4. It is self-latching: ViewPager2.java:640 returns early on
                //      `item == mCurrentItem && smoothScroll`, so no later smooth setCurrentItem for the
                //      same page can re-drive it.
                // Net: logical page desyncs from the rendered page, permanently, with nothing to fix it —
                // no bind, no cover request, and the old holder keeps its old drawable.
                //
                // ⚠️ THE ESCAPE IS setCurrentItem(index, FALSE), NOT A currentItem COMPARISON. With state
                // SETTLING, smooth=false passes BOTH guards (:636 needs isIdle(), false; :640 needs
                // smoothScroll, false) and reaches :682 mRecyclerView.scrollToPosition(item), a pending
                // position applied on the next layout with no frames required. But `if (vp.currentItem !=
                // index)` is FALSE in the stalled state — mCurrentItem was set at step 1 — so a guarded
                // re-commit is a NO-OP in exactly the scenario it looks like it fixes. That is what the
                // 2026-07-28 onResume pre-draw block (cf60b564, reverted 2026-07-30 by 60ab8d0c) did; it
                // could never have fixed this bug. Do not reinstate it in that shape.
                //
                // Asymmetry that justifies erring conservative: smooth=false is ALWAYS correct — the
                // non-smooth path commits the same page through the LayoutManager — so a false negative
                // costs only an animation, while a false positive leaves the page stale until the user
                // interacts. NO PATH REQUIRES the animated variant: the user-drag path never comes through
                // here (it is ViewPager2's own touch handling), and every caller of submit() wants the
                // page committed, not animated. This flag is the ONLY thing changed; the writers of the
                // page position are untouched, which is what the reverted pre-draw re-commit got wrong (it
                // added a third writer and produced a permanent one-behind).
                // ⚠⚠ viewPager.context, NEVER requireContext() — THIS LINE WAS A FATAL CRASH ON BUILD 1084.
                // "IllegalStateException: Fragment not attached to a context", Fragment.requireContext at
                // configurePlayerControls$submit$lambda, reached from AsyncListDiffer.onCurrentListChanged
                // -> latchList -> Handler. AsyncListDiffer diffs OFF-THREAD and posts the commit callback
                // back to the main looper; the fragment detached inside that window and the callback then
                // asked the Fragment for a Context. View.getContext() never throws and is the same Activity
                // context, and `viewPager` is already non-null here — so this reads the display exactly as
                // before with no attachment dependency.
                // ⚠️ THE READ STAYS INSIDE THE CALLBACK. DO NOT HOIST IT INTO submit() FOR TIDINESS — that
                // would sample the screen BEFORE the off-thread diff, and a stale displayOn=true is exactly
                // the false positive that produces a stale page.
                // AND displayOn EXISTS BECAUSE AN ACTIVITY-STATE PROXY WAS ALREADY TRIED AND FOUND WRONG.
                // The gate used to read `started && !isInitialLoad && abs(index - current) <= 1`. A POWER
                // BUTTON drives the Activity to STOPPED promptly, so `started` went false and the page
                // committed instantly — fine. A NATURAL TIMEOUT dims the display FIRST and the Activity may
                // still report STARTED while frames have stopped: `started` stayed true, the smooth scroll
                // waited on Choreographer frames that never came, and ViewPager2's logical mCurrentItem
                // desynced from the rendered page with nothing pending to reconcile it. Reading the DISPLAY
                // is the fix for that, and reading it LATE is what keeps it true. A hoist reintroduces the
                // same class of staleness the read was added to remove.
                //
                // ⚠️ CONFIRMED SAFE ON A DETACHED-ACTIVITY CONTEXT, which is the one link this fix depends
                // on. View.getContext() on a detached fragment returns the Context the view was inflated
                // with — possibly a destroyed Activity or a ContextThemeWrapper around one. That is fine:
                // AOSP's DisplayManager constructor is `mContext = context; mGlobal =
                // DisplayManagerGlobal.getInstance();` and getDisplay(int) delegates to that PROCESS-WIDE
                // singleton, not to per-Context state — the Context is used for resources/user-id, not for
                // display enumeration. So the state read is real regardless of the Activity's condition.
                // Belt and braces anyway: the chain below is null-safe and a null service yields
                // displayOn=false, which is the CONSERVATIVE value (smooth=false is always correct — see
                // the asymmetry note). The worst case degrades to an un-animated commit, never a stale page.
                //
                // ⚠️ THIS CHANGES *WHERE THE CONTEXT COMES FROM*, NOT *WHEN THE WRITE HAPPENS* — stated
                // explicitly because "we changed the submit callback" is alarming on this surface. The page
                // position has THREE independent writers racing the async adapter: current.value (async),
                // viewModel.queue (synchronous), and adapter.currentList (async DiffUtil commit, lagging
                // both), and this file has a history of one-behind bugs from exactly that. Nothing here
                // adds, removes or reorders a writer: the same callback fires at the same moment, computes
                // the same boolean from the same display, and calls the same setCurrentItem with the same
                // index. Only the source of the Context object changed.
                //
                // ⚠️ WHY NOT THE TWO OBVIOUS GUARDS — both were considered and both are WORSE THAN THE CRASH:
                //   `context ?: return@submitList` and an `isAdded` check stop the throw by SKIPPING THE
                //   PAGE COMMIT, which is the entire purpose of this callback. A fragment that detaches and
                //   reattaches then sits on the WRONG PAGE, silently — a worse bug than a crash, because
                //   nothing reports it. The commit must still happen; only the Fragment dependency goes.
                //   `viewLifecycleOwner` is not merely insufficient here, it is INAPPLICABLE: this is a
                //   Handler-posted diff callback, not a coroutine, and no lifecycle scope governs it. (That
                //   distinction matters because the ~25 observe() calls in this file bound to the Fragment
                //   rather than viewLifecycleOwner ARE a real and separate family — same symptom, different
                //   mechanism. Do not fix this one by reaching for that one's tool.)
                //
                // ⚠️ WHY THE SIBLING CRASH'S REJECTION DOES NOT TRANSFER — THE MECHANISM IS ABSENT HERE, NOT
                // MERELY UNLIKELY. The same exception at PlayerTvFragment.configureColors (:290) was fixed
                // WITHOUT hoisting the context, because that callback wrote uiViewModel.playerColors —
                // ACTIVITY-SCOPED, survives recreate — so a silent guard let it write null, MainActivity
                // themed without the accent, and the next fragment's observer saw null != last accent and
                // called recreate() again: a loop. THIS callback writes only isInitialLoad (:565),
                // pendingPageScroll (:566) and ViewPager state — every one of which dies with the fragment
                // or the view. Nothing here outlives a recreate, so there is nothing to feed a loop.
                // Inherit the caution only where the write is; do not inherit it as a rule.
                //
                // WHY STARTUP — A PROBABILITY AMPLIFIER, NOT A PRECONDITION. Keys: process_age_s 0, all ages
                // 0-1, restore_build_count 80, heap 26MB. Both factors peak in the same second: the FIRST
                // submit after a cold restore diffs an empty list against the WHOLE restored queue (the
                // longest off-thread window there is), and the accent path calls requireActivity().recreate()
                // (:1062, :1067) as the first track's colours arrive. INFERENCE, NOT PROOF: the keys
                // establish the WINDOW, not the CAUSE — a config change or process teardown would look
                // identical. The bug is reachable whenever a detach coincides with a commit; startup just
                // makes both likely at once.
                // Not a stale diff: AsyncListDiffer's mMaxScheduledGeneration means a SUPERSEDED diff
                // produces no callback at all, so this was the CURRENT diff. The fix is about attachment.
                //
                // POSITIVE EXAMPLE, ALREADY CORRECT: QueueFragment's commit callback (:114) uses only
                // `binding?.root?.scrollToPosition(...)` — null-safe binding read, no fragment API. That is
                // the shape a commit callback should have.
                val displayOn = viewPager.context.getSystemService(DisplayManager::class.java)
                    ?.getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON
                // ⚠⚠ ONE INDEX, TWO USES — `smooth` AND setCurrentItem MUST READ THE SAME
                // VARIABLE, AND THEY DID NOT UNTIL 2026-10-16. `smooth` is the only thing stopping a far
                // jump from ANIMATING through every intermediate page, and it was computed from `index`
                // while the call below passed a DIFFERENT index. Keep them on one name: if a future
                // change needs a different target, it must flow through `index` so this gate follows it.
                // [2026-11-19] SAME ART, NO SLIDE. Device test 2026-11-19, on Deezer, YouTube Music and OpenGonic: every
                // Next and natural advance slid the old cover off and the identical one in, which reads as a glitch (Spotify and
                // Apple Music leave identical art in place). So an adjacent move between two tracks with the same cover (equal
                // ImageHolder) or the same album (same extension and the same non-empty album id, because OpenGonic and YouTube
                // Music cover URLs can differ per track) takes the existing smooth=false path: the always-correct jump described
                // above, not a new one. It can only turn `smooth` off, never on, so a wrong verdict costs an animation at most.
                // Both tracks come from `submitted`, the list the adapter has committed, never from viewModel.queue, and the new
                // one is read at `index`, the same variable setCurrentItem uses (the 2026-10-16 rule). `current` can be a stale
                // page after a front insert (defect 1 above); then the outgoing track may be the wrong one, which again only
                // changes whether this move animates. index == current is left alone, so the many same-track submits (isLoaded,
                // isPlaying) still reach setCurrentItem exactly as before.
                val sameArt = index != current && submitted.getOrNull(current)?.let { outgoing ->
                    val old = outgoing.track
                    val new = submitted[index].track
                    (old.cover != null && old.cover == new.cover) ||
                        (outgoing.extensionId == submitted[index].extensionId &&
                            !old.album?.id.isNullOrEmpty() && old.album?.id == new.album?.id)
                } == true
                val smooth = displayOn && isResumed && !isInitialLoad && abs(index - current) <= 1 && !sameArt
                isInitialLoad = false
                if (!viewPager.isLaidOut) viewPager.setCurrentItem(index, smooth)
                else {
                    pendingPageScroll?.let { viewPager.removeCallbacks(it) }
                    val runnable = Runnable {
                        // ⚠⚠ [CORRECTED 2026-10-16] THE HAZARD FIRED. This read
                        // `viewModel.playerState.current.value`, re-derived a `liveIndex` from
                        // viewModel.queue at POST time, and passed THAT to setCurrentItem while `smooth`
                        // above was computed from `index`. The note here called it a KNOWN HAZARD "never
                        // observed to fire" and told the next reader to "take `index` and delete the
                        // re-derivation". That is now done.
                        // HOW IT PRESENTED: the full-screen player scrolled through many covers, sometimes
                        // BACKWARDS, at crossfade hand-offs on shuffled 97-100 track playlists — manual
                        // Next was always clean.
                        // WHY THE CROSSFADE AND NOT Next: a hand-off makes the main player the INCOMING
                        // leg, so Current changes several times while it buffers (transition, isLoaded,
                        // isPlaying — see PlayerState.Current), and each one calls submit(). Those submits
                        // STRADDLE the 50ms emitFullQueue write, which is the only writer of
                        // viewModel.queue. A manual Next is a single burst that finishes inside the 50ms,
                        // which is why it always agreed.
                        // WHY SHUFFLE AND A LONG QUEUE: the old note assumed the generations differ "by
                        // however many tracks were removed" — i.e. one. After a FRESH SHUFFLE they differ
                        // by a whole-queue REORDER (ShufflePlayer's rearrange removes and re-adds around
                        // current, and onTimelineChanged's emitFullQueue is NOT gated by isRearranging),
                        // so indexOfFirst in the older list returns an essentially arbitrary position in
                        // 0..96, in either direction. With `smooth` true for the OTHER index, ViewPager2
                        // animated the whole distance. That is the "many covers, sometimes backwards".
                        // ⚠️ THE 2026-08-24 "MEASUREMENT" NEVER COVERED THIS, which is why the
                        // hazard read as benign for seven weeks: it was eight consecutive SCREEN-OFF
                        // auto-advances — single-burst, inside the 50ms, no reorder, and `smooth` false
                        // with the display off. An absence of failures on one path was recorded as
                        // "never observed to fire" on all of them.
                        //
                        // ⚠⚠ AND THIS IS NOT THE JUL 13 REVERT BEING RE-ATTEMPTED — CHECKED
                        // BEFORE APPLYING, BECAUSE IT LOOKS EXACTLY LIKE IT. aecc6700 (Jul 13) shipped this
                        // same deletion and 25fae92a (Jul 14) reverted it for a one-behind cover on
                        // auto-advance. The difference is what `index` was: Jul 13 captured it via a
                        // Current.queueIndex() that PREFERRED Current.index and only fell back to mediaId,
                        // and the Aug 24-29 record attributes that one-behind to Current.index — on an
                        // auto-advance Current carries a POST-removal index while viewModel.queue is still
                        // PRE-removal for ~50ms, so it is off by one, behind. Jul 14 deleted queueIndex()
                        // and switched the capture to indexOfFirst { mediaId }, which is what submit() does
                        // today. Nothing in the record attributes that one-behind to removing liveIndex.
                        // So the reverted configuration was queueIndex() + no liveIndex; this one is
                        // indexOfFirst + no liveIndex, which has never shipped and does not contain the
                        // mechanism that was reverted.
                        // ⚠️ WHAT MAKES `index` SAFE HERE, and the property to preserve: it is
                        // captured in submit() from `submitted` — the exact list instance handed to
                        // submitList — and this runnable is posted from INSIDE the commit callback.
                        // AsyncListDiffer.latchList swaps mList and currentList and dispatches the
                        // notifyItem* calls BEFORE running that callback (recyclerview 1.4.0,
                        // AsyncListDiffer.java:360-370), and a superseded diff runs no callback at all
                        // (:347-353), so `index` provably points into the list the adapter has ALREADY
                        // committed. That is the Jul 28-30 / Aug 1 one-behind mechanism (an index applied
                        // to an uncommitted list) being structurally absent, not merely unlikely.
                        // DO NOT ADD A THIRD DERIVATION HERE. A later Current gets its own submit(),
                        // which captures a consistent pair and supersedes this runnable via the
                        // removeCallbacks above.
                        binding?.viewPager?.setCurrentItem(index, smooth)
                    }
                    pendingPageScroll = runnable
                    viewPager.post(runnable)
                }
            }
        }

        val binding = binding!!
        binding.playerControls.trackHeart.addOnCheckedStateChangedListener(likeListener)
        // Deliberately not using observe()/flowWithLifecycle here: that restarts collection
        // (and redelivers the StateFlow's current value) on every STARTED re-entry, which can
        // fire multiple times in quick succession during Activity recreation. This must collect
        // exactly once per Fragment instance since it drives non-idempotent side effects
        // (image load/dispose, page scroll).
        // PHONE-ONLY sheet-state driver. This is the sole place the sheet is shown or hidden IN RESPONSE TO
        // THE CURRENT TRACK on phone. It is NOT the only caller of changePlayerState — FragmentUtils drives
        // STATE_EXPANDED from notification and intent entry points, and this file does too on user actions —
        // so if you are chasing an unexpected expand, look there first; what this block owns is the
        // track-driven show/hide. The THIRD phone caller is MainActivity's gearhead launch block — a
        // `referrer?.host == "com.google.android.projection.gearhead"` check that asks for
        // STATE_EXPANDED from a coroutine after a hasSavedQueue stat, i.e. ASYNCHRONOUSLY and possibly
        // before the sheet has ever been measured. It is Android-Auto-specific and phone-live, so an
        // AA-shaped sheet bug belongs there as much as here.
        // MainActivity's current-observer, by contrast, does NOT participate here — it is TV-only, gated by
        // R.id.tvMiniPlayer (see MainActivity.setupTvMiniPlayer). TV uses PlayerTvFragment + tvMiniPlayer;
        // Android Auto has no Fragment at all. So changes in this block affect phone only.
        // Verified 2026-08-23, with commit references so this is checkable rather than folklore:
        // setupTvMiniPlayer() early-returns on `R.id.tvMiniPlayer ?: return` (that id exists only in
        // layout-land-television).
        // ⚠️ [CORRECTED 2026-10-11] THIS CLAIMED THE OBSERVER HAD BEEN GATED BY THAT
        // `R.id.tvMiniPlayer ?: return` "since the method was created in 75501299 (2026-05-26)". The
        // conclusion holds, the anchor did not. 75501299 created TWO methods, and at that commit this
        // observer (the one carrying the May isRestoringQueue guards) sat in setupTvNowPlaying(), which
        // early-returns on `R.id.nowPlayingRail ?: return`; it migrated into setupTvMiniPlayer later.
        // Read at 75501299 directly. So: TV-gated since 2026-05-26, by a DIFFERENT id in a DIFFERENT
        // method. Chased 2026-10-11 while auditing the "mini player drawn at the top" bug, where the
        // May guards had to be classified as live or dead and the citation was the only lead.
        // The RESUMED-gated STATE_COLLAPSED transition inside it was added LATER, in
        // d4c3b9bb (2026-06-08), whose session notes describe it as a PHONE cold-start fix ("blank Now
        // Playing bar") — but it went into the already-TV-gated method, so it has never executed on a
        // phone. Do not reason about phone sheet state from that guard. Approaching from the phone side
        // and assuming otherwise cost real debugging time on 2026-08-23; the mirror of this note, written
        // after the same mistake from the TV side, is at MainActivity:242-249.
        lifecycleScope.launch {
            viewModel.playerState.current.collectLatest {
                uiViewModel.run {
                    // Persistent transport bar (Spotify / YouTube Music / Apple Music model): the mini bar is
                    // shown whenever there is a current track and hidden ONLY when the queue empties. There is
                    // no dismiss gesture — the sheet is non-hideable while shown (applyPlayerBehaviorState).
                    // This is a pure current-STATE rule, not an edge: the first non-null emission shows
                    // COLLAPSED, so a cold-start restore (current is set before this Fragment subscribes) needs
                    // no prior null and no dependence on when the sheet settles. playerSheetState is read only
                    // to preserve a user's EXPANDED and to avoid churn when the bar is already shown.
                    if (it == null) changePlayerState(STATE_HIDDEN)
                    else if (playerSheetState.value == STATE_HIDDEN) changePlayerState(STATE_COLLAPSED)
                }
                submit()
                it?.mediaItem ?: return@collectLatest
                binding.applyCurrent(it.mediaItem)
                loadCurrentBackground(it.mediaItem)
                // ═══ THIRD ATTEMPT ON THE SCREEN-OFF STALE COVER BUG. Read before changing. ═══
                // The two before it are REFUTED, both shipped in f2b661b0 (build 1057) and both live in
                // 1058 and 1059 while the bug survived:
                //   the paint guard (a superseded load must not paint) - so it is NOT a stale delivery
                //     overwriting a correct one. The guard stays because it is correct anyway;
                //   a resume-time unconditional re-issue - so re-issuing at ON_START does not cure it.
                //     Removed entirely rather than narrowed; it had a failed experiment behind it.
                //
                // WHAT THIS TESTS, and it is ONE property: a request that is ALREADY AT THE LIFECYCLE GATE
                // when the gate opens. Nothing executes while the screen is off - every enqueued load
                // awaitStarted()s on the Activity lifecycle (ImageUtils:140), the art_probe included, so
                // "issued in the dark" was never the distinguishing trait and an earlier reading of mine
                // that said so was wrong. What the probe had was a request ENQUEUED per dark advance, so at
                // ON_START one already existed for the current track; the recorded consequence was bind
                // resolving src=MEMORY_CACHE in ~2ms at a healthy wake. The ViewHolder enqueues NOTHING
                // while dark: its only two entry points are bind (onBindViewHolder) and retryLoad
                // (onViewAttachedToWindow), both driven by a layout traversal that a STOPPED Activity never
                // performs - and at wake both are guarded and may decline to issue at all.
                // NOTE the corollary, which the smooth-scroll gate in submit() got wrong until 2026-09-03:
                // "stopped" here means THIS WINDOW gets no traversals and no frames, and that is true of a
                // BACKGROUNDED app whose display is fully on. A display-state check alone reads that case
                // as "frames are flowing" and is wrong about it; the gate now also requires isResumed.
                //
                // TWO EXISTENCE PROOFS, and what they share. The mini bar's cover (loaded into
                // collapsedTrackCover by FragmentPlayerBinding.applyCurrent) has
                // never had this bug, and neither did art_probe. Both load from THIS collector by identity
                // into a non-recycled view; both use loadWithThumb's lambda target, so NEITHER gets
                // requestManager coalescing - which rules coalescing out as the discriminator. The property
                // they share with each other and not with the ViewHolder is issuance from `current`.
                // [CORRECTED 2026-11-23] "has never had this bug" is wrong for a song with no cover: 1187 (OpenGonic) kept the previous
                // song's art in the mini bar after a natural advance, because a null cover's load skips the lifecycle gate and the previous
                // song's waiting loads painted last. It is guarded now (FragmentPlayerBinding.applyCurrent, a tag keyed on mediaId), so it
                // is no longer an unguarded existence proof either.
                //
                // CLEAR OF THE RESUME-TIME TRAP. A prior resume-time re-commit made things worse, a
                // permanent one-behind rather than an intermittent one: the onResume doOnPreDraw block
                // added by cf60b564 (2026-07-28) and reverted by 60ab8d0c (2026-07-30), whose subject is
                // "revert album-art onResume re-commit". (An earlier comment here cited "aecc6700,
                // reverted 3 Aug by 25fae92a" — VERIFIED WRONG 2026-09-03: aecc6700 is 2026-07-13 and
                // 25fae92a is 2026-07-14, and `git log -S "doOnPreDraw"` lists neither. Commit hashes in
                // comments are checkable; check them.) This is not one: it writes no page position, touches no
                // ViewPager state, and is not a resume-time action - it runs when `current` changes.
                //
                // COST is one decode per advance into a ~38MB memory cache. Deliberately not engineered
                // around: the 1032/1039 OOMs were the service-restart loop, not bitmaps, and toMaxRes's
                // 1920x1920 rewrite is TV only.
                //
                // ⚠️ IF THIS FAILS, the next suspect is NOT the cache. It is that the holder declines to
                // issue at wake - retryLoad returns early on `coverDrawable != null`, bind on
                // `item?.mediaId == lastBoundMediaId` - in which case a warm cache is never consulted and
                // this refutes for a reason unrelated to warming.
                context?.let { ctx -> it.mediaItem.track.cover.warmMemoryCache(ctx) }
            }
        }

        // The wave's primary driver, and deliberately a GATED observer rather than a raw launch:
        // ContextUtils.observe is flowWithLifecycle(STARTED), so it re-subscribes on every ON_START and a
        // StateFlow replays its current value. That makes this LEVEL-driven — a missed edge self-corrects
        // at the next wake instead of leaving the wave wrong indefinitely, which is what the previous
        // edge-only wiring off the `current` collector did.
        observe(viewModel.playWhenReady) { updateWaveMotion() }

        // ⚠️ DELIBERATELY UNGATED — DO NOT REPLACE WITH observe(). 2026-09-04.
        //
        // WHAT THE GATE WAS FOR, AND HOW I KNOW: nothing specific. `observe` is ContextUtils.observe =
        // flowWithLifecycle(STARTED), the house default for collecting in a Fragment; both queueFlow
        // collectors used it because that is what everything here uses. PlayerViewModel's note on queueFlow
        // treats the gating as the PROBLEM, not as a decision, and recommends driving new work off the
        // `current` collector instead. There is no commit adding the gate to fix anything — it was never
        // not there.
        //
        // WHAT IT COSTS: queueFlow is a MutableSharedFlow<Unit> with replay = 0. A stopped Activity has no
        // subscriber, and such a flow DROPS an emission outright rather than deferring it. So the queue
        // correction published 50ms after a backgrounded advance is destroyed, the adapter keeps the
        // departed track as a real extra page, and nothing regenerates the lost signal: `viewModel.queue`
        // is already correct by then, so no further fullQueueFlow write occurs until the next timeline
        // change. Confirmed on device 2026-09-04: after ANY backgrounded advance — natural timeout or a
        // power-button press alike — the previous track's page is still swipeable at wake.
        //
        // WHY THIS IS NOT THE replay = 1 THAT WAS REVERTED (2026-08-28, cold-start hang): replay changes
        // what a LATE subscriber sees at subscribe time, which is what raced the restore block. Ungating
        // adds no replay and no buffer; it only keeps a subscriber alive while stopped, so emit() has
        // somewhere to go. Nothing about cold-start subscribe timing changes.
        //
        // WHY IT DOES NOT REINTRODUCE THE JUNE 11 TEARING: that defect was changeQueue()'s incremental
        // removeMediaItems/addMediaItems each firing a separate onTimelineChanged and rendering
        // intermediate torn-down queue states. The 50ms debounce that fixed it lives UPSTREAM, in
        // PlayerEventListener.emitFullQueue, which cancels its pending write on every new timeline change.
        // Only the coalesced result ever reaches queueFlow, gated or not. The debounce is untouched.
        //
        // WHY IT DOES NOT REINTRODUCE THE JUNE 21-26 RE-DELIVERY: that was observe() on `current`, a
        // StateFlow, which REPLAYS its latest value to each re-subscription, so applyCurrent()/submit()
        // re-fired on every ON_START during Activity recreation. A replay-0 SharedFlow replays nothing on
        // re-subscribe — which is precisely why this one loses emissions instead of duplicating them. The
        // two flows fail in opposite directions under the same operator.
        //
        // viewLifecycleOwner.lifecycleScope, NOT lifecycleScope: this is a view-bound collector and must die
        // with the view. (The sibling `current` collector above uses the FRAGMENT scope while being started
        // from onViewCreated — if the view is ever recreated without the fragment being destroyed, that one
        // stacks. Pre-existing; not changed here, but do not copy it.)
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.queueFlow.collect { submit() }
        }
        observe(viewModel.browser) { controller ->
            if (controller != null && viewModel.queue.isNotEmpty() && adapter.currentList.isEmpty()) {
                submit()
            }
        }

        // [2026-12-22] EVERY PLAY TAP COUNTS, right after an unlock too. Since 1208 a Play tap was ignored for 1.5 s after opening from
        // the lock screen or a notification, which also dropped real presses, with no cast involved (1211, confirmed on the
        // phone). Removed, the user's decision. Music that starts on the TV by itself is prevented in the cast code:
        // CastSessionController.onCastResumed. The tap in the 1207 capture, which the guard was built on, was in this player
        // about 29 s after that cast had ended, so the cast code does not cover one like it.
        val playPauseListener = CheckBoxListener { viewModel.setPlaying(it) }
        // ⚠⚠ NOT SAVED, OR REOPENING THE APP STARTS THE MUSIC (2026-11-05, reproduced on the phone with "Don't
        // keep activities": play, Home, pause from the notification, reopen). The saved state is from when the
        // user left, so it can say playing while the player is paused. Restoring it runs in Fragment.restoreViewState
        // after onViewCreated and before STARTED, when this listener is on and the observer below has not run, and
        // MaterialCheckBox.setCheckedState notifies listeners of a restored change. viewModel.playWhenReady
        // sets these boxes at every start, so the saved value is never needed.
        binding.playerControls.trackPlayPause.isSaveEnabled = false
        binding.playerCollapsedContainer.collapsedTrackPlayPause.isSaveEnabled = false
        binding.playerControls.trackPlayPause
            .addOnCheckedStateChangedListener(playPauseListener)
        binding.playerCollapsedContainer.collapsedTrackPlayPause
            .addOnCheckedStateChangedListener(playPauseListener)
        observe(viewModel.playWhenReady) {
            binding.run {
                playPauseListener.enabled = false
                playerControls.trackPlayPause.isChecked = it
                playerCollapsedContainer.collapsedTrackPlayPause.isChecked = it
                playPauseListener.enabled = true

                val isBuffering = viewModel.buffering.value && it
                playerControls.playingIndicator.alpha = if (isBuffering) 1f else 0f
                playerCollapsedContainer.collapsedPlayingIndicator.alpha = if (isBuffering) 1f else 0f
            }
        }
        observe(viewModel.buffering) {
            val playWhenReady = viewModel.playWhenReady.value
            val isBuffering = it && playWhenReady
            binding.playerControls.playingIndicator.alpha = if (isBuffering) 1f else 0f
            binding.playerCollapsedContainer.collapsedPlayingIndicator.alpha = if (isBuffering) 1f else 0f
        }

        observe(viewModel.progress) { (curr, buff) ->
            binding.playerCollapsedContainer.run {
                collapsedBuffer.progress = buff.toInt()
                collapsedSeekbar.progress = curr.toInt()
            }
            binding.playerControls.run {
                if (!seekBar.isPressed) {
                    bufferBar.progress = buff.toInt()
                    seekWaveBar.progress = curr.toInt()
                    seekBar.value = max(0f, min(curr.toFloat(), seekBar.valueTo))
                    trackCurrentTime.text = curr.toTimeString()
                }
            }
        }

        // Duration comes from a COMBINE of totalDuration + current, not totalDuration alone. On cold start
        // player.duration is TIME_UNSET (unprepared) so totalDuration stays null, and its null->null is
        // conflated to no emission — but the restored track carries a known duration. combine re-fires when
        // current arrives, so the `?: current.track.duration` fallback actually evaluates instead of being
        // stranded behind a totalDuration emission that never comes. Precedence stays totalDuration-first.
        // DELIBERATE MIRROR of PlayerTvFragment's duration observer — keep the two in sync; each writes its
        // own views (phone: playerControls + collapsed bar; TV: tvSeekBar/tvTotalTime/tvBufferBar).
        observe(combine(viewModel.totalDuration, viewModel.playerState.current) { total, current ->
            total ?: current?.track?.duration ?: 0L
        }) { duration ->
            binding.playerCollapsedContainer.run {
                collapsedSeekbar.max = duration.toInt()
                collapsedBuffer.max = duration.toInt()
            }
            binding.playerControls.run {
                bufferBar.max = duration.toInt()
                seekWaveBar.max = duration.toInt()
                seekBar.apply {
                    value = max(0f, min(value, duration.toFloat()))
                    valueTo = 1f + duration
                }
                trackTotalTime.text = duration.toTimeString()
            }
        }


        val repeatModes = listOf(REPEAT_MODE_OFF, REPEAT_MODE_ALL, REPEAT_MODE_ONE)
        val animatedVectorDrawables = requireContext().run {
            fun asAnimated(id: Int) =
                AppCompatResources.getDrawable(this, id) as AnimatedVectorDrawable
            listOf(
                asAnimated(R.drawable.ic_repeat_one_to_repeat_off_40dp),
                asAnimated(R.drawable.ic_repeat_off_to_repeat_40dp),
                asAnimated(R.drawable.ic_repeat_to_repeat_one_40dp)
            )
        }
        val drawables = requireContext().run {
            fun asDrawable(id: Int) = AppCompatResources.getDrawable(this, id)!!
            listOf(
                asDrawable(R.drawable.ic_repeat_off_40dp),
                asDrawable(R.drawable.ic_repeat_40dp),
                asDrawable(R.drawable.ic_repeat_one_40dp),
            )
        }

        binding.playerControls.trackRepeat.icon =
            drawables[repeatModes.indexOf(viewModel.repeatMode.value)]
        // Seeded next to the icon, and for the same reason that line exists: the observer below
        // delivers on the next main-loop dispatch, so without this the circle shows its OFF tone
        // for a frame on a queue that was restored with repeat already on.
        binding.playerControls.trackRepeat.isActivated =
            viewModel.repeatMode.value != REPEAT_MODE_OFF

        fun changeRepeatDrawable(repeatMode: Int) = binding.playerControls.trackRepeat.run {
            // ⚠️ THE TONAL CIRCLE'S ON-STATE, AND IT HAS TO BE SET IMPERATIVELY.
            // trackRepeat is a MaterialButton with THREE modes, so there is no view state that
            // tracks "repeat is doing something" the way state_checked tracks a checkbox. Driving
            // android:state_activated from here is what lets the COLOUR stay declarative, in the
            // playerColors observer's state lists, instead of needing the current PlayerColors
            // held in a field and re-read on every mode change.
            // The glyph still carries all three states on its own (slash OFF / plain ALL / "1"
            // ONE) - see the note at trackRepeat in item_player_controls.xml.
            isActivated = repeatMode != REPEAT_MODE_OFF
            val index = repeatModes.indexOf(repeatMode)
            icon = animatedVectorDrawables[index]
            (icon as Animatable).start()
        }

        binding.playerControls.run {
            seekBar.apply {
                addOnChangeListener { _, value, fromUser ->
                    if (fromUser) {
                        trackCurrentTime.text = value.toLong().toTimeString()
                        // The wave is a separate view from the Slider, so it is NOT carried along by the
                        // drag. The progress observer above is gated on !seekBar.isPressed, so during a
                        // gesture nothing else updates it and the wave would visibly lag the thumb for the
                        // whole drag. Drive it from here so the two stay together; fromUser keeps this off
                        // the programmatic path, which the observer already owns.
                        seekWaveBar.progress = value.toInt()
                        onSeekTouchValue(seekBar, value)
                    }
                }
                addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                    override fun onStartTrackingTouch(slider: Slider) {
                        seekDragOrigin = Float.NaN
                    }

                    override fun onStopTrackingTouch(slider: Slider) {
                        endSeekDrag()
                        viewModel.seekTo(slider.value.toLong())
                    }
                })
                val uiModeManager =
                    requireContext().getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
                val isTV = requireContext().packageManager
                    .hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
                    uiModeManager.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
                if (isTV) {
                    setOnKeyListener { _, keyCode, event ->
                        if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                        when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_LEFT -> { viewModel.seekToAdd(-10_000); true }
                            KeyEvent.KEYCODE_DPAD_RIGHT -> { viewModel.seekToAdd(10_000); true }
                            else -> false
                        }
                    }
                }
            }

            trackNext.setOnClickListener {
                viewModel.next()
                (trackNext.icon as Animatable).start()
            }
            observe(viewModel.nextEnabled) { trackNext.isEnabled = it }

            trackPrevious.setOnClickListener {
                viewModel.previous()
                (trackPrevious.icon as Animatable).start()
            }
            observe(viewModel.previousEnabled) { trackPrevious.isEnabled = it }

            val shuffleListener = CheckBoxListener { viewModel.setShuffle(it) }
            trackShuffle.addOnCheckedStateChangedListener(shuffleListener)
            observe(viewModel.shuffleMode) {
                shuffleListener.enabled = false
                trackShuffle.isChecked = it
                shuffleListener.enabled = true
            }

            trackRepeat.setOnClickListener {
                val mode = when (viewModel.repeatMode.value) {
                    REPEAT_MODE_OFF -> REPEAT_MODE_ALL
                    REPEAT_MODE_ALL -> REPEAT_MODE_ONE
                    else -> REPEAT_MODE_OFF
                }
                changeRepeatDrawable(mode)
                viewModel.setRepeat(mode)
            }
            observe(viewModel.repeatMode) { changeRepeatDrawable(it) }

            trackSubtitle.setOnClickListener {
                QualitySelectionBottomSheet().show(parentFragmentManager, null)
            }
            observe(viewModel.serverAndTracks) { (tracks, server, index) ->
                // HIDE, DO NOT BLANK, and do not clear the text. Between an item transition and its
                // onTracksChanged `tracks` is null (the stamp does not match yet), and this window is the
                // full resolve time - 2.4-3.8s measured. Writing "Unknown quality" there would flash it on
                // every advance, which is worse than the stale value it replaced. Blanking is no better:
                // this view has a 40dp minHeight and a shape_pill background, so an empty string leaves an
                // empty capsule that reads as a failure. Absent reads as "not known yet", which is true.
                // The text is deliberately left in place while hidden so a re-show does not repaint.
                // [CORRECTED 2026-11-04] Not hidden until then, as this said: `tracks` was null only until the new item's
                // Tracks.EMPTY arrived, stamped with the new id, and that printed "Unknown Quality" for the rest of the
                // resolve. PlayerViewModel.serverAndTracks now returns null for it, so this description holds.
                val details = tracks?.getPillDetails(requireContext(), server, index, viewModel.pillSourceName())
                    ?.joinToString(" ⦿ ")?.takeIf { it.isNotBlank() }
                if (details != null) trackSubtitle.text = details
                trackSubtitle.isVisible = details != null
            }
        }
    }

    private val likeListener = CheckBoxListener { viewModel.likeCurrent(it) }

    // Ken Burns background is driven by CURRENT TRACK IDENTITY (loadCurrentBackground), like the mini bar —
    // NOT by the attached page's coverDrawable, which is null/detached after a screen-off auto-advance and
    // left it stale + downstream of the pager. Guarded by lastBlurredItemId so re-applying on every resume is
    // a no-op when the track is unchanged.
    private var lastBlurredItemId: String? = null
    private fun loadCurrentBackground(item: MediaItem?) {
        val bg = binding?.bgImage ?: return
        val context = context ?: return
        if (!context.showBackground()) {
            bg.setImageDrawable(null)
            lastBlurredItemId = null
            return
        }
        val itemId = item?.mediaId
        if (itemId == lastBlurredItemId) return
        lastBlurredItemId = itemId
        // [2026-11-13] PAINTS ONLY IF THIS IS STILL THE CURRENT SONG when the image arrives, the cover's 1057 guard
        // (PlayerTrackAdapter.pendingMediaId) for this view (the user's decision). The collector above runs while the
        // Activity is stopped, so each song change with the screen off parks one load until ON_START; at wake they all run and
        // the last to finish painted, so a previous song's art could stay (1179, Deezer, natural timeout: Twist and Shout
        // behind Blackbird), and it stayed, because the early return above made later emissions for the same song no-ops.
        // The user's record (Aug 13-24) has a natural timeout leaving the Activity STARTED longer through the dim phase than
        // the power button does, so those loads are parked differently: the record's reading of why that path showed it.
        bg.loadBlurred(item?.track?.cover, 8f) { lastBlurredItemId == itemId }
    }

    private fun configureColors() {
        observe(viewModel.playerState.current) { adapter.onCurrentUpdated() }
        var last: Drawable? = null
        // Colors/dynamic-theming still derive from the attached page drawable; only the Ken Burns background
        // was moved to identity-based loading (loadCurrentBackground).
        // Captured once at setup (onViewCreated, provably attached) rather than per-invocation. This
        // listener is NOT lifecycle-gated: PlayerTrackAdapter.applyDrawable() invokes it from the
        // ViewHolder's async cover-load callback, which can land after onDestroyView (activity recreation),
        // and requireContext() would throw there. isDynamic()/getColorsFrom() only need a Context, not an
        // attached one. Same fix as PlayerTvFragment.configureColors — the phone site has the identical
        // shape and simply hasn't been the one to crash yet.
        val listenerContext = requireContext()
        adapter.currentDrawableListener = { drawable ->
            // [2026-11-29] The mini bar repaints from the full player's cover. The mini bar loads its own once per `current`
            // emission and never retries (FragmentPlayerBinding.applyCurrent), so a single failed cold-start load kept the note
            // for the whole song while the full player, which retries (PlayerTrackAdapter.retryLoad), had the art. Only a real
            // cover, and only while the mini bar's mediaId tag is the current song, so it never paints another song's art. A copy
            // of the drawable, not the same instance: two ImageViews of different sizes would fight over one drawable's bounds.
            val miniCover = binding?.playerCollapsedContainer?.collapsedTrackCover
            if (drawable != null && miniCover != null &&
                miniCover.getTag(R.id.collapsedTrackCover) == viewModel.playerState.current.value?.mediaItem?.mediaId
            ) miniCover.setImageDrawable(drawable.constantState?.newDrawable(miniCover.resources) ?: drawable)
            if (last != drawable) {
                uiViewModel.playerDrawable.value = drawable
                val colors = if (listenerContext.isDynamic())
                    listenerContext.getColorsFrom(drawable?.toBitmap()) else null
                uiViewModel.playerColors.value = colors
                // After the work, for the same reason as PlayerTvFragment's lastDrawable: an early exit
                // must not leave the cache claiming this drawable was applied. Wholly synchronous here, so
                // moving it is free.
                last = drawable
            }
        }
        val bufferView =
            binding?.playerView?.findViewById<ProgressBar>(androidx.media3.ui.R.id.exo_buffering)
        observe(uiViewModel.playerColors) {
            val context = requireContext()
            if (context.isPlayerColor() && context.isDynamic()) {
                val newAccent = it?.accent
                if (uiViewModel.lastPlayerAccentColor != newAccent) {
                    // See PlayerTvFragment.configureColors for the full reasoning: written only where the
                    // recreate actually runs, and inside the withResumed block so no cancellation point
                    // separates the recreate from the flag recording it. Pre-assigning left the deferred
                    // branch able to drop the recreate while claiming it happened — and since the accent is
                    // seeded into the theme only by MainActivity.applyUiChanges at activity creation, that
                    // stales the theme until an unrelated recreate, with no retry (the guard blocks it).
                    if (requireActivity().lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        requireActivity().recreate()
                        uiViewModel.lastPlayerAccentColor = newAccent
                    } else {
                        lifecycleScope.launch {
                            lifecycle.withResumed {
                                requireActivity().recreate()
                                uiViewModel.lastPlayerAccentColor = newAccent
                            }
                        }
                    }
                    return@observe
                }
            }
            val colors = it ?: context.defaultPlayerColors()
            val binding = binding!!
            adapter.onColorsUpdated()

            binding.run {
                val color = if (requireContext().isDynamic()) colors.accent
                else colors.background
                root.setBackgroundColor(color)
                val backgroundState = ColorStateList.valueOf(colors.background)
                bgGradient.imageTintList = backgroundState
                bgCollapsed.backgroundTintList = backgroundState
                bufferView?.indeterminateDrawable?.setTint(colors.accent)
                expandedToolbar.run {
                    setTitleTextColor(colors.onBackground)
                    setSubtitleTextColor(colors.onBackground)
                }
            }

            binding.playerCollapsedContainer.run {
                collapsedPlayingIndicator.setIndicatorColor(colors.accent)
                collapsedSeekbar.setIndicatorColor(colors.accent)
                // collapsedBuffer.setIndicatorColor is DELIBERATELY ABSENT - do not restore it without
                // also changing the layout. collapsedBuffer's indicator is transparent in XML, and a
                // runtime setIndicatorColor here would override that and paint the buffer line straight
                // back. Only the rail is tinted now. Same treatment as bufferBar below and tvBufferBar in
                // PlayerTvFragment; keep all three in step.
                // BUFFERING IS NOW SHOWN NOWHERE IN THE APP - the full screen and TV players lost it in
                // 1055 for the wavy seek bar, and this was the last surface still drawing one. See the
                // note on collapsed_buffer in item_player_collapsed_controls.xml for the full reasoning
                // and for why this view still exists (it carries the rail, its 0.5 alpha and its zero
                // gap size, none of which can move to collapsed_seekbar).
                collapsedBuffer.trackColor = colors.onBackground
                collapsedTrackTitle.setTextColor(colors.onBackground)
                collapsedTrackArtist.setTextColor(colors.onBackground)
            }

            binding.playerControls.run {
                // The accent goes on the WAVE, not the Slider's active track. seekBar.trackColorActive is
                // transparent in XML so the wave is the only thing drawing the position line — but a
                // runtime tint would override that XML and paint a straight line back under the wave.
                // ⚠⚠ NEUTRAL BY DESIGN - DO NOT RE-TINT THIS FROM PlayerColors.accent.
                // It will look plain next to the rest of the player and that is the trade, made knowingly.
                //
                // ⚠⚠ 1. THE COUPLING WAS STRUCTURAL, NOT A TUNING PROBLEM. The background here is
                // a BLURRED VERSION OF THE SAME ARTWORK the accent is extracted from (bgImage via
                // ImageUtils.loadBlurred; accent via Palette in PlayerColors.getColorsFrom). On a monochrome
                // cover both land in the same region of colour space BY CONSTRUCTION, and no swatch choice
                // escapes it - lightVibrant, darkVibrant and the muted fallbacks are all drawn from the same
                // pixels. OBSERVED: a warm red cover (Ray Lamontagne, "Supernova") rendered the played wave
                // as dark red on red - a smudge, not a progress indicator - while the theme-derived rail
                // beside it stayed perfectly legible. The two halves of one control, opposite problems,
                // same track.
                //
                // ⚠️ 2. THE PAUSED STATE IS THE ACCESSIBILITY BASELINE, NOT THE PLAYING ONE.
                // updateWaveMotion sets waveAmplitude = 0 on pause, so the wave flattens to a plain 4dp
                // line and loses the shape cue that helps it read at low contrast. Motion cannot be the
                // sole means of making a control perceivable (WCAG 1.4.11, which also sets the 3:1 non-text
                // contrast threshold). Judge any future tint against the PAUSED render.
                //
                // ⚠️ 3. FOUR SHIPPING PLAYERS BREAK THE COUPLING THE SAME WAY - Spotify, Apple
                // Music, YouTube Music, Tidal: the background carries the artwork, the progress control is a
                // fixed neutral. None of them tints the bar.
                //
                // ⚠️ 4. AND GLADIX ALREADY AGREED WITH THEM EVERYWHERE ELSE: the Android Auto and
                // lock-screen renderings use a fixed-colour bar. The in-app player was the odd one out
                // within its own app.
                //
                // ⚠⚠ WHY amoled_fg AND NOT ?attr/colorOnSurface, WHICH THE RAIL USED TO USE:
                // colorOnSurface is WALLPAPER-DERIVED under DynamicColors on Android 12+, so it carries a
                // tint unrelated to the artwork and DIFFERS PER DEVICE. amoled_fg is a pure neutral -
                // @color/black in light, @color/white in night - and is already this player's foreground
                // token (transport buttons, artist name, trackSubtitle, icon tints). ONE SOURCE FOR BOTH
                // HALVES means they cannot drift apart on someone else's phone.
                // Verified on device in LIGHT mode: the player renders light, the transport buttons are
                // black, and they read clearly against the dimmed blurred cover - so the buttons were
                // already the experiment for this colour in both themes.
                //
                // ⚠️ PARKED, NOT BUILT: an AMBIENT-GLOW alternative - a soft blurred
                // artwork-tinted shadow BEHIND a neutral wave. It would keep artwork presence on the control
                // without putting colour where contrast has to be. More work than this and unverified; it is
                // the answer if the tinting is ever missed.
                //
                // ⚠️ SCOPE: THIS ROW ONLY. PlayerColors.accent is untouched and still tints the
                // blurred background, the heart when checked, the playing indicator, the collapsed
                // mini-player, MainActivity's system chrome and TV's root background.
                // [CORRECTED 2026-09-17] THIS LIST USED TO INCLUDE "the codec pill". IT NEVER TOOK
                // ACCENT - it took PlayerColors.background, as the note at trackSubtitle below has
                // always said. The two comments contradicted each other; this one was wrong.
                val seekNeutral = ContextCompat.getColor(requireContext(), R.color.amoled_fg)
                seekWaveBar.setIndicatorColor(seekNeutral)
                // The heart is the one control here that shows a persistent CHOICE, so it gets the
                // accent when checked and stays amoled_fg otherwise (see color/button_player_heart.xml
                // for why accent's weak-palette fallback is acceptable on a glyph but not on a fill).
                trackHeart.buttonTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(colors.accent, colors.onBackground)
                )
                // ⚠⚠ THE TRANSPORT ROW IS PlayerColors.onBackground NOW, NOT amoled_fg,
                // AND THAT IS A CONTRAST FIX RATHER THAN A RESTYLE. amoled_fg is pure black or
                // white chosen by NIGHT MODE, while everything it sits on is artwork-derived:
                // bgImage is the blurred cover and bgGradient is tinted with colors.background,
                // which is a Palette swatch. Those two inputs are independent, so a pale cover in
                // dark mode gave white glyphs on a light ground - and no scrim fixes that, because
                // the mismatch is in the pairing, not the opacity.
                // onBackground is bgSwatch.bodyTextColor, i.e. a contrast Palette computed AGAINST
                // colors.background, and it is already what trackTitle, trackArtist and both
                // timestamps use below. Taking it here means the row cannot drift from the text
                // beside it, per device or per track.
                // ⚠️ THIS IS NOT A REVERSAL OF THE "NEUTRAL BY DESIGN" DECISION ABOVE.
                // That one is about the SEEK ROW - the wave, the thumb and the pill - and its
                // argument is that artwork COLOUR must not land where contrast has to be. These are
                // not artwork colour: onBackground is the artwork's own paired FOREGROUND, and the
                // accent still goes nowhere near this row.
                // ⚠⚠ colorPrimary / colorOnPrimary FOR THE ON-STATE, NEVER colors.accent.
                // accent has no paired on-colour anywhere in PlayerColors and its fallback chain
                // bottoms out in a muted swatch - acceptable on a glyph, fatal on a fill, which is
                // the finding already recorded at color/button_player_heart.xml. The theme pair is
                // still artwork-derived under isPlayerColor() + isDynamic(), because that path
                // recreates the activity with the accent seeded into the theme (see the top of this
                // observer) - so this buys the guarantee without giving up the artwork.
                // THE TWO LISTS ARE SHARED BY ALL FOUR BUTTONS BY DESIGN: one shuffle checkbox, one
                // activated-driven repeat button and two plain skip buttons, whose states simply do
                // not overlap (shuffle is never activated, repeat is never checked, the skips are
                // neither). -enabled is FIRST so a disabled skip dims even if some future state is
                // added above it.
                val transportFill = MaterialColors.getColor(
                    requireContext(),
                    androidx.appcompat.R.attr.colorPrimary,
                    colors.onBackground
                )
                val transportOnFill = MaterialColors.getColor(
                    requireContext(),
                    com.google.android.material.R.attr.colorOnPrimary,
                    colors.background
                )
                val transportGlyph = ColorStateList(
                    arrayOf(
                        intArrayOf(-android.R.attr.state_enabled),
                        intArrayOf(android.R.attr.state_checked),
                        intArrayOf(android.R.attr.state_activated),
                        intArrayOf()
                    ),
                    intArrayOf(
                        // 0x61 = 38%, Material's own disabled emphasis and what
                        // color/button_player.xml's material_emphasis_disabled entry gave these
                        // buttons before. It MUST be carried over: trackPrevious and trackNext
                        // start disabled and are toggled by the previousEnabled/nextEnabled
                        // observers, so a flat list would make an unusable skip look usable.
                        ColorUtils.setAlphaComponent(colors.onBackground, 0x61),
                        transportOnFill,
                        transportOnFill,
                        colors.onBackground
                    )
                )
                val transportCircle = ColorStateList(
                    arrayOf(
                        intArrayOf(android.R.attr.state_checked),
                        intArrayOf(android.R.attr.state_activated),
                        intArrayOf()
                    ),
                    intArrayOf(
                        transportFill,
                        transportFill,
                        // 0x1F = 12%, THE SAME CONSTANT AS pillScrim BELOW and deliberately not a
                        // second number: the pill and these circles are the two scrims in the lower
                        // player, and one value is what stops them reading as two materials. The
                        // ceiling argument there does NOT apply here, though - the pill's fill and
                        // TEXT are the same token so its contrast falls as alpha rises, whereas
                        // these circles sit behind a glyph that is onBackground at FULL opacity.
                        ColorUtils.setAlphaComponent(colors.onBackground, 0x1F)
                    )
                )
                // trackPlayPause is deliberately absent: its glyph is ?attr/colorOnPrimary in XML
                // because it is the only one drawn on an opaque fill, and theme pairing already
                // guarantees that contrast. A Palette colour there could only break it.
                trackShuffle.buttonTintList = transportGlyph
                trackShuffle.backgroundTintList = transportCircle
                trackRepeat.iconTint = transportGlyph
                trackRepeat.backgroundTintList = transportCircle
                trackPrevious.iconTint = transportGlyph
                trackPrevious.backgroundTintList = transportCircle
                trackNext.iconTint = transportGlyph
                trackNext.backgroundTintList = transportCircle
                // ⚠⚠ THE PILL IS NEUTRAL, NOT ARTWORK-TINTED, AND BOTH HALVES COME FROM THE SAME
                // TOKEN AS THE WAVE AND THUMB. It used to take PlayerColors.background with
                // onBackground text - correct while the wave and thumb were artwork-tinted too, and
                // wrong the moment they went neutral, because it left the pill as the ONLY coloured
                // element in the seek row. It is also the least important thing in that row (a
                // secondary affordance opening QualitySelectionBottomSheet), so it was pulling the
                // most attention for the least reason. Softening the artwork colour would have left
                // it the odd one out, only quieter; making it neutral answers the actual complaint.
                //
                // ⚠⚠ 0x1F IS 12%, AND 0x33 (20%) IS THE CEILING. THE REASON IS NOT TASTE -
                // THE FILL AND THE TEXT ARE NOW THE SAME TOKEN, so raising the alpha moves the
                // backdrop TOWARD the text colour and CONTRAST FALLS AS ALPHA RISES. That is the
                // opposite of the usual intuition ("more opaque = more readable"), which is exactly
                // how someone would discover it by making it worse. Written down so nobody has to.
                // ⚠️ AND IT IS THE ONE NUMBER HERE THAT NEEDS A LOOK ON DEVICE RATHER THAN A
                // DERIVATION: this is a scrim, so its apparent strength depends on the dimmed blurred
                // cover behind it - 12% over a busy bright cover reads differently than over a flat
                // dark one. If it reads too faint, 0x33 and stop.
                // ⚠️ WHAT THIS BUYS BESIDES THE LOOK: the Palette coupling is gone. The old
                // pairing was onBackground = bgSwatch.bodyTextColor, a contrast Palette computes
                // AGAINST bgSwatch.rgb - so any change to the fill silently invalidated the
                // guarantee, and how badly depended on the artwork. Two fixed tokens cannot drift,
                // per device or per track.
                val pillScrim = ColorUtils.setAlphaComponent(seekNeutral, 0x1F)
                trackSubtitle.backgroundTintList = ColorStateList.valueOf(pillScrim)
                trackSubtitle.setTextColor(seekNeutral)
                // The thumb MUST match the wave: it reads as the LEADING EDGE of the played portion, and
                // a coloured thumb over a neutral track is not a pattern any shipping player uses.
                seekBar.thumbTintList = ColorStateList.valueOf(seekNeutral)
                playingIndicator.setIndicatorColor(colors.accent)
                // bufferBar.setIndicatorColor is DELIBERATELY ABSENT — do not restore it without also
                // changing the layout. bufferBar's indicator is transparent in XML because
                // DeterminateDrawable never assigns startFraction (it stays 0f), so the indicator can only
                // fill from the left edge and drew a solid accent line under the whole played portion,
                // visible through the wave. A runtime setIndicatorColor here would override that XML and
                // paint it straight back. Only the rail is tinted now. See the note on bufferBar in
                // item_player_controls.xml. PlayerTvFragment carries the same omission for tvBufferBar —
                // keep the two in step.
                bufferBar.trackColor = colors.onBackground
                trackCurrentTime.setTextColor(colors.onBackground)
                trackTotalTime.setTextColor(colors.onBackground)
                trackTitle.setTextColor(colors.onBackground)
                trackArtist.setTextColor(colors.onBackground)
            }
        }
    }

    private fun FragmentPlayerBinding.applyCurrent(item: MediaItem) {
        val track = item.track
        val extId = item.extensionId
        expandedToolbar.run {
            val itemContext = item.context
            // [2026-11-08] Both set only when they change, and the subtitle scrolls like the song title (setMarqueeText). Toolbar's
            // setTitle and setSubtitle call setText every time (appcompat 1.8.0, decoded), and any re-measure of this toolbar
            // re-measures a centred subtitle at the narrowed width (MaterialToolbar 1.14.0 layoutTitleCenteredHorizontally), which
            // restarts its scroll. Toolbar keeps one subtitle view for good (removed from the bar while empty, re-added after), so
            // its settings survive a context with no title; it is found as the child showing the subtitle, as Material's
            // internal ToolbarUtils does. The last match, since Toolbar adds the title view first.
            val newTitle = if (itemContext != null) context.getString(R.string.playing_from) else null
            if (title?.toString() != newTitle) title = newTitle
            val newSubtitle = itemContext?.title
            if (subtitle?.toString() != newSubtitle) subtitle = newSubtitle
            if (newSubtitle != null) children.filterIsInstance<TextView>()
                .lastOrNull { it.text?.toString() == newSubtitle }?.setMarqueeText(newSubtitle)
            // [CORRECTED 2026-11-07] Was `is EchoMediaItem.Lists, is Artist` since a14a8bc7 (2026-05-11), which made a Radio
            // context tappable too, because Radio is an EchoMediaItem.Lists: "Playing from <song> Radio"
            // (MediaItemUtils.trackRadioPlaceholder) opened a radio page for an id that is a track's. Now album, playlist and
            // artist only, never Radio or Track, so the feed-page label (MediaItemUtils.feedPageLabel) is a label only as well.
            // Same Lists-captures-Radio trap as isReplayableContext.
            // [CORRECTED 2026-11-08] The correction above was a mistake and is reverted: Radio taps are a working feature
            // since May 13 (a14a8bc7). The first-song case was solved Jun 21 (radio=track on the SearchFragment placeholder) and
            // silently undone Jul 8 (542b094f), when MediaItemUtils.trackRadioPlaceholder replaced it without that extra; restored
            // 2026-11-08. 1174 removed Radio taps on the claude.ai assistant's Nov 7 recommendation (citing the May 13 intent,
            // not a device finding). Every Radio context taps as in 1173 again, real stations, the "<song> Radio" placeholder
            // and History-restored ones alike. The one exception is the feed-page label (MediaItemUtils.feedPageLabel), excluded
            // by its FEED_PAGE_LABEL marker: its id is "feed_page:<feedId>", which no extension can load as a radio.
            val navigableContext = when (itemContext) {
                is EchoMediaItem.Lists, is Artist -> itemContext.takeUnless {
                    it.extras[MediaItemUtils.FEED_PAGE_LABEL] == "true"
                }
                else -> null
            }
            // [2026-11-08] The feed-page label is tappable now too: it reopens its folder or "see all" page (openFeedPage).
            setOnClickListener(when {
                navigableContext != null -> View.OnClickListener { openItem(extId, navigableContext) }
                // [2026-11-08] Before the feed-page arm: the Library label carries FEED_PAGE_LABEL too (MediaItemUtils.libraryTabLabel).
                itemContext is Radio && itemContext.extras[MediaItemUtils.LIBRARY_TAB] != null ->
                    View.OnClickListener { openLibraryTab(itemContext) }
                itemContext is Radio && itemContext.extras[MediaItemUtils.FEED_PAGE_LABEL] == "true" ->
                    View.OnClickListener { openFeedPage(extId, itemContext, track.id) }
                else -> null
            })
        }
        // Overflow moved out of the toolbar menu (PlayerToolbarStyle no longer sets `menu`) and down
        // beside the heart, so it is a plain click listener now rather than setOnMenuItemClickListener.
        // [CORRECTED 2026-11-07] Back in the top bar, rightmost (playerMore, a child view of the toolbar - still not a
        // menu, see the note in fragment_player.xml); same action.
        playerMore.setOnClickListener { onMoreClicked(item) }
        // Playing extension's icon, top right. Resolved from the item's extensionId - the PLAYING
        // extension - not from extensionLoader.current, which is the BROWSING one and would swap the
        // icon mid-track when the user changes tabs. loadAsCircle keeps ic_extension_32dp when the
        // extension has none, so the slot never goes empty.
        // [2026-11-07] Now from the extension the song plays from (a Unified song's stamped sub-extension, see
        // PlayerViewModel.getPlayingExtension), and tappable: it opens that extension's settings page, the one Settings ->
        // Extensions opens; openFragment collapses the player first. Until the lookup returns, and when the extension
        // is not installed, the tap does nothing. The tag drops a lookup that finishes after the next song's.
        extensionIcon.setOnClickListener(null)
        extensionIcon.contentDescription = null
        extensionIcon.tag = item.mediaId
        lifecycleScope.launch {
            val extension = viewModel.getPlayingExtension(extId, track)
            if (extensionIcon.tag != item.mediaId) return@launch
            extensionIcon.contentDescription = extension?.let { getString(R.string.x_settings, it.name) }
            extensionIcon.setOnClickListener(extension?.let { ext ->
                View.OnClickListener {
                    requireActivity().openFragment<ExtensionInfoFragment>(
                        null, ExtensionInfoFragment.getBundle(ext).apply { putBoolean(ExtensionInfoFragment.RETURN_TO_PLAYER, true) }
                    )
                }
            })
            // [2026-11-09] Not reloaded when the extension shown is the same one (every play/pause re-runs this). Coil
            // delivers the 32dp placeholder before the image (coil 3.6.3 RealImageLoader.execute, onStart before the
            // chain), so a reload swapped the drawable's size twice, and ImageView.setImageDrawable requests a layout on a
            // size change. That re-measured the toolbar, which re-measures the centred "Playing from" subtitle at two widths
            // (MaterialToolbar 1.14.0 layoutTitleCenteredHorizontally) and restarted its marquee. Keyed on the resolved
            // extension, so a Unified stamp or a song from another extension still reloads; a view tag, so a recreated
            // view starts empty. The placeholder stays: it is what resets the slot for an extension with no icon.
            val shownKey = extension?.id ?: ""
            if (extensionIcon.getTag(R.id.extensionIcon) == shownKey) return@launch
            extensionIcon.setTag(R.id.extensionIcon, shownKey)
            extension?.metadata?.icon.loadAsCircle(extensionIcon, R.drawable.ic_extension_32dp) {
                // Only overwrite on a real image: a null delivery must leave the XML fallback in place
                // rather than blanking the slot.
                // [CORRECTED 2026-11-24] A null delivery now paints the fallback rather than leaving the slot as it is, which could be
                // a previous extension's icon (it never blanks the slot either). And a late load for a different extension does not
                // paint: loadAsCircle's lambda target is never cancelled by a newer load, the same last-one-paints shape as the mini
                // bar cover below, and this view changes with the extension while the app can be in the background. Keyed on the
                // shownKey tag above, so a load for the extension still shown paints as before.
                if (extensionIcon.getTag(R.id.extensionIcon) != shownKey) return@loadAsCircle
                extensionIcon.setImageDrawable(
                    it ?: ResourcesCompat.getDrawable(
                        extensionIcon.resources, R.drawable.ic_extension_32dp, extensionIcon.context.theme
                    )
                )
            }
        }
        playerCollapsedContainer.run {
            collapsedTrackTitle.text = track.title
            collapsedTrackArtist.text = track.artists.joinToString(", ") { it.name }
            // [2026-12-22] The picture on screen stays only while it is the SAME song's (this runs on every play, pause and load, and
            // reloading would flash). It used to stay for any song (c7680c01, 2026-06-21, against a flash on rotation), so a new
            // title showed with the previous song's cover until the new one loaded. A new song now takes its own cover from
            // memory at any size, then its saved copy, then the note below. The tag still names the song shown before.
            val sameSong = collapsedTrackCover.getTag(R.id.collapsedTrackCover) == item.mediaId
            val thumb = collapsedTrackCover.drawable?.takeIf { sameSong }
                ?: findInMemory(requireContext(), track.cover, item.unloadedCover)
                ?: item.unloadedCover?.getCachedDrawable(requireContext())
            // [2026-11-23] A superseded load must not paint: the same guard as PlayerTrackAdapter's pendingMediaId, keyed on a view
            // tag as extensionIcon is above. Loads for this view are never cancelled (see ImageUtils.loadWithThumb), and while the
            // Activity is stopped every one waits at the lifecycle gate, except a song with no cover, whose null-data answer comes
            // back at once (coil 3.6.3 RealImageLoader.execute throws NullRequestDataException before awaitStarted). So the new song
            // painted ic_music first and the previous song's waiting loads painted over it at ON_START (1187, OpenGonic, Rag Mop
            // kept on If I Didn't Care while the full player was blank). A late load for the same song still paints its own art.
            collapsedTrackCover.setTag(R.id.collapsedTrackCover, item.mediaId)
            track.cover.loadWithThumb(collapsedTrackCover, thumb, sizePx = playerCoverPx()) {
                if (getTag(R.id.collapsedTrackCover) != item.mediaId) return@loadWithThumb
                // [2026-11-26] art_music, the themed note the full player shows, not ic_music (untinted black, dark on the pink
                // theme): the 1175 rule for placeholders. Drawn directly, not through Coil's shared cache.
                val image = it
                    ?: ResourcesCompat.getDrawable(resources, R.drawable.art_music, context.theme)
                setImageDrawable(image)
            }
        }
        playerControls.run {
            // [2026-11-08] setMarqueeText, not text + marquee(): this runs on every play/pause and load, and re-setting the same
            // title restarted its scroll each time.
            trackTitle.setMarqueeText(track.title)
            val artists = track.artists
            val artistNames = artists.joinToString(", ") { it.name }
            val span = SpannableString(artistNames)

            artists.forEach { artist ->
                val start = artistNames.indexOf(artist.name)
                val end = start + artist.name.length
                val clickableSpan = SimpleItemSpan(trackArtist.context) {
                    openItem(extId, artist)
                }
                runCatching {
                    span.setSpan(
                        clickableSpan, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }

            trackArtist.text = span
            trackArtist.movementMethod = LinkMovementMethod.getInstance()
            likeListener.enabled = false
            trackHeart.isChecked = item.isLiked
            likeListener.enabled = true
            lifecycleScope.launch {
                val isTrackClient = viewModel.isLikeClient(item.extensionId)
                // && isLikeable (2026-11-02): an item the extension marks not likeable (a Deezer podcast episode) shows
                // no heart, as the ⋮ menu already did, instead of one whose tap can only fail.
                trackHeart.isVisible = isTrackClient && item.track.isLikeable
            }
        }
    }

    private fun openItem(extension: String, item: EchoMediaItem) {
        requireActivity().openFragment<MediaFragment>(
            null, MediaFragment.getBundle(extension, item, false)
        )
    }

    /**
     * [2026-11-08] "Playing from Library - <tab>": the Library screen on that tab, the way a bottom-nav tap reaches it (close
     * any page on top, then switch the nav). Nothing is loaded here, so it never ends in "Couldn't load". The tab goes as a
     * fragment result that LibraryFragment applies (FeedData.selectTabById); a Library not yet created gets it once it is.
     */
    private fun openLibraryTab(label: Radio) {
        uiViewModel.collapsePlayer()
        val manager = requireActivity().supportFragmentManager
        if (!uiViewModel.isMainFragment.value)
            manager.popBackStack(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        uiViewModel.navigation.value = uiViewModel.navIds.indexOf(R.id.libraryFragment)
        val tabId = label.extras[MediaItemUtils.LIBRARY_TAB]?.takeIf { it.isNotEmpty() } ?: return
        manager.setFragmentResult(LibraryFragment.LIBRARY_TAB_RESULT, Bundle().apply {
            putString("tabId", tabId)
            putString("extensionId", label.extras[MediaItemUtils.FEED_PAGE_EXTENSION])
        })
    }

    private var feedPageOpen: Job? = null

    /**
     * [2026-11-08] "Playing from <page>": reopen that folder or "see all" page. In order:
     * 1. The live page, when the label's slot key matches FeedPageSlot's (the queue was set from that page in this process).
     * 2. Otherwise the cached copy, ONLY IF IT HOLDS THE PLAYING SONG ([cachedPageHolds]): feed ids are not unique (see
     *    FeedPageSlot), so the cache entry under this id can be another page of the same id.
     * 3. Otherwise "Couldn't load <page>", rather than a page whose Retry cannot work (FeedFragment's loader note).
     * The opener always sets all three of FeedFragment.VM's fields. FeedFragment.feedData copies vm.feed, which otherwise holds
     * whatever page openFeed opened last, and its loader would save that page under this feed id (Cached.savingFeed). With
     * null the loader throws Cached.NotFound before saving, and the cached copy renders, the process-death path FeedArgs
     * describes. The ids also go in the arguments, which win (FeedArgs.resolveFeedIds), and are the same values.
     */
    private fun openFeedPage(itemExtId: String, label: Radio, trackId: String) {
        if (feedPageOpen?.isActive == true) return
        val feedId = label.id.removePrefix(MediaItemUtils.FEED_PAGE_ID_PREFIX)
        val extId = label.extras[MediaItemUtils.FEED_PAGE_EXTENSION] ?: itemExtId
        val live = label.extras[MediaItemUtils.FEED_PAGE_SLOT]?.let { FeedPageSlot.get(it, extId, feedId) }
        feedPageOpen = lifecycleScope.launch {
            val found = feedId.isNotEmpty() &&
                (live != null || withContext(Dispatchers.IO) { cachedPageHolds(extId, feedId, trackId) })
            if (!found) {
                createSnack(getString(R.string.could_not_load_x, label.title))
                return@launch
            }
            val feedVm by activityViewModels<FeedFragment.VM>()
            feedVm.extensionId = extId
            feedVm.feedId = feedId
            feedVm.feed = live
            requireActivity().openFragment<FeedFragment>(
                null, FeedFragment.getBundle(label.title, null, extId, feedId)
            )
        }
    }

    // The first tab's declared list when the page has one (Offline's folders, OpenGonic's), otherwise its first cached page.
    // A song further down a page with no declared list reads as absent, which gives the message, never a wrong page.
    private suspend fun cachedPageHolds(extId: String, feedId: String, trackId: String): Boolean = runCatching {
        val feed = Cached.getFeedShelf(viewModel.app, extId, feedId).getOrThrow()
        val data = feed.getPagedData(feed.notSortTabs.firstOrNull())
        data.buttons?.customTrackList?.let { list -> return@runCatching list.any { it.id == trackId } }
        data.pagedData.loadPage(null).data.any { shelf ->
            when (shelf) {
                is Shelf.Item -> shelf.media.id == trackId && shelf.media is Track
                is Shelf.Lists.Tracks -> shelf.list.any { it.id == trackId }
                is Shelf.Lists.Items -> shelf.list.any { it is Track && it.id == trackId }
                else -> false
            }
        }
    }.getOrElse {
        if (it is CancellationException) throw it
        false
    }

    private fun onMoreClicked(item: MediaItem) {
        MediaMoreBottomSheet.show(
            this, requireActivity().supportFragmentManager,
            R.id.navHostFragment, item.extensionId, item.track, item.isLoaded, true
        )
    }

    private fun Player?.hasVideo() =
        this?.currentTracks?.groups.orEmpty().any { it.type == C.TRACK_TYPE_VIDEO }

    private fun applyVideoVisibility(visible: Boolean) {
        binding?.playerView?.isVisible = visible
        binding?.bgImage?.isVisible = !visible
        if (requireContext().isLandscape()) return
        binding?.playerControls?.trackCoverPlaceHolder?.isVisible = visible
        adapter.updatePlayerVisibility(visible)
    }

    private var oldBg: Streamable.Media.Background? = null
    private var backgroundPlayer: Player? = null

    @OptIn(UnstableApi::class)
    private fun applyPlayer() {
        // Canvas/video is fullscreen-only. When NOT expanded (mini-bar / hidden), DETACH the video surface so
        // the Canvas/video stops rendering in the collapsed bar. `playerView.player = null` clears ONLY the
        // view's video surface (clearVideoSurface); the actual playback lives in the service player behind
        // the MediaController (mainPlayer), so AUDIO IS UNAFFECTED — it keeps playing while collapsed. The
        // static bg_image (blurred art) shows instead. Video/Canvas re-attaches on expand (below), rendering
        // at the live position. Setting isVisible alone did NOT stop the SurfaceView-backed PlayerView —
        // detaching the surface is the reliable stop (the true analog of KenBurns' animator pause).
        if (uiViewModel.playerSheetState.value != STATE_EXPANDED) {
            binding?.playerView?.player = null
            backgroundPlayer?.playWhenReady = false   // no-op for the main-player video path (null); pauses
                                                      // the silent Canvas loop in the background-streamable case
            binding?.playerView?.isVisible = false
            binding?.bgImage?.isVisible = true
            return
        }
        val mainPlayer = viewModel.browser.value
        val background = viewModel.playerState.current.value?.mediaItem?.background
        val visible = if (mainPlayer.hasVideo()) {
            binding?.playerView?.player = mainPlayer
            binding?.playerView?.resizeMode = RESIZE_MODE_FIT
            backgroundPlayer?.release()
            backgroundPlayer = null
            true
        } else if (background != null) {
            if (oldBg != background || backgroundPlayer == null) {
                oldBg = background
                backgroundPlayer?.release()
                backgroundPlayer = getPlayer(requireContext(), viewModel.cache, background)
            }
            binding?.playerView?.player = backgroundPlayer
            binding?.playerView?.resizeMode = RESIZE_MODE_ZOOM
            backgroundPlayer?.playWhenReady = true   // resume a Canvas that was paused on collapse
            true
        } else {
            backgroundPlayer?.release()
            backgroundPlayer = null
            binding?.playerView?.player = null
            false
        }
        applyVideoVisibility(visible)
    }

    @OptIn(UnstableApi::class)
    private fun configureBackgroundPlayerView() {
        binding?.playerView?.subtitleView?.setStyle(
            CaptionStyleCompat(
                Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT,
                EDGE_TYPE_OUTLINE, Color.BLACK, null
            )
        )
        observe(viewModel.serverAndTracks) { applyPlayer() }
    }

    companion object {
        private fun Context.showBackground() = getSettings().showBackground()
        const val DYNAMIC_PLAYER = "dynamic_player"
        const val PLAYER_COLOR = "player_app_color"
        fun Context.isDynamic(): Boolean =
            getSettings().getBoolean(DYNAMIC_PLAYER, true)

        private fun Context.isPlayerColor() =
            getSettings().getBoolean(PLAYER_COLOR, false)

        @OptIn(UnstableApi::class)
        fun getPlayer(
            context: Context, cache: SimpleCache, video: Streamable.Media.Background,
        ): ExoPlayer {
            val cacheFactory = CacheDataSource
                .Factory().setCache(cache)
                .setUpstreamDataSourceFactory(
                    DefaultHttpDataSource.Factory()
                        .setDefaultRequestProperties(video.request.headers)
                )
            val factory = DefaultMediaSourceFactory(context)
                .setDataSourceFactory(cacheFactory)
            val player = ExoPlayer.Builder(context).setMediaSourceFactory(factory).build()
            player.setMediaItem(MediaItem.fromUri(video.request.url.toUri()))
            player.repeatMode = REPEAT_MODE_ONE
            player.volume = 0f
            player.prepare()
            player.play()
            return player
        }
    }
}