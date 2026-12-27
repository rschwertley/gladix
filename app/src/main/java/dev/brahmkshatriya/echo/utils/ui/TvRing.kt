package dev.brahmkshatriya.echo.utils.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import androidx.appcompat.content.res.AppCompatResources
import dev.brahmkshatriya.echo.R

/**
 * [2026-12-26] THE TV FOCUS RING, drawn inside its bounds with any corners: a line, then a thin gap. Thickness, gap and colours come from
 * values/tv.xml, the same as the XML rings (tv_focus_ring_rect and the others there). Used by TvFocusRing for views with no ring of their
 * own, and by TvGroupRowRing for rows in shaded groups. Always drawn: whoever holds it decides when.
 */
class TvRing(context: Context) : Drawable() {

    private val line = context.resources.getDimension(R.dimen.tv_ring_line)
    private val gap = context.resources.getDimension(R.dimen.tv_ring_gap)

    /** Line and gap together: how far the ring reaches in from its bounds. */
    val thickness = line + gap

    private val linePaint = stroke(context, line, R.color.tv_ring_line)
    private val gapPaint = stroke(context, gap, R.color.tv_ring_gap)
    private val linePath = Path()
    private val gapPath = Path()

    // As Path.addRoundRect: x and y for top left, top right, bottom right, bottom left.
    private var radii = FloatArray(8)

    /** Returns whether the corners changed. */
    fun setRadii(radii: FloatArray): Boolean {
        if (this.radii.contentEquals(radii)) return false
        this.radii = radii.copyOf()
        build(bounds)
        invalidateSelf()
        return true
    }

    // A stroke is centred on its path, so each path runs down the middle of its own band and its radii shrink as much.
    private fun build(bounds: Rect) {
        fun Path.ring(by: Float) {
            reset()
            val rect = RectF(bounds).apply { inset(by, by) }
            addRoundRect(rect, FloatArray(8) { (radii[it] - by).coerceAtLeast(0f) }, Path.Direction.CW)
        }
        linePath.ring(line / 2)
        gapPath.ring(line + gap / 2)
    }

    override fun onBoundsChange(bounds: Rect) = build(bounds)

    override fun draw(canvas: Canvas) {
        canvas.drawPath(gapPath, gapPaint)
        canvas.drawPath(linePath, linePaint)
    }

    // Nothing sets these on a ring; the view's own alpha applies to all of it.
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    private companion object {
        fun stroke(context: Context, width: Float, color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = width
            this.color = AppCompatResources.getColorStateList(context, color).defaultColor
        }
    }
}
