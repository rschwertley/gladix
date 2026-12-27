package dev.brahmkshatriya.echo

import android.app.UiModeManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color.TRANSPARENT
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.add
import androidx.fragment.app.commit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_COLLAPSED
import com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
import com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_HIDDEN
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.DynamicColorsOptions
import com.google.android.material.navigation.NavigationBarView
import com.google.android.material.navigationrail.NavigationRailView
import dev.brahmkshatriya.echo.databinding.ActivityMainBinding
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.playback.PlayerState
import dev.brahmkshatriya.echo.playback.ResumptionUtils.hasSavedQueue
import dev.brahmkshatriya.echo.ui.common.ExceptionUtils.setupExceptionHandler
import dev.brahmkshatriya.echo.ui.common.FragmentUtils.setupIntents
import dev.brahmkshatriya.echo.ui.common.SnackBarHandler.Companion.setupSnackBar
import dev.brahmkshatriya.echo.ui.common.TvAwareRecyclerView
import dev.brahmkshatriya.echo.ui.common.UiViewModel
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.setupNavBarAndInsets
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.setupPlayerBehavior
import dev.brahmkshatriya.echo.ui.extensions.ExtensionsViewModel.Companion.configureExtensionsUpdater
import dev.brahmkshatriya.echo.ui.main.MainFragment
import dev.brahmkshatriya.echo.ui.player.PlayerFragment
import dev.brahmkshatriya.echo.ui.player.PlayerFragment.Companion.PLAYER_COLOR
import dev.brahmkshatriya.echo.ui.player.PlayerTvFragment
import dev.brahmkshatriya.echo.ui.player.PlayerViewModel
import dev.brahmkshatriya.echo.utils.ContextUtils.getSettings
import dev.brahmkshatriya.echo.utils.ContextUtils.observe
import dev.brahmkshatriya.echo.utils.CrashKeys
import dev.brahmkshatriya.echo.utils.PermsUtils.checkAppPermissions
import dev.brahmkshatriya.echo.utils.PermsUtils.setupPermissionRequests
import dev.brahmkshatriya.echo.utils.PermsUtils.checkBatteryOptimization
import dev.brahmkshatriya.echo.utils.PodcastShow.artistLine
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadInto
import dev.brahmkshatriya.echo.utils.ui.CheckBoxListener
import dev.brahmkshatriya.echo.utils.ui.TvFocusRing
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isNightMode
import dev.brahmkshatriya.echo.utils.ui.UiUtils.marquee
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

open class MainActivity : AppCompatActivity() {

    val binding by lazy { ActivityMainBinding.inflate(layoutInflater) }
    private val uiViewModel by viewModel<UiViewModel>()
    private val app by inject<App>()
    private val extensionLoader by inject<ExtensionLoader>()
    private val playerState by inject<PlayerState>()

    private val playerViewModel by viewModel<PlayerViewModel>()

    private val isTV by lazy {
        val uiModeManager = getSystemService(UI_MODE_SERVICE) as UiModeManager
        packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            uiModeManager.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTheme(getAppTheme())
        DynamicColors.applyToActivityIfAvailable(
            this, applyUiChanges(this, uiViewModel)
        )

        // ══ KNOWN OEM LIMITATION — HONOR Magic V3 / MagicOS, Android 16. NOT OUR BUG, NOT GUARDED ══
        // One fatal, one user, build 1081 (device FCP-AN10, a foldable):
        //   RuntimeException: Unable to start activity MainActivity
        //   Caused by NPE: read field 'android.graphics.Rect ContentFrameLayout.y' on a null object
        //     ContentFrameLayout.setDecorPadding(ContentFrameLayout.java:90)
        //     AppCompatDelegateImpl.applyFixedSizeWindow(:1021)  <- the real throwing frame
        //     AppCompatDelegateImpl.ensureSubDecor(:829) <- setContentView(:689) <- this line
        //
        // MECHANISM, read from appcompat 1.8.0 sources. createSubDecor (:973-986) assigns
        // android.R.id.content to the subdecor's ContentFrameLayout ONLY inside
        // `if (windowContentView != null)`, where windowContentView is mWindow.findViewById(
        // android.R.id.content). On this ROM that lookup returns NULL, so the subdecor's frame keeps its
        // original R.id.action_bar_activity_content, applyFixedSizeWindow's unconditional lookup at :1014
        // finds nothing, and :1021 dereferences it. Note :1021 is NOT gated by windowFixedWidthMajor /
        // windowFixedHeightMajor — those only gate the a.hasValue() blocks from :1025 on — so no theme
        // attribute of ours is involved and none would prevent it. We set none of them anyway.
        // ⚠⚠ AND THAT IS THE OBVIOUS FIRST MOVE, SO IT IS CALLED OUT RATHER THAN LEFT IMPLICIT:
        // "applyFixedSizeWindow is in the stack, therefore something declared a fixed window size" is the
        // natural reading of this trace and IT IS WRONG. The method runs on EVERY ensureSubDecor, for every
        // theme, on every device; the hasValue() guards are BELOW the dereference, not around it. Checking
        // whether we set windowFixedWidthMajor / WidthMinor / HeightMajor / HeightMinor leads nowhere -
        // grep says we set none (2026-09-13), and setting or unsetting them would change nothing.
        //
        // WHY IT IS THE ROM: on a stock Window this null is UNREACHABLE. PhoneWindow.generateLayout
        // (android-34 sources, :2711-2714) does `if (contentParent == null) throw new RuntimeException(
        // "Window couldn't find content container view")`, installDecor (:2771) assigns mContentParent
        // from it, and Window.findViewById delegates to getDecorView(), which installs the decor. Stock
        // either has the content parent or throws a different, explicit exception — it never returns null.
        // ⚠️ [NARROWED 2026-09-13 - THIRD OCCURRENCE] This paragraph used to end "Foldables are
        // exactly where OEMs replace or wrap Window for fold/unfold continuity and display switching, which
        // is what this needs." THAT SCOPE IS TOO NARROW. The third report is HONOR FCP-AN10 (Android 16,
        // build 1100, sideloaded), which is NOT A FOLDABLE - the first two were Magic V3, which is. So the
        // fold/unfold rationale explains why a foldable OEM would touch Window, but it does not bound WHO
        // is affected: the scope is HONOR'S Window IMPLEMENTATION GENERALLY, across their range, not their
        // foldables specifically.
        // The conclusion is unchanged and slightly strengthened - three crashes, one manufacturer, one
        // signature is what a ROM-specific Window replacement looks like.
        //
        // ⚠️ WHY THE REPORT READS AS A NULL FIELD ACCESS RATHER THAN A NULL RECEIVER — this paragraph is
        // the one that saves the next person a retrace. R8 inlined ContentFrameLayout.setDecorPadding into
        // applyFixedSizeWindow into ensureSubDecor, merging all three into `za.y()` (za =
        // AppCompatDelegateImpl; the field `y` on ContentFrameLayout is mDecorPadding). Inlining removes
        // the receiver null-check at the invoke, so the fault surfaces at the callee's first field read.
        // mapping.txt carries R8's own annotation at that offset:
        //   {"id":"com.android.tools.r8.rewriteFrame","conditions":["throws(Ljava/lang/NullPointerException;)"],
        //    "actions":["removeInnerFrames(1)"]}
        // i.e. R8 states that for an NPE here the innermost frame should be dropped. R8 shaped the REPORT;
        // it did not create the null, and the same minified config ships to Play without this crash.
        //
        // UPSTREAM STATUS: appcompat is pinned at 1.8.0 and 1.8.0 IS the newest release (maven
        // group-index, checked 2026-09-06) — there is no patch to bump to. Tracker issue 157633857 was
        // checked and is UNRELATED (a 2020 Compose BottomAppBar/FAB cutout frame-lag bug, fixed in 2020;
        // the search matched on adjacency, not substance). Issue 67675432 requires sign-in and remains
        // UNCHECKED. Record this as SEARCHED, NOTHING FOUND — not as "not a known upstream defect".
        //
        // ⚠️ DELIBERATELY NOT GUARDED. There is no injection point: the dereference is inside AppCompat's
        // private method. try/catch around this line would leave an Activity with no content view, turning
        // a crash into a blank window plus downstream NPEs that are far harder to attribute. Touching
        // window.decorView early to force decor installation is a GUESS about someone else's Window — it
        // helps only if their null means "not installed yet" rather than "findViewById is broken", and we
        // cannot tell which.
        //
        // ESCALATION CONDITION: if this signature appears on a SECOND UNRELATED DEVICE FAMILY, the
        // stock-unreachability read above is wrong somewhere and that is the thread to pull.
        // ⚠️ STILL NOT TRIGGERED AT THREE REPORTS (2026-09-13), AND THAT IS DELIBERATE RATHER
        // THAN AN OVERSIGHT: Magic V3 x2 and FCP-AN10 are all HONOR. SAME MANUFACTURER IS NOT A SECOND
        // UNRELATED DEVICE FAMILY - it is the same ROM lineage, so more of them is confirmation of the
        // existing diagnosis rather than evidence against it. The condition is about a DIFFERENT OEM.
        // Muted rather than fixed; there is still no injection point.
        setContentView(binding.root)

        enableEdgeToEdge(
            SystemBarStyle.auto(TRANSPARENT, TRANSPARENT),
            if (isNightMode()) SystemBarStyle.dark(TRANSPARENT)
            else SystemBarStyle.light(TRANSPARENT, TRANSPARENT)
        )

        setupNavBarAndInsets(uiViewModel, binding.root, binding.navView as NavigationBarView)
        val gradientEnabled = getSettings().getBoolean(UiViewModel.NAVBAR_GRADIENT, true)
        observe(uiViewModel.playerSheetOffset) { offset ->
            binding.navGradientOverlay?.alpha = (1f - offset).coerceIn(0f, 1f)
            binding.navGradientOverlay?.isVisible = gradientEnabled
        }
        setupTvNavRail()
        setupTvMiniPlayer()
        setupTvPlayerCollapseFocus()
        // Keep the TV screen awake during playback: with no d-pad input and no video surface, the system
        // starts the screensaver / powers off the display even while audio plays. View-level keepScreenOn on
        // the activity root (like LyricsFragment) keeps the window awake while playing, released when
        // paused/stopped. playWhenReady (not isPlaying, which flickers off during buffering). TV-only —
        // phones are meant to sleep during audio playback (battery); the phone player manages its own case.
        if (isTV) observe(playerViewModel.playWhenReady) { binding.root.keepScreenOn = it }

        // ⚠⚠ HEAP TICKER, FOREGROUND HALF. heap_peak_mb used to advance ONLY at five
        // checkpoints (service create, AA cache clear, queue build, feed load, controller connect), so
        // a session that climbed between them recorded nothing: a 1111 OOM read 29 MB at 35s and died
        // at 256 MB seven minutes later with no sample in between. PlayerService runs the other half,
        // for sessions with no Activity in the foreground at all.
        // ⚠️ FOREGROUND-ONLY BY CONSTRUCTION, NOT BY A CHECK. observe() is
        // flowWithLifecycle(lifecycle), which CANCELS the upstream below STARTED and restarts it on
        // STARTED - so the flow does not exist while backgrounded. There is no ProcessLifecycleOwner in
        // this project (no lifecycle-process dependency), which is why the Activity lifecycle is the
        // signal here.
        // ⚠️ NO WAKEUPS: delay() suspends a coroutine; it schedules no alarm and cannot wake the
        // device. Emitting BEFORE the delay is deliberate - every return to the foreground takes a free
        // sample, which is exactly where an unobserved background climb would show up.
        // ⚠️ onHeapTick only advances the peak, writes nothing when it does not, and leaves
        // heap_first_* alone. See its note in CrashKeys for why it does not call sampleHeap.
        observe(flow { while (true) { emit(Unit); delay(60_000) } }) { CrashKeys.onHeapTick() }
        setupPlayerBehavior(
            uiViewModel, binding.playerFragmentContainer, isTV,
            binding.root.findViewById(R.id.navRailContainer)
        )
        setupExceptionHandler(setupSnackBar(uiViewModel, binding.root))
        checkAppPermissions { extensionLoader.setPermGranted() }
        // The Activity-side broker for permissions asked for by code that has no Activity -
        // currently only CastSessionController's local-network gate. Wired unconditionally and
        // costs nothing until something emits; see App.permissionRequestFlow, whose subscription
        // count this call is what makes non-zero.
        setupPermissionRequests(app)
        // TV: the pink focus ring on every focused view that does not draw its own - see TvFocusRing. Phone: not installed.
        if (isTV) TvFocusRing.install(this)
        checkBatteryOptimization()
        configureExtensionsUpdater()
        supportFragmentManager.commit {
            if (savedInstanceState != null) return@commit
            add<MainFragment>(R.id.navHostFragment, "main")
            if (isTV) add<PlayerTvFragment>(R.id.playerFragmentContainer, "player")
            else add<PlayerFragment>(R.id.playerFragmentContainer, "player")
        }
        setupIntents(uiViewModel)
        val isFromGearhead = try {
            referrer?.host == "com.google.android.projection.gearhead"
        } catch (_: Exception) {
            false
        }
        // ⚠⚠ THIS IS A PHONE SHEET DRIVER, AND THE ONLY ANDROID-AUTO-SPECIFIC ONE.
        // PlayerFragment's playerState.current collector owns the TRACK-DRIVEN show/hide and its note
        // calls itself the sole driver of that; this block is the other kind — an ENTRY-POINT drive,
        // like FragmentUtils' notification/intent expands. It matters when chasing an AA-shaped sheet
        // bug for two reasons: it fires only when gearhead launched us, and it asks for its state
        // ASYNCHRONOUSLY, from a continuation after the hasSavedQueue stat, so it can land either side
        // of the sheet's first measurement. A pre-measurement request goes through
        // UiViewModel.changePlayerState's doOnLayout deferral, which is why UiViewModel's
        // setupPlayerBehavior clears pendingPlayerState — read its note there.
        if (savedInstanceState == null && isFromGearhead) {
            lifecycleScope.launch {
                // Stat-only (hasSavedQueue = file exists() checks), NOT recoverTracks() — the latter did a
                // full read+decode of the whole queue just to compute this boolean, one of the concurrent
                // cold-start reads that fed the build-1013 restore OOM. Presence of the queue file faithfully
                // means "non-empty saved queue" (writeQueueEntries only writes non-empty; clearQueue deletes).
                val hasTracks = withContext(Dispatchers.IO) { hasSavedQueue(this@MainActivity) }
                if (hasTracks && playerViewModel.playWhenReady.value) {
                    uiViewModel.changePlayerState(STATE_EXPANDED)
                    uiViewModel.changeMoreState(STATE_COLLAPSED)
                }
            }
        }
    }

    // #7: player leaves the screen (collapse/hide on TV) -> hand focus to the visible feed. Reclaim
    // only from the dismissed player or from nothing; never steal the nav rail / mini bar / drill-in.
    // This is a playerSheetState event, distinct from the window-focus arbiter below.
    private fun setupTvPlayerCollapseFocus() {
        if (!isTV) return
        observe(uiViewModel.playerSheetState) { state ->
            if (state != STATE_HIDDEN) return@observe
            val focus = currentFocus
            val inPlayer = focus != null &&
                generateSequence(focus.parent) { it.parent }.any { it === binding.playerFragmentContainer }
            // [2026-12-25] A message's button (Sign in, Retry) counts as the player: it is reachable from there now
            // (SnackBarHandler.createSnackBar), and Back from it closes the player like Back anywhere in it.
            val onMessage = focus?.id == com.google.android.material.R.id.snackbar_action
            // Only reclaim from the dismissed player or from nothing — never steal the nav rail / drill-in.
            // Posted so the mini bar's visibility/layout has settled before claimBrowsingFocus reads it.
            if (focus == null || inPlayer || onMessage) binding.root.post {
                // [2026-12-25] Unless a page opened from "Playing from" already took it (landOnOpenedPage).
                if (openedPage?.invoke()?.hasFocus() != true) claimBrowsingFocus()
            }
        }
    }

    private var openedPage: (() -> View?)? = null

    /**
     * [2026-12-25] TV: the page opened from the player's "Playing from" gets the focus. Closing the player hands it to the mini
     * bar (claimBrowsingFocus) while the page loads, and the page's own first-focus rule never takes it from there
     * (TvAwareRecyclerView.maybeInitialAnchor; an album page's list is not even one). So: on each layout, try the page's first
     * row that can take focus, until one does. It gives up as soon as the user moves off the mini bar, opens the player again
     * or leaves the page. Pages opened any other way are unchanged. [page]: see PlayingFromPage.beforeOpen.
     */
    fun landOnOpenedPage(page: () -> View?) {
        if (!isTV) return
        openedPage = page
        var seen = false
        fun done(): Boolean {
            if (openedPage !== page || uiViewModel.playerSheetState.value != STATE_HIDDEN) return true
            val view = page() ?: return seen
            seen = true
            val focus = currentFocus
            // An empty list can hold the focus itself, with nothing to show for it: not a landing.
            val waiting = focus == null || !focus.isShown || focus is RecyclerView || focus.id == R.id.tvMiniPlayer ||
                generateSequence(focus.parent) { it.parent }.any { it === binding.playerFragmentContainer }
            if (!waiting) return true
            return view.findShownList()?.children.orEmpty().any { it.hasFocusable() && it.requestFocus() }
        }
        binding.root.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (done()) binding.root.viewTreeObserver.removeOnGlobalLayoutListener(this)
            }
        })
        // The Library tab may be there already, with nothing left to lay out.
        binding.root.requestLayout()
    }

    private fun View.findShownList(): RecyclerView? {
        if (this is RecyclerView && isShown) return this
        if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).findShownList()?.let { return it }
        return null
    }

    // [2026-11-14] At most one new player connection per return to the app, and only after one has failed (b1b80943; see
    // PlayerViewModel.reconnectIfDead). With the player connected, or its first connection still in flight, this does nothing.
    override fun onStart() {
        super.onStart()
        playerViewModel.reconnectIfDead()
    }

    // SINGLE TV window-focus arbiter (warm resume, and cold-start window gain). Exactly one
    // destination per window-focus event: expanded player -> play/pause; otherwise -> visible feed.
    // Replaces both the feed RV's former onWindowFocusChanged and the former B3 player fallback, so
    // no two handlers can request focus on one window-focus event. Resume-into-expanded and
    // resume-into-feed are both legitimate and are chosen here, not designed away.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !isTV) return
        if (uiViewModel.playerSheetState.value == STATE_EXPANDED) {
            val container = binding.playerFragmentContainer
            if (!container.hasFocus())
                container.findViewById<View>(R.id.tv_track_play_pause)?.requestFocus()
        } else {
            val feed = binding.navHostFragment.findVisibleTvFeed()
            val focus = currentFocus
            val inFeed = focus != null && feed != null &&
                generateSequence(focus.parent) { it.parent }.any { it === feed }
            // Window-refocus (return-to-app) ONLY: also claim when the retained focus is STALE/DEAD —
            // null, or a view that's no longer shown (a recycled/detached RV row, or an ancestor gone).
            // After backgrounding while playing, focus is often stranded on such a dead view, and the
            // plain `null || inFeed` guard refused to reclaim it → "can't regain D-pad focus". A
            // genuinely-shown view outside the feed (mini bar root, nav rail) has isShown == true, so it
            // is left alone. Destination is still the single claimBrowsingFocus() authority.
            if (focus == null || inFeed || !focus.isShown) claimBrowsingFocus()
        }
    }

    private fun View.findVisibleTvFeed(): TvAwareRecyclerView? {
        if (this is TvAwareRecyclerView && isShown) return this
        if (this is ViewGroup) for (i in 0 until childCount) {
            getChildAt(i).findVisibleTvFeed()?.let { return it }
        }
        return null
    }

    // SINGLE destination authority for "where focus goes when the player isn't on screen": the mini bar
    // ROOT if it's visible (it carries the expand-click, focus ring, and nextFocusUp — the child play/pause
    // button does not), else the visible feed. Callers own the WHEN/guard; this owns the WHERE, so the
    // sheet-hide observer and the window-focus arbiter can't race to different destinations.
    private fun claimBrowsingFocus() {
        val mini = binding.root.findViewById<View>(R.id.tvMiniPlayer)?.takeIf { it.isVisible }
        if (mini != null && mini.requestFocus()) return
        binding.navHostFragment.findVisibleTvFeed()?.establishFeedFocus(allowClaim = true)
    }

    private fun setupTvNavRail() {
        if (!isTV) return
        val navView = binding.navView as? NavigationRailView ?: return
        val nowPlayingItem = navView.menu.findItem(R.id.navNowPlaying) ?: return

        // setupNavBarAndInsets installed a listener that does navIds.indexOf(itemId) — navNowPlaying
        // is not in navIds so indexOf returns -1, corrupting navigation.value. Replace it.
        navView.setOnItemSelectedListener { item ->
            if (item.itemId == R.id.navNowPlaying) {
                uiViewModel.changePlayerState(STATE_EXPANDED)
                false
            } else {
                // Pop a drilled-in detail page off the back stack BEFORE switching tabs. This pop used to
                // live only in setupNavBarAndInsets' per-item click listener, which navNowPlaying's
                // visibility-toggle rebuild discards — after which TV SELECT reaches only THIS listener.
                // Guard preserved: pop ONLY when a detail page is actually on the stack (never from root).
                // This is the navView-level listener, so it survives the item-view rebuild.
                if (!uiViewModel.isMainFragment.value)
                    supportFragmentManager.popBackStack(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
                uiViewModel.navigation.value = uiViewModel.navIds.indexOf(item.itemId)
                true
            }
        }

        // setupNavBarAndInsets also installed a click listener on every menu item view.
        // Override it for navNowPlaying so it expands the player instead of navigating.
        findViewById<View>(R.id.navNowPlaying)?.setOnClickListener {
            uiViewModel.changePlayerState(STATE_EXPANDED)
        }

        nowPlayingItem.isVisible = playerState.current.value != null
        observe(playerState.current) { nowPlayingItem.isVisible = it != null }
    }

    // PHONE / TV SWITCH — and the map of who owns the mini player per surface. R.id.tvMiniPlayer exists ONLY
    // in layout-land-television, so the `?: return` below makes this ENTIRE method TV-only: the
    // playerState.current observer here (which drives the TV mini bar AND its sheet show/hide, including the
    // RESUMED gate) never runs on a phone. Three surfaces, three independent mini players / sheet models:
    //   phone: BottomSheet + PlayerFragment  — dismissable (see PlayerFragment's phone-only sheet-state block)
    //   TV:    this tvMiniPlayer + PlayerTvFragment — no dismiss
    //   AA:    Android Auto / gearhead's own UI — NO Fragment at all (nothing PlayerFragment does reaches it)
    // Nothing else in the code says this; assuming this observer was "general" cost real debugging time.
    private fun setupTvMiniPlayer() {
        val miniPlayer = binding.root.findViewById<LinearLayout>(R.id.tvMiniPlayer) ?: return
        val miniArt = binding.root.findViewById<ImageView>(R.id.miniArt)
        val miniTitle = binding.root.findViewById<TextView>(R.id.miniTitle)
        val miniArtist = binding.root.findViewById<TextView>(R.id.miniArtist)
        val miniPlayPause = binding.root.findViewById<MaterialCheckBox>(R.id.miniPlayPause)
        val miniProgress = binding.root.findViewById<ProgressBar>(R.id.miniProgress)

        miniPlayer.setOnClickListener { uiViewModel.changePlayerState(STATE_EXPANDED) }

        // LEFT from the bar → the rail's SELECTED item, the current tab (2026-11-02). Was nextFocusLeft = self in
        // fragment_player_mini_tv.xml (Jun 1–5 left-edge containment, from before Left-to-rail became the rule in
        // TvAwareRecyclerView). Follows `navigation`, the same flow that sets navView.selectedItemId
        // (UiViewModel.setupNavBarAndInsets); a rail item view carries its menu item's id, and the id is looked up
        // at key time, so the rail's item rebuild (navNowPlaying's visibility toggle) does not drop it. The rail is
        // never blocked while the bar shows: the bar is visible only with the sheet HIDDEN, the one state in which
        // setupPlayerBehavior leaves navRailContainer FOCUS_AFTER_DESCENDANTS. miniPlayPause keeps Left → this root.
        observe(uiViewModel.navigation) { index ->
            miniPlayer.nextFocusLeftId = uiViewModel.navIds.getOrNull(index) ?: R.id.tvMiniPlayer
        }

        val playPauseListener = CheckBoxListener { playerViewModel.setPlaying(it) }
        // Not saved, or a restore presses play: see PlayerFragment.configurePlayerControls.
        miniPlayPause.isSaveEnabled = false
        miniPlayPause.addOnCheckedStateChangedListener(playPauseListener)

        fun updateVisibility() {
            val hasTrack = playerState.current.value != null
            val isHidden = uiViewModel.playerSheetState.value == STATE_HIDDEN
            val showMini = hasTrack && isHidden
            miniPlayer.isVisible = showMini
            uiViewModel.tvMiniPlayerVisible.value = showMini
            binding.navHostFragment.nextFocusDownId =
                if (showMini) R.id.tvMiniPlayer else View.NO_ID
            // DOWN from the bottom rail item → the mini bar, when the bar is visible. navNowPlaying is the
            // bottom rail item while playing (Home/Search/Library/History/Now Playing), so it's the one to
            // wire. This MUST be item-level: the container navView's nextFocusDown isn't honored for a
            // focused child item. Post it so it runs AFTER navNowPlaying's visibility toggle rebuilds the
            // rail item views (that rebuild drops any view-level attr — same rebuild that dropped the
            // nav-select handler). Cleared to NO_ID when the bar is gone (or the item absent) so DOWN never
            // targets a hidden bar. showMini true ⟹ hasTrack ⟹ navNowPlaying is present.
            binding.root.post {
                binding.root.findViewById<View>(R.id.navNowPlaying)?.nextFocusDownId =
                    if (showMini) R.id.tvMiniPlayer else View.NO_ID
            }
        }

        var hadTrack = false
        var lastMiniArtId: String? = null
        observe(playerState.current) { current ->
            val hasTrack = current != null
            if (hasTrack && !hadTrack && uiViewModel.playerSheetState.value == STATE_HIDDEN) {
                if (playerViewModel.playWhenReady.value) {
                    uiViewModel.changePlayerState(STATE_EXPANDED)
                } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    uiViewModel.changePlayerState(STATE_COLLAPSED)
                }
            }
            hadTrack = hasTrack
            updateVisibility()
            if (current == null) return@observe
            val track = current.track
            miniTitle.text = track.title
            // The layout asks for a marquee, but a TextView only scrolls while selected; same helper as the
            // full TV player's title (PlayerTvFragment). Without it long titles were cut off and never moved.
            // [CORRECTED 2026-12-25] The full player's title uses setMarqueeText now; this one stays on marquee().
            miniTitle.marquee()
            // [2026-12-26] A podcast episode shows its show (PodcastShow).
            miniArtist.text = track.artistLine
            if (current.mediaItem.mediaId != lastMiniArtId) {
                lastMiniArtId = current.mediaItem.mediaId
                // [2026-11-26] Themed art_music, not the untinted black ic_music: the 1175 rule for placeholders, as on the phone.
                // [2026-11-29] A failed load clears lastMiniArtId so the next `current` update (play/pause, loaded) loads again.
                // It loads once per song, so a single failed cold-start load kept the note for the whole song (the phone mini
                // bar's twin, fixed at PlayerFragment.configureColors). Only while this is still the song shown.
                val artId = lastMiniArtId
                track.cover.loadInto(miniArt, R.drawable.art_music) {
                    if (lastMiniArtId == artId) lastMiniArtId = null
                }
            }
        }

        observe(uiViewModel.playerSheetState) { state ->
            updateVisibility()
            // Focus on STATE_HIDDEN is owned solely by setupTvPlayerCollapseFocus → claimBrowsingFocus()
            // now (mini bar ROOT, not this play/pause child). The old child-grab here raced that authority
            // and pinned focus on the button (faint ring, no expand, no up-exit) — removed.
        }

        observe(playerViewModel.playWhenReady) {
            playPauseListener.enabled = false
            miniPlayPause.isChecked = it
            playPauseListener.enabled = true
        }

        observe(playerViewModel.progress) { (curr, _) ->
            val duration = playerViewModel.totalDuration.value
                ?: playerState.current.value?.track?.duration ?: 0
            miniProgress.progress =
                if (duration > 0) ((curr.toFloat() / duration) * 1000).toInt() else 0
        }
    }

    companion object {
        const val THEME_KEY = "theme"
        const val AMOLED_KEY = "amoled"
        const val BIG_COVER = "big_cover"
        const val CUSTOM_THEME_KEY = "custom_theme"
        const val COLOR_KEY = "color"

        fun Context.getAppTheme(): Int {
            val settings = getSettings()
            val bigCover = settings.getBoolean(BIG_COVER, false)
            val amoled = settings.getBoolean(AMOLED_KEY, false)
            return when {
                amoled && bigCover -> R.style.AmoledBigCover
                amoled -> R.style.Amoled
                bigCover -> R.style.BigCover
                else -> R.style.Default
            }
        }

        fun Context.defaultColor() =
            ContextCompat.getColor(this, R.color.app_color)

        fun Context.isAmoled() = getSettings().getBoolean(AMOLED_KEY, false)

        fun applyUiChanges(context: Context, uiViewModel: UiViewModel): DynamicColorsOptions {
            val settings = context.getSettings()
            val mode = when (settings.getString(THEME_KEY, "system")) {
                "light" -> AppCompatDelegate.MODE_NIGHT_NO
                "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
            AppCompatDelegate.setDefaultNightMode(mode)

            val custom = settings.getBoolean(CUSTOM_THEME_KEY, true)
            val color = if (custom) settings.getInt(COLOR_KEY, context.defaultColor()) else null
            val playerColor = settings.getBoolean(PLAYER_COLOR, false)
            val customColor = uiViewModel.playerColors.value?.accent?.takeIf { playerColor }

            val builder = DynamicColorsOptions.Builder()
            (customColor ?: color)?.let { builder.setContentBasedSource(it) }
            return builder.build()
        }

        // [2026-11-15] BACK_ANIM ("back_anim") and the Back class are gone with the setting; the stored value is left unread.

        // Picks the Back-animation launcher variant when the BACK_ANIM pref is on — but Back's <activity> is
        // android:enabled="false" by default and only ENABLED at runtime by the settings toggle
        // (changeEnabledComponent). The pref (SharedPreferences) and the component-enabled state can DIVERGE — a
        // reinstall/update reverts Back to the manifest default, or a settings restore turns the pref on without
        // enabling the component — and startActivity() on a DISABLED component throws a fatal
        // ActivityNotFoundException (it hit all four getMainActivity() callers: opener, player/download
        // notifications, webview login). Guard at this single chokepoint: return Back ONLY when it is actually
        // ENABLED, else fall back to MainActivity. getComponentEnabledSetting returns ENABLED only for the explicit
        // runtime-enable; DEFAULT (=manifest false) and DISABLED both mean "not usable". The fallback is always
        // safe: the toggle only disables MainActivity in the SAME call that ENABLES Back, so whenever Back is not
        // enabled, MainActivity is. runCatching guards the rare case of the query itself failing.
        //
        // ⚠⚠ [CORRECTED 2026-10-08] THE PARAGRAPH ABOVE IS KEPT BECAUSE IT IS STILL RIGHT ABOUT Back
        // AND ABOUT WHY THIS CHOKEPOINT IS THE PLACE TO FIX IT - BUT ITS LAST TWO SENTENCES WERE WRONG, AND
        // THEY SHIPPED THE SAME FATAL BACK ONE MIRROR OVER. Two claims to retire:
        //   1. "The fallback is always safe." Never checked - only argued, and the argument is about the
        //      COMPONENT PAIR (MainActivity is disabled only in the call that enables Back). The old first
        //      line never consulted the pair: it consulted the PREF and returned early. So the guard covered
        //      (pref on, Back disabled) and left (pref off, MainActivity DISABLED) wide open. That is the
        //      build-1114 fatal: ActivityNotFoundException naming MainActivity, from
        //      ExtensionOpenerActivity.onStart, Android 10, GitHub install. The pref lives in
        //      SharedPreferences (app data); the component state lives in PackageManager (OUTSIDE app data),
        //      so clearing app data or losing the prefs XML drops one and keeps the other.
        //   2. "DEFAULT (=manifest false) ... mean not usable" IS TRUE OF Back ONLY. The two halves have
        //      OPPOSITE manifest defaults - MainActivity is android:enabled="true" (AndroidManifest, the
        //      .MainActivity <activity>) - so DEFAULT means USABLE there. Reading that sentence as general is
        //      how a reader inverts the polarity and makes every healthy install look broken. isUsable takes
        //      the default as a PARAMETER for exactly that reason: there is no shared constant to get
        //      backwards, and each call site has to name which half it means.
        // ⚠️ THE OLD runCatching MADE A FAILED QUERY PICK THE CRASHING BRANCH. A thrown query
        // became `getOrNull() == ENABLED` -> false -> "Back not enabled" -> return MainActivity, which in the
        // divergence state is precisely the component that does not resolve. Unknown is now a THIRD state
        // (null) and never counts as evidence against either half.
        // ⚠️ BOTH HALVES CARRY category.LAUNCHER (verified 2026-07-20, for the predictive-back
        // swap), WHICH IS WHY THIS FAILS THE WAY IT DOES. In the divergence state the launcher entry comes
        // from Back and the app opens normally, so nobody reports "the app is broken" - only these four
        // getMainActivity() callers break (this opener, PlayerService's session activity, DownloadWorker's
        // notification, WebViewClientFactory's login). A single stray fatal from an otherwise working install
        // is the EXPECTED shape here, not evidence that the state was transient.
        // ⚠️ NO SELF-HEAL, DECIDED 2026-10-08 - RECORDED SO IT IS NOT RE-SCOPED AS AN OVERSIGHT.
        // This picks a usable target; it does NOT rewrite the component state to match the pref, so a
        // divergent install stays divergent and keeps working. Writing to a settings-owned area from a read
        // path reached by a notification builder and a Worker is a different change; if it is wanted it
        // belongs in SettingsLookFragment.changeEnabledComponent's screen, on its own pass.
        //
        // ⚠⚠ [CORRECTED 2026-11-15] THE SETTING IS RETIRED, AND SO IS MOST OF THE ABOVE. Predictive back is on for everyone,
        // and MainActivity$Back is now a filter-less <activity-alias> of MainActivity (AndroidManifest, at the alias). Three
        // claims change:
        //   1. "NO SELF-HEAL" is reversed by the user's decision: LauncherEntryReset re-enables MainActivity after the update,
        //      off the main thread, and leaves the alias alone.
        //   2. "a reinstall/update reverts Back to the manifest default" (1bff9b02) looks wrong for an update. The stored
        //      component state survives an update and is cleared only by uninstalling (inference). The reset exists because of
        //      that.
        //   3. There is no pref to consult. This now returns MainActivity unless PackageManager says it is DISABLED, and then
        //      the alias. That covers the window before the reset runs, and a reset that failed. Opening the alias opens
        //      MainActivity, so either answer gets predictive back.

        /**
         * Usability of one half of the launcher pair: true/false when PackageManager answers, null when the
         * query itself fails. [enabledByManifest] is what COMPONENT_ENABLED_STATE_DEFAULT means for THIS
         * component - true for MainActivity, false for the $Back alias. DISABLED, and the app-level DISABLED_USER /
         * DISABLED_UNTIL_USED which cannot apply to a component, all read as unusable.
         */
        private fun Context.isUsable(
            component: ComponentName, enabledByManifest: Boolean
        ): Boolean? {
            val state = runCatching {
                packageManager.getComponentEnabledSetting(component)
            }.getOrNull() ?: return null
            return when (state) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> enabledByManifest
                else -> false
            }
        }

        // ⚠⚠ RESOLVES ON THE COMPONENT STATE (see the correction above). Unknown counts as usable for MainActivity, as
        // before: with no evidence, follow the manifest. The alias is only returned when MainActivity is KNOWN disabled and
        // the alias is not KNOWN disabled; if both are, nothing can be started and MainActivity is returned as before.
        fun Context.getMainActivity(): ComponentName {
            val main = ComponentName(this, MainActivity::class.java)
            val alias = ComponentName(this, MainActivity::class.java.name + "\$Back")
            val mainUsable = isUsable(main, enabledByManifest = true)
            val aliasUsable = isUsable(alias, enabledByManifest = false)
            return if (mainUsable == false && aliasUsable != false) alias else main
        }
    }
}