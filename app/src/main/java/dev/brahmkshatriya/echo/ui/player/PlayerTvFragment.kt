package dev.brahmkshatriya.echo.ui.player

import android.graphics.Color
import androidx.fragment.app.FragmentManager
import android.content.res.ColorStateList
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedVectorDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.doOnLayout
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.commitNow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import androidx.media3.common.MediaItem
import androidx.media3.common.Player.REPEAT_MODE_ALL
import androidx.media3.common.Player.REPEAT_MODE_OFF
import androidx.media3.common.Player.REPEAT_MODE_ONE
import com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
import com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_HIDDEN
import com.google.android.material.color.MaterialColors
import com.google.android.material.slider.Slider
import kotlinx.coroutines.flow.combine
import androidx.core.content.ContextCompat
import androidx.core.view.MenuItemCompat
import android.view.MenuItem
import dev.brahmkshatriya.echo.MainActivity
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.databinding.FragmentPlayerTvBinding
import dev.brahmkshatriya.echo.ui.media.more.MediaMoreBottomSheet
import dev.brahmkshatriya.echo.playback.MediaItemUtils.context
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLiked
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.playback.MediaItemUtils.unloadedCover
import dev.brahmkshatriya.echo.ui.common.UiViewModel
import dev.brahmkshatriya.echo.ui.player.PlayerColors.Companion.defaultPlayerColors
import dev.brahmkshatriya.echo.ui.player.PlayerColors.Companion.getColorsFrom
import dev.brahmkshatriya.echo.ui.player.more.info.TrackInfoFragment
import dev.brahmkshatriya.echo.ui.player.more.lyrics.LyricsFragment
import dev.brahmkshatriya.echo.ui.player.more.upnext.QueueFragment
import dev.brahmkshatriya.echo.ui.player.quality.FormatUtils.getPillDetails
import dev.brahmkshatriya.echo.utils.ContextUtils.getSettings
import dev.brahmkshatriya.echo.utils.ContextUtils.observe
import dev.brahmkshatriya.echo.common.models.ImageHolder
import dev.brahmkshatriya.echo.common.models.ImageHolder.Companion.toImageHolder
import dev.brahmkshatriya.echo.utils.PodcastShow.artistLine
import dev.brahmkshatriya.echo.utils.image.ImageUtils.findInMemory
import dev.brahmkshatriya.echo.utils.image.ImageUtils.getCachedDrawable
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadDrawable
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadRoundedInto
import dev.brahmkshatriya.echo.utils.ui.AutoClearedValue.Companion.autoClearedNullable
import dev.brahmkshatriya.echo.utils.ui.CheckBoxListener
import dev.brahmkshatriya.echo.utils.ui.UiUtils.setMarqueeText
import dev.brahmkshatriya.echo.utils.ui.UiUtils.toTimeString
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import java.lang.ref.WeakReference
import kotlin.math.max
import kotlin.math.min

class PlayerTvFragment : Fragment(), LyricsFragment.TvHost {

    private var binding by autoClearedNullable<FragmentPlayerTvBinding>()
    private val viewModel by activityViewModel<PlayerViewModel>()
    private val uiViewModel by activityViewModel<UiViewModel>()

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        binding = FragmentPlayerTvBinding.inflate(inflater, container, false)
        return binding!!.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        configureBack()
        configureControls()
        configureColors()
        configurePanel(savedInstanceState)
    }

    /**
     * [2026-12-26] UP NEXT, LYRICS AND INFO, TV only: the phone's own pages, one at a time, in one panel over the right side.
     * [panel] is the one that is open, or null, and [panelOpener] the button that opened it, which gets the focus back.
     */
    enum class Panel(val title: Int, val button: Int, val create: () -> Fragment) {
        UP_NEXT(R.string.up_next, R.id.tv_up_next, { QueueFragment() }),
        LYRICS(R.string.lyrics, R.id.tv_lyrics, { LyricsFragment() }),
        INFO(R.string.info, R.id.tv_info, { TrackInfoFragment() })
    }

    private var panel: Panel? = null
    private var panelOpener = 0

    // The page behind the player when the panel opened; see landOnNewPage.
    private var pageBehind: WeakReference<Fragment>? = null

    override val lyricsSource get() = binding?.tvPanelSource

    // Back first ends what is going on in the page (a song being moved, browsing the lyrics), then closes the panel.
    private val panelBack = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            val ended = when (val page = panelPage()) {
                is QueueFragment -> page.cancelMove()
                is LyricsFragment -> page.stopBrowsing()
                else -> false
            }
            if (!ended) closePanel()
        }
    }

    // Closes the player to the mini bar; the music is not touched.
    private val playerBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = uiViewModel.changePlayerState(STATE_HIDDEN)
    }

    /**
     * Added again each time the player opens, the panel opens and the app resumes: the last one added is asked first, so the panel
     * comes before the player, and both before the pages behind them.
     * [2026-12-27] The player's too, not only the panel's. A page added later was asked first, and two act on Back for themselves: a
     * web sign-in page with history, and the add-songs page with its list of chosen songs open. The arrow was the way round that.
     */
    private fun putBackFirst() {
        val dispatcher = requireActivity().onBackPressedDispatcher
        playerBack.remove()
        dispatcher.addCallback(viewLifecycleOwner, playerBack)
        if (panel == null) return
        panelBack.remove()
        dispatcher.addCallback(viewLifecycleOwner, panelBack)
    }

    private fun panelPage() = childFragmentManager.findFragmentById(R.id.tv_panel_page)

    private fun configurePanel(savedInstanceState: Bundle?) {
        Panel.entries.forEach { each ->
            binding!!.root.findViewById<View>(each.button).setOnClickListener { openPanel(each, each.button) }
        }
        // From the ⋮ menu (MediaMoreBottomSheet.getPlayerButtons).
        parentFragmentManager.setFragmentResultListener(OPEN_PANEL, viewLifecycleOwner) { _, result ->
            result.getString(OPEN_PANEL)?.let { openPanel(Panel.valueOf(it), R.id.menu_more) }
        }
        // Open before the activity was recreated (the player colour setting does that on a song change): its page is restored already.
        savedInstanceState?.getString(OPEN_PANEL)?.let {
            openPanel(Panel.valueOf(it), savedInstanceState.getInt(PANEL_OPENER))
        }
        if (panel == null) removePanelPage()
        viewLifecycleOwner.observe(uiViewModel.playerSheetState) {
            if (it == STATE_EXPANDED || panel == null) return@observe
            closePanel()
            landOnNewPage()
        }
    }

    private fun openPanel(wanted: Panel, opener: Int) {
        val b = binding ?: return
        if (panel != null || uiViewModel.playerSheetState.value != STATE_EXPANDED) return
        if (childFragmentManager.isStateSaved) return
        panel = wanted
        panelOpener = opener
        pageBehind = requireActivity().supportFragmentManager.findFragmentById(R.id.navHostFragment)?.let { WeakReference(it) }
        // Nothing behind the panel takes the focus: not from a key at its edge, nor from what lands on play/pause or the ⋮ by itself
        // (UiViewModel's settle, MainActivity.onWindowFocusChanged, returnFocusToMoreWhenSheetCloses).
        b.tvPlayerContent.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        b.tvToolbar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        b.tvPanelTitle.setText(wanted.title)
        b.tvPanelSource.isVisible = wanted == Panel.LYRICS
        b.tvPanelMoving.isInvisible = true
        b.tvPanelEmpty.isVisible = false
        b.tvPanel.isVisible = true
        if (panelPage() == null) childFragmentManager.commitNow { add(R.id.tv_panel_page, wanted.create()) }
        (panelPage() as? QueueFragment)?.run {
            onTvMoving = { binding?.tvPanelMoving?.isInvisible = !it }
            onTvEmpty = { binding?.tvPanelEmpty?.isVisible = it }
        }
        putBackFirst()
    }

    // The button takes the focus before the page goes, or Android would hand it to the first thing on the screen. When the player went
    // away with the panel open and the focus has already moved on (MainActivity.claimBrowsingFocus), it stays there.
    private fun closePanel() {
        if (panel == null) return
        panel = null
        panelBack.remove()
        val b = binding ?: return
        b.tvPlayerContent.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        b.tvToolbar.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        if (uiViewModel.playerSheetState.value == STATE_EXPANDED || b.tvPanel.hasFocus())
            b.root.findViewById<View>(panelOpener)?.requestFocus()
        b.tvPanel.isVisible = false
        removePanelPage()
    }

    private fun removePanelPage() {
        val page = panelPage() ?: return
        childFragmentManager.commitNow(allowStateLoss = true) { remove(page) }
    }

    /**
     * [2026-12-26] A page opened from the panel (an album in Info, the extension pages in the lyrics source picker) gets the focus, the
     * same way as one opened from "Playing from". FragmentUtils.openFragment closes the player first and adds the page with its next
     * message, so look for it after that one.
     */
    private fun landOnNewPage() {
        val root = binding?.root ?: return
        val main = activity as? MainActivity ?: return
        val before = pageBehind
        val page = {
            main.supportFragmentManager.findFragmentById(R.id.navHostFragment)?.takeIf { it !== before?.get() }?.view
        }
        root.post { root.post { if (page() != null) main.landOnOpenedPage(page) } }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        panel?.let {
            outState.putString(OPEN_PANEL, it.name)
            outState.putInt(PANEL_OPENER, panelOpener)
        }
    }

    private fun configureBack() {
        // PlayerToolbarStyle, shared with the phone, sets a down arrow here. [2026-12-27] The TV player has no arrow at all now: see
        // the note at the end of fragment_player_tv.xml's tv_player_content.
        binding!!.tvToolbar.navigationIcon = null
        // [2026-12-25] PlayerToolbarStyle sets both; on TV "Playing from" is tvPlayingFrom, in the right column.
        binding!!.tvToolbar.title = null
        binding!!.tvToolbar.subtitle = null
        // ⚠⚠ THE ⋮ IS INFLATED HERE, BECAUSE THE SHARED STYLE NO LONGER DOES IT (2026-10-31). Until bc25f358
        // (2026-08-28, "Rework the full-screen player's lower region") PlayerToolbarStyle carried
        // `menu = @menu/more_menu`; that commit moved the PHONE's overflow down beside the heart and removed the
        // item from the shared style, which silently took the TV player's ⋮ with it. Everything below - the
        // focus routing, the click handler opening MediaMoreBottomSheet - kept pointing at a menu_more view that
        // no longer existed, so on TV there was nothing to see or focus (1158). Tinted amoled_fg, like the rest
        // of the TV player's chrome. [CORRECTED 2026-10-31] Now white - it sits on a dark scrim; see the tint below.
        binding!!.tvToolbar.inflateMenu(R.menu.more_menu)
        binding!!.tvToolbar.menu.findItem(R.id.menu_more)?.let {
            // ALWAYS, not the menu's ifRoom: collapsed into an overflow button it would lose the menu_more id
            // that the focus routing below targets.
            it.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            // White, not amoled_fg (2026-10-31): the ⋮ always sits on the dark tv_minimize_scrim (wireMoreButtonFocus),
            // and amoled_fg follows night mode - black in light mode, i.e. black-on-dark.
            MenuItemCompat.setIconTintList(it, ColorStateList.valueOf(Color.WHITE))
        }
        // Let the toolbar's overflow action (menu_more) receive D-pad focus. The old FOCUS_BLOCK_DESCENDANTS
        // blocked EVERY descendant to hide the removed nav-icon slot — but navigationIcon=null above already
        // removes that view from the tree, and title/subtitle aren't focusable, so AFTER_DESCENDANTS exposes
        // ONLY the overflow button. (TO the overflow is wired by id, resolved to the current instance at focus-search time:
        // routeAroundHeart, and tv_playing_from's nextFocusUp in the XML.)
        binding!!.tvToolbar.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        // Routing FROM the overflow: Down -> "Playing from", the heart or the seek bar (routeAroundHeart); Left/Up/Right stay on it
        // ([2026-12-27] Left went to the minimize arrow, which is gone). ActionMenuView (re)builds its item view on
        // layout, so RE-APPLY on every toolbar layout — a rebuilt view would otherwise lose these ids.
        fun wireMoreButtonFocus() {
            binding?.tvToolbar?.findViewById<View>(R.id.menu_more)?.apply {
                // The player's 4dp ring; the action view's own highlight is too faint at
                // 10 feet. Set once per built view (ActionMenuView may rebuild it, hence the null check).
                if (foreground == null) foreground = ContextCompat.getDrawable(context, R.drawable.tv_focus_indicator)
                // Visible at all times, not only when focused (2026-10-31): a 40%-black circular scrim
                // under the amoled_fg icon [CORRECTED 2026-10-31: the icon is now white,
                // since amoled_fg is black in light mode and the scrim is always dark]. amoled_fg follows night mode, not the
                // player background (which is the album accent when Player Color is on), so on its own it is not
                // guaranteed to read; the scrim gives it the same contrast everywhere.
                // Once per built view: setting a background re-lays out the toolbar, which re-runs this function.
                if (getTag(R.id.tv_more_scrim) != true) {
                    background = ContextCompat.getDrawable(context, R.drawable.tv_minimize_scrim)
                    setTag(R.id.tv_more_scrim, true)
                }
                nextFocusLeftId = R.id.menu_more
                nextFocusUpId = R.id.menu_more
                nextFocusRightId = R.id.menu_more
            }
            routeAroundHeart()
        }
        binding!!.tvToolbar.doOnLayout { wireMoreButtonFocus() }
        binding!!.tvToolbar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> wireMoreButtonFocus() }
        playerBack.isEnabled = uiViewModel.playerSheetState.value == STATE_EXPANDED
        putBackFirst()
        viewLifecycleOwner.observe(uiViewModel.playerSheetState) { state ->
            playerBack.isEnabled = state == STATE_EXPANDED
            if (state == STATE_EXPANDED) putBackFirst()
            updateWaveMotion()
            // Landing is driven by the physical settle in UiViewModel.onStateChanged plus the single
            // MainActivity window-focus arbiter — the old flow-driven doOnLayout here raced the unlock.
        }
    }

    // Wave motion — TV twin of PlayerFragment.updateWaveMotion(); the gating note lives in styles.xml
    // (EchoLinearProgressIndicator.Wavy) and applies verbatim here. Two TV-specific differences:
    //   - TV rests at STATE_HIDDEN, not STATE_COLLAPSED (it has a separate mini bar), so the on-screen
    //     test is "== STATE_EXPANDED" rather than "!= STATE_COLLAPSED".
    //   - PlayerTvFragment had no onPause/onResume at all, so unlike the phone there was no Ken Burns
    //     discipline to mirror; the pair below exists solely for this.
    private var waveSpeedPx = -1
    private var waveAmplitudePx = -1
    private var waveResumed = false

    private fun updateWaveMotion() {
        val wave = binding?.tvSeekWaveBar ?: return
        if (waveSpeedPx < 0) {
            waveSpeedPx = wave.waveSpeed
            waveAmplitudePx = wave.waveAmplitude
        }
        // playWhenReady, not Current.isPlaying — see the note on PlayerFragment's twin of this line.
        val playing = viewModel.playWhenReady.value
        val expanded = uiViewModel.playerSheetState.value == STATE_EXPANDED
        wave.waveAmplitude = if (playing) waveAmplitudePx else 0
        wave.waveSpeed = if (playing && expanded && waveResumed) waveSpeedPx else 0
    }

    override fun onPause() {
        super.onPause()
        waveResumed = false
        updateWaveMotion()
    }

    override fun onResume() {
        super.onResume()
        waveResumed = true
        updateWaveMotion()
        putBackFirst()
    }

    private val likeListener = CheckBoxListener { viewModel.likeCurrent(it) }

    private val playingFromPage by lazy {
        PlayingFromPage(this, viewModel, uiViewModel) { (activity as? MainActivity)?.landOnOpenedPage(it) }
    }

    private fun heartUsable() = binding?.tvTrackHeart?.run { isVisible && isEnabled } == true

    private fun configureControls() {
        val binding = binding!!
        binding.tvTrackHeart.addOnCheckedStateChangedListener(likeListener)

        // Track metadata
        observe(viewModel.playerState.current) { current ->
            if (current == null) {
                uiViewModel.changePlayerState(STATE_HIDDEN)
                return@observe
            }
            val item = current.mediaItem
            val track = item.track
            // [2026-12-25] Not marquee(): this one keeps scrolling through play and pause, as on the phone.
            binding.tvTrackTitle.setMarqueeText(track.title)
            // [2026-12-26] A podcast episode shows its show (PodcastShow).
            binding.tvTrackArtist.text = track.artistLine

            val itemContext = item.context
            val open = playingFromPage.opener(item)
            // Nothing to open any more: move the focus on before the view stops taking it.
            if (open == null && binding.tvPlayingFrom.hasFocus())
                (if (heartUsable()) binding.tvTrackHeart else binding.tvSeekBar).requestFocus()
            binding.tvPlayingFrom.setOnClickListener(open?.let { View.OnClickListener { _ -> it() } })
            binding.tvPlayingFrom.isClickable = open != null
            binding.tvPlayingFrom.isFocusable = open != null
            binding.tvPlayingFromLabel.isVisible = itemContext != null
            binding.tvPlayingFrom.isVisible = itemContext != null
            binding.tvPlayingFrom.setMarqueeText(itemContext?.title)
            routeAroundHeart()
            showPlayingExtension(binding.tvExtensionIcon, viewModel, item, R.drawable.ic_tv_extension_32dp)

            likeListener.enabled = false
            binding.tvTrackHeart.isChecked = item.isLiked
            likeListener.enabled = true
            lifecycleScope.launch {
                // && isLikeable (2026-11-02): no heart for an item the extension marks not likeable (a Deezer podcast
                // episode), as on the phone. The focus hand-off below covers this hide too.
                val showHeart = viewModel.isLikeClient(item.extensionId) && item.track.isLikeable
                // Hiding the FOCUSED heart (next track from an extension without likes) dropped focus out of the
                // player entirely (2026-10-31). Hand it to the heart's own Down neighbour first.
                if (!showHeart && binding.tvTrackHeart.hasFocus()) binding.tvSeekBar.requestFocus()
                binding.tvTrackHeart.isVisible = showHeart
                routeAroundHeart()
            }
        }

        // [2026-12-25] TextView stops its scroll when it loses focus even while it is selected, and only a new selection starts it
        // again. Posted, so it runs after TextView's own focus handling.
        binding.tvPlayingFrom.setOnFocusChangeListener { v, focused ->
            if (!focused) v.post { if (v.isSelected) { v.isSelected = false; v.isSelected = true } }
        }

        // Play / pause
        val playPauseListener = CheckBoxListener { viewModel.setPlaying(it) }
        // Not saved, or a restore presses play: see PlayerFragment.configurePlayerControls.
        binding.tvTrackPlayPause.isSaveEnabled = false
        binding.tvTrackPlayPause.addOnCheckedStateChangedListener(playPauseListener)
        observe(viewModel.playWhenReady) {
            // Also the wave's primary driver — observe() is flowWithLifecycle(STARTED) over a StateFlow,
            // so this re-asserts on every ON_START and a missed edge self-corrects. Folded into the
            // existing observer rather than adding a second one over the same flow.
            updateWaveMotion()
            playPauseListener.enabled = false
            binding.tvTrackPlayPause.isChecked = it
            playPauseListener.enabled = true
            binding.tvPlayingIndicator.alpha = if (viewModel.buffering.value && it) 1f else 0f
        }
        observe(viewModel.buffering) {
            binding.tvPlayingIndicator.alpha = if (it && viewModel.playWhenReady.value) 1f else 0f
        }

        // Progress
        observe(viewModel.progress) { (curr, buff) ->
            binding.tvBufferBar.progress = buff.toInt()
            if (!binding.tvSeekBar.isPressed) {
                binding.tvSeekWaveBar.progress = curr.toInt()
                binding.tvSeekBar.value =
                    max(0f, min(curr.toFloat(), binding.tvSeekBar.valueTo))
                binding.tvCurrentTime.text = curr.toTimeString()
            }
        }
        // DELIBERATE MIRROR of PlayerFragment's duration observer (see the rationale there): combine
        // totalDuration + current so the track-duration fallback re-fires when current arrives, instead of
        // being stranded behind a totalDuration null->null that never emits. Keep the two in sync; this one
        // writes the TV views (tvBufferBar / tvSeekBar / tvTotalTime).
        observe(combine(viewModel.totalDuration, viewModel.playerState.current) { total, current ->
            total ?: current?.track?.duration ?: 0L
        }) { duration ->
            binding.tvBufferBar.max = duration.toInt()
            binding.tvSeekWaveBar.max = duration.toInt()
            binding.tvSeekBar.apply {
                value = max(0f, min(value, duration.toFloat()))
                valueTo = 1f + duration
            }
            binding.tvTotalTime.text = duration.toTimeString()
        }

        // Seek bar interactions
        binding.tvSeekBar.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                binding.tvCurrentTime.text = value.toLong().toTimeString()
                // Mirrors PlayerFragment: the wave is a separate view, the progress observer is gated on
                // !isPressed, so without this the wave lags the thumb for the whole drag. On TV the drag
                // also arrives from DPAD_LEFT/RIGHT via seekToAdd, which comes back through the observer.
                binding.tvSeekWaveBar.progress = value.toInt()
            }
        }
        binding.tvSeekBar.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit
            override fun onStopTrackingTouch(slider: Slider) =
                viewModel.seekTo(slider.value.toLong())
        })
        binding.tvSeekBar.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { viewModel.seekToAdd(-10_000); true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { viewModel.seekToAdd(10_000); true }
                else -> false
            }
        }

        // Skip buttons
        binding.tvTrackNext.setOnClickListener {
            viewModel.next()
            (binding.tvTrackNext.icon as Animatable).start()
        }
        observe(viewModel.nextEnabled) {
            // Disabling the FOCUSED Next (the last track, repeat off) must not strand focus (2026-10-31): hand it
            // to Next's Left neighbour, play/pause. Previous needs nothing - it is enabled whenever an item is
            // current (PlayerUiListener's previousEnabled).
            if (!it && binding.tvTrackNext.hasFocus()) binding.tvTrackPlayPause.requestFocus()
            binding.tvTrackNext.isEnabled = it
            // [2026-12-21] Android follows a nextFocus id to a disabled view and then cannot focus it, so Right from play/pause
            // and Left from Repeat did nothing on the last song. While Next is off they point past it, at each other.
            binding.tvTrackPlayPause.nextFocusRightId = if (it) R.id.tv_track_next else R.id.tv_track_repeat
            binding.tvTrackRepeat.nextFocusLeftId = if (it) R.id.tv_track_next else R.id.tv_track_play_pause
        }

        binding.tvTrackPrevious.setOnClickListener {
            viewModel.previous()
            (binding.tvTrackPrevious.icon as Animatable).start()
        }
        observe(viewModel.previousEnabled) { binding.tvTrackPrevious.isEnabled = it }

        // Shuffle
        val shuffleListener = CheckBoxListener { viewModel.setShuffle(it) }
        binding.tvTrackShuffle.addOnCheckedStateChangedListener(shuffleListener)
        observe(viewModel.shuffleMode) {
            shuffleListener.enabled = false
            binding.tvTrackShuffle.isChecked = it
            shuffleListener.enabled = true
        }

        // Repeat
        val repeatModes = listOf(REPEAT_MODE_OFF, REPEAT_MODE_ALL, REPEAT_MODE_ONE)
        val animatedDrawables = requireContext().run {
            fun anim(id: Int) = AppCompatResources.getDrawable(this, id) as AnimatedVectorDrawable
            listOf(
                anim(R.drawable.ic_repeat_one_to_repeat_off_40dp),
                anim(R.drawable.ic_repeat_off_to_repeat_40dp),
                anim(R.drawable.ic_repeat_to_repeat_one_40dp)
            )
        }
        val staticDrawables = requireContext().run {
            fun d(id: Int) = AppCompatResources.getDrawable(this, id)!!
            listOf(
                d(R.drawable.ic_repeat_off_40dp),
                d(R.drawable.ic_repeat_40dp),
                d(R.drawable.ic_repeat_one_40dp)
            )
        }
        binding.tvTrackRepeat.icon =
            staticDrawables[repeatModes.indexOf(viewModel.repeatMode.value)]

        // [2026-12-25] isActivated fills the circle while repeat is on, as on the phone (configureColors' lists read it).
        binding.tvTrackRepeat.isActivated = viewModel.repeatMode.value != REPEAT_MODE_OFF
        fun changeRepeatDrawable(mode: Int) = binding.tvTrackRepeat.run {
            isActivated = mode != REPEAT_MODE_OFF
            icon = animatedDrawables[repeatModes.indexOf(mode)]
            (icon as Animatable).start()
        }
        binding.tvTrackRepeat.setOnClickListener {
            val mode = when (viewModel.repeatMode.value) {
                REPEAT_MODE_OFF -> REPEAT_MODE_ALL
                REPEAT_MODE_ALL -> REPEAT_MODE_ONE
                else -> REPEAT_MODE_OFF
            }
            changeRepeatDrawable(mode)
            viewModel.setRepeat(mode)
        }
        observe(viewModel.repeatMode) { changeRepeatDrawable(it) }

        // Quality subtitle
        observe(viewModel.serverAndTracks) { (tracks, server, index) ->
            // Same hide-don't-blank rule as the phone pill - see the note there. TV matters slightly
            // more: these observers are flowWithLifecycle(STARTED) and serverAndTracks is a stateIn
            // StateFlow, so every ON_START replays the latest value. Under the old always-write shape a
            // stale value re-appeared on each return to the player; under this one an ungated (null)
            // value replays as hidden.
            val details = tracks?.getPillDetails(requireContext(), server, index, viewModel.pillSourceName())
                ?.joinToString(" ⦿ ")?.takeIf { it.isNotBlank() }
            if (details != null) binding.tvTrackSubtitle.text = details
            // [2026-12-26] Invisible, not gone: it has a line of its own now, and the buttons above moved when it came and went.
            binding.tvTrackSubtitle.isInvisible = details == null
        }

        // Overflow → the same media "more" sheet the phone player opens for the current track
        // (PlayerFragment.onMoreClicked): MediaMoreBottomSheet for the current item, fromPlayer=true.
        // The sheet is already used on TV from the feed/history/media pages, so it's reachable and
        // D-pad navigable as-is. No-op when nothing is playing.
        binding.tvToolbar.setOnMenuItemClickListener {
            if (it.itemId == R.id.menu_more) {
                viewModel.playerState.current.value?.let { current ->
                    returnFocusToMoreWhenSheetCloses()
                    MediaMoreBottomSheet.show(
                        this, requireActivity().supportFragmentManager,
                        R.id.navHostFragment, current.mediaItem.extensionId, current.track,
                        current.isLoaded, true
                    )
                }
                true
            } else false
        }
    }

    /**
     * ⚠️ THE HEART'S NEIGHBOURS, SET EXPLICITLY (2026-10-31). The heart sits between the seek bar and the ⋮:
     * seek bar Up -> heart, ⋮ Down -> heart. When the heart is hidden (an extension
     * without likes) or disabled, those ids point at a view that cannot take focus and Android falls back to a
     * geometric guess. Route straight across it instead, and back when it returns. Called whenever the heart's
     * visibility is set and whenever the ⋮ view is (re)built.
     * [2026-12-25] "Playing from" sits between the heart and the top row while it has a page to open, and is routed across the
     * same way while it has none. Also called on every song change for that.
     * [2026-12-27] The minimize arrow is gone, so with neither usable, Up from the seek bar is the ⋮.
     */
    private fun routeAroundHeart() {
        val b = binding ?: return
        val heartUsable = heartUsable()
        val pageUsable = b.tvPlayingFrom.isFocusable
        b.tvSeekBar.nextFocusUpId = when {
            heartUsable -> R.id.tv_track_heart
            pageUsable -> R.id.tv_playing_from
            else -> R.id.menu_more
        }
        // Up from the heart goes to the ⋮ directly above it on the right (2026-10-31). A hidden heart is never focused, so this
        // needs no branch.
        // [2026-12-25] To "Playing from" first when it has a page; its own Up is the ⋮ (fragment_player_tv.xml).
        b.tvTrackHeart.nextFocusUpId = if (pageUsable) R.id.tv_playing_from else R.id.menu_more
        val belowPage = if (heartUsable) R.id.tv_track_heart else R.id.tv_seek_bar
        b.tvPlayingFrom.nextFocusDownId = belowPage
        val belowTop = if (pageUsable) R.id.tv_playing_from else belowPage
        b.tvToolbar.findViewById<View>(R.id.menu_more)?.nextFocusDownId = belowTop
    }

    /**
     * Back (or any close) of the player's ⋮ sheet puts focus back on the ⋮ (2026-10-31), rather than leaving it to
     * the window's default. One-shot: unregisters on the first MediaMoreBottomSheet view destroyed. Skipped when
     * the sheet's action left the player (a page opened, so the player is no longer expanded); when an action
     * opened another sheet (Audio effects, Sleep timer, Quality) the ⋮ becomes the activity's focused view
     * underneath it, so closing that sheet lands there too.
     */
    private fun returnFocusToMoreWhenSheetCloses() {
        val manager = requireActivity().supportFragmentManager
        manager.registerFragmentLifecycleCallbacks(object : FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
                if (f !is MediaMoreBottomSheet) return
                fm.unregisterFragmentLifecycleCallbacks(this)
                val toolbar = binding?.tvToolbar ?: return
                toolbar.post {
                    if (uiViewModel.playerSheetState.value != STATE_EXPANDED) return@post
                    toolbar.findViewById<View>(R.id.menu_more)?.requestFocus()
                }
            }
        }, false)
    }

    private var lastDrawable: Drawable? = null

    /**
     * [2026-12-26] THE COVER, as the phone's player does it (PlayerTrackAdapter.standIn and retryLoad). It showed the note until the
     * 1920 cover arrived, and a failed load kept the note.
     * - A new song first shows a copy already on the device: from memory at any size, then its saved copy, then the note. It is put
     *   on the view here and not left to the load, so the song before's cover is gone at once, even if the load has to wait.
     * - Then the 1920 cover ([toMaxRes]) replaces it. That is the only load, so the view ends on it.
     * - A failed load keeps the copy and is tried again after each of [COVER_RETRY_MS], on the next `current` update, when the
     *   player is opened and when the app comes back.
     * A late answer for another song cannot paint: this is a normal view load, so Coil cancels it when the next one starts; and
     * [coverKey] keeps it from marking the wrong song. All state is local, so a new view starts clean.
     */
    private fun coverLoader(): (MediaItem) -> Unit {
        var coverKey: Pair<String, ImageHolder?>? = null
        var failed = false
        var tries = 0
        var retry: Job? = null
        fun load(item: MediaItem) {
            val albumArt = binding?.tvAlbumArt ?: return
            val cover = item.track.cover.toMaxRes()
            val key = item.mediaId to cover
            val before = coverKey
            if (key == before && !failed) return
            retry?.cancel()
            if (key != before) tries = 0
            coverKey = key
            failed = false
            // The same song with a new cover (its details loaded) keeps what is on screen until that cover arrives.
            if (item.mediaId != before?.first) {
                val context = albumArt.context
                // [2026-11-26] Themed art_music, not the untinted black ic_music: the 1175 rule for placeholders, as on the phone.
                albumArt.setImageDrawable(
                    findInMemory(context, item.track.cover, item.unloadedCover)
                        ?: item.unloadedCover?.getCachedDrawable(context)
                        ?: AppCompatResources.getDrawable(context, R.drawable.art_music)
                )
            }
            cover.loadRoundedInto(albumArt, 24f, R.drawable.art_music, standIn = albumArt.drawable) { loaded ->
                if (coverKey == key) {
                    failed = !loaded
                    val wait = COVER_RETRY_MS.getOrNull(tries)
                    if (failed && wait != null) {
                        tries++
                        retry = lifecycleScope.launch {
                            delay(wait)
                            load(item)
                        }
                    }
                }
            }
        }
        return ::load
    }

    private fun configureColors() {
        val loadCover = coverLoader()
        observe(uiViewModel.playerSheetState) { state ->
            if (state == STATE_EXPANDED) viewModel.playerState.current.value?.let { loadCover(it.mediaItem) }
        }
        observe(viewModel.playerState.current) { current ->
            if (current == null) return@observe
            val cover = current.track.cover
            if (binding == null) return@observe
            loadCover(current.mediaItem)
            // Context captured HERE, synchronously in the observe body while the fragment is provably
            // attached — not re-fetched after the suspend below. The old code called requireContext() again
            // on resumption, which threw "not attached to a context" whenever an activity recreation (the
            // accent path below calls recreate() itself; night-mode/settings changes do too) detached the
            // fragment mid-load. Nothing in the tail needs a *fresh* context: getSettings() is
            // SharedPreferences and getColorsFrom() is Palette + a config read, both fine on the context the
            // load started with — and semantically that IS the right one, since these colours belong to the
            // load that was kicked off then.
            val ctx = requireContext()
            lifecycleScope.launch {
                val drawable = cover.loadDrawable(ctx)
                if (lastDrawable !== drawable) {
                    uiViewModel.playerDrawable.value = drawable
                    val dynamic = ctx.getSettings().getBoolean(DYNAMIC_PLAYER, true)
                    val colors = if (dynamic) ctx.getColorsFrom(drawable?.toBitmap()) else null
                    uiViewModel.playerColors.value = colors
                    // Assigned AFTER the work, not before. Pre-assigning meant any early exit from the tail
                    // left the cache claiming this drawable had been applied when its colours never were —
                    // and since the guard is identity-based, the same drawable would then short-circuit
                    // forever and the player would keep stale colours. Safe to move: loadDrawable above is
                    // the only suspension point, so everything from the check to here is synchronous on
                    // Main and no other coroutine can interleave between them.
                    lastDrawable = drawable
                }
            }
        }

        observe(uiViewModel.playerColors) {
            val ctx = requireContext()
            val dynamic = ctx.getSettings().getBoolean(DYNAMIC_PLAYER, true)
            val playerColor = ctx.getSettings().getBoolean(PLAYER_COLOR, false)

            if (playerColor && dynamic) {
                val newAccent = it?.accent
                if (uiViewModel.lastPlayerAccentColor != newAccent) {
                    // The bookkeeping is written only where the recreate actually happens. It used to be
                    // assigned up front, which broke the DEFERRED branch: withResumed resumes its caller
                    // through a dispatch, and that dispatch is a cancellation point — so the coroutine could
                    // be cancelled after recreate() was requested but before an assignment placed *after*
                    // withResumed, leaving the flag stale and the accent retrying on every emission forever.
                    // lastPlayerAccentColor lives on UiViewModel, which SURVIVES recreate(), so the write
                    // persists across the teardown it just triggered. Nothing else re-applies the accent —
                    // MainActivity.applyUiChanges seeds the theme from playerColors at activity creation
                    // only — so a dropped recreate does not self-heal, which is why this ordering matters.
                    if (requireActivity().lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        requireActivity().recreate()
                        uiViewModel.lastPlayerAccentColor = newAccent
                    } else {
                        lifecycleScope.launch {
                            lifecycle.withResumed {
                                // No suspension point between these two, so cancellation cannot land
                                // between the recreate and the flag that records it.
                                requireActivity().recreate()
                                uiViewModel.lastPlayerAccentColor = newAccent
                            }
                        }
                    }
                    return@observe
                }
            }

            val colors = it ?: ctx.defaultPlayerColors()
            val b = binding ?: return@observe

            b.root.setBackgroundColor(if (dynamic) colors.accent else colors.background)
            b.tvBgGradient.imageTintList = ColorStateList.valueOf(colors.background)
            // Accent goes on the WAVE, not the Slider's active track — see PlayerFragment's twin of this
            // line. A runtime tint here would override the transparent trackColorActive in XML and draw a
            // straight line back under the wave.
            // ⚠⚠ NEUTRAL, MIRRORING PlayerFragment - AND THE CASE IS STRONGER HERE, NOT WEAKER.
            // Read the full rationale at PlayerFragment's twin of this line. On phone the wave and its
            // background are two colours drawn from ONE image; on TV, `b.root.setBackgroundColor(...)` a few
            // lines above sets the root to `colors.accent` ITSELF when dynamic - so the wave and the surface
            // behind it were the SAME VALUE, not merely the same region of colour space. Invisible by
            // arithmetic rather than by coincidence.
            // TV already uses amoled_fg for its own chrome (icon tints, text in fragment_player_tv.xml), so
            // this matches what is beside it. tvPlayingIndicator below KEEPS the accent: it is not on the
            // seek row and does not sit on the progress track.
            val seekNeutral = ContextCompat.getColor(ctx, R.color.amoled_fg)
            b.tvSeekWaveBar.setIndicatorColor(seekNeutral)
            b.tvSeekBar.thumbTintList = ColorStateList.valueOf(seekNeutral)
            b.tvPlayingIndicator.setIndicatorColor(colors.accent)
            // tvBufferBar.setIndicatorColor is DELIBERATELY ABSENT — mirrors PlayerFragment. The buffer
            // indicator is transparent in XML because DeterminateDrawable never assigns startFraction, so
            // it could only draw from the left edge and put a solid line under the whole played portion,
            // visible through the wave. A runtime setIndicatorColor here would override that XML. Only the
            // rail is tinted. See the note on tv_buffer_bar in fragment_player_tv.xml.
            b.tvBufferBar.trackColor = colors.onBackground
            b.tvCurrentTime.setTextColor(colors.onBackground)
            b.tvTotalTime.setTextColor(colors.onBackground)
            b.tvTrackTitle.setTextColor(colors.onBackground)
            b.tvTrackArtist.setTextColor(colors.onBackground)
            b.tvPlayingFromLabel.setTextColor(colors.onBackground)
            b.tvPlayingFrom.setTextColor(colors.onBackground)

            // [2026-12-25] The phone's button colours, same values: see transportGlyph and transportCircle in
            // PlayerFragment's playerColors observer for why each is what it is. Play/pause is absent there too: its disc and
            // glyph are the theme's colorPrimary / colorOnPrimary pair, set in XML.
            val fill = MaterialColors.getColor(ctx, androidx.appcompat.R.attr.colorPrimary, colors.onBackground)
            val onFill = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnPrimary, colors.background)
            val glyph = ColorStateList(
                arrayOf(
                    intArrayOf(-android.R.attr.state_enabled),
                    intArrayOf(android.R.attr.state_checked),
                    intArrayOf(android.R.attr.state_activated),
                    intArrayOf()
                ),
                intArrayOf(ColorUtils.setAlphaComponent(colors.onBackground, 0x61), onFill, onFill, colors.onBackground)
            )
            val circle = ColorStateList(
                arrayOf(
                    intArrayOf(android.R.attr.state_checked),
                    intArrayOf(android.R.attr.state_activated),
                    intArrayOf()
                ),
                intArrayOf(fill, fill, ColorUtils.setAlphaComponent(colors.onBackground, 0x1F))
            )
            b.tvTrackShuffle.buttonTintList = glyph
            b.tvTrackShuffle.backgroundTintList = circle
            listOf(b.tvTrackPrevious, b.tvTrackNext, b.tvTrackRepeat, b.tvUpNext, b.tvLyrics, b.tvInfo).forEach {
                it.iconTint = glyph
                it.backgroundTintList = circle
            }
        }
    }

    private fun ImageHolder?.toMaxRes(): ImageHolder? {
        val holder = (this as? ImageHolder.NetworkRequestImageHolder) ?: return this
        val url = holder.request.url
        if (!url.contains("cdn-images.dzcdn.net")) return this
        val newUrl = url.replace(Regex("""\d+x\d+(?=-000000-)"""), "1920x1920")
        return newUrl.toImageHolder(holder.request.headers, holder.crop)
    }

    companion object {
        private const val OPEN_PANEL = "open_panel"
        private const val PANEL_OPENER = "panel_opener"

        /** Asks the TV player to open [panel]; Back then returns to the ⋮. [manager] is the activity's. */
        fun requestPanel(manager: FragmentManager, panel: Panel) =
            manager.setFragmentResult(OPEN_PANEL, Bundle().apply { putString(OPEN_PANEL, panel.name) })

        private const val DYNAMIC_PLAYER = PlayerFragment.DYNAMIC_PLAYER
        private const val PLAYER_COLOR = PlayerFragment.PLAYER_COLOR
        // [2026-12-26] Waits before each new try at a cover that failed; see coverLoader.
        private val COVER_RETRY_MS = listOf(3_000L, 10_000L, 30_000L)
    }
}
