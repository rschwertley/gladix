package dev.brahmkshatriya.echo.ui.player.more.lyrics

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import com.google.android.material.color.MaterialColors
import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.databinding.ItemLoadingBinding
import dev.brahmkshatriya.echo.databinding.ItemLyricBinding
import dev.brahmkshatriya.echo.ui.common.UiViewModel
import dev.brahmkshatriya.echo.ui.feed.FeedLoadingAdapter
import dev.brahmkshatriya.echo.ui.player.PlayerColors.Companion.defaultPlayerColors
import dev.brahmkshatriya.echo.utils.ui.AnimationUtils.applyTranslationYAnimation
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimListAdapter
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimViewHolder

class LyricAdapter(
    val uiViewModel: UiViewModel, val listener: Listener,
) : ScrollAnimListAdapter<Lyrics.Item, LyricAdapter.ViewHolder>(DiffCallback) {
    fun interface Listener {
        fun onLyricSelected(adapter: LyricAdapter, lyric: Lyrics.Item)
    }

    object DiffCallback : DiffUtil.ItemCallback<Lyrics.Item>() {
        override fun areItemsTheSame(oldItem: Lyrics.Item, newItem: Lyrics.Item) =
            oldItem.text == newItem.text

        override fun areContentsTheSame(oldItem: Lyrics.Item, newItem: Lyrics.Item) =
            oldItem == newItem
    }

    inner class ViewHolder(val binding: ItemLyricBinding) : ScrollAnimViewHolder(binding.root) {
        init {
            binding.root.setOnClickListener {
                val lyrics = getItem(bindingAdapterPosition) ?: return@setOnClickListener
                listener.onLyricSelected(this@LyricAdapter, lyrics)
            }
            if (onTvKey != null) binding.root.run {
                // The row's edge, and so the focus ring, 12dp outside the text; the list has the rest (TvLyricsRemote).
                setPaddingRelative(12.dpToPx(context), paddingTop, 12.dpToPx(context), paddingBottom)
                setOnKeyListener { _, keyCode, event -> onTvKey?.invoke(keyCode, event) == true }
                setOnFocusChangeListener { _, _ -> updateCurrent() }
            }
        }
    }

    // [2026-12-26] TV only (TvLyricsRemote): every key on a line, and whether the lines are timed. Null on the phone.
    private var onTvKey: ((Int, KeyEvent) -> Boolean)? = null
    var tvTimed = false

    fun setUpForTv(onKey: (Int, KeyEvent) -> Boolean) {
        onTvKey = onKey
    }

    private fun ViewHolder.updateColors() {
        binding.root.run {
            // [2026-12-26] TV: the panel is the theme's background, not the cover's, so the text is the theme's too.
            if (onTvKey != null) {
                setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
                return
            }
            val colors = uiViewModel.playerColors.value ?: context.defaultPlayerColors()
            val alphaStrippedColor = colors.onBackground or -0x1000000
            setTextColor(alphaStrippedColor)
        }
    }

    private fun getItemOrNull(position: Int) = runCatching { getItem(position) }.getOrNull()

    private var currentPos = -1
    private fun ViewHolder.updateCurrent() {
        // [2026-12-26] TV: only the line being sung is bright, and the selected one. The phone keeps the sung lines bright too.
        if (onTvKey != null) {
            val bright = !tvTimed || itemView.isFocused || bindingAdapterPosition == currentPos
            itemView.alpha = if (bright) 1f else 0.4f
            return
        }
        val currentTime = getItemOrNull(currentPos)?.startTime ?: 0
        val time = getItemOrNull(bindingAdapterPosition)?.startTime ?: 0
        binding.root.alpha = if (currentTime >= time) 1f else 0.5f
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        val binding = ItemLyricBinding.inflate(inflater, parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val lyric = getItem(position) ?: return
        holder.binding.root.text = lyric.text.trim().trim('\n').ifEmpty { "♪" }
        holder.updateColors()
        holder.updateCurrent()
        if (onTvKey == null) holder.itemView.applyTranslationYAnimation(scrollY)
    }

    override fun onViewAttachedToWindow(holder: ViewHolder) {
        holder.updateColors()
        // A line that was off screen can come back without a bind.
        if (onTvKey != null) holder.updateCurrent()
    }

    fun updateColors() {
        onEachViewHolder { updateColors() }
    }

    fun updateCurrent(currentPos: Int) {
        this.currentPos = currentPos
        onEachViewHolder { updateCurrent() }
    }

    companion object {
        /**
         * [2026-12-26] The row being sung at [position], for the phone (LyricsFragment.updateLyrics) and TV (TvLyricsRemote.lineAt). [rows]
         * must be the rows as shown, with the "♪" that LyricsFragment adds on top when the first line starts after 2 seconds. The phone
         * counted in the song's own list, without that row, so its highlight and scrolling were one line behind in those songs. Only
         * lyrics sent with fillTimeGaps false get that row: for the rest LyricsViewModel.fillGaps has put a blank one at 0 in both lists.
         */
        fun rowAt(rows: List<Lyrics.Item>, position: Long) = rows.indexOfLast { it.startTime <= position }

        /** [2026-12-26] When [rowAt] next changes after [position], or null after the last row has started (LyricsFragment.followLines). */
        fun nextStart(rows: List<Lyrics.Item>, position: Long) =
            rows.minOfOrNull { if (it.startTime > position) it.startTime else Long.MAX_VALUE }?.takeIf { it != Long.MAX_VALUE }
    }

    class Loading(
        parent: ViewGroup,
        val binding: ItemLoadingBinding = ItemLoadingBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
    ) : FeedLoadingAdapter.ViewHolder(binding.root)
}