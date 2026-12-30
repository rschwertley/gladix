package dev.brahmkshatriya.echo.utils.ui

import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.EditText
import androidx.appcompat.widget.Toolbar
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv

/**
 * [2026-12-28] TV: WHAT IS SELECTED WHEN A BOTTOM SHEET OPENS. Android selects the first view that can take focus, which in every sheet with
 * a title bar is its close X, so OK closed what had just been opened. Each sheet names its own first item with [openTvSheetOn].
 * Not used by the sleep timer (SleepTimerBottomSheet has its own, the ruler) and the long-press menus (no X). Phone: does nothing.
 */
object TvSheetFocus {

    /**
     * Selects [first] as soon as it is there, which can be after a load (accounts, playlists). Until then the X keeps the selection. Moving
     * off the X in the meantime ends it, so the selection is never taken from the user. [close]: the X, when it is not a Toolbar's.
     * Before a frame is drawn, so the X is not seen selected first.
     */
    fun Fragment.openTvSheetOn(close: View? = null, first: () -> View?) {
        val root = requireView()
        if (!root.context.isTv()) return
        root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                // [first] reads the binding, which is gone with the view.
                if (view != null) {
                    val focus = root.findFocus()
                    val moved = focus != null && focus !== close && focus.parent !is Toolbar && !focus.isScroller()
                    if (!moved && first()?.takeIf { it.isShown }?.requestFocus() != true) return true
                }
                root.viewTreeObserver.removeOnPreDrawListener(this)
                return true
            }
        })
    }

    /** The first view in [this], itself included, that the remote can select. */
    fun View.firstFocusable(): View? = getFocusables(View.FOCUS_DOWN).firstOrNull { !it.isScroller() }

    private fun View.isScroller() = this is NestedScrollView || this is RecyclerView

    /**
     * TV: a sheet that opens on a text field keeps the keyboard closed until OK. A window that opens on one and resizes for the keyboard, as
     * the sheets do (Material's windowSoftInputMode, adjustResize), otherwise gets it at once. The decor is made first: it is what takes
     * that adjustResize from the theme, and it leaves a mode that is already set alone.
     */
    fun DialogFragment.keepTvKeyboardClosed() {
        if (!requireContext().isTv()) return
        val window = dialog?.window ?: return
        window.decorView
        val mode = window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE.inv()
        window.setSoftInputMode(mode or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
    }

    /**
     * TV: Up and Down leave a one-line text field at the first press. Android spends one on the cursor first, moving it to the start or the
     * end of the text (Selection.moveUp and moveDown, API 34). With the keyboard open these keys are the keyboard's.
     */
    fun EditText.leaveWithUpAndDown() {
        if (!context.isTv()) return
        setOnKeyListener { field, keyCode, event ->
            val direction = when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
                KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
                else -> return@setOnKeyListener false
            }
            event.action == KeyEvent.ACTION_DOWN && field.focusSearch(direction)?.requestFocus(direction) == true
        }
    }
}
