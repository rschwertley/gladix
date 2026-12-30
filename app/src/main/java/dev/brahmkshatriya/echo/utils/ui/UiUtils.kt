package dev.brahmkshatriya.echo.utils.ui

import androidx.recyclerview.widget.RecyclerView
import android.view.ViewGroup
import android.view.KeyEvent
import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.provider.Settings
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration.ORIENTATION_LANDSCAPE
import android.content.res.Configuration.UI_MODE_NIGHT_MASK
import android.content.res.Configuration.UI_MODE_NIGHT_NO
import android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
import android.text.TextUtils
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.ui.common.UiViewModel.Companion.BACKGROUND_GRADIENT
import dev.brahmkshatriya.echo.utils.ContextUtils.getSettings
import java.util.Locale
import kotlin.math.max
import androidx.appcompat.content.res.AppCompatResources
import dev.brahmkshatriya.echo.R

object UiUtils {

    /**
     * Material's disabled-content opacity, which is what an unplayable row IS - present, not
     * actionable. Material 3 specifies 38% for disabled content, so this is the design system's
     * number rather than a chosen one; do not nudge it to taste.
     * NOT android:disabledAlpha, which is 0.5 on the platform themes - an earlier draft of this
     * note claimed the two agreed and they do not. 0.38 is the Material figure.
     */
    const val DISABLED_CONTENT_ALPHA = 0.38f

    /**
     * Dims a feed row's CONTENT when its item is a track the extension has declared unplayable.
     *
     * ⚠⚠ ALWAYS ASSIGNS, WHICH IS THE WHOLE RECYCLING STORY. RecyclerView hands
     * back a view with whatever alpha the PREVIOUS item left on it, so a one-sided `if (unplayable)`
     * would smear 0.38 onto playable rows as the user scrolls. Both branches write, so every bind is
     * self-contained and no reset call is needed anywhere else.
     * ⚠⚠ CONTENT VIEWS, NOT root. Dimming the row root would take the `more`
     * button and the ripple with it, and `more` still WORKS on an unplayable row (long-press and the
     * overflow sheet are deliberately unchanged) - a dimmed control that still works is a worse lie
     * than no dimming. Callers therefore pass cover, title and subtitle explicitly.
     * ⚠️ THE SUBTITLE ALREADY SAYS WHY, INDEPENDENTLY OF THIS.
     * MediaViewHolder.subtitle is `is Track -> playableString(context) ?: subtitleWithE`, so the row
     * reads "Not playable: <reason>" in place of its artist line. This adds the dimming that was
     * missing, it does not add the explanation.
     * [CORRECTED 2026-10-30] No longer true at the callers of this: they pass showNotPlayable = false, so
     * a Playable.No row keeps its title and artist, dimmed, and the tap message gives the reason.
     * ⚠️ NON-TRACKS AND NULLS ARE NEVER DIMMED. Albums, artists and
     * playlists have no isPlayable, and a null item is "not bound yet", not "unavailable".
     */
    fun dimIfUnplayable(item: EchoMediaItem?, vararg views: View) {
        val track = item as? Track
        val unplayable = track != null && track.isPlayable != Track.Playable.Yes
        val alpha = if (unplayable) DISABLED_CONTENT_ALPHA else 1f
        views.forEach { it.alpha = alpha }
    }

    fun Activity.hideSystemUi(hide: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        if (hide) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    fun AppBarLayout.configureAppBar(block: (offset: Float) -> Unit) {
        val settings = context.getSettings()
        val isGradient = settings.getBoolean(BACKGROUND_GRADIENT, true)
        val extra = if (isGradient) -191 else 0
        addOnOffsetChangedListener { _, verticalOffset ->
            val offset = -verticalOffset / totalScrollRange.toFloat()
            background?.mutate()?.alpha = max(0, extra + (offset * 255).toInt())
            runCatching { block(offset) }
        }
    }

    /**
     * [2026-12-27] configureAppBar for a header that never opens or closes (FeedFragment). That one works from how far the header has
     * closed, which divides by a scroll range that is 0 here. Same two looks: clear at the top of [list], as an open header, and tinted
     * with its outline once the list is scrolled, as a closed one.
     */
    fun AppBarLayout.configureFixedAppBar(list: RecyclerView, outline: View) {
        val isGradient = context.getSettings().getBoolean(BACKGROUND_GRADIENT, true)
        fun update() {
            val scrolled = list.canScrollVertically(-1)
            background?.mutate()?.alpha = if (!scrolled) 0 else if (isGradient) 64 else 255
            outline.alpha = if (scrolled) 1f else 0f
        }
        update()
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) = update()
        })
    }

    fun Context.isRTL() =
        resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL

    fun Context.isLandscape() =
        resources.configuration.orientation == ORIENTATION_LANDSCAPE

    fun Context.isNightMode() =
        resources.configuration.uiMode and UI_MODE_NIGHT_MASK != UI_MODE_NIGHT_NO

    /**
     * Is there anything on this device that can handle a document picker?
     *
     * ⚠⚠ CREATE AND OPEN ARE CHECKED INDEPENDENTLY AND MUST STAY THAT WAY. They are separate
     * framework actions, and a device can resolve one without the other; collapsing them into one flag
     * would hide Import on a device that can only Open, or offer Export on one that cannot Create.
     *
     * ⚠⚠ THESE READS DEPEND ON THE <queries> ENTRIES IN AndroidManifest.xml AND ARE WORSE
     * THAN NOTHING WITHOUT THEM. Under API 30+ package visibility, resolveActivity returns null for an
     * unqueried action even when a handler exists - so gating a preference on this WITHOUT the manifest
     * entries hides Export/Import on every modern device. Same coupling the equalizer check has, and
     * the same reason its <intent> entry exists. If you ever remove those entries, remove these gates.
     *
     * ⚠️ CAPABILITY-GATED, NOT isTv()-GATED, DELIBERATELY. Android TV usually ships no
     * DocumentsUI, which is why this matters there most - but a TV box that DOES have a file manager
     * keeps the feature, and a phone that somehow lacks one loses it. The device answers the question;
     * the form factor only correlates with the answer.
     *
     * ⚠️ CACHED PER PROCESS, like hasSystemEqualizer. A picker cannot appear or vanish without
     * a package install, and the tap-time catch is the backstop for the window where it does.
     */
    private var canCreateDocument: Boolean? = null
    private var canOpenDocument: Boolean? = null

    fun Context.hasCreateDocument() = canCreateDocument ?: resolves(
        Intent(Intent.ACTION_CREATE_DOCUMENT)
    ).also { canCreateDocument = it }

    fun Context.hasOpenDocument() = canOpenDocument ?: resolves(
        Intent(Intent.ACTION_OPEN_DOCUMENT)
    ).also { canOpenDocument = it }

    // CATEGORY_OPENABLE + a concrete type, because that is what the contracts actually launch -
    // resolving a bare action would answer a question nobody asks.
    private fun Context.resolves(intent: Intent) = intent
        .addCategory(Intent.CATEGORY_OPENABLE)
        .setType("application/json")
        .resolveActivity(packageManager) != null

    // Google TV reports UI_MODE_TYPE_TELEVISION but NOT FEATURE_LEANBACK, so the UiModeManager check must
    // come first (and stay) — FEATURE_LEANBACK alone would miss Google TV boxes.
    fun Context.isTv() =
        (getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).currentModeType ==
            UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    /**
     * [2026-12-21] TV: the list-row focus ring (tv_focused_list_item) on a view from a layout shared with the phone, as
     * QuickSearchAdapter.onCreateViewHolder does. For views TvFocusRing skips: those styled Selectable (its ripple is a
     * foreground, so a focused one showed only a faint wash) and Sliders. The ring is 6dp drawn inside the view's bounds,
     * so the view needs more than 6dp of its own padding. Phone: does nothing.
     */
    fun View.setTvRowRing() {
        if (!context.isTv()) return
        foreground = AppCompatResources.getDrawable(context, R.drawable.tv_focused_list_item)
    }

    /**
     * [2026-12-28] TV: AN ERROR ROW STARTS ON REFRESH, NOT ON VIEW. Refresh is the second button, and focus from above, from the list or
     * from Android's own search took the first or the nearest. So the receiver takes focus only from [first]: from anywhere else [first] is
     * the only button there is. Takes both buttons' focus listener. Phone: does nothing.
     */
    fun View.setTvFocusAfter(first: View) {
        if (!context.isTv()) return
        // The button gaining focus is already marked when the other one's listener runs (View.handleFocusGainInternal).
        val listener = View.OnFocusChangeListener { _, _ -> isFocusable = isFocused || first.isFocused }
        isFocusable = false
        onFocusChangeListener = listener
        first.onFocusChangeListener = listener
    }

    /**
     * ⚠️ TV: A FOCUSABLE ROW THAT HOLDS VISIBLE BUTTONS - MOVE INTO THEM WITH RIGHT (2026-10-31). Android's focus
     * search never moves into a view that sits inside the focused one, so on TV these buttons could not be
     * reached at all: Downloads' Retry and Remove, quick search's insert, Play and the more button on media
     * rows, the video more button.
     * The row keeps focus and its own OK action (open the item, open the error). The END key (Right; Left in
     * RTL) moves to the first visible, enabled button, then on through the others; the START key moves back,
     * from the first button to the row. When no button is showing, or from the last one, the key is not
     * consumed and focus moves on as before - so a two-column feed still reaches the next column.
     * Not the slider fix's "row unfocusable", because these rows have an action of their own.
     * [rowKeys] runs first for a row that already needs its own key handling (a view has one key listener).
     * [buttonKeys] is the same for the buttons (2026-11-02, quick search's last row keeps Down). ⚠️ KEEP IT BEFORE
     * rowKeys: callers pass rowKeys as a TRAILING LAMBDA, which binds to the LAST parameter.
     * Phone: returns without registering anything.
     */
    fun View.setTvRowButtons(
        buttons: List<View>,
        buttonKeys: ((keyCode: Int, event: KeyEvent) -> Boolean)? = null,
        rowKeys: ((keyCode: Int, event: KeyEvent) -> Boolean)? = null,
    ) {
        if (!context.isTv()) return
        val row = this
        fun View.isEndKey(keyCode: Int) = keyCode ==
            if (layoutDirection == View.LAYOUT_DIRECTION_RTL) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        fun View.isStartKey(keyCode: Int) = keyCode ==
            if (layoutDirection == View.LAYOUT_DIRECTION_RTL) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        fun shown() = buttons.filter { it.isShown && it.isEnabled }
        row.setOnKeyListener { v, keyCode, event ->
            if (rowKeys?.invoke(keyCode, event) == true) return@setOnKeyListener true
            if (!v.isEndKey(keyCode)) return@setOnKeyListener false
            val first = shown().firstOrNull() ?: return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_DOWN) first.requestFocus()
            true
        }
        buttons.forEach { button ->
            button.isFocusable = true
            button.setOnKeyListener { v, keyCode, event ->
                if (buttonKeys?.invoke(keyCode, event) == true) return@setOnKeyListener true
                val visible = shown()
                val index = visible.indexOf(v)
                if (index < 0) return@setOnKeyListener false
                val target = when {
                    v.isStartKey(keyCode) -> visible.getOrNull(index - 1) ?: row
                    v.isEndKey(keyCode) -> visible.getOrNull(index + 1) ?: return@setOnKeyListener false
                    else -> return@setOnKeyListener false
                }
                if (event.action == KeyEvent.ACTION_DOWN) target.requestFocus()
                true
            }
        }
    }

    /**
     * ⚠️ TV: THE END KEY FROM ANY ROW REACHES THE PAGE'S FLOATING BUTTON (2026-10-31). Manage extensions' Add and
     * Downloads' Cancel all float over the list's bottom-end corner, so focus search reached them only from a
     * row that happened to sit next to them. Every row - and every focusable view inside it - gets the button as
     * its user-set next focus toward the end (Right; Left in RTL) as it attaches. A row that consumes that key
     * first (UiUtils.setTvRowButtons) still does; its last button then continues here. When the button is hidden,
     * the user-set target is skipped and focus search runs as before.
     * Phone: returns without registering anything.
     */
    fun RecyclerView.setTvEndFocusTo(fab: View) {
        if (!context.isTv()) return
        fun View.point() {
            if (layoutDirection == View.LAYOUT_DIRECTION_RTL) nextFocusLeftId = fab.id
            else nextFocusRightId = fab.id
            if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).point()
        }
        addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) = view.point()
            override fun onChildViewDetachedFromWindow(view: View) {}
        })
    }

    fun Int.dpToPx(context: Context) = (this * context.resources.displayMetrics.density).toInt()

    fun Context.resolveStyledDimension(attr: Int): Int {
        val typed = theme.obtainStyledAttributes(intArrayOf(attr))
        val itemWidth = typed.getDimensionPixelSize(typed.getIndex(0), 0)
        return itemWidth
    }

    // [2026-12-09] WHOLE SECONDS, CUT OFF, NOT ROUNDED: the player's elapsed and total labels (phone and TV, and while scrubbing).
    // Song lists show Track.toDurationString (common), which already cuts off, and a server that sends whole seconds is cut off
    // too. Rounded, a 12.7 s OpenGonic song read 0:12 in lists and 0:13 in the player. With both labels cut off, a song ends at
    // its listed length. Display only: nothing that seeks or times playback reads this.
    fun Long.toTimeString(): String {
        val seconds = this / 1000
        val minutes = seconds / 60
        val hours = minutes / 60
        return if (hours > 0) {
            String.format(Locale.ENGLISH, "%02d:%02d:%02d", hours, minutes % 60, seconds % 60)
        } else {
            String.format(Locale.ENGLISH, "%02d:%02d", minutes, seconds % 60)
        }
    }

    // [2026-12-09] Cut off as toTimeString is.
    fun Long.toCompactDurationString(): String {
        val totalSeconds = this / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        return when {
            hours > 0 && minutes > 0 -> "${hours}h ${minutes}min"
            hours > 0 -> "${hours}h"
            else -> "${minutes}min"
        }
    }

    fun TextView.marquee() {
        isSelected = true
        ellipsize = TextUtils.TruncateAt.MARQUEE
        maxLines = 1
        marqueeRepeatLimit = -1
        setHorizontallyScrolling(true)
    }

    /**
     * [2026-11-08] marquee() for a title that is re-set on every player update (the phone player's song title and its
     * "Playing from" subtitle, PlayerFragment.applyCurrent), so both scroll the same way and neither restarts each time.
     * Two differences from marquee(), which stays as it is for the mini player and the TV [CORRECTED 2026-12-25: the TV mini
     * bar; the full-screen TV player uses this one now]:
     * - Nothing is set that already holds. Any setText rebuilds the layout and stops the scroll (TextView.makeNewLayout,
     *   android-34 TextView.java:10537), and PlayerState.Current is re-emitted on every play/pause and load, with the same
     *   text. marquee()'s maxLines = 1 also requests a layout every time, which re-measures a toolbar subtitle and restarts it.
     * - "Remove animations" (animator scale 0) gives a plain end ellipsis: the platform marquee does not check it.
     * [CORRECTED 2026-11-09] This said the setText guard was enough to keep the scroll through play/pause. It was not (1175,
     * on device): any re-measure at a different width also rebuilds the layout and restarts the marquee, and sibling
     * relayouts did that to both titles. The song title: the artist line, re-set in the same title row, re-measured it at
     * two widths through baseline alignment (fixed by baselineAligned="false" on that row, item_player_controls.xml). The
     * subtitle: the extension icon's placeholder-then-image swap re-measured the toolbar (fixed by skipping an unchanged
     * icon in PlayerFragment.applyCurrent). This guard is still needed; a sibling that requests a layout can still undo it.
     */
    fun TextView.setMarqueeText(value: CharSequence?) {
        if (text?.toString() != value?.toString()) text = value
        if (maxLines != 1) maxLines = 1
        val animationsOff = Settings.Global.getFloat(
            context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        ) == 0f
        if (animationsOff) {
            if (isSelected) isSelected = false
            if (ellipsize != TextUtils.TruncateAt.END) ellipsize = TextUtils.TruncateAt.END
            return
        }
        if (marqueeRepeatLimit != -1) marqueeRepeatLimit = -1
        if (ellipsize != TextUtils.TruncateAt.MARQUEE) ellipsize = TextUtils.TruncateAt.MARQUEE
        setHorizontallyScrolling(true)
        if (!isSelected) isSelected = true
    }

    fun BottomSheetDialogFragment.configureBottomBar(bar: View) {
        val view = requireView()
        val dialog = requireDialog() as BottomSheetDialog
        val behavior = dialog.behavior
        val barHeight = 72.dpToPx(requireContext())
        var peek = 0
        var toScroll = 0
        var offset = 0f

        val callback = object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(p0: View, p1: Int) {}
            override fun onSlide(p0: View, p1: Float) {
                offset = p1.coerceAtLeast(0f)
                bar.y = peek + toScroll * offset
            }
        }
        view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val screen = v.height - barHeight
            peek = (behavior.peekHeight - barHeight).coerceAtMost(screen)
            toScroll = screen - peek
            bar.y = peek + toScroll * offset
        }
        behavior.addBottomSheetCallback(callback)
    }
}