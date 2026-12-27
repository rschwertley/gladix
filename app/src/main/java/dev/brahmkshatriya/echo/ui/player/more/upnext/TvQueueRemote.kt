package dev.brahmkshatriya.echo.ui.player.more.upnext

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import kotlin.math.abs

/**
 * [2026-12-26] TV: THE REMOTE FOR THE UP NEXT LIST (QueueFragment in the TV player's panel). Only which row is selected, the keys, and
 * the row being moved. The list, the rows and what play, move and remove do are QueueFragment's, the same as on the phone.
 * - Up and Down go from song to song. Right goes to the row's Move, then Remove; Left goes back.
 * - [following]: the list goes to the playing song, on opening and when the song changes, until the first key that moves. From then on
 *   every update of the list keeps the selected song selected, by id, or the row in its place when that song is gone.
 * - Moving: only the list here changes, and [drop] tells the player once, on OK. So Back has nothing to undo in the player, and a song
 *   that ends meanwhile cannot make the player move a different one.
 */
class TvQueueRemote(
    private val list: RecyclerView,
    private val adapter: QueueAdapter,
    private val reorder: (from: Int, to: Int, shown: () -> Unit) -> Boolean,
    private val drop: (start: Int, at: Int) -> Unit,
    private val refresh: () -> Unit,
    private val onMoving: (Boolean) -> Unit,
) {

    enum class Spot { ROW, MOVE, REMOVE }

    private class Place(val id: String?, val position: Int, val spot: Spot)

    private val manager = list.layoutManager as LinearLayoutManager

    private var following = true
    private var followed: String? = null
    private var place = Place(null, 0, Spot.ROW)

    // The selection is on its way to [place]: the row is not laid out yet, or cannot take the focus yet.
    private var pending = false

    private var start = -1
    private var at = -1

    // A step is being shown. AsyncListDiffer works in the background, so a held key would otherwise move from the old place.
    private var stepping = false

    val isMoving get() = at >= 0
    var movingId: String? = null
        private set

    private fun idAt(position: Int) = adapter.currentList.getOrNull(position)?.second?.mediaId

    private fun holderAt(position: Int) =
        list.findViewHolderForAdapterPosition(position) as? QueueAdapter.ViewHolder

    // The playing song has no Move (it stays first, QueueFragment.moveRow), so its row stands in for it.
    private fun QueueAdapter.ViewHolder.viewAt(spot: Spot): View = when (spot) {
        Spot.ROW -> itemView
        Spot.MOVE -> binding.playlistItemDrag.takeIf { it.isVisible } ?: itemView
        Spot.REMOVE -> binding.playlistItemClose
    }

    private fun goTo(position: Int, spot: Spot = Spot.ROW) {
        place = Place(idAt(position), position, spot)
        reach(place, 20)
    }

    private fun reach(wanted: Place, tries: Int) {
        val holder = holderAt(wanted.position)
        pending = holder?.viewAt(wanted.spot)?.requestFocus() != true
        if (!pending || tries == 0) return
        if (holder == null) list.scrollToPosition(wanted.position)
        list.postDelayed({ if (place === wanted) reach(wanted, tries - 1) }, 16)
    }

    // After the layout that a list update asks for, unless a key has moved the selection meanwhile.
    private fun goToAfterLayout(position: Int, spot: Spot) {
        val before = place
        list.post { if (place === before) goTo(position, spot) }
    }

    /** The list has been updated; [current] is the playing song's row, or -1. */
    fun listChanged(current: Int) {
        // An update that was already on its way when the song was picked up: its place may be another one now, so put it back.
        if (isMoving) {
            cancelMove()
            return
        }
        if (adapter.itemCount == 0) {
            list.requestFocus()
            return
        }
        val song = idAt(current)
        if (following && song != null && (song != followed || list.focusedChild == null)) {
            followed = song
            manager.scrollToPositionWithOffset(current, 0)
            goToAfterLayout(current, Spot.ROW)
            return
        }
        val same = adapter.currentList.map { it.second.mediaId }.nearest(place.id, place.position)
        goToAfterLayout(if (same >= 0) same else place.position.coerceIn(0, adapter.itemCount - 1), place.spot)
    }

    /** Called before the song at [position] is removed: select the next one, or the one above if it is the last. */
    fun beforeRemove(position: Int) {
        val next = if (position + 1 < adapter.itemCount) position + 1 else position - 1
        if (next < 0) return
        following = false
        goTo(next)
    }

    fun onKey(position: Int, spot: Spot, keyCode: Int, event: KeyEvent): Boolean {
        val pressed = event.action == KeyEvent.ACTION_DOWN
        val rtl = list.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val end = if (rtl) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        if (isMoving) when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> if (pressed) step(-1)
            KeyEvent.KEYCODE_DPAD_DOWN -> if (pressed) step(1)
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> Unit
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE ->
                if (!pressed && !event.isCanceled) putDown()

            else -> return false
        } else when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> if (pressed) goBy(position, -1)
            KeyEvent.KEYCODE_DPAD_DOWN -> if (pressed) goBy(position, 1)
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> if (pressed && !pending) {
                val canMove = holderAt(position)?.binding?.playlistItemDrag?.isVisible == true
                val spots = Spot.entries.filter { it != Spot.MOVE || canMove }
                spots.getOrNull(spots.indexOf(spot) + if (keyCode == end) 1 else -1)?.let {
                    following = false
                    goTo(position, it)
                }
            }

            else -> return false
        }
        return true
    }

    private fun goBy(position: Int, by: Int) {
        val to = (if (pending) place.position else position) + by
        if (to !in 0 until adapter.itemCount) return
        following = false
        goTo(to)
    }

    fun pickUp(position: Int) {
        if (isMoving) return
        movingId = idAt(position) ?: return
        following = false
        start = position
        at = position
        lift(true)
        onMoving(true)
        goTo(position)
    }

    private fun step(by: Int) {
        if (stepping || pending) return
        val to = at + by
        stepping = reorder(at, to) { if (isMoving) stepShown(to) }
    }

    private fun stepShown(to: Int) {
        at = to
        manager.scrollToPosition(to)
        list.post {
            stepping = false
            if (at == to) goTo(to)
        }
    }

    private fun putDown() {
        if (!isMoving) return
        if (stepping) {
            list.postDelayed(::putDown, 16)
            return
        }
        val from = start
        val to = at
        end()
        drop(from, to)
    }

    /** Puts the song being moved back where it was. False when none is. */
    fun cancelMove(): Boolean {
        if (!isMoving) return false
        place = Place(movingId, start, Spot.ROW)
        end()
        refresh()
        return true
    }

    private fun end() {
        lift(false)
        start = -1
        at = -1
        movingId = null
        // A step that a newer list overtakes never reports back (AsyncListDiffer.submitList drops it).
        stepping = false
        onMoving(false)
    }

    private fun lift(up: Boolean) {
        holderAt(at)?.itemView?.run {
            scaleX = if (up) LIFTED else 1f
            scaleY = scaleX
            translationZ = if (up) 8.dpToPx(context).toFloat() else 0f
        }
    }

    fun save(state: Bundle) {
        state.putBoolean("following", following)
        state.putString("id", if (isMoving) movingId else place.id)
        state.putInt("position", if (isMoving) start else place.position)
    }

    /** The player's colour setting recreates the activity on a song change: keep the place. */
    fun restore(state: Bundle) {
        following = state.getBoolean("following", true)
        place = Place(state.getString("id"), state.getInt("position"), Spot.ROW)
    }

    companion object {
        private const val LIFTED = 1.03f

        /** The place of [id] closest to [position], or -1. A song can be in the queue twice. */
        fun List<String>.nearest(id: String?, position: Int) =
            indices.filter { this[it] == id }.minByOrNull { abs(it - position) } ?: -1
    }
}
