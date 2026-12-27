package dev.brahmkshatriya.echo.utils.ui

import android.graphics.Outline
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.FocusFinder
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.widget.AbsListView
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.preference.PreferenceFragmentCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import com.google.android.material.slider.Slider
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import java.util.Collections
import java.util.WeakHashMap

/**
 * ⚠⚠ THE TV FOCUS RING FOR EVERY VIEW THAT DOES NOT DRAW ITS OWN (2026-11-01, 1158 TV sweep item #19).
 * Cards, rows and a list of buttons get the pink ring from an android:foreground selector (tv_focused_list_item,
 * tv_focus_pill, tv_focus_indicator) set in TV layouts or in code. Everything else - the main tabs' extension and
 * account icons, toolbar navigation and menu buttons, sheet headers, DialogFragment rows and buttons, chips,
 * Settings rows, nav rail items - fell back to the theme's ripple focus state, a faint white wash. So this draws the
 * same ring (tv_focus_ring_pill / tv_focus_ring_rect) in the FOCUSED view's ViewOverlay, from one global focus
 * listener per window, instead of a foreground on each view.
 * WHY AN OVERLAY, NOT A STYLE: the two toolbar icons are MaterialCardViews, whose helper replaces any
 * android:foreground with its own ripple, and toolbar menu items are framework-built views no layout reaches.
 * SKIPPED, so nothing gets two rings: a view with its own foreground (every explicit android:foreground in the app
 * is one of the three TV rings - checked 2026-11-01 - except MaterialCardView's internal one), scroll containers
 * (a focused list is not a target), text fields (TextInputLayout's focused stroke) and sliders (their focus halo,
 * tv_slider_focus_selector on the player).
 * [CORRECTED 2026-12-21] Sliders have no visible focus halo: Widget.Material3.Slider's haloColor is transparent, so only
 * the player's seek bar showed focus. The others (Settings, Audio effects, the quality sheet's volume) now get the row ring
 * from UiUtils.setTvRowRing, and are still skipped here.
 * Shape: the pill for anything up to 64dp tall (buttons, icons, chips, toolbar items - all pill or round in M3),
 * the card/row ring above that.
 * WINDOWS: MainActivity's, and every DialogFragment's (bottom sheets included) via a recursive fragment lifecycle
 * callback. A plain AlertDialog shown without a fragment has no hook; its buttons get the same pill ring from the
 * TV dialog button style (values-television/styles.xml).
 * TV ONLY: installed from MainActivity behind isTv(). Phone - touch or hardware keyboard - is not touched.
 * ⚠️ IT ONLY RINGS WHAT CAN TAKE FOCUS. Below API 26 a clickable view is NOT focusable by default (focusable="auto"
 * arrived in 26), so on an Android 7 TV the rows and cards clicked through code were unreachable with the D-pad.
 * The layout views with a click listener and no focusable attribute now say android:focusable="true" (2026-11-01:
 * the main header's extension/account cards, dialog_settings' two cards, dialog_sort's two rows, the Audio effects
 * rows, the add-colour card, item_selectable_header); on 26+ that is what "auto" already resolved to, so nothing
 * changes there. Rows styled @style/Selectable already set it. Plain dialog LIST rows are drawn by the ListView's
 * selector, not focused individually - see tv_focus_list_selector.
 * [2026-11-02] TWO KINDS OF VIEW NO LONGER GET THE OVERLAY RING, because a fixed pill or rectangle cannot match them:
 * - A MaterialButton whose shape changes with state (every Widget.Material3Expressive.Button style: its
 *   shapeAppearance is m3expressive_button_shape_state_list - pressed CornerSmall, checked CornerMedium, else Full,
 *   material-1.14.0 values.xml), e.g. the selected Library tab, a rounded rectangle inside a pill ring. Its focus is
 *   drawn as the button's OWN stroke (4dp, colorPrimary), restored on blur. MaterialButtonHelper.updateStroke sets
 *   the stroke on the same MaterialShapeDrawable that updateButtonShape gives the state-list shape and corner spring
 *   (decoded from 1.14.0), so the ring follows every state and the morph between them. Picked by
 *   ShapeAppearance.isStateful (false for a fixed ShapeAppearanceModel); getShapeAppearance throws when the button's
 *   background was replaced, which counts as fixed. A button with its own foreground still keeps that instead.
 * - A nav rail item: one ring around its active-indicator pill (same shape, 2dp outside it, so it shows on the
 *   selected item's pink fill too) instead of a rectangle round icon and label. The indicator keeps its full layout
 *   bounds on every item - selection only animates its scale and alpha (NavigationBarItemView
 *   .ActiveIndicatorTransform.updateForProgress, 1.14.0) - so the ring sits where the pill is, selected or not.
 *   The rail's own focus wash is gone with it (tv_nav_item_ripple's focused state is now transparent).
 * [CORRECTED 2026-11-02] "nav rail items" in the first paragraph's list: they get the indicator ring above, not
 * this overlay's ring.
 * [CORRECTED 2026-11-02, later] "so the ring sits where the pill is" was wrong on the TV rail: it was centred on the
 * indicator's LAYOUT box, while the pill draws with the icon container's bounds (taller here), so the ring sat ~2dp
 * high - seen on the 1164 device (bottom touching, gap on top). It now uses the drawn bounds; see drawnPillBounds.
 * [CORRECTED 2026-11-04] "It now uses the drawn bounds" overcorrected on 1166 (thin gap on top, larger below): those
 * are the drawable's current bounds, not necessarily what is on screen. The TV indicator is now 36dp, so the two
 * agree; see drawnPillBounds.
 * [CORRECTED 2026-11-02, later] "e.g. the selected Library tab, a rounded rectangle" no longer holds on TV: the tabs
 * and the feed's search toggle use values-television's TabButton / ToggleIconButton, a full pill in every state. Their
 * shape is still a state LIST (xml/tv_button_shape_pill), so they still take this stroke path.
 * [CORRECTED 2026-11-04] Nearly all of that stroke path is gone on TV. A stroke has one colour, so a pink one vanished
 * on a pink fill (the Play pill) and barely showed on a selected tab. tv_button_shape_pill is now one state, not
 * stateful, and values-television gives it to the tabs, toggles and the app's Expressive button styles (FilledButton,
 * IconButton, IconButtonTonal, IconButtonOutlined, IconButtonTransparent, SideBarButton), so they take the two-tone
 * overlay ring (tv_focus_ring_pill: pink, then a ?colorSurface gap). "Every Widget.Material3Expressive.Button style"
 * above now means only what still reaches shapeChangingButton: connected-group segments, whose corners a pill cannot
 * match, and dialog_settings' closeButton (its layout names Material's style directly); both stay one pink stroke.
 * The Shuffle cookie never took the stroke path, as its replaced background makes getShapeAppearance throw. The rail
 * ring also stays one colour: it has a real 2dp gap outside the pill.
 * The 64dp limit: a TextView with text is always the rect ring, as a pill's curve crossed the first letters of a
 * multi-line block (MediaHeaderAdapter's description, 1166). Those views add their own clearance.
 * [2026-12-26] A fourth foreground ring: a row in a shaded group has TvGroupRowRing, which follows the group's 20dp and 4dp
 * corners, so it is skipped here like the other three.
 * [CORRECTED 2026-12-26] ONE LOOK. Every ring here is TvRing now: the same line and gap as the foreground rings (values/tv.xml), on
 * the view's own corners ([ringOn]). What that replaces above:
 * - The button's own one-colour stroke is gone. Connected segments and dialog_settings' closeButton take the ring on the corners
 *   their shape has in the current state.
 * - The rail pill's ring is two-tone too, still outside the pill (its gap is now the ring's own).
 * - "The pill for anything up to 64dp" is only the last resort. Material buttons, cards and chips and any view with a rounded
 *   outline give their own corners: an ExtendedFloatingActionButton has 16dp ones and chips 8dp, and both had a pill round them.
 *   The Shuffle button still takes the pill on its full bounds: its cookie background is an image, with no shape to read.
 * - Sliders with no row ring (the player's seek bar) are no longer skipped: the ring goes round the thumb. It was a solid pink disc.
 * The foreground rings lost their 15% wash, and values-television turns off the theme's own focus tints, so the ring is the only
 * highlight. Text fields keep TextInputLayout's stroke: the floating label sits in that outline and a ring would cut through it.
 * [2026-12-22] The same two hooks also do two things that are not the ring, because they already reach every TV window:
 * [keepInSafeArea] for bottom sheets, and [revealTop] for lists in bottom sheets and on the settings pages only.
 */
object TvFocusRing {

    private const val SAFE_AREA_DP = 27
    private const val PILL_MAX_HEIGHT_DP = 64

    fun install(activity: FragmentActivity) {
        install(activity.window)
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(
            object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentViewCreated(
                    fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?
                ) {
                    (f as? PreferenceFragmentCompat)?.listView?.let(settingsLists::add)
                    val dialog = (f as? DialogFragment)?.dialog ?: return
                    dialog.window?.let { install(it, isSheet = dialog is BottomSheetDialog) }
                }

                // Started, not view created: the sheet's own frame is in the window only once the dialog has been shown.
                override fun onFragmentStarted(fm: FragmentManager, f: Fragment) {
                    ((f as? DialogFragment)?.dialog as? BottomSheetDialog)?.keepInSafeArea()
                }
            }, true
        )
    }

    /**
     * [2026-12-22] TV: every bottom sheet stays 27dp from the top and bottom of the screen, the safe area the main tabs use
     * (MainFragment.applyInsets). A sheet taller than the screen reached its top edge, where a TV may crop the picture and
     * BottomSheetBehavior (Material 1.14.0) squares an expanded sheet's corners. The cap goes on the behavior, so a shorter
     * sheet keeps its height. The bottom 27dp is padding on the sheet's frame, so its colour still reaches the screen's edge;
     * the behavior adds any system inset to the padding it finds at its first layout, which comes after this.
     */
    private fun BottomSheetDialog.keepInSafeArea() {
        val sheet = findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        val safe = SAFE_AREA_DP.dpToPx(context)
        val max = context.resources.displayMetrics.heightPixels - safe
        // Runs again when the app comes back to the front.
        if (behavior.maxHeight == max) return
        behavior.maxHeight = max
        sheet.updatePadding(bottom = sheet.paddingBottom + safe)
    }

    // The lists of the settings and extension settings pages, the only ones [revealTop] acts on in the main window. Weak, so a
    // closed page's list is let go.
    private val settingsLists = Collections.newSetFromMap(WeakHashMap<RecyclerView, Boolean>())

    // How far row 1 starts below row 0, per list, remembered while both are laid out: scrolled down, row 0 is not. See [revealTop].
    private val firstRowHeights = WeakHashMap<RecyclerView, Int>()

    /**
     * [2026-12-22] TV: SCROLL TO THE VERY TOP WHEN FOCUS REACHES THE FIRST ROWS. A list scrolls only far enough to show the
     * focused view, so what sits above it stayed cut off: the padding, cover and title of a long-press menu's header (1211
     * photo), or a Settings page's first heading. For a list that is row 0 or 1; for a page in a NestedScrollView, a view with
     * nothing focusable above it. Only when [this] stays fully visible, so a tall header never pushes the focused row out.
     * Called after the list's own scroll for the new focus has started (View.handleFocusGainInternal, API 34: requestChildFocus
     * first, then the global listeners), and replaces it. App bars are not touched: smoothScrollBy and smoothScrollTo do not
     * start a nested scroll.
     * ⚠️ ONLY IN A BOTTOM SHEET ([inSheet]) OR ONE OF [settingsLists]. Home, Search, Library, History and the media pages were
     * found unaffected, and have focus work of their own that a second scroll on a focus change could fight:
     * TvAwareRecyclerView's save and restore (Jul), TabsAdapter.refocusSelected (Library's tabs, Oct 31) and
     * FragmentUtils.focusFirstRowOnTv, which also collapses the app bar (Oct 31). Only the last one runs on a page this acts
     * on, the settings pages: it moves focus and the app bar, this moves only the list.
     */
    private fun View.revealTop(inSheet: Boolean) {
        val focused = this
        var parent = focused.parent
        while (parent is ViewGroup) {
            if (parent is RecyclerView && parent.layoutManager?.canScrollVertically() == true) {
                if (inSheet || parent in settingsLists) parent.revealTopFor(focused)
                return
            }
            if (parent is NestedScrollView) {
                if (inSheet) parent.revealTopFor(focused)
                return
            }
            parent = parent.parent
        }
    }

    private fun RecyclerView.revealTopFor(focused: View) {
        val manager = layoutManager ?: return
        val first = manager.findViewByPosition(0)
        val second = manager.findViewByPosition(1)
        if (first != null && second != null)
            firstRowHeights[this] = manager.getDecoratedTop(second) - manager.getDecoratedTop(first)
        val item = findContainingItemView(focused) ?: return
        val top = when {
            getChildAdapterPosition(item) !in 0..1 -> return
            first != null -> manager.getDecoratedTop(first)
            else -> manager.getDecoratedTop(item) - (firstRowHeights[this] ?: return)
        }
        val hidden = paddingTop - top
        if (hidden > 0 && focused.bottomIn(this) + hidden <= height - paddingBottom) smoothScrollBy(0, -hidden)
    }

    private fun NestedScrollView.revealTopFor(focused: View) {
        // bottomIn is in the content's coordinates here, so it is also where the view ends once scrolled to the top.
        if (scrollY > 0 && focused.bottomIn(this) <= height - paddingBottom &&
            FocusFinder.getInstance().findNextFocus(this, focused, View.FOCUS_UP) == null
        ) smoothScrollTo(0, 0)
    }

    private fun View.bottomIn(ancestor: ViewGroup): Int {
        val rect = Rect(0, 0, width, height)
        ancestor.offsetDescendantRectToMyCoords(this, rect)
        return rect.bottom
    }

    private fun install(window: Window, isSheet: Boolean = false) {
        val root = window.decorView
        // The window's own context (the Activity, or the dialog's themed wrapper), so the ring's colours resolve
        // in the theme that window is drawn with.
        val ring = TvRing(window.context)
        var current: View? = null
        // Where the ring goes in `current`; re-run when it, or a rail item's indicator, is laid out again.
        var place: (() -> Unit)? = null
        var followed: List<View> = emptyList()
        val follow = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            place?.invoke()
            current?.invalidate()
        }
        // For what moves with no layout change: the rail pill's drawn bounds (see drawnPillBounds), a button whose corners change
        // when checked or pressed, and a slider's thumb. Re-placed just before every frame; invalidates only when the ring moved.
        var preDraw: ViewTreeObserver.OnPreDrawListener? = null
        root.viewTreeObserver.addOnGlobalFocusChangeListener(ViewTreeObserver.OnGlobalFocusChangeListener { _, new ->
            current?.overlay?.remove(ring)
            followed.forEach { it.removeOnLayoutChangeListener(follow) }
            preDraw?.let { listener -> root.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(listener) }
            preDraw = null
            current = null
            place = null
            followed = emptyList()
            if (new == null) return@OnGlobalFocusChangeListener
            new.revealTop(isSheet)
            val indicator = new.railIndicator()
            if (indicator == null && !needsRing(new)) return@OnGlobalFocusChangeListener
            place = { ring.ringOn(new, indicator) }
            place?.invoke()
            new.overlay.add(ring)
            current = new
            followed = listOfNotNull(new, indicator)
            followed.forEach { it.addOnLayoutChangeListener(follow) }
            if (indicator != null || new is Slider || new.changesShape()) {
                preDraw = ViewTreeObserver.OnPreDrawListener {
                    if (ring.ringOn(new, indicator)) new.invalidate()
                    true
                }.also { root.viewTreeObserver.addOnPreDrawListener(it) }
            }
        })
    }

    private fun View.changesShape() =
        this is MaterialButton && runCatching { shapeAppearance.isStateful }.getOrDefault(false)

    /**
     * [2026-12-26] Puts the ring on [view]'s own corners, in [view]'s coordinates. Returns whether it moved. Inside the view's bounds,
     * except round a rail pill ([indicator]) and a slider's thumb, where the ring is outside what it marks.
     */
    private fun TvRing.ringOn(view: View, indicator: View?): Boolean {
        val out = kotlin.math.ceil(thickness).toInt()
        val box = Rect(0, 0, view.width, view.height)
        val radii = when {
            indicator != null -> {
                val at = indicator.boundsIn(view)
                box.set(indicator.drawnPillBounds())
                box.offset(at.left, at.top)
                val pill = (indicator.background as? MaterialShapeDrawable)?.shapeAppearanceModel?.radii(box)
                box.inset(-out, -out)
                pill?.let { FloatArray(8) { i -> it[i] + out } } ?: box.fullyRound()
            }

            view is Slider -> {
                val range = view.valueTo - view.valueFrom
                val part = if (range > 0) (view.value - view.valueFrom) / range else 0f
                val along = if (view.layoutDirection == View.LAYOUT_DIRECTION_RTL) 1 - part else part
                val x = view.trackSidePadding + (along * view.trackWidth).toInt()
                val half = maxOf(view.thumbWidth, view.thumbHeight) / 2 + out
                box.set(x - half, view.height / 2 - half, x + half, view.height / 2 + half)
                box.fullyRound()
            }

            else -> {
                val drawn = Rect(box)
                val own = view.ownCorners(drawn)
                val half = minOf(drawn.width(), drawn.height()) / 2f
                when {
                    own == null -> view.fallbackCorners(box)
                    // A pill or a circle: on the whole view, round a button's insets too, so the ring stands off a small button.
                    own.all { it >= half - 1 } -> box.fullyRound()
                    else -> own.also { box.set(drawn) }
                }
            }
        }
        val before = copyBounds()
        val sameCorners = !setRadii(radii)
        bounds = box
        return before != box || !sameCorners
    }

    // The corners [this] is drawn with, and in [drawn] where it is drawn, or null when it has no shape to read.
    private fun View.ownCorners(drawn: Rect): FloatArray? = when (this) {
        is MaterialButton -> {
            // Throws once the button's background was replaced (Shuffle's cookie).
            val shape = runCatching { shapeAppearance.getShapeForState(drawableState) }.getOrNull()
            drawn.set(insetLeft, insetTop, width - insetRight, height - insetBottom)
            shape?.radii(drawn)
        }

        is MaterialCardView -> shapeAppearanceModel.radii(drawn)
        is Chip -> {
            chipDrawable?.bounds?.takeUnless { it.isEmpty }?.let(drawn::set)
            shapeAppearanceModel.radii(drawn)
        }

        else -> {
            val outline = Outline().also { outlineProvider?.getOutline(this, it) }
            val radius = outline.radius
            if (radius > 0 && outline.getRect(drawn)) FloatArray(8) { radius } else null
        }
    }

    // No shape of its own: a pill for something small, the list row's corners for a row, a block of text or anything taller.
    private fun View.fallbackCorners(box: Rect): FloatArray {
        val isTextBlock = this is TextView && this !is Button && !text.isNullOrEmpty()
        val isRow = this is ViewGroup && width > 3 * height
        if (height <= PILL_MAX_HEIGHT_DP.dpToPx(context) && !isTextBlock && !isRow) return box.fullyRound()
        val corner = resources.getDimension(R.dimen.item_corner)
        return FloatArray(8) { corner }
    }

    private fun Rect.fullyRound() = (minOf(width(), height()) / 2f).let { r -> FloatArray(8) { r } }

    private fun ShapeAppearanceModel.radii(box: Rect): FloatArray {
        val rect = RectF(box)
        val corners = listOf(topLeftCornerSize, topRightCornerSize, bottomRightCornerSize, bottomLeftCornerSize)
        return FloatArray(8) { corners[it / 2].getCornerSize(rect) }
    }

    // A nav rail (NavigationBarItemView) item's active-indicator view, found by Material's own id.
    private fun View.railIndicator(): View? =
        findViewById<View>(com.google.android.material.R.id.navigation_bar_item_active_indicator_view)
            ?.takeIf { it !== this }

    /**
     * ⚠⚠ WHERE THE PILL IS ACTUALLY DRAWN, in the indicator's own coordinates - NOT its layout box (2026-11-02, the
     * 1164 ring sat ~2dp high: bottom touching the pill, a gap on top). Material 1.14.0's
     * NavigationBarItemView.refreshItemBackground (decoded) builds the icon container's FOREGROUND as
     * RippleDrawable(itemRippleColor, null, mask = getActiveIndicatorDrawable()), and that getter returns the
     * indicator view's own background - the SAME MaterialShapeDrawable instance. FrameLayout sizes its foreground
     * to the icon container, and RippleDrawable (a LayerDrawable) gives its mask layer those bounds; the indicator
     * view resets its background's bounds only when its own size changes (View.setBackgroundBounds, API 34). So
     * after the first frame the pill draws at the indicator's origin with the ICON CONTAINER's size. On the TV rail
     * the 36dp icon (NavViewTv itemIconSize) makes that container 36dp tall around a 32dp indicator
     * (BottomNavbarActiveIndicator), centred on it: the drawn pill starts at the indicator's top and runs 4dp
     * further down, centre 2dp lower than the box this ring was centred on. Widths are equal, hence no horizontal
     * error. Reading the drawable's current bounds follows whatever Material does; the layout box is the fallback
     * before anything has been drawn. Unselected items draw the same bounds (only scaled and faded), so the ring
     * sits where their pill appears.
     * [CORRECTED 2026-11-04] "After the first frame the pill draws ... with the ICON CONTAINER's size" treats the
     * bounds as the picture, and 1166 showed the opposite error (thin gap on top, larger below). Read from source: the
     * pill on screen is what was recorded the last time the indicator view itself drew (View.getDrawableRenderNode,
     * AOSP android14-release, View.java:24161), while the ripple mask can change these bounds later without
     * re-recording it, so it could show 32dp while this read 36dp. INFERRED, not measured: 32dp on the 1166 item and
     * 36dp on the 1164 one fit both photos; why each item had which was not found. Fixed at the source of the two
     * heights: NavViewTv's BottomNavbarActiveIndicatorTv is 36dp, the icon container's height, so both writers set
     * the same bounds, and the "32dp indicator" above no longer applies on TV. This read and the pre-draw re-place in
     * install are now redundant [CORRECTED 2026-12-26: for the rail; the re-place also serves buttons and the seek bar now]; kept until the device confirms equal gaps.
     */
    private fun View.drawnPillBounds(): Rect =
        background?.bounds?.takeUnless { it.isEmpty }?.let(::Rect) ?: Rect(0, 0, width, height)

    // This view's layout rect in [ancestor]'s coordinates. Layout positions only: the indicator's scale and alpha
    // animation is deliberately left out (see the class note).
    private fun View.boundsIn(ancestor: View): Rect {
        var x = 0
        var y = 0
        var v: View = this
        while (v !== ancestor) {
            val parent = v.parent as? View ?: break
            x += v.left - parent.scrollX
            y += v.top - parent.scrollY
            v = parent
        }
        return Rect(x, y, x + width, y + height)
    }

    private fun needsRing(view: View) = when {
        view is MaterialCardView -> true
        view.foreground != null -> false
        // AbsListView too (2026-11-01): a focused ListView draws its row ring through its selector
        // (tv_focus_list_selector in dialogs), so a ring round the whole list would be a second one.
        view is RecyclerView || view is AbsListView || view is ScrollView || view is NestedScrollView ||
            view is HorizontalScrollView -> false
        view is EditText -> false
        else -> true
    }
}
