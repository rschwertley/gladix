package dev.brahmkshatriya.echo.ui.feed.viewholders.shelf

import android.graphics.drawable.Animatable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.databinding.ItemShelfCategoryBinding
import dev.brahmkshatriya.echo.databinding.ItemShelfListsMediaBinding
import dev.brahmkshatriya.echo.databinding.ItemShelfListsThreeTracksBinding
import dev.brahmkshatriya.echo.playback.PlayerState
import dev.brahmkshatriya.echo.playback.PlayerState.Current.Companion.isPlaying
import dev.brahmkshatriya.echo.ui.feed.FOLDER_SORT_SCOPE
import dev.brahmkshatriya.echo.ui.feed.FeedClickListener
import dev.brahmkshatriya.echo.ui.feed.SongColumns
import dev.brahmkshatriya.echo.ui.feed.hasTracksOnTap
import dev.brahmkshatriya.echo.ui.feed.isMarkedFolder
import dev.brahmkshatriya.echo.ui.feed.viewholders.CategoryViewHolder.Companion.bind
import dev.brahmkshatriya.echo.ui.feed.viewholders.HorizontalListViewHolder.Companion.SONG_GAP_DP
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.applyCover
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.bind
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.subtitle
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dimIfUnplayable
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimViewHolder

sealed class ShelfViewHolder<T : ShelfType>(view: View) : ScrollAnimViewHolder(view) {
    var scrollX = 0
    abstract fun bind(index: Int, list: List<T>)
    open fun onCurrentChanged(current: PlayerState.Current?) {}

    class Category(
        parent: ViewGroup,
        listener: FeedClickListener,
        private val binding: ItemShelfCategoryBinding = ItemShelfCategoryBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        ),
    ) : ShelfViewHolder<ShelfType.Category>(binding.root) {

        private var item: ShelfType.Category? = null

        init {
            // [2026-11-20] KNOWN GAP, left on purpose (the user's decision): unlike CategoryViewHolder's click, this passes neither
            // a tracks-on-tap row's extras nor FOLDER_SORT_SCOPE, so a marked folder or "All songs" opened from a carousel chip
            // would get no load-on-tap Play/Shuffle and its own sort instead of the shared folder sort. No producer is known to
            // put folders in a Lists.Categories (OpenGonic's shape is not in this tree); revisit if one does.
            // [CORRECTED 2026-11-21] Closed: OpenGonic's search All tab now sends folders in a row, so the gap was live. The chip
            // passes the same two arguments as CategoryViewHolder's click, from the same Shelf.Category: the tracks-on-tap extras
            // (the page's Play and Shuffle load the whole list) and FOLDER_SORT_SCOPE for a marked folder (the shared folder sort).
            // The folder icon was already shared through CategoryViewHolder.bind. The long-press folder menu is still list-row only.
            // [CORRECTED 2026-11-21] No longer list-row only: the chip's long-press below gives the same menu.
            binding.root.setOnClickListener {
                val category = item?.category
                listener.openFeed(
                    it,
                    item?.extensionId,
                    item?.id,
                    category?.title,
                    category?.subtitle,
                    category?.feed,
                    category?.takeIf { c -> c.hasTracksOnTap() }?.extras,
                    FOLDER_SORT_SCOPE.takeIf { category?.isMarkedFolder() == true },
                )
            }
            // [2026-11-21] The folder menu, as CategoryViewHolder's long-press: marked folders and tracks-on-tap rows only. Any
            // other chip returns false, so the press is not consumed and nothing changes for it.
            binding.root.setOnLongClickListener {
                val category = item?.category?.takeIf { it.isMarkedFolder() || it.hasTracksOnTap() }
                    ?: return@setOnLongClickListener false
                listener.onCategoryLongClicked(it, item?.extensionId, category)
            }
            binding.root.updateLayoutParams { width = WRAP_CONTENT }
            binding.icon.clipToOutline = true
        }

        override fun bind(index: Int, list: List<ShelfType.Category>) {
            val item = list[index]
            this.item = item
            binding.bind(item.category)
        }
    }

    class Media(
        parent: ViewGroup,
        listener: FeedClickListener,
        private val binding: ItemShelfListsMediaBinding = ItemShelfListsMediaBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        ),
    ) : ShelfViewHolder<ShelfType.Media>(binding.root) {
        var shelf: ShelfType.Media? = null

        init {
            binding.coverContainer.cover.clipToOutline = true
            binding.root.setOnClickListener {
                when (val item = shelf?.media) {
                    is Track -> {
                        if (item.isPlayable != Track.Playable.Yes) {
                            listener.onUnplayableClicked(item)
                        } else listener.onTracksClicked(
                            it, shelf?.extensionId, shelf?.context, listOf(item), 0,
                            rowId = shelf?.rowId, rowTitle = shelf?.rowTitle,
                        )
                    }

                    else -> listener.onMediaClicked(it, shelf?.extensionId, item, shelf?.context)
                }
            }
            binding.root.setOnLongClickListener {
                listener.onMediaLongClicked(
                    it, shelf?.extensionId, shelf?.media,
                    shelf?.context, shelf?.tabId, bindingAdapterPosition
                )
                true
            }
        }

        override fun bind(index: Int, list: List<ShelfType.Media>) {
            val shelf = list[index]
            this.shelf = shelf
            binding.bind(shelf.media, showNotPlayable = false)
            dimIfUnplayable(shelf.media, binding.coverContainer.root, binding.title, binding.subtitle)
        }

        override fun onCurrentChanged(current: PlayerState.Current?) {
            val isPlaying = current.isPlaying(shelf?.media?.id)
            binding.coverContainer.isPlaying.isVisible = isPlaying
            (binding.coverContainer.isPlaying.icon as Animatable).start()
        }
    }

    class ThreeTracks(
        parent: ViewGroup,
        listener: FeedClickListener,
        binding: ItemShelfListsThreeTracksBinding = ItemShelfListsThreeTracksBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        ),
    ) : ShelfViewHolder<ShelfType.ThreeTracks>(binding.root) {
        private val bindings = listOf(binding.track1, binding.track2, binding.track3)

        private var shelf: ShelfType.ThreeTracks? = null

        // [2026-12-25] Every page of the row this tile is in NOW, set by bind with [shelf]. The tap used to ask the adapter that CREATED
        // the tile for its list, but all rows share one RecycledViewPool (FeedAdapter.viewPool), so a tile reused in another row read
        // the old row's list: another song after a Videos row, "No Item found" after an Albums row, whose list holds no songs. The
        // pages carry the dead-song marks already (HorizontalListViewHolder.Adapter.shownItems).
        private var pages: List<ShelfType.ThreeTracks> = emptyList()

        // [2026-12-21] Songs per page, 3 on phone and 2 on TV: the size HorizontalListViewHolder.toShelfType splits the list by.
        private val pageSize = binding.root.resources.getInteger(R.integer.shelf_tracks_per_page)

        init {
            // [2026-12-26] The gap between covers that a full-width list has (GridAdapter's 8dp): these rows sat directly on each other.
            // HorizontalListViewHolder.threeTracksHeightPx counts it. TV's rows have their own 12dp padding. The column's width on
            // phone is set by HorizontalListViewHolder.layoutManager.
            val gap = SONG_GAP_DP.dpToPx(parent.context)
            if (!parent.context.isTv()) {
                bindings.drop(1).forEach {
                    it.root.updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin = gap }
                }
                // [2026-12-28] Every song takes the height the row counts for it. A video's cover keeps the picture's own shape
                // (MediaViewHolder.applyCover): a wide one made its song shorter, and a tall one pushed the songs below it out.
                val cover = parent.resources.getDimensionPixelSize(R.dimen.row_cover_size)
                bindings.forEach {
                    it.root.minimumHeight = cover
                    it.coverContainer.cover.maxHeight = cover
                }
            }
            bindings.forEachIndexed { index, binding ->
                binding.coverContainer.cover.clipToOutline = true
                // [2026-11-21] One line each, ellipsized, in this carousel only. The page is a fixed height
                // (R.dimen.shelf_three_tracks_row_height, 216dp phone / 280dp TV, set by HorizontalListViewHolder.fixedRowHeightPx
                // so the row does not collapse and re-expand while it fills), and item_shelf_media allows two lines of each, so a
                // wrapped title or subtitle pushed the third row's text under the next shelf's header (OpenGonic search, All tab,
                // 2026-11-21). Deezer's search and artist Top use this same holder and get the same cap. The layout keeps maxLines 2
                // because MediaViewHolder's vertical list rows share it and size to their content.
                // [CORRECTED 2026-11-21] "Deezer's search and artist Top use this same holder" is wrong: no Deezer shelf reaches it.
                // Deezer sends Shelf.Lists.Items (DeezerParser.toShelfItemsList, DeezerArtistClient), which HorizontalListViewHolder
                // shows as one card per item; only Shelf.Lists.Tracks is split into pages of three. Used by Offline's track shelves
                // and older OpenGonic builds.
                // [CORRECTED 2026-12-25] And by R9's search (a row of songs only, or of videos only, on the All tab).
                // [CORRECTED 2026-12-21] TV: 284dp and two songs per page (pageSize). Three needed 426dp.
                // [CORRECTED 2026-12-26] On phone the height is measured from the songs, not the dimen. R9's one-row tabs are drawn as
                // a list now (FeedType.toFeedType's rowAsList) and no longer reach this holder; its All tab still does.
                binding.title.maxLines = 1
                binding.subtitle.maxLines = 1
                // ⚠⚠ [CORRECTED 2026-10-25] THIS WAS A `val` COMPUTED RIGHT
                // HERE, IN init, WHERE `shelf` IS STILL NULL - so `shelf?.number` was always null,
                // the whole expression collapsed to the elvis branch `index` (0..2 within this row
                // of three), and every shelf after the first reported positions 0, 1, 2 to
                // onMediaLongClicked instead of its real ones. A FUNCTION, NOT A val: it has to be
                // evaluated at EVENT time, once bind has assigned `shelf`. Same expression the tap
                // path's `pos` uses - the two were out of step, and this is the long-press half of
                // the fault fixed there.
                fun actualIndex() = shelf?.number?.let { SongColumns.position(it, index, pageSize) } ?: index
                binding.root.setOnClickListener { view ->
                    val tracks = pages.flatMap { it.tracks.toList().filterNotNull() }
                    val pos = actualIndex()
                    // ⚠⚠ [CORRECTED 2026-10-25] THIS READ `getOrNull(index)`, AND
                    // index IS 0..2 WITHIN THIS PAGE OF THREE while `tracks` is the FLAT list this
                    // carousel was chunked FROM - HorizontalListViewHolder sets
                    // `adapter.tracks = feed.shelf.list.filterIsInstance<Track>()` and pages it with
                    // `list.chunked(3)`. So for every page after the first (number > 0) the
                    // playability gate tested PAGE ONE's tracks and handed the wrong track to the
                    // unplayable branch. `pos` is the index the sibling onTracksClicked call and
                    // bind's display number both already use - the two were simply out of step.
                    // [A first draft of this note said `tracks` was the WHOLE FEED's list. It is one
                    // shelf's. The fix is unchanged either way - pos indexes whatever list was
                    // chunked - but the reason is this, not that.]
                    // [CORRECTED 2026-12-25] `adapter.tracks` is gone: the list is this row's own pages, see [pages].
                    // Visible only once something sets isPlayable, which is why it surfaced now
                    // rather than when it was written.
                    val track = tracks.getOrNull(pos)
                    if (track?.isPlayable != Track.Playable.Yes) listener.onUnplayableClicked(track)
                    else listener.onTracksClicked(
                        view, shelf?.extensionId, shelf?.context, tracks, pos,
                        rowId = shelf?.rowId, rowTitle = shelf?.rowTitle,
                    )
                }
                binding.root.setOnLongClickListener {
                    listener.onMediaLongClicked(
                        it, shelf?.extensionId, shelf?.tracks?.toList()?.getOrNull(index),
                        shelf?.context, shelf?.tabId, actualIndex()
                    )
                    true
                }
                binding.more.setOnClickListener {
                    listener.onMediaLongClicked(
                        it, shelf?.extensionId, shelf?.tracks?.toList()?.getOrNull(index),
                        shelf?.context, shelf?.tabId, actualIndex()
                    )
                }
            }
        }

        override fun bind(index: Int, list: List<ShelfType.ThreeTracks>) {
            val shelf = list[index]
            this.shelf = shelf
            pages = list
            val number = shelf.number
            val tracks = shelf.tracks.toList()
            bindings.forEachIndexed { index, view ->
                val track = tracks.getOrNull(index)
                view.root.isVisible = track != null
                if (track == null) return@forEachIndexed
                view.bind(track, number?.let { SongColumns.position(it, index, pageSize) }, showNotPlayable = false)
                dimIfUnplayable(track, view.coverContainer.root, view.title, view.subtitle)
            }
        }

        override fun onCurrentChanged(current: PlayerState.Current?) {
            val tracks = shelf?.tracks?.toList() ?: return
            bindings.forEachIndexed { index, binding ->
                val track = tracks.getOrNull(index) ?: return@forEachIndexed
                val isPlaying = current.isPlaying(track.id)
                binding.coverContainer.isPlaying.isVisible = isPlaying
                (binding.coverContainer.isPlaying.icon as Animatable).start()
            }
        }
    }

    companion object {
        fun ItemShelfListsMediaBinding.bind(item: EchoMediaItem, showNotPlayable: Boolean = true) {
            val gravity = if (item is Artist) Gravity.CENTER else Gravity.NO_GRAVITY
            title.text = item.title
            title.gravity = gravity
            val sub = item.subtitle(root.context, showNotPlayable)
            subtitle.text = sub
            subtitle.gravity = gravity
            subtitle.isVisible = !sub.isNullOrBlank()
            coverContainer.run { applyCover(item, cover, listBg1, listBg2, icon, card = true) }
        }
    }
}