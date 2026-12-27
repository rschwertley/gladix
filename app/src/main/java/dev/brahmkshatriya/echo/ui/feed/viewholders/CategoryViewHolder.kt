package dev.brahmkshatriya.echo.ui.feed.viewholders

import android.graphics.Color
import android.graphics.Color.HSVToColor
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.cardview.widget.CardView
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.toColorInt
import androidx.core.view.isVisible
import com.google.android.material.color.MaterialColors
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.databinding.ItemShelfCategoryBinding
import dev.brahmkshatriya.echo.ui.feed.FOLDER_SORT_SCOPE
import dev.brahmkshatriya.echo.ui.feed.FeedClickListener
import dev.brahmkshatriya.echo.ui.feed.FeedType
import dev.brahmkshatriya.echo.ui.feed.hasTracksOnTap
import dev.brahmkshatriya.echo.ui.feed.isMarkedFolder
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadInto
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isNightMode
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import kotlin.math.roundToInt

class CategoryViewHolder(
    parent: ViewGroup,
    listener: FeedClickListener,
    private val binding: ItemShelfCategoryBinding = ItemShelfCategoryBinding.inflate(
        LayoutInflater.from(parent.context), parent, false
    )
) : FeedViewHolder<FeedType.Category>(binding.root) {

    private var feed: FeedType.Category? = null

    init {
        binding.root.setOnClickListener {
            listener.openFeed(
                it,
                feed?.extensionId,
                feed?.id,
                feed?.shelf?.title,
                feed?.shelf?.subtitle,
                feed?.shelf?.feed,
                // [2026-11-11] A tracks-on-tap row's extras go to its page, whose Play and Shuffle then load its whole list
                // (FeedClickListener.onPlayClicked). Null for every other row, which opens exactly as before.
                feed?.shelf?.takeIf { it.hasTracksOnTap() }?.extras,
                // [2026-11-18] A marked folder opens with the shared folder sort (FeedData.sortScope); other categories keep their own.
                FOLDER_SORT_SCOPE.takeIf { feed?.shelf?.isMarkedFolder() == true },
            )
        }
        // [2026-11-08] Marked folder rows only (FeedSort's isMarkedFolder): the folder menu. Any other row returns
        // false, so the press is not consumed and nothing changes for it.
        binding.root.setOnLongClickListener {
            // [2026-11-11] And tracks-on-tap rows (TracksOnTap), e.g. OpenGonic's "All songs", which is not a folder.
            val category = feed?.shelf?.takeIf { it.isMarkedFolder() || it.hasTracksOnTap() }
                ?: return@setOnLongClickListener false
            listener.onCategoryLongClicked(it, feed?.extensionId, category)
        }
    }

    override fun bind(feed: FeedType.Category) {
        this.feed = feed
        val category = feed.shelf
        // A null-feed Category is a header/label (see Shelf.Category doc), not a destination: neuter the
        // (unconditionally wired) click so tap / D-pad-center can't fire the dead "No feed found" snack.
        // Keep it FOCUSABLE — the TV feed anchors initial focus to position 0 with no fallback, so a
        // non-focusable leading row would strand initial focus. Focusable-but-inert = visible, no snack.
        binding.root.isClickable = category.feed != null
        binding.bind(category)
        // ⚠️ TWO LINES NEED MORE THAN THE PHONE LAYOUT'S FIXED 48dp (2026-10-30): with the 6dp padding set
        // in bind, a 16sp title plus a subtitle overflows it and the subtitle is cut off - first seen on the
        // artist page's "Favorite tracks" ("1 song"). A row with a subtitle takes collapsed_cover_size, the
        // height of the track rows beside it. Phone only: the TV layout already wraps (minHeight 64dp),
        // so its WRAP_CONTENT is left alone. Recycled rows are reset to the layout's own height.
        // [2026-12-20] Same two heights, now as MINIMUMS: the phone layout wraps its content above a 48dp minimum
        // (item_shelf_category), so a large font grows the box instead of clipping it. At the default font both rows
        // are under their minimum, so they look as before: 48dp, or collapsed_cover_size with a subtitle.
        if (!isTv) binding.root.minimumHeight = binding.root.resources.getDimensionPixelSize(
            if (binding.subtitle.isVisible) R.dimen.collapsed_cover_size else R.dimen.category_box_min_height
        )
        // [2026-12-22] Boxes in a category GRID only (Search > Explore, Home), phone only: a half-width box cut long names off at
        // 17sp, so the title wraps to a second line when it needs one, then ends with an ellipsis. No second line is
        // reserved: a row of short names stays at the 48dp minimum. A row with a wrapped name is as tall as its tallest box, and
        // both its boxes match, because GridLayoutManager.layoutChunk stretches every box in a row to the tallest (RecyclerView
        // 1.4.0). Every other user of item_shelf_category keeps the layout's one line; the grid has its own view type, so
        // a recycled box never carries this to a list row.
        // [CORRECTED 2026-12-26] "Phone only" no longer: TV's boxes wrap too. Its layout has no fixed height, so the box grows with them.
        if (feed.type == FeedType.Enum.CategoryGrid) {
            binding.title.maxLines = 2
            binding.title.ellipsize = TextUtils.TruncateAt.END
        }
    }

    private val isTv = binding.root.context.isTv()

    companion object {
        fun ItemShelfCategoryBinding.bind(category: Shelf.Category) {
            title.text = category.title
            subtitle.text = category.subtitle
            subtitle.isVisible = !category.subtitle.isNullOrEmpty()
            // [2026-11-20] Marked folder and tracks-on-tap rows ("All songs") always keep the icon slot, so their titles line up:
            // the row's image when it has one, otherwise art_folder, which also shows if the image fails to load
            // (ImageUtils.createRequest falls back to the placeholder for both). Every other row passes no placeholder, as before.
            // Shared by ShelfViewHolder.Category's carousel chips and both the phone and TV layouts.
            val reserveIcon = category.isMarkedFolder() || category.hasTracksOnTap()
            icon.isVisible = category.image != null || reserveIcon
            category.image.loadInto(icon, if (reserveIcon) R.drawable.art_folder else null)
            root.run {
                val color = applyBackground(category.backgroundColor)
                    ?: ResourcesCompat.getColor(resources, R.color.amoled_fg_semi, null)
                setCardBackgroundColor(color)
            }
            val isPlainLabel = category.image == null && category.backgroundColor == null && category.feed == null
            val vertPad = if (isPlainLabel) 4.dpToPx(root.context) else 6.dpToPx(root.context)
            innerLayout?.setPadding(innerLayout.paddingLeft, vertPad, innerLayout.paddingRight, vertPad)
        }

        fun CardView.applyBackground(hex: String?): Int? {
            val hsv = runCatching { hex?.toColorInt() }.getOrNull()?.run {
                val hsv = FloatArray(3)
                Color.colorToHSV(this, hsv)
                hsv
            } ?: return null
            val actualSat = (hsv[1] * 0.25).roundToInt()
            val sat = if (context.isNightMode()) (35f + actualSat) / 100 else 0.2f
            val value = if (context.isNightMode()) 0.5f else 0.9f
            val color = HSVToColor(floatArrayOf(hsv[0], sat, value))
            val with = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)
            return MaterialColors.harmonize(color, with)
        }
    }
}