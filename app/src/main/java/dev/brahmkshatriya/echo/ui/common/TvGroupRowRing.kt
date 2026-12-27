package dev.brahmkshatriya.echo.ui.common

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.MaterialColors
import dev.brahmkshatriya.echo.utils.ui.TvRing

/**
 * [2026-12-26] TV: THE FOCUS RING OF A ROW IN A SHADED GROUP (ShadedGroupDecoration, PreferenceGroupDecoration,
 * MoreButtonAdapter). The same two-tone ring as tv_focus_ring_rect, 4dp ?colorPrimary with 2dp ?colorSurface inside it, but
 * with the row's own corners: 20dp at a group's edge, 4dp inside a group. TvFocusRing's pill and rectangle have one fixed
 * radius, so neither fits a group's first or last row, and the row's outline would cut their corners off.
 *
 * All 6dp are inside the row's bounds, so neither the list's edge nor the 2dp to the next row can cut it. It is the row's
 * foreground, which is also what makes TvFocusRing leave the row alone (needsRing).
 *
 * [CORRECTED 2026-12-26] The ring itself is TvRing now, shared with TvFocusRing.
 *
 * [wash]: also a light fill of the same shape while pressed, for rows whose own background is removed (it showed while focused
 * too, a second highlight under the ring). That background is a plain rectangle, and below Android 13 a path outline does not
 * clip it, so on a group's first and last rows it would show as square corners outside the shade for as long as OK is held.
 */
class TvGroupRowRing private constructor(context: Context, private val wash: Boolean) : Drawable() {

    private val ring = TvRing(context)
    private val washPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ColorUtils.setAlphaComponent(
            MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnSurface, 0), WASH_ALPHA
        )
    }

    private val washPath = Path()
    private var top = 0f
    private var bottom = 0f
    private var focused = false
    private var pressed = false

    private fun shape(top: Float, bottom: Float) {
        if (this.top == top && this.bottom == bottom) return
        this.top = top
        this.bottom = bottom
        build(bounds)
        invalidateSelf()
    }

    private fun build(bounds: Rect) {
        val radii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
        ring.setRadii(radii)
        ring.bounds = bounds
        washPath.reset()
        washPath.addRoundRect(RectF(bounds), radii, Path.Direction.CW)
    }

    override fun onBoundsChange(bounds: Rect) = build(bounds)

    override fun draw(canvas: Canvas) {
        if (wash && pressed) canvas.drawPath(washPath, washPaint)
        if (focused) ring.draw(canvas)
    }

    override fun isStateful() = true

    override fun onStateChange(state: IntArray): Boolean {
        val nowFocused = android.R.attr.state_focused in state
        val nowPressed = android.R.attr.state_pressed in state
        if (nowFocused == focused && nowPressed == pressed) return false
        focused = nowFocused
        pressed = nowPressed
        invalidateSelf()
        return true
    }

    // Nothing sets these on a row's foreground; the row's own alpha applies to all of it.
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        private const val WASH_ALPHA = 26 // 10%

        /**
         * Gives the row this ring with the corners [top] and [bottom] (px), or moves the ring it has to them. Call on TV only.
         * Cheap when nothing changed, so the decorations also call it on every draw: a row whose NEIGHBOUR was added or
         * removed keeps its old offsets and is not laid out again, but its corners change.
         */
        fun View.setTvGroupRing(top: Float, bottom: Float, wash: Boolean) {
            // Set again after every bind: androidx.preference 1.2.1 puts a row's background back (PreferenceViewHolder.resetState).
            if (wash && background != null) background = null
            (foreground as? TvGroupRowRing)?.let { return it.shape(top, bottom) }
            // Android draws its own square highlight on a focused view whose drawables declare no focus state, as this one.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) defaultFocusHighlightEnabled = false
            foreground = TvGroupRowRing(context, wash).also { it.shape(top, bottom) }
        }
    }
}
