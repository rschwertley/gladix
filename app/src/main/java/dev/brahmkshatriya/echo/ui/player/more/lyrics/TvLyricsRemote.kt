package dev.brahmkshatriya.echo.ui.player.more.lyrics

import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.view.doOnNextLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx

/**
 * [2026-12-26] TV: THE REMOTE FOR THE LYRICS (LyricsFragment in the TV player's panel). Only the keys, the selected line and where the
 * list is scrolled to. Loading the lyrics, the rows, the messages and the jump to a line are LyricsFragment's, as on the phone.
 * - Following: the line being sung stays at one place, [LINE_TOP_DP] from the top. The list itself holds the focus and no line shows a ring.
 * - Browsing: Up or Down selects a line. The song plays on and the list stays with the selection, until OK jumps there, or Back or
 *   [IDLE_MS] without a key returns to following.
 * - Lyrics without times: Up and Down scroll, and there is nothing to browse.
 * - The source button is Right of the lyrics, or Up from the top of lyrics without times; Left or Down returns.
 */
class TvLyricsRemote(
    private val list: RecyclerView,
    private val adapter: LyricAdapter,
    private val source: View,
) {
    private val manager = list.layoutManager as LinearLayoutManager

    private var timed = false
    private var empty = false
    private var failed = false

    // False from a new song or source until its lines are in the adapter.
    private var ready = false
    private var playing = -1
    private var selected = -1
    private var browsing = false

    // The first state shown takes the focus into the panel.
    private var landed = false

    // The focus went to the source button because there was nothing else to select. New lyrics take it back.
    private var parked = false

    private val idle = Runnable { stopBrowsing() }

    init {
        list.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        list.setOnKeyListener { _, keyCode, event -> onKey(keyCode, event) }
        source.setOnKeyListener { _, keyCode, event -> onSourceKey(keyCode, event) }
        adapter.setUpForTv(::onKey)
    }

    // The loading and error rows come before the lines and are gone once there are any.
    private fun rowOf(line: Int) = (list.adapter?.itemCount ?: 0) - adapter.itemCount + line

    // A pause too short to read as one (LyricsViewModel.fillGaps makes a "♪" line of every pause) stays on the line before it, or the
    // bright line would jump to a note and on again between most lines. TV only: the phone's highlight in a pause stays as it was.
    private fun lineAt(position: Long): Int {
        val line = LyricAdapter.rowAt(adapter.currentList, position)
        val item = adapter.currentList.getOrNull(line) ?: return line
        return if (line > 0 && item.text.isBlank() && item.endTime - item.startTime < SHORT_PAUSE_MS) line - 1 else line
    }

    /** A new state is about to be shown. Ends browsing; the focus stays in the list if it was there. */
    fun show(timed: Boolean, empty: Boolean, failed: Boolean) {
        val mine = !landed || list.hasFocus() || (parked && source.isFocused)
        landed = true
        parked = false
        ready = false
        browsing = false
        playing = -1
        this.timed = timed
        this.empty = empty
        this.failed = failed
        adapter.tvTimed = timed
        list.removeCallbacks(idle)
        list.stopScroll()
        list.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        // The line being sung needs room below it, down to the last one. Everything else starts at the top.
        fun dp(value: Int) = value.dpToPx(list.context)
        list.setPaddingRelative(dp(12), dp(if (timed) LINE_TOP_DP else 32), dp(36), dp(if (timed) 320 else 64))
        if (mine) {
            if (empty) parked = source.requestFocus() else list.requestFocus()
        }
        if (failed) {
            list.doOnNextLayout {
                if (!this.failed) return@doOnNextLayout
                list.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                if (list.hasFocus()) focusErrorButton()
            }
            list.requestLayout()
        }
    }

    // [2026-12-27] View?, because an error row can be off screen or have neither button; the ?. is what keeps that from crashing.
    private fun focusErrorButton() =
        (list.findViewById<View?>(R.id.retry) ?: list.findViewById<View?>(R.id.login))?.requestFocus() == true

    /** The lines are in the adapter; the song is at [position]. */
    fun shown(position: Long) {
        ready = true
        if (!timed) {
            manager.scrollToPositionWithOffset(0, 0)
            return
        }
        playing = lineAt(position)
        adapter.updateCurrent(playing)
        if (!browsing) place(playing, 0)
    }

    fun progress(position: Long) {
        if (!ready || !timed) return
        val line = lineAt(position)
        if (line == playing) return
        playing = line
        adapter.updateCurrent(line)
        if (!browsing) place(line, FOLLOW_MS)
    }

    // To the one place every line is shown at: the top of the padded area. [duration] 0, or a line that is not laid out: at once.
    private fun place(line: Int, duration: Int) {
        val position = rowOf(line.coerceAtLeast(0))
        val row = list.findViewHolderForAdapterPosition(position)?.itemView
        list.stopScroll()
        if (row == null || duration == 0) manager.scrollToPositionWithOffset(position, 0)
        else list.smoothScrollBy(0, row.top - list.paddingTop, null, duration)
    }

    private fun onKey(keyCode: Int, event: KeyEvent): Boolean {
        val pressed = event.action == KeyEvent.ACTION_DOWN
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (pressed) {
                val by = if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1
                when {
                    !ready || adapter.itemCount == 0 -> if (by < 0) source.requestFocus()
                    timed -> browse(by)
                    list.canScrollVertically(by) -> list.smoothScrollBy(0, by * list.height * 2 / 5)
                    by < 0 && event.repeatCount == 0 -> source.requestFocus()
                }
            }

            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> if (pressed) {
                if (keyCode == endKey()) {
                    stopBrowsing()
                    source.requestFocus()
                } else if (browsing) keepBrowsing()
            }

            else -> return false
        }
        return true
    }

    private fun endKey() = if (list.layoutDirection == View.LAYOUT_DIRECTION_RTL) KeyEvent.KEYCODE_DPAD_LEFT
    else KeyEvent.KEYCODE_DPAD_RIGHT

    private fun onSourceKey(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) return false
        // With no lyrics there is nothing to go back to.
        val back = keyCode != KeyEvent.KEYCODE_DPAD_UP && keyCode != endKey()
        if (event.action == KeyEvent.ACTION_DOWN && back && !empty && !(failed && focusErrorButton())) list.requestFocus()
        return true
    }

    private fun browse(by: Int) {
        val from = if (browsing) selected else playing
        selected = (from + by).coerceIn(0, adapter.itemCount - 1)
        browsing = true
        list.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        keepBrowsing()
        select(selected, 20)
    }

    private fun keepBrowsing() {
        list.removeCallbacks(idle)
        list.postDelayed(idle, IDLE_MS)
    }

    private fun select(line: Int, tries: Int) {
        if (!browsing || line != selected) return
        val row = list.findViewHolderForAdapterPosition(rowOf(line))?.itemView
        row?.requestFocus()
        place(line, BROWSE_MS)
        if (row == null && tries > 0) list.postDelayed({ select(line, tries - 1) }, 16)
    }

    /** Back to following the song. False when nothing was being browsed. */
    fun stopBrowsing(): Boolean {
        list.removeCallbacks(idle)
        if (!browsing) return false
        browsing = false
        val mine = list.hasFocus()
        list.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        if (mine) list.requestFocus()
        place(playing, FOLLOW_MS)
        return true
    }

    fun release() {
        list.removeCallbacks(idle)
        source.setOnKeyListener(null)
        source.setOnClickListener(null)
    }

    private companion object {
        const val LINE_TOP_DP = 120
        const val IDLE_MS = 5_000L
        const val SHORT_PAUSE_MS = 2_000L

        // [2026-12-26] Was 500. As the phone's (LyricsFragment.CenterSmoothScroller): the line is lit at once and the scroll catches up.
        const val FOLLOW_MS = 300
        const val BROWSE_MS = 200
    }
}
