package dev.brahmkshatriya.echo.ui.player

import android.content.Context
import android.util.AttributeSet
import android.view.FocusFinder
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import androidx.core.view.children
import androidx.recyclerview.widget.RecyclerView

/**
 * [2026-12-26] TV: THE PANEL OVER THE RIGHT SIDE OF THE PLAYER (Up Next, Lyrics, Info). KEEPS THE FOCUS INSIDE IT WHILE IT IS SHOWN:
 * - A key at its edge stays where it is, instead of going to the pages behind the player.
 * - When the focused row goes away (a new song's Info replaces every row), Android gives the focus to the first thing in the window.
 *   It comes back here, to the first row on screen, once there is one.
 * A list that blocks its rows on purpose (the lyrics, while they follow the song) holds the focus itself and is left alone.
 * The page is the last child, and the panel is hidden before the focus goes back to the button that opened it (PlayerTvFragment).
 */
class TvPanelLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private var hadFocus = false

    private val onFocus = ViewTreeObserver.OnGlobalFocusChangeListener { _, _ -> onFocusMoved() }

    private val onLayout = ViewTreeObserver.OnGlobalLayoutListener { keepFocus() }

    private fun onFocusMoved() {
        if (hasFocus()) {
            hadFocus = true
        } else if (hadFocus && isShown) {
            post { keepFocus() }
        }
    }

    private fun keepFocus() {
        if (!isShown) {
            hadFocus = false
            return
        }
        val focus = findFocus()
        if (focus != null) focus.firstRow()?.requestFocus()
        else if (hadFocus) getChildAt(childCount - 1).run { requestFocus() || this@TvPanelLayout.requestFocus() }
    }

    // A list focused itself, with a row to go to: nothing shows the focus there, and no key leads into the rows.
    private fun View.firstRow() = (this as? RecyclerView)
        ?.takeIf { it.descendantFocusability != ViewGroup.FOCUS_BLOCK_DESCENDANTS }
        ?.children?.firstOrNull { it.hasFocusable() }

    override fun focusSearch(focused: View?, direction: Int): View? {
        focused ?: return null
        return FocusFinder.getInstance().findNextFocus(this, focused, direction) ?: focused
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnGlobalFocusChangeListener(onFocus)
        viewTreeObserver.addOnGlobalLayoutListener(onLayout)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnGlobalFocusChangeListener(onFocus)
        viewTreeObserver.removeOnGlobalLayoutListener(onLayout)
        super.onDetachedFromWindow()
    }
}
