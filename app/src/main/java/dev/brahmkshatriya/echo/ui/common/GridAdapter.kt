package dev.brahmkshatriya.echo.ui.common

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import androidx.core.util.toKotlinPair
import androidx.core.view.children
import androidx.core.view.doOnLayout
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.resolveStyledDimension
import kotlin.math.floor

interface GridAdapter {
    val adapter: RecyclerView.Adapter<*>
    fun getSpanSize(position: Int, width: Int, count: Int): Int

    // Section headings, for VerticalSpacingItemDecoration's section gap and its no-gap-after-a-heading rule.
    fun isSectionHeader(position: Int): Boolean = false

    // [2026-12-04] True for the first row of the adapter that owns [position]; for a Concat, of the wrapped adapter. Lets
    // VerticalSpacingItemDecoration tell the first heading of a feed (no section gap) from the later ones.
    fun isFirstOfAdapter(position: Int): Boolean = position == 0

    class Concat(
        vararg adapters: GridAdapter
    ) : GridAdapter {
        override val adapter = ConcatAdapter(adapters.map { it.adapter })
        private val getSpanSizeMap = adapters.mapIndexed { index, gridAdapter ->
            gridAdapter.adapter to gridAdapter::getSpanSize
        }.toMap()
        private val isSectionHeaderMap = adapters.mapIndexed { index, gridAdapter ->
            gridAdapter.adapter to gridAdapter::isSectionHeader
        }.toMap()

        override fun getSpanSize(position: Int, width: Int, count: Int): Int {
            val (adapter, pos) = adapter.getWrappedAdapterAndPosition(position).toKotlinPair()
            val getSpanSize = getSpanSizeMap[adapter]
                ?: throw IllegalStateException("No span size function found for adapter: ${adapter.javaClass.name}")
            return getSpanSize(pos, width, count)
        }

        override fun isSectionHeader(position: Int): Boolean {
            val (adapter, pos) = adapter.getWrappedAdapterAndPosition(position).toKotlinPair()
            val isSectionHeader = isSectionHeaderMap[adapter] ?: return false
            return isSectionHeader(pos)
        }

        override fun isFirstOfAdapter(position: Int) =
            adapter.getWrappedAdapterAndPosition(position).second == 0

    }

    class VerticalSpacingItemDecoration(
        private val spacingPx: Int, private val gridAdapter: GridAdapter
    ) : RecyclerView.ItemDecoration() {
        // [2026-12-04] THE SPACE GOES ABOVE EACH ROW NOW, AND IT DEPENDS ONLY ON THE ROW ITSELF AND THE ROW BEFORE IT. …
        // Spec (visible edges, agreed 2026-12-04): 24dp between sections, 12dp from a heading to its own content, 8dp row to
        // row, 8dp after a shown tab or buttons row and 0 for a hidden one, no extra space above the first heading of a page,
        // 0 for an empty heading. TV keeps the same structure; its section gap is still to be judged on the TV.
        // How the decoration reaches it, from the 1194 measurements (tools\spacing\baseline-1194 in the reference folder):
        // with 0dp above a heading its text sat ~19.4dp below the last card's text, and with 8dp under it the content sat
        // ~19.8dp below its text (24dp under stacked album/playlist covers). So a heading gets [SECTION_GAP_DP] = 4 above it
        // (-> ~24) and the row after it 0 (-> ~12); every other row gets [spacingPx] (8) above it; the first row of the
        // list, the first heading of a feed and any row that draws nothing get 0.
        // WHAT IT REPLACES: since Jun 21-26 each row had 8dp UNDER it and 0 under a row followed by a heading
        // (HEADER_PRE_SPACING_DP, below). That put every heading 10.3dp from the section above and 18.7dp from its own
        // content (layout boxes, measured on every 1194 feed screen) - closer to the wrong section.
        // WHY ABOVE, NOT BELOW: a row's space used to depend on the row AFTER it, and RecyclerView recomputes offsets only
        // on bind, attach, a position change or a full data change (RecyclerView 1.4.0, RecyclerView.java:5711-5733). Rows
        // inserted after a row change none of those, so its gap went stale (the 1194 buttons-row shift, fixed by
        // ButtonsAdapter.refreshDecor). A row's PREVIOUS neighbour cannot change without the row's position changing, which
        // does mark it dirty. Left open: the previous item turning into a heading (or out of one) at the same position.
        // "DRAWS NOTHING" is read from the bound view ([drawsNothing]), so a hidden buttons or tab row and an empty heading
        // take no space whichever adapter they come from. Their visibility is set in bind, which re-marks the offsets.
        // The empty heading's own 48dp minHeight is not this class's to remove; that is the heading-layout step.
        // History: the "Aug 29 uniform 8dp" in the notes described the carousel-height fix (contentRowHeightPx, the
        // per-type extraSpacingBeforeHeaderDp deleted 2026-09-04), not a spacing rule. 1189's fast-scroller "header
        // measuring" only moved its track below the app bar, and PixelFastScrollViewHelper reads decorated heights, so it
        // follows this automatically. These values are by a row's ROLE (heading / after a heading / other), not by section
        // type, so the 2026-09-04 rule below still holds.
        override fun getItemOffsets(
            outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State
        ) {
            val position = parent.getChildAdapterPosition(view)
            if (position == RecyclerView.NO_POSITION || state.itemCount == 0) return
            if (view.drawsNothing()) return
            val lm = parent.layoutManager as? GridLayoutManager
            val lookup = lm?.spanSizeLookup
            // The first item of this row, so every item of a grid row gets the same offset (GridLayoutManager sizes the
            // row by its tallest decorated item).
            // [CORRECTED 2026-11-12, kept from the old lastInRow walk] The span lookup's group cache is never written in
            // layout (RecyclerView 1.4.0, GridLayoutManager.java:1618 and :1723-1758), so getSpanGroupIndex/getSpanIndex
            // walk from position 0 - the O(position) walk behind ANR 911f7347 (1178). The row is found from the child's
            // own LayoutParams instead: GridLayoutManager.layoutChunk sets spanIndex and spanSize before
            // calculateItemDecorationsForChild calls this, so the walk back is at most spanCount steps. A child with no
            // span yet (INVALID_SPAN_ID) is treated as starting its row: a grid row's later items could then be one
            // layout off, the same one-frame worst case the old walk accepted.
            val lp = view.layoutParams as? GridLayoutManager.LayoutParams
            val firstInRow = runCatching {
                if (lookup != null && lp != null && lp.spanIndex != GridLayoutManager.LayoutParams.INVALID_SPAN_ID) {
                    var first = position
                    var spanIndex = lp.spanIndex
                    while (spanIndex > 0 && first > 0) {
                        first--
                        spanIndex -= lookup.getSpanSize(first)
                    }
                    first
                } else position
            }.getOrDefault(position)
            if (firstInRow == 0) return
            val isHeading = runCatching { gridAdapter.isSectionHeader(position) }.getOrDefault(false)
            outRect.top = when {
                isHeading ->
                    if (runCatching { gridAdapter.isFirstOfAdapter(position) }.getOrDefault(false)) 0
                    else SECTION_GAP_DP.dpToPx(parent.context)
                runCatching { gridAdapter.isSectionHeader(firstInRow - 1) }.getOrDefault(false) -> 0
                else -> spacingPx
            }
        }

        // A GONE view, or a plain ViewGroup whose children all draw nothing. INVISIBLE counts as drawing: it keeps its
        // height on purpose (the buttons row during a reload, 1160/1166 no-flash). A RecyclerView or a ViewGroup with a
        // background counts as drawing, so a carousel bound before its cards are laid out is never taken for empty.
        private fun View.drawsNothing(): Boolean {
            if (visibility == View.GONE) return true
            if (visibility == View.INVISIBLE) return false
            if (this !is ViewGroup || this is RecyclerView || background != null) return false
            return children.all { it.drawsNothing() }
        }

        companion object {
            // [2026-12-04] Above a heading that is not the first of its feed; see the class note for how 4 gives ~24dp.
            private const val SECTION_GAP_DP = 4

            // [CORRECTED 2026-12-04] HEADER_PRE_SPACING_DP (= 0) is gone. It was the space UNDER the row before a heading,
            // replacing the 8dp row spacing, "so the gap is the header's own 8dp marginVertical and nothing else". That
            // left headings closer to the section above than to their own content (class note). Its rule below stands.
            //
            // ⚠️ ONE VALUE, DELIBERATELY. A per-type hook (extraSpacingBeforeHeaderDp) lived here until
            // 2026-09-04 and was deleted rather than zeroed: it COMPENSATED for section types ending
            // differently instead of making them end the same, so every new section type needed a new
            // number and the numbers could only ever be tuned against each other. The differences it was
            // compensating for were 4dp of vertical padding in three layouts (the carousel card, video,
            // video-horizontal), all now normalised to zero, plus a variable amount of unconsumed row
            // reservation in carousels, now gone because HorizontalListViewHolder MEASURES the row instead
            // of reserving a dimen. With every type contributing nothing of its own, this constant is the
            // only lever and it moves all of them together.
            //
            // If a section type ever ends with the wrong gap again, the fix is to find what padding that
            // type carries and remove it — not to reintroduce a per-type exception here.
        }
    }

    companion object {
        fun configureGridLayout(
            recycler: RecyclerView, gridAdapter: GridAdapter, even: Boolean = true
        ) {
            val context = recycler.context
            val isTV = (context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager)
                .currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
            // [2026-12-26] TV: a focused card grows by 5% (tv_card_grow), about 7dp above and below it, and a carousel is exactly as tall as
            // its cards, so this list cut the growth off at the carousel's edges. Rows only: the list's parent still cuts everything
            // off at the list's own edges, so no row shows outside it.
            if (isTV) recycler.clipChildren = false
            val layoutManager = GridLayoutManager(context, 1)
            // ══ DO NOT RE-ENABLE setUsingSpansToEstimateScrollbarDimensions(true) ═══════════════════
            // Added 2026-09-05, REVERTED 2026-09-06 after it shipped in build 1081 and produced a FATAL
            // crash: 10 events, 7 users, including Play installs (install_source_installer =
            // com.android.vending).
            //
            //   java.lang.IllegalArgumentException: Cannot find wrapper for 4
            //     ConcatAdapter.getWrappedAdapterAndPosition
            //     GridAdapter$Concat.getSpanSize          (this file, the getSpanSize above)
            //     GridLayoutManager$SpanSizeLookup.getSpanSize
            //     GridLayoutManager.getCachedSpanGroupIndex
            //     GridLayoutManager.computeScrollOffsetWithSpanInfo
            //     GridLayoutManager.computeVerticalScrollOffset
            //     RecyclerView.canScrollVertically
            //     SwipeRefreshLayout.canChildScrollUp / onInterceptTouchEvent
            //
            // WHY IT IS FATAL RATHER THAN COSMETIC: the entry point is a TOUCH, not a scroll.
            // SwipeRefreshLayout asks canChildScrollUp on every intercepted touch, so with the flag on,
            // ANY tap on a feed screen runs the span-info estimator, which walks positions through our
            // ConcatAdapter-backed getSpanSize. If the adapter set has changed since the positions the
            // estimator is working from, getWrappedAdapterAndPosition cannot resolve one and throws
            // IllegalArgumentException — out of a touch handler, so it takes the process down.
            //
            // ⚠️ THE SAFETY ARGUMENT THAT WAS ACCEPTED FOR THIS WAS EXACTLY BACKWARDS. The scoping
            // question was "does enabling it globally matter", and the answer taken was that the flag
            // moves RANGE and OFFSET together — computeScrollRangeWithSpanInfo and
            // computeScrollOffsetWithSpanInfo both switch on this one flag — so the offset+extent==range
            // identity could not break. That pairing is real, and it is the thing that crashes: the
            // OFFSET half is what reaches getCachedSpanGroupIndex, and the default offset path never
            // calls it. The argument for why it was safe was a description of the defect.
            //
            // AND IT BOUGHT NOTHING. Measured on device before the crash arrived: Search still stalled at
            // the same row, Home and History unchanged. So row density was never the driver of the range
            // swing — which also weakens the row-height-cache proposal that attacks the same quantity
            // from the same premise.
            //
            // DO NOT "FIX" THIS BY GUARDING getSpanSize (returning 1 for an unresolvable position, or
            // catching IllegalArgumentException). That would hide a real staleness signal to buy back an
            // estimator that has already been refuted on device, on the path where a wrong span size
            // silently corrupts layout instead of crashing. The flag stays off.
            recycler.adapter = gridAdapter.adapter
            recycler.layoutManager = layoutManager
            recycler.addItemDecoration(VerticalSpacingItemDecoration(8.dpToPx(context), gridAdapter))
            recycler.doOnLayout { view ->
                val itemWidth = if (isTV) {
                    val screenHeight = context.resources.displayMetrics.heightPixels
                    val miniPlayerHeight = 84.dpToPx(context)
                    val usableHeight = screenHeight - miniPlayerHeight
                    (usableHeight / 2.5f).toInt()
                } else context.resolveStyledDimension(R.attr.itemCoverSize)
                val width = view.width - view.paddingLeft - view.paddingRight
                val calc = floor(width.toFloat() / (itemWidth + 8.dpToPx(context))).toInt()
                val count = if (calc > 1) calc - if (even) calc % 2 else 0 else 1
                recycler.post {
                    layoutManager.spanCount = count
                    layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                        override fun getSpanSize(position: Int): Int {
                            return gridAdapter.getSpanSize(position, width, count)
                        }
                    }
                    layoutManager.spanSizeLookup.setSpanGroupIndexCacheEnabled(true)
                    layoutManager.spanSizeLookup.setSpanIndexCacheEnabled(true)
                    // ⚠️ [2026-12-21] DO NOT REMOVE: KEEPS THE CARDS OF A ROW THE SAME HEIGHT. THIRD TIME FOR UNEVEN CATEGORY
                    // CARDS. Until this post runs the list has ONE column, so rows already there at the first layout (a feed
                    // still in memory) get their offsets as if each card were its own row: the first card under a heading 0dp,
                    // the card beside it 8dp. RecyclerView keeps those offsets when the span count changes (1.4.0,
                    // GridLayoutManager.setSpanCount only requests a layout; RecyclerView.getItemDecorInsetsForChild reuses
                    // them unless marked dirty), and GridLayoutManager.layoutChunk then stretches the first card to fill the
                    // row: 56dp beside a 48dp card that starts 8dp lower. This marks them dirty and requests the layout.
                    // History: June 2026 (f281437a, and the row walk after it) corrected the offsets for the real columns,
                    // when the space was UNDER a row and the LAST card grew. a292ed58 (2026-12-05) moved the space ABOVE,
                    // so the FIRST card grew. Neither re-asked the offsets here. The height in item_shelf_category (48dp
                    // fixed or minimum) is not the cause: layoutChunk stretches a fixed height too.
                    recycler.invalidateItemDecorations()
                }
            }
        }
    }
}