package dev.brahmkshatriya.echo.ui.feed

import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.view.doOnNextLayout
import androidx.recyclerview.widget.RecyclerView
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv

/**
 * [2026-12-25] TV: KEEPS D-PAD FOCUS WHILE A RETRY RELOADS A FEED (FeedAdapter.withLoading). The pressed Retry button leaves with
 * its row, and Android then gives focus to whatever it finds first in the window (ViewGroup.removeViewInternal), typically the nav
 * rail. RecyclerView's own recovery needs focus to still be inside the list (1.4.0, RecyclerView.java:4545), so it cannot help.
 * So the LIST ITSELF holds focus from the press until the reload settles, with its rows blocked so nothing else takes it; then
 * focus goes where [settle]'s caller says. A D-pad key meanwhile ends the hold on the first row that can take focus.
 * Never pulls focus back: if it has left the list by then, the hold just ends. Phone: does nothing.
 * [2026-12-25] PUTS BACK WHAT THE LIST HAD: descendantFocusability, and any focus-change listener, which is also still called
 * during the hold. ⚠️ NOT A KEY LISTENER: View has no public getter for one, so it would be overwritten and then lost. No list
 * passed to withLoading sets one (checked: the seven callers, their layouts, TvAwareRecyclerView, RecyclerView 1.4.0; only
 * RulerAdapter's own lists do). If you add one to such a list, have this class call it.
 * CAN'T STAY BLOCKED: the list is focused for as long as it is held, and losing focus ends the hold. Removing or hiding the page
 * takes focus away (ViewGroup.removeViewInternal and View.setFlags, API 34). A reload that never settles ends on a D-pad key.
 */
class TvRetryFocus {
    private var held: RecyclerView? = null
    private var focusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
    private var focusListener: View.OnFocusChangeListener? = null

    fun hold(list: RecyclerView?) {
        if (list == null || held != null || !list.context.isTv() || !list.hasFocus()) return
        held = list
        focusability = list.descendantFocusability
        focusListener = list.onFocusChangeListener
        list.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        list.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN || keyCode !in DPAD) return@setOnKeyListener false
            release(list)
            list.requestFocus()
            // Nothing in the list can take focus: let the key move out of it.
            !list.isFocused
        }
        // Focus moved on some other way (the page was hidden, the player opened): never leave the rows blocked.
        val previous = focusListener
        list.setOnFocusChangeListener { view, hasFocus ->
            if (!hasFocus) release(list)
            previous?.onFocusChange(view, hasFocus)
        }
        // Last, so focus moving on at once already ends the hold.
        if (!list.requestFocus()) release(list)
    }

    // [find] runs after the next layout, when the new rows are in place. Null = not there yet, keep holding.
    fun settle(find: (RecyclerView) -> View?) {
        val list = held ?: return
        list.doOnNextLayout {
            if (held !== list) return@doOnNextLayout
            val target = find(list) ?: return@doOnNextLayout
            release(list)
            if (!target.requestFocus()) list.requestFocus()
        }
        list.requestLayout()
    }

    // Once per hold: a second call must not put back old values.
    private fun release(list: RecyclerView) {
        if (held !== list) return
        held = null
        list.setOnKeyListener(null)
        list.onFocusChangeListener = focusListener
        focusListener = null
        list.descendantFocusability = focusability
    }

    private companion object {
        val DPAD = KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER
    }
}
