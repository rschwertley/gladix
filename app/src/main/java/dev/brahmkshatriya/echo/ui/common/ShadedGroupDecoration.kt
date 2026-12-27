package dev.brahmkshatriya.echo.ui.common

import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.View
import android.view.ViewOutlineProvider
import androidx.appcompat.content.res.AppCompatResources
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.ui.common.TvGroupRowRing.Companion.setTvGroupRing
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv

/**
 * [2026-12-20] SHADED GROUPS FOR PLAIN LISTS, phone only: the long-press menu's look (MoreButtonAdapter) for lists whose
 * rows are not its buttons. Manage extensions and Add extensions. Rows of one group are drawn on one shade
 * (?colorSurfaceContainerHigh, the main Settings sheet's), 20dp outer corners, 4dp inner corners, 2dp between rows and
 * 8dp between groups.
 *
 * [groupOf] gives the group of an ABSOLUTE adapter position (the list's ConcatAdapter included), or null for a row that is
 * not shaded (headers, footers, the empty-state row). Groups are runs of equal keys. Neighbours are read by position, not
 * from laid-out views, so a group's first and last corners are right even when the neighbour is off screen.
 *
 * Drawn under the rows in onDraw, at each row's current position plus its translation, so a row dragged by
 * ItemTouchHelper (Manage extensions) carries its shade, and corners follow the adapter's moves. The shade takes the row's
 * alpha, so a greyed row (an installed extension in Add extensions) is greyed with it. Each row's ripple is clipped to its
 * shape through its outline, set where offsets are computed; mixed corners need a path outline, which clips from
 * Android 13, as in PreferenceGroupDecoration.
 *
 * ⚠️ [2026-12-21] THE COUNT IS THE ADAPTER'S, NEVER State.getItemCount. Fatal on 1209 (Crashlytics 9e7b1c82, "Cannot find
 * wrapper for 4"). When rows are removed with animations on, RecyclerView first lays the list out as it was: State then
 * gives the OLD count (recyclerview 1.4.0, RecyclerView.java:13748-13752) while getChildAdapterPosition gives the position
 * AFTER the removal (:12588) and the adapter is already shorter. So the last row was asked for a neighbour below it that no
 * longer exists, and the ConcatAdapter lookup in the key threw. The row's own position was valid; its neighbour's was not.
 *
 * [CORRECTED 2026-12-26] No longer phone only: TV has the same groups. There each row's focus ring follows its corners
 * (TvGroupRowRing), set with the outline and again in onDraw, where the corners are always current.
 */
class ShadedGroupDecoration(
    list: RecyclerView,
    private val groupOf: (Int) -> Any?,
) : RecyclerView.ItemDecoration() {

    private val context = list.context
    private val isTv = context.isTv()
    private val rowGap = 2.dpToPx(context)
    private val groupGap = 8.dpToPx(context)
    private val outer = 20.dpToPx(context).toFloat()
    private val inner = 4.dpToPx(context).toFloat()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = shade(list) }
    private val path = Path()
    private val rect = RectF()
    private val radii = FloatArray(8)

    private fun key(position: Int, count: Int) = if (position < 0 || position >= count) null else groupOf(position)

    private fun corners(position: Int, count: Int, group: Any): Pair<Float, Float> {
        val top = if (key(position - 1, count) == group) inner else outer
        val bottom = if (key(position + 1, count) == group) inner else outer
        return top to bottom
    }

    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val position = parent.getChildAdapterPosition(view)
        if (position == RecyclerView.NO_POSITION) return
        val count = parent.adapter?.itemCount ?: 0
        val group = key(position, count) ?: return
        val before = key(position - 1, count)
        outRect.top = when (before) {
            null -> 0
            group -> rowGap
            else -> groupGap
        }
        val (top, bottom) = corners(position, count, group)
        view.outlineProvider = RowOutline(top, bottom)
        view.clipToOutline = true
        if (isTv) view.setTvGroupRing(top, bottom, wash = true)
    }

    override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val count = parent.adapter?.itemCount ?: 0
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            val position = parent.getChildAdapterPosition(child)
            if (position == RecyclerView.NO_POSITION) continue
            val group = key(position, count) ?: continue
            val (top, bottom) = corners(position, count, group)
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
        private fun shade(view: View) =
            MaterialColors.getColor(view, com.google.android.material.R.attr.colorSurfaceContainerHigh)

        /**
         * [2026-12-21] For the keys: ConcatAdapter.getWrappedAdapterAndPosition, but null instead of a throw for a position the
         * adapter does not have.
         */
        fun ConcatAdapter.wrappedOrNull(position: Int) =
            if (position in 0 until itemCount) getWrappedAdapterAndPosition(position) else null

        /** Adds the decoration. [CORRECTED 2026-12-26] It was a no-op on TV. */
        fun RecyclerView.shadeGroups(groupOf: (Int) -> Any?) {
            addItemDecoration(ShadedGroupDecoration(this, groupOf))
        }

        /**
         * A single row outside any list (the sort sheet's Reversed and Save rows) as a one-row group: the shade with 20dp
         * corners, and the ripple clipped to the same shape. Replaces the row's background.
         * [CORRECTED 2026-12-26] Not phone only: on TV it also sets the focus ring, with the same corners.
         */
        fun View.shadeAsSingleRow() {
            val corner = 20.dpToPx(context).toFloat()
            val shape = ShapeAppearanceModel.builder().setAllCornerSizes(corner).build()
            val fill = MaterialShapeDrawable(shape).apply { fillColor = ColorStateList.valueOf(shade(this@shadeAsSingleRow)) }
            // [2026-12-26] The same ripple from a colour file, which on TV has no focused tint: the ring is the highlight there.
            val ripple = AppCompatResources.getColorStateList(context, R.color.ripple_row)
            background = RippleDrawable(ripple, fill, MaterialShapeDrawable(shape))
            if (context.isTv()) setTvGroupRing(corner, corner, wash = false)
        }
    }
}
