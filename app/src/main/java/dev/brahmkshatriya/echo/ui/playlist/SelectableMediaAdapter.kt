package dev.brahmkshatriya.echo.ui.playlist

import android.graphics.Rect
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.databinding.ItemMediaSelectableBinding
import dev.brahmkshatriya.echo.databinding.ItemSelectableHeaderBinding
import dev.brahmkshatriya.echo.ui.common.GridAdapter
import dev.brahmkshatriya.echo.ui.feed.viewholders.shelf.ShelfViewHolder.Companion.bind
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimListAdapter
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimRecyclerAdapter
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimViewHolder
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import dev.brahmkshatriya.echo.utils.ui.UiUtils.resolveStyledDimension

class SelectableMediaAdapter(
    val listener: Listener
) : ScrollAnimListAdapter<Pair<EchoMediaItem, Boolean>, SelectableMediaAdapter.ViewHolder>(
    object : DiffUtil.ItemCallback<Pair<EchoMediaItem, Boolean>>() {
        override fun areItemsTheSame(
            oldItem: Pair<EchoMediaItem, Boolean>, newItem: Pair<EchoMediaItem, Boolean>
        ) = oldItem.first.id == newItem.first.id

        override fun areContentsTheSame(
            oldItem: Pair<EchoMediaItem, Boolean>, newItem: Pair<EchoMediaItem, Boolean>
        ) = oldItem == newItem
    }
), GridAdapter {

    fun interface Listener {
        fun onItemSelected(selected: Boolean, item: EchoMediaItem)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = ViewHolder(parent, listener)
    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        super.onBindViewHolder(holder, position)
        holder.bind(getItem(position))
    }

    class ViewHolder(
        parent: ViewGroup,
        val listener: Listener,
        val binding: ItemMediaSelectableBinding = ItemMediaSelectableBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
    ) : ScrollAnimViewHolder(binding.root) {

        private var item: EchoMediaItem? = null

        init {
            // [2026-12-26] TV: the card grows when focused (tv_card_grow), past the frame that is exactly its size.
            if (binding.root.context.isTv()) binding.root.clipChildren = false
            binding.media.root.setOnClickListener {
                val item = item ?: return@setOnClickListener
                listener.onItemSelected(!binding.selected.isVisible, item)
            }
            binding.media.coverContainer.cover.clipToOutline = true
            binding.media.coverContainer.isPlaying.isVisible = false
        }

        fun bind(item: Pair<EchoMediaItem, Boolean>) {
            val mediaItem = item.first
            this.item = mediaItem
            binding.media.bind(mediaItem)
            binding.selected.isVisible = item.second
        }
    }

    private var header: Header? = null
    fun withHeader(selectAll: (Boolean) -> Unit): GridAdapter.Concat {
        val header = Header(selectAll)
        this.header = header
        return GridAdapter.Concat(header, this)
    }

    override fun onCurrentListChanged(
        previousList: MutableList<Pair<EchoMediaItem, Boolean>>,
        currentList: MutableList<Pair<EchoMediaItem, Boolean>>
    ) {
        header?.submitList(
            currentList.count { it.second },
            currentList.all { it.second }
        )
    }

    override val adapter = this
    override fun getSpanSize(position: Int, width: Int, count: Int) = 1

    class Header(
        private val onSelectAll: (Boolean) -> Unit
    ) : ScrollAnimRecyclerAdapter<Header.ViewHolder>(), GridAdapter {
        class ViewHolder(val binding: ItemSelectableHeaderBinding) :
            ScrollAnimViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            val binding = ItemSelectableHeaderBinding.inflate(inflater, parent, false)
            binding.root.setOnClickListener {
                onSelectAll(!binding.selectAll.isChecked)
            }
            return ViewHolder(binding)
        }

        override fun getItemCount() = 1
        private var count = 0
        private var selected = false

        fun submitList(count: Int, selected: Boolean) {
            this.count = count
            this.selected = selected
            notifyItemChanged(0)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            super.onBindViewHolder(holder, position)
            holder.binding.selected.run {
                text = context.getString(R.string.selected_n, count)
            }
            holder.binding.selectAll.isChecked = selected
        }

        override val adapter = this
        override fun getSpanSize(position: Int, width: Int, count: Int) = count
    }

    companion object {
        /**
         * Phone only: moves each row's spare width between the columns, so the outer cards sit on the
         * list's padding (the same 24dp edge as the header rows) and every card exactly fills its cell.
         * Why there is spare width: GridAdapter.configureGridLayout ROUNDS THE COLUMN COUNT DOWN
         * (floor(width / (itemCoverSize + 8dp))), so each cell is wider than its card, and centring the card
         * left that slack on both outer edges - about 10dp each side on a 411dp phone, so the grid sat inset
         * from the rows above it and the right column stopped short of the Select all checkbox.
         * Call AFTER configureGridLayout: it sets the real span count in a post, and decoration insets are
         * cached per child and not re-asked on a span count change, so this posts an invalidation behind it.
         * Not on TV: its cells come from the screen height, not the card size, and were left as they are.
         */
        fun RecyclerView.spreadGridColumns() {
            if (context.isTv()) return
            // addItemDecoration does not dedupe (RecyclerView 1.4.0 just appends to mItemDecorations) and
            // insets from every decoration are summed, so a second call on the same view would double the gaps.
            if ((0 until itemDecorationCount).any { getItemDecorationAt(it) === SpreadColumnsDecoration }) return
            addItemDecoration(SpreadColumnsDecoration)
            doOnLayout { post { invalidateItemDecorations() } }
        }

        private object SpreadColumnsDecoration : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State
            ) {
                val n = (parent.layoutManager as? GridLayoutManager)?.spanCount ?: return
                val lp = view.layoutParams as? GridLayoutManager.LayoutParams ?: return
                if (n < 2 || lp.spanSize != 1 ||
                    lp.spanIndex == GridLayoutManager.LayoutParams.INVALID_SPAN_ID
                ) return
                val context = parent.context
                // The card's width as configureGridLayout counts it: the cover plus its 4dp padding each side.
                val card = context.resolveStyledDimension(R.attr.itemCoverSize) + 8.dpToPx(context)
                val cell = (parent.width - parent.paddingLeft - parent.paddingRight) / n
                if (cell <= card) return
                // Per-cell share that leaves each child exactly `card` wide: first column flush with the
                // start padding, last column flush with the end padding, equal gaps between.
                val g = (cell - card) * n / (n - 1)
                val start = lp.spanIndex * g / n
                val end = g - (lp.spanIndex + 1) * g / n
                if (parent.layoutDirection == View.LAYOUT_DIRECTION_RTL) outRect.set(end, 0, start, 0)
                else outRect.set(start, 0, end, 0)
            }
        }
    }
}