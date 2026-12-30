package dev.brahmkshatriya.echo.ui.feed.viewholders

import android.annotation.SuppressLint
import android.content.Context
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePaddingRelative
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.databinding.ItemShelfCategoryBinding
import dev.brahmkshatriya.echo.databinding.ItemShelfListsBinding
import dev.brahmkshatriya.echo.databinding.ItemShelfListsMediaBinding
import dev.brahmkshatriya.echo.databinding.ItemShelfMediaBinding
import dev.brahmkshatriya.echo.playback.PlayerState
import dev.brahmkshatriya.echo.ui.feed.FeedClickListener
import dev.brahmkshatriya.echo.ui.feed.FeedType
import dev.brahmkshatriya.echo.ui.feed.SongColumns
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.subtitle
import dev.brahmkshatriya.echo.ui.feed.viewholders.shelf.ShelfType
import dev.brahmkshatriya.echo.ui.feed.viewholders.shelf.ShelfViewHolder
import dev.brahmkshatriya.echo.utils.image.FinishedCover.Companion.withLateCover
import dev.brahmkshatriya.echo.utils.ui.AnimationUtils.applyTranslationAndScaleAnimation
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import dev.brahmkshatriya.echo.utils.ui.UiUtils.resolveStyledDimension

class HorizontalListViewHolder(
    parent: ViewGroup,
    listener: FeedClickListener,
    pool: RecyclerView.RecycledViewPool,
    private val binding: ItemShelfListsBinding = ItemShelfListsBinding.inflate(
        LayoutInflater.from(parent.context), parent, false
    )
) : FeedViewHolder<FeedType.HorizontalList>(binding.root) {
    val adapter = Adapter(listener)

    // [2026-12-26] Phone: the number of song columns in the row bound now, or 0 for any other row (and always on TV, whose column width
    // is a dimen). The width is set where the row measures a child, not at bind, so it follows the row's real width when the
    // insets or the window change, and a column reused from another row (the shared pool) takes this row's width.
    private var columns = 0
    val layoutManager: LinearLayoutManager =
        object : LinearLayoutManager(parent.context, RecyclerView.HORIZONTAL, false) {
            override fun measureChildWithMargins(child: View, widthUsed: Int, heightUsed: Int) {
                if (columns > 0) child.layoutParams.width = columnWidthPx(child.context, width, columns)
                super.measureChildWithMargins(child, widthUsed, heightUsed)
            }
        }

    // Scratch copy of the media card layout, inflated once and never attached to a parent.
    // Used only to measure label text height when sizing the radio row (see contentRowHeightPx).
    // Inflating per measure would reintroduce per-bind work on these carousels — keep it cached.
    private val measureBinding = ItemShelfListsMediaBinding.inflate(
        LayoutInflater.from(parent.context)
    )

    // [2026-12-20] Minimum heights, phone only. The three-track pages and the category chips sat in a fixed-height row
    // (shelf_three_tracks_row_height, shelf_category_row_height), so a large font clipped their text. The dimen is now
    // the minimum: the row takes the measured height when that is taller, and the dimen otherwise, so the default-font
    // look is unchanged (a chip WITH a subtitle is the exception: it was ~5dp taller than 48dp and clipped, and now shows
    // whole). Each measure is one scratch view, inflated once per holder and cached per case, so binding a row does no
    // new per-item work. TV keeps the fixed dimens: its layouts are different and were tuned at those values.
    // [CORRECTED 2026-12-26] TV has the dimens as minimums now, so a large font grows these rows there too. The default font fits both.
    private val isTv = parent.context.isTv()
    private val trackMeasureBinding by lazy {
        ItemShelfMediaBinding.inflate(LayoutInflater.from(parent.context)).apply {
            // As ShelfViewHolder.ThreeTracks' init: one line each in this carousel.
            title.maxLines = 1
            subtitle.maxLines = 1
            title.text = "Ag"
            subtitle.text = "Ag"
            // [2026-12-28] The cover's real size, as MediaViewHolder.applyCover sets it. The layout leaves its height to the picture, and
            // this copy has none, so it measured 0: the song came out 48dp tall (its menu button) instead of 72dp, a column of three
            // 160dp instead of 232dp, and the third song lay wholly below the edge (1217 and 1218; the 240dp dimen hid it before).
            val cover = root.resources.getDimensionPixelSize(R.dimen.row_cover_size)
            coverContainer.cover.updateLayoutParams {
                width = cover
                height = cover
            }
        }
    }
    private val categoryMeasureBinding by lazy {
        ItemShelfCategoryBinding.inflate(LayoutInflater.from(parent.context)).apply {
            title.text = "Ag"
            subtitle.text = "Ag"
            // CategoryViewHolder.bind's larger vertical padding, the worst case.
            val pad = 6.dpToPx(root.context)
            innerLayout?.run { setPadding(paddingLeft, pad, paddingRight, pad) }
        }
    }
    // [CORRECTED 2026-12-26] For the song columns the dimen is TV's only now: on phone their height is measured (threeTracksHeightPx).
    private var trackRowPx = -1
    private val categoryMinPx = intArrayOf(-1, -1)

    // [2026-12-26] Phone: as tall as the songs in a column plus the 8dp between them (ShelfViewHolder.ThreeTracks), so a row of one or
    // two songs leaves no blank below it. It was at least the 240dp dimen, 24dp more than its three 72dp rows, which touched.
    // Title and subtitle are one line each here, so the height does not depend on the width measured at (the old 240dp page's).
    private fun threeTracksHeightPx(songs: Int, fixedPx: Int): Int {
        val context = binding.root.context
        if (trackRowPx < 0) trackRowPx = trackMeasureBinding.root.naturalHeightPx(268.dpToPx(context))
        val perPage = binding.root.resources.getInteger(R.integer.shelf_tracks_per_page)
        // [2026-12-26] TV: the dimen, or a full column when a large font makes its songs taller than that.
        if (isTv) return maxOf(fixedPx, trackRowPx * perPage)
        return SongColumns.heightPx(songs, perPage, trackRowPx, SONG_GAP_DP.dpToPx(context))
    }

    private fun categoryHeightPx(shelf: Shelf.Lists.Categories, fixedPx: Int): Int {
        val withSubtitle = shelf.list.any { !it.subtitle.isNullOrEmpty() }
        val slot = if (withSubtitle) 1 else 0
        if (categoryMinPx[slot] < 0) categoryMinPx[slot] = categoryMeasureBinding.run {
            subtitle.visibility = if (withSubtitle) View.VISIBLE else View.GONE
            root.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            // [2026-12-26] The TV box has a 4dp margin above and below, which a scratch view with no parent does not measure.
            root.measuredHeight + if (isTv) 8.dpToPx(root.context) else 0
        }
        return maxOf(fixedPx, categoryMinPx[slot])
    }

    init {
        binding.root.setRecycledViewPool(pool)
        binding.root.layoutManager = layoutManager
        // [2026-12-27] Phone: a scroll that starts on this row must still close the page's header. On touch-down the page's list
        // asks the CoordinatorLayout for a vertical nested scroll, and then this row asks for a horizontal one. AppBarLayout's
        // behavior refuses that, and CoordinatorLayout.onStartNestedScroll (1.1.0) keeps only the LAST answer per touch type, so
        // the header was left out of the whole drag. The list reached its end with the header open, and its last 64dp, with the
        // space kept for the mini player, stayed below the screen (HeaderScrollingViewBehavior). A flick there did not help: with
        // the end stretched, RecyclerView.fling (1.4.0) absorbs it. This row needs no nested scrolling of its own.
        // On the player's Info tab this also lets a drag that starts on a row move the sheet, as one beside it does.
        if (!isTv) binding.root.isNestedScrollingEnabled = false
    }

    private fun resolvedItemCoverSizePx(): Int {
        val typedValue = TypedValue()
        binding.root.context.theme.resolveAttribute(R.attr.itemCoverSize, typedValue, true)
        return TypedValue.complexToDimensionPixelSize(
            typedValue.data, binding.root.context.resources.displayMetrics
        )
    }

    // Natural height of a view at a fixed width with height unconstrained. Respects the XML's
    // maxLines/padding/textSize at the current density and font scale — so a label that wraps
    // to two lines on a dense or large-font device reports its real height here.
    private fun View.naturalHeightPx(widthPx: Int): Int {
        measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        return measuredHeight
    }

    // Vertical chrome around the cover, READ FROM THE ACTUAL inflated card (measureBinding) so it tracks
    // whichever layout variant is in use instead of assuming phone's: the card root's vertical padding plus
    // the cover container's net vertical chrome (its vertical padding + its SIGNED topMargin, which
    // item_shelf_media_cover_big pulls up by -4dp, so this subtracts).
    //
    // Shared by BOTH measured branches. Density-scaled and font-scale-independent (it holds no text), so a
    // padding change in either layout variant flows through here automatically and cannot reintroduce the
    // under-budgeting that once clipped TV titles off the bottom of a fixed row height.
    private fun measuredCoverChromePx(): Int {
        val coverRoot = measureBinding.coverContainer.root
        val coverTopMargin =
            (coverRoot.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
        return measureBinding.root.paddingTop + measureBinding.root.paddingBottom +
            coverRoot.paddingTop + coverRoot.paddingBottom + coverTopMargin
    }

    // Generic row height = deterministic cover/card geometry (baseHeightPx) + the tallest measured
    // label block across the shelf's items. Only the labels are measured (they bind synchronously);
    // the cover is async-loaded and would under-measure, so its height stays analytic in baseHeightPx.
    private fun <T> contentRowHeightPx(
        items: List<T>,
        baseHeightPx: Int,
        textWidthPx: Int,
        bindLabels: (T) -> List<TextView>,
    ): Int = baseHeightPx + (items.maxOfOrNull { item ->
        bindLabels(item).sumOf { it.naturalHeightPx(textWidthPx) }
    } ?: 0)

    private fun fixedRowHeightPx(shelf: Shelf.Lists<*>): Int = binding.root.context.run {
        when {
            shelf is Shelf.Lists.Items && shelf.list.all { it is Radio } -> {
                val coverSize = resolvedItemCoverSizePx()
                // Radio cards carry a title and no subtitle; chrome via measuredCoverChromePx().
                contentRowHeightPx(
                    items = shelf.list,
                    baseHeightPx = coverSize + measuredCoverChromePx(),
                    textWidthPx = coverSize,
                ) { media ->
                    measureBinding.title.text = media.title
                    listOf(measureBinding.title)
                }
            }
            // STANDARD MEDIA CAROUSEL — MEASURED, NOT RESERVED. Was
            // `coverSize + R.dimen.shelf_media_text_block_height` (80dp phone / 100dp TV), a worst-case
            // reservation for two-line title + two-line subtitle. That dimen now has no consumers and is
            // deleted. The reservation was not merely generous, it was VARIABLE: how much of it a row
            // actually consumed depended on that row's longest label and on whether its items had subtitles
            // at all, so two carousels on one screen ended with different amounts of dead space and no
            // constant could equalise them. Measuring sizes each row to its own tallest card, which is what
            // the radio branch above has always done — same mechanism, same cached measureBinding, no new
            // machinery.
            //
            // ⚠️ THE SUBTITLE IS INCLUDED ONLY WHEN NON-BLANK, mirroring ShelfViewHolder's
            // `ItemShelfListsMediaBinding.bind` (`subtitle.isVisible = !sub.isNullOrBlank()`). Measuring it
            // unconditionally would budget a full line for shelves whose items carry no subtitle — artist
            // shelves especially — reinstating exactly the slack this replaces. The three fields read here
            // (title, subtitle text, subtitle visibility) are the whole of the coupling to that binder; if
            // it ever grows a fourth that affects HEIGHT, mirror it here.
            //
            // Font scale is handled by construction: measured heights are real pixels at the current scale,
            // where the dp reservation could be overflowed by a large font setting and clip.
            shelf is Shelf.Lists.Items -> {
                val coverSize = resolvedItemCoverSizePx()
                contentRowHeightPx(
                    items = shelf.list,
                    baseHeightPx = coverSize + measuredCoverChromePx(),
                    textWidthPx = coverSize,
                ) { media ->
                    measureBinding.title.text = media.title
                    val sub = media.subtitle(binding.root.context)
                    measureBinding.subtitle.text = sub
                    if (sub.isNullOrBlank()) listOf(measureBinding.title)
                    else listOf(measureBinding.title, measureBinding.subtitle)
                }
            }
            shelf is Shelf.Lists.Categories ->
                categoryHeightPx(shelf, resources.getDimensionPixelSize(R.dimen.shelf_category_row_height))
            else ->
                threeTracksHeightPx(shelf.list.size, resources.getDimensionPixelSize(R.dimen.shelf_three_tracks_row_height))
        }
    }

    override fun bind(feed: FeedType.HorizontalList) {
        val endPadding = if (feed.shelf is Shelf.Lists.Tracks) 8 else 20
        binding.root.updatePaddingRelative(end = endPadding.dpToPx(binding.root.context))
        binding.root.updateLayoutParams { height = fixedRowHeightPx(feed.shelf) }
        columns = if (isTv) 0 else (feed.shelf as? Shelf.Lists.Tracks)?.let { columnsOf(binding.root.context, it) } ?: 0
        adapter.resetScroll()
        binding.root.adapter = adapter
        adapter.setItems(feed.shelf.toShelfType(feed.extensionId, feed.context, feed.tabId))
    }

    override fun onCurrentChanged(current: PlayerState.Current?) {
        adapter.onCurrentChanged(current)
    }

    fun Shelf.Lists<*>.toShelfType(
        extensionId: String, context: EchoMediaItem?, tabId: String?
    ) = when (this) {
        is Shelf.Lists.Items -> list.map { ShelfType.Media(extensionId, context, tabId, it, id, title) }
        is Shelf.Lists.Categories -> list.map {
            ShelfType.Category(extensionId, context, tabId, it)
        }

        // [2026-12-21] Three songs per page on phone, two on TV. The page stays a ThreeTracks with its last slots null, as the
        // last page always could be. ShelfViewHolder.ThreeTracks reads the same integer to number its songs.
        is Shelf.Lists.Tracks -> SongColumns.split(
            list, binding.root.resources.getInteger(R.integer.shelf_tracks_per_page)
        ).mapIndexed { index, it ->
            ShelfType.ThreeTracks(
                extensionId, context, tabId, index,
                Triple(
                    it[0],
                    it.getOrNull(1),
                    it.getOrNull(2)
                ),
                id, title,
            )
        }
    }

    /**
     * [2026-12-26] SIZES OF A SIDEWAYS ROW, shared by the row and its heading's arrow (HeaderViewHolder), so both agree on what fits.
     * Song columns, phone and tablet: the row's width less [PEEK_EDGE_DP], which leaves about 32dp of the next column's covers in view
     * (the row starts 20dp in and a cover sits 4dp into its column), and at most [MAX_COLUMN_DP], so landscape and tablets show two
     * or more. A row with one column has nothing to hint at: it takes the width of a full list row, its menu button ending where
     * a list row's does, with the same maximum. The last column, scrolled to the end, lines up there too (the 8dp end padding).
     */
    companion object {
        const val SONG_GAP_DP = 8
        private const val PEEK_EDGE_DP = 56
        private const val FULL_EDGE_DP = 28
        private const val MAX_COLUMN_DP = 400

        private fun columnsOf(context: Context, shelf: Shelf.Lists.Tracks) =
            SongColumns.count(shelf.list.size, context.resources.getInteger(R.integer.shelf_tracks_per_page))

        // Phone and tablet only; TV's column is the dimen as it is.
        private fun columnWidthPx(context: Context, rowWidthPx: Int, columns: Int): Int {
            val min = context.resources.getDimensionPixelSize(R.dimen.shelf_tracks_page_width)
            val edge = if (columns > 1) PEEK_EDGE_DP else FULL_EDGE_DP
            return (rowWidthPx - edge.dpToPx(context)).coerceIn(min, MAX_COLUMN_DP.dpToPx(context))
        }

        /** Whether [shelf] is wider than the screen, so it scrolls. The receiver is the page's list, not the row's. */
        fun ViewGroup.rowOverflows(shelf: Shelf.Lists<*>, isTv: Boolean): Boolean {
            // item_shelf_lists reaches 20dp past the list's own padding on each side, and starts its items 20dp in.
            val listWidth = if (width > 0) width else resources.displayMetrics.widthPixels
            val rowWidth = listWidth - paddingLeft - paddingRight + 40.dpToPx(context)
            val itemsWidth = when (shelf) {
                is Shelf.Lists.Tracks -> {
                    val columns = columnsOf(context, shelf)
                    columns.toLong() * if (isTv) resources.getDimensionPixelSize(R.dimen.shelf_tracks_page_width)
                    else columnWidthPx(context, rowWidth, columns)
                }

                is Shelf.Lists.Items -> {
                    // item_shelf_lists_media's own side padding: 4dp each on phone, 12dp each on TV.
                    val padding = if (isTv) 24 else 8
                    shelf.list.size.toLong() *
                        (context.resolveStyledDimension(R.attr.itemCoverSize) + padding.dpToPx(context))
                }

                is Shelf.Lists.Categories -> return false
            }
            return 20.dpToPx(context) + itemsWidth > rowWidth
        }
    }

    class Adapter(
        private val listener: FeedClickListener
    ) : RecyclerView.Adapter<ShelfViewHolder<*>>() {
        private var items: List<ShelfType> = emptyList()

        // Synchronous list swap. The carousel is rebound wholesale on every section bind;
        // notifyDataSetChanged updates content within the same layout pass (no AsyncListDiffer
        // window) and, since this adapter has no stable IDs, flushes the item-view cache too —
        // so a recycled carousel can't keep showing the previously-bound section's leading items.
        @SuppressLint("NotifyDataSetChanged")
        fun setItems(list: List<ShelfType>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemCount() = items.size
        override fun getItemViewType(position: Int) = items[position].type.ordinal
        /**
         * [2026-11-07] Dead-song marks by track id, from FeedAdapter.playableMarks - its in-place marks for a carousel's
         * cards (Library -> All's Tracks row). Only a Yes track takes a mark; a track's own verdict stands. Applied at bind
         * and so to the pages a ThreeTracks tap reads (ShelfViewHolder.ThreeTracks.pages, [CORRECTED 2026-12-25]).
         * A change rebinds the cards with [PLAYABLE_MARKS], which skips the scroll animation: a full bind would start one
         * from the last scroll delta on cards already on screen.
         */
        var playableMarks: Map<String, Track.Playable> = emptyMap()
            set(value) {
                if (field == value) return
                field = value
                notifyItemRangeChanged(0, itemCount, PLAYABLE_MARKS)
            }

        /** [2026-12-30] Late playlist covers by id, from FeedAdapter.lateCovers; the same in-place rebind. */
        var lateCovers: Map<String, Playlist> = emptyMap()
            set(value) {
                if (field == value) return
                field = value
                notifyItemRangeChanged(0, itemCount, PLAYABLE_MARKS)
            }

        private fun ShelfType.covered(): ShelfType {
            val old = (this as? ShelfType.Media)?.media ?: return this
            val new = old.withLateCover(lateCovers)
            return if (new === old) this else ShelfType.Media(extensionId, context, tabId, new, rowId, rowTitle)
        }

        private fun Track.marked(): Track =
            if (isPlayable != Track.Playable.Yes) this
            else playableMarks[id]?.let { copy(isPlayable = it) } ?: this

        private fun ShelfType.marked(): ShelfType = when (this) {
            is ShelfType.Media -> (this.media as? Track)?.marked()?.takeIf { it !== this.media }
                ?.let { ShelfType.Media(extensionId, context, tabId, it, rowId, rowTitle) } ?: this

            is ShelfType.ThreeTracks -> {
                val (a, b, c) = this.tracks
                val marked = Triple(a.marked(), b?.marked(), c?.marked())
                if (marked.first === a && marked.second === b && marked.third === c) this
                else ShelfType.ThreeTracks(extensionId, context, tabId, number, marked, rowId, rowTitle)
            }

            else -> this
        }

        private fun shownItems() = if (playableMarks.isEmpty() && lateCovers.isEmpty()) items
        else items.map { it.marked().covered() }

        override fun onCreateViewHolder(
            parent: ViewGroup, viewType: Int
        ) = when (ShelfType.Enum.entries[viewType]) {
            ShelfType.Enum.Category -> ShelfViewHolder.Category(parent, listener)
            ShelfType.Enum.Media -> ShelfViewHolder.Media(parent, listener)
            // [2026-12-25] Hand a tile nothing of THIS row here: the pool is shared, so it may be bound in another row later.
            ShelfType.Enum.ThreeTracks -> ShelfViewHolder.ThreeTracks(parent, listener)
        }

        override fun onBindViewHolder(
            holder: ShelfViewHolder<*>, position: Int, payloads: MutableList<Any>
        ) {
            if (payloads.isNotEmpty() && payloads.all { it === PLAYABLE_MARKS }) bindContent(holder, position)
            else super.onBindViewHolder(holder, position, payloads)
        }

        override fun onBindViewHolder(
            holder: ShelfViewHolder<*>, position: Int
        ) {
            holder.itemView.applyTranslationAndScaleAnimation(scrollAmountX)
            holder.scrollX = scrollAmountX
            bindContent(holder, position)
        }

        private fun bindContent(holder: ShelfViewHolder<*>, position: Int) {
            val items = shownItems()
            when (holder) {
                is ShelfViewHolder.Category -> holder.bind(
                    position,
                    items.map { it as ShelfType.Category })

                is ShelfViewHolder.Media -> holder.bind(
                    position,
                    items.map { it as ShelfType.Media })

                is ShelfViewHolder.ThreeTracks -> holder.bind(
                    position,
                    items.map { it as ShelfType.ThreeTracks })
            }
            holder.onCurrentChanged(current)
        }

        var current: PlayerState.Current? = null

        override fun onViewDetachedFromWindow(holder: ShelfViewHolder<*>) {
            holder.onCurrentChanged(current)
        }

        override fun onViewAttachedToWindow(holder: ShelfViewHolder<*>) {
            holder.onCurrentChanged(current)
        }

        private var scrollAmountX: Int = 0
        private val scrollListener = object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                scrollAmountX = dx
            }
        }

        // A recycled HorizontalListViewHolder's Adapter instance retains scrollAmountX from
        // whatever row it previously displayed. Without resetting it on rebind, cards in a
        // freshly bound row that was never actually scrolled inherit a stale nonzero value,
        // triggering applyTranslationAndScaleAnimation's entrance shrink-from-50% animation
        // incorrectly.
        fun resetScroll() {
            scrollAmountX = 0
        }

        var recyclerView: RecyclerView? = null
        override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
            this.recyclerView = recyclerView
            recyclerView.addOnScrollListener(scrollListener)
        }

        override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
            recyclerView.removeOnScrollListener(scrollListener)
            this.recyclerView = null
        }

        private fun onEachViewHolder(action: ShelfViewHolder<*>.() -> Unit) {
            recyclerView?.let { rv ->
                for (i in 0 until rv.childCount) {
                    val holder = rv.getChildViewHolder(rv.getChildAt(i)) as? ShelfViewHolder<*>
                    holder?.action()
                }
            }
        }

        fun onCurrentChanged(current: PlayerState.Current?) {
            this.current = current
            onEachViewHolder { onCurrentChanged(current) }
        }

        private companion object {
            val PLAYABLE_MARKS = Any()
        }
    }
}