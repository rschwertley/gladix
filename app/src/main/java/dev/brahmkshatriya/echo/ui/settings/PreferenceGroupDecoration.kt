package dev.brahmkshatriya.echo.ui.settings

import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.View
import android.view.ViewOutlineProvider
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import dev.brahmkshatriya.echo.ui.common.TvGroupRowRing.Companion.setTvGroupRing
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv

/**
 * [2026-12-20] SHADED GROUPS ON THE SETTINGS PAGES (Look and Feel, Player, Other), phone only: the rows under each
 * category heading sit in one shaded block, in the main Settings sheet's shade (SideBarButton's
 * ?colorSurfaceContainerHigh), with the long-press menu's shape (MoreButtonAdapter): 20dp outer corners, 4dp inner
 * corners, 2dp between rows. The block is inset 16dp from the screen edges, and so are the headings, so a heading
 * lines up with its rows' icons.
 *
 * Group edges come from the ADAPTER, not the preference tree: PreferenceGroupAdapter leaves hidden preferences out
 * of its list (androidx.preference 1.2.1, PreferenceGroupAdapter.flattenPreferenceGroup skips !isVisible), so a
 * hidden first or last row moves the rounded corner to the row that is shown. Category positions are read through
 * the public PreferenceGroup.PreferencePositionCallback and re-read after every adapter change (the adapter
 * rebuilds with notifyDataSetChanged, which also re-marks every row's offsets).
 *
 * Each row's ripple is clipped to its shape through its outline, set where its offsets are computed (on bind or a
 * position change, never per frame). Mixed corners need a path outline, which clips from Android 13; before that the
 * ripple keeps its square corners on a group's first and last rows.
 *
 * [2026-12-20] Also on the extension settings pages (ExtensionInfoFragment.ExtensionPreference), which use the same
 * androidx adapter and the same row layouts. Two additions for them: [separate] keeps a row out of every group (the
 * extension's info card and the loading row, which are not settings rows), and a group also ends where the rows'
 * PARENT changes, so the screen-level Export and Import rows after an extension's last category are a group of their
 * own instead of joining that category's.
 *
 * [CORRECTED 2026-12-26] No longer phone only: TV has the same groups, with each row's focus ring on its own corners
 * (TvGroupRowRing). A slider row does not take focus on TV; its slider does, with its own ring inside the row
 * (MaterialSliderPreference). Two groups with no heading between them are 8dp apart, on phone too (they touched there).
 */
class PreferenceGroupDecoration(
    private val fragment: PreferenceFragmentCompat,
    list: RecyclerView,
    private val separate: (Preference) -> Boolean,
) : RecyclerView.ItemDecoration() {

    private val context = list.context
    private val isTv = context.isTv()
    private val inset = 16.dpToPx(context)
    private val rowGap = 2.dpToPx(context)
    private val groupGap = 8.dpToPx(context)
    private val outer = 20.dpToPx(context).toFloat()
    private val inner = 4.dpToPx(context).toFloat()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(list, com.google.android.material.R.attr.colorSurfaceContainerHigh)
    }
    private val path = Path()
    private val rect = RectF()
    private val radii = FloatArray(8)

    // breaks: adapter positions of headings and separated rows (unshaded). separated: the latter alone, which also keep
    // their full width. parents: each shaded row's parent group.
    private class Layout(val breaks: Set<Int>, val separated: Set<Int>, val parents: Map<Int, PreferenceGroup>)

    private var categories: Layout? = null
    private val observer = object : RecyclerView.AdapterDataObserver() {
        override fun onChanged() { categories = null }
        override fun onItemRangeInserted(positionStart: Int, itemCount: Int) { categories = null }
        override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) { categories = null }
        override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) { categories = null }
    }

    // Followed by identity: setPreferenceScreen after the first bind gives the list a new adapter
    // (PreferenceFragmentCompat.bindPreferences).
    private var observed: RecyclerView.Adapter<*>? = null

    private fun categoryPositions(adapter: RecyclerView.Adapter<*>?): Layout {
        if (adapter !== observed) {
            observed?.unregisterAdapterDataObserver(observer)
            adapter?.registerAdapterDataObserver(observer)
            observed = adapter
            categories = null
        }
        return categories ?: findCategories(adapter)
    }

    private fun findCategories(adapter: RecyclerView.Adapter<*>?): Layout = run {
        val callback = adapter as? PreferenceGroup.PreferencePositionCallback
        val screen = fragment.preferenceScreen
        val breaks = mutableSetOf<Int>()
        val separated = mutableSetOf<Int>()
        val parents = mutableMapOf<Int, PreferenceGroup>()
        // Hidden preferences are not in the adapter, so their position is NO_POSITION and they are skipped.
        fun walk(group: PreferenceGroup) {
            for (i in 0 until group.preferenceCount) {
                val pref = group.getPreference(i)
                val pos = callback?.getPreferenceAdapterPosition(pref) ?: RecyclerView.NO_POSITION
                when {
                    pref is PreferenceGroup -> {
                        if (pos != RecyclerView.NO_POSITION) breaks.add(pos)
                        walk(pref)
                    }
                    pos == RecyclerView.NO_POSITION -> Unit
                    separate(pref) -> { breaks.add(pos); separated.add(pos) }
                    else -> parents[pos] = group
                }
            }
        }
        if (screen != null) walk(screen)
        Layout(breaks, separated, parents).also { categories = it }
    }

    // Corners of the row at [position]: top and bottom, outer at a group edge, inner inside a group.
    private fun corners(position: Int, count: Int, cats: Layout): Pair<Float, Float> {
        val parent = cats.parents[position]
        fun edge(other: Int) = other < 0 || other >= count || other in cats.breaks || cats.parents[other] !== parent
        val first = edge(position - 1)
        val last = edge(position + 1)
        return (if (first) outer else inner) to (if (last) outer else inner)
    }

    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val position = parent.getChildAdapterPosition(view)
        if (position == RecyclerView.NO_POSITION) return
        val cats = categoryPositions(parent.adapter)
        // Untouched: a separated row keeps its own width and outline (its layout is its own view type, never recycled as a row).
        if (position in cats.separated) return
        outRect.left = inset
        outRect.right = inset
        if (position in cats.breaks) {
            view.clipToOutline = false
            return
        }
        val (top, bottom) = corners(position, state.itemCount, cats)
        if (top == inner) outRect.top = rowGap
        else if (position > 0 && position - 1 !in cats.breaks) outRect.top = groupGap
        view.outlineProvider = RowOutline(top, bottom)
        view.clipToOutline = true
        if (isTv) view.setTvGroupRing(top, bottom, wash = true)
    }

    override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val cats = categoryPositions(parent.adapter)
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val position = parent.getChildAdapterPosition(child)
            if (position == RecyclerView.NO_POSITION || position in cats.breaks) continue
            if (child.visibility != View.VISIBLE) continue
            val (top, bottom) = corners(position, state.itemCount, cats)
            if (isTv) child.setTvGroupRing(top, bottom, wash = true)
            radii.fill(top, 0, 4)
            radii.fill(bottom, 4, 8)
            rect.set(
                child.left + child.translationX, child.top + child.translationY,
                child.right + child.translationX, child.bottom + child.translationY,
            )
            path.reset()
            path.addRoundRect(rect, radii, Path.Direction.CW)
            paint.alpha = (255 * child.alpha).toInt()
            c.drawPath(path, paint)
        }
    }

    private class RowOutline(private val top: Float, private val bottom: Float) : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            if (top == bottom || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                outline.setRoundRect(0, 0, view.width, view.height, minOf(top, bottom))
                return
            }
            val p = Path()
            p.addRoundRect(
                0f, 0f, view.width.toFloat(), view.height.toFloat(),
                floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom), Path.Direction.CW
            )
            outline.setPath(p)
        }
    }

    companion object {
        /**
         * Call after BaseSettingsFragment.configure(), once the list exists. [separate] marks rows that
         * stay unshaded and outside every group.
         */
        fun PreferenceFragmentCompat.groupRows(separate: (Preference) -> Boolean = { false }) {
            val list = listView ?: return
            // [2026-12-21] No line under a group: androidx.preference 1.2.1 draws its own across the screen above every category
            // (PreferenceFragmentCompat.DividerDecoration, from the PreferenceFragment.Material style). [CORRECTED 2026-12-26] TV too, which kept it until it got the groups.
            setDivider(null)
            list.addItemDecoration(PreferenceGroupDecoration(this, list, separate))
        }
    }
}
