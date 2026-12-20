package dev.brahmkshatriya.echo.ui.feed.viewholders

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import dev.brahmkshatriya.echo.databinding.ItemShelfHeaderBinding
import dev.brahmkshatriya.echo.ui.feed.FeedClickListener
import dev.brahmkshatriya.echo.ui.feed.FeedType
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv

class HeaderViewHolder(
    parent: ViewGroup,
    listener: FeedClickListener,
    private val binding: ItemShelfHeaderBinding = ItemShelfHeaderBinding.inflate(
        LayoutInflater.from(parent.context), parent, false
    )
) : FeedViewHolder<FeedType.Header>(binding.root) {

    private var feed: FeedType.Header? = null

    init {
        binding.more.setOnClickListener {
            listener.openFeed(
                it,
                feed?.extensionId,
                feed?.id,
                feed?.title,
                feed?.subtitle,
                feed?.more
            )
        }
        binding.shuffle.setOnClickListener {
            listener.onPlayClicked(it, feed?.extensionId, feed?.context, feed?.tracks, true)
        }
    }

    override fun bind(feed: FeedType.Header) {
        this.feed = feed
        binding.title.text = feed.title
        binding.title.isVisible = feed.title.isNotEmpty()
        binding.subtitle.text = feed.subtitle
        binding.subtitle.isVisible = !feed.subtitle.isNullOrEmpty()
        binding.shuffle.isVisible = feed.tracks != null
        binding.more.isVisible = feed.more != null
        // [2026-12-20] The heading-layout step of the Dec 5 spacing (GridAdapter.VerticalSpacingItemDecoration leaves it here):
        // an empty heading takes no height. With every part hidden the decoration already gives it no gap, but the row
        // still stood 48dp tall from minHeight, plus the text block's 8dp margins. It is not set GONE: a GONE RecyclerView
        // row keeps its measured height. Phone only; TV keeps its heading as it was. Integer writes only, no new work.
        if (!isTv) {
            val empty = !binding.title.isVisible && !binding.subtitle.isVisible &&
                !binding.shuffle.isVisible && !binding.more.isVisible
            binding.root.minimumHeight = if (empty) 0 else minHeightPx
            binding.textBlock.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = if (empty) 0 else textMarginPx
                bottomMargin = if (empty) 0 else textMarginPx
            }
        }
    }

    private val isTv = binding.root.context.isTv()
    private val minHeightPx = 48.dpToPx(binding.root.context)
    private val textMarginPx = 8.dpToPx(binding.root.context)
}