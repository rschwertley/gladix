package dev.brahmkshatriya.echo.ui.feed

import android.content.Context
import android.text.TextUtils
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatTextView

/**
 * [2026-12-27] The small line under a category, see all or folder page's title (fragment_feed): "Deezer › Rock › 1970s". Too long, it
 * drops whole names from the start and keeps the end: "… › Rock › 1970s". That is why it is a view of its own: Android's own
 * start ellipsis cuts in the middle of a name. One line, never scrolls. Fitted again whenever the width changes.
 *
 * [detail] is the row's own subtitle ("120 songs"), which used to have this line to itself. It follows the path: "Deezer › Rock • 120 songs".
 * When the two do not fit, it takes at most half the line, or what the path leaves free, and is cut at its own end.
 */
class PathTextView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = android.R.attr.textViewStyle,
) : AppCompatTextView(context, attrs, defStyleAttr) {

    private var levels: List<String> = listOf()
    private var detail: String? = null

    init {
        setSingleLine()
        ellipsize = null
    }

    fun setPath(levels: List<String>, detail: String?) {
        if (levels == this.levels && detail == this.detail) return
        this.levels = levels
        this.detail = detail
        // The whole path, whatever fits.
        contentDescription = levels.joinToString(SEPARATOR) + tail()
        val space = width - compoundPaddingLeft - compoundPaddingRight
        if (space > 0) fit(space) else requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED)
            fit(MeasureSpec.getSize(widthMeasureSpec) - compoundPaddingLeft - compoundPaddingRight)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun fit(space: Int) {
        val fitted = fitted(space.toFloat())
        if (text?.toString() != fitted) text = fitted
    }

    private fun tail(): String {
        val detail = detail?.takeIf { it.isNotBlank() } ?: return ""
        return if (levels.isEmpty()) detail else DETAIL_SEPARATOR + detail
    }

    private fun fitted(space: Float): String {
        if (space <= 0) return ""
        val path = levels.joinToString(SEPARATOR)
        val tail = tail()
        if (paint.measureText(path + tail) <= space) return path + tail
        if (path.isEmpty()) return cut(tail, space, TextUtils.TruncateAt.END)
        val shownTail = if (tail.isEmpty()) ""
        else cut(tail, maxOf(space / 2, space - paint.measureText(path)), TextUtils.TruncateAt.END)
        return shortened(path, space - paint.measureText(shownTail)) + shownTail
    }

    private fun shortened(path: String, space: Float): String {
        if (paint.measureText(path) <= space) return path
        for (first in 1..levels.lastIndex) {
            val end = DROPPED + levels.drop(first).joinToString(SEPARATOR)
            if (paint.measureText(end) <= space) return end
        }
        // Not even the last name fits: it loses its own start.
        val lead = if (levels.size > 1) DROPPED else ""
        return lead + cut(levels.last(), space - paint.measureText(lead), TextUtils.TruncateAt.START)
    }

    private fun cut(value: String, space: Float, where: TextUtils.TruncateAt) =
        TextUtils.ellipsize(value, paint, space, where).toString()

    companion object {
        private const val SEPARATOR = " › "
        private const val DROPPED = "… › "
        private const val DETAIL_SEPARATOR = " • "
    }
}
