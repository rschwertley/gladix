package dev.brahmkshatriya.echo.ui.media.more

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.ListAdapter
import com.google.android.material.color.MaterialColors
import com.google.android.material.shape.ShapeAppearanceModel
import dev.brahmkshatriya.echo.databinding.ItemMoreButtonBinding
import dev.brahmkshatriya.echo.ui.common.GridAdapter
import dev.brahmkshatriya.echo.ui.common.TvGroupRowRing.Companion.setTvGroupRing
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimViewHolder

class MoreButtonAdapter
    : ListAdapter<MoreButton, MoreButtonAdapter.ViewHolder>(MoreButton.DiffCallback), GridAdapter {
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = ViewHolder(parent)
    override fun onBindViewHolder(holder: ViewHolder, position: Int) =
        holder.bind(getItem(position), groupOf(position - 1), groupOf(position), groupOf(position + 1))

    // A row's corners depend on its neighbours, and DiffUtil rebinds only rows whose own content changed: a row added next
    // to another (a placeholder resolving, Radio appearing) would leave that neighbour's corners stale. So every row is
    // rebound after each list change. The payload makes it a plain rebind with no change animation (DefaultItemAnimator
    // reuses the holder when payloads are non-empty). A menu has at most about 20 rows.
    override fun onCurrentListChanged(previousList: List<MoreButton>, currentList: List<MoreButton>) {
        notifyItemRangeChanged(0, currentList.size, REGROUP)
    }

    override val adapter = this
    override fun getSpanSize(position: Int, width: Int, count: Int) = count

    // [2026-12-20] SHADED GROUPS. [CORRECTED 2026-12-26] This said phone only; TV has them too, with a focus ring on each row's
    // own corners (TvGroupRowRing) and the row's text, icon and height as they were. By type, so the same rule serves song, album, artist,
    // playlist and folder menus: the player's rows (Audio FX, Sleep timer, Quality), then the play rows, then
    // like/follow/save, then the rest. Groups are runs of neighbouring rows of one type, so the order is never changed:
    // MediaMoreBottomSheet.getButtons keeps deciding it. "Save to playlist" joins like/follow/save only where it follows
    // them (songs); on album and playlist menus it sits lower, among the rest, as getButtons places it.
    private fun groupOf(position: Int): Int {
        if (position < 0 || position >= itemCount) return NONE
        val id = getItem(position).id
        return when (id) {
            "up_next", "lyrics", "info", "audio_fx", "sleep_timer", "quality_selection" -> PLAYER
            "play", "shuffle_play", "next", "queue", "radio" -> PLAY
            "like", "follow", "save_to_library" -> LIBRARY
            "save_to_playlist" ->
                if (position > 0 && groupOf(position - 1) == LIBRARY) LIBRARY else OTHER
            else -> OTHER
        }
    }

    class ViewHolder(
        parent: ViewGroup,
        val binding: ItemMoreButtonBinding = ItemMoreButtonBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
    ) : ScrollAnimViewHolder(binding.root) {
        private val context = binding.root.context
        private val isTv = context.isTv()
        private val outer = 20.dpToPx(context).toFloat()
        private val inner = 4.dpToPx(context).toFloat()
        // GridAdapter.VerticalSpacingItemDecoration puts 8dp above every row; inside a group -6dp of margin takes it to
        // 2dp, and the first row of a group keeps the full 8dp.
        private val inGroupMargin = (-6).dpToPx(context)

        init {
            binding.root.run {
                // The main Settings sheet's shade (SideBarButton's backgroundTint).
                backgroundTintList = ColorStateList.valueOf(
                    MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainerHigh)
                )
                // The groups' edges line up with the header's 16dp padding (the list itself is padded 4dp).
                updateLayoutParams<ViewGroup.MarginLayoutParams> {
                    marginStart = 12.dpToPx(context)
                    marginEnd = 12.dpToPx(context)
                }
            }
        }

        fun bind(item: MoreButton, before: Int, group: Int, after: Int) = with(binding.root) {
            text = item.title
            isEnabled = item.enabled
            setOnClickListener { item.onClick() }
            setIconResource(item.icon)
            val top = if (before == group) inner else outer
            val bottom = if (after == group) inner else outer
            shapeAppearanceModel = ShapeAppearanceModel.builder()
                .setTopLeftCornerSize(top).setTopRightCornerSize(top)
                .setBottomLeftCornerSize(bottom).setBottomRightCornerSize(bottom)
                .build()
            if (isTv) setTvGroupRing(top, bottom, wash = false)
            updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = if (before == group) inGroupMargin else 0
            }
        }
    }

    companion object {
        private val REGROUP = Any()
        private const val NONE = -1
        private const val PLAYER = 0
        private const val PLAY = 1
        private const val LIBRARY = 2
        private const val OTHER = 3
    }
}
