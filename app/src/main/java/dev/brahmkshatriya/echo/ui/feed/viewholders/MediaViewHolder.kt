package dev.brahmkshatriya.echo.ui.feed.viewholders

import dev.brahmkshatriya.echo.utils.ui.UiUtils.setTvRowButtons
import android.content.Context
import android.graphics.drawable.Animatable
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.databinding.ItemShelfMediaBinding
import dev.brahmkshatriya.echo.playback.PlayerState
import dev.brahmkshatriya.echo.playback.PlayerState.Current.Companion.isPlaying
import dev.brahmkshatriya.echo.ui.feed.FeedClickListener
import dev.brahmkshatriya.echo.ui.feed.FeedType
import dev.brahmkshatriya.echo.ui.media.MediaHeaderAdapter.Companion.playableString
import dev.brahmkshatriya.echo.ui.media.MediaHeaderAdapter.Companion.unfuckedString
import dev.brahmkshatriya.echo.utils.PodcastShow.rowLine
import dev.brahmkshatriya.echo.utils.image.ImageUtils
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadCollageOr
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadFittedInto
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadInto
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dimIfUnplayable

class MediaViewHolder(
    parent: ViewGroup,
    listener: FeedClickListener,
    getAllTracks: (FeedType) -> Pair<List<Track>, Int>,
    private val binding: ItemShelfMediaBinding = ItemShelfMediaBinding.inflate(
        LayoutInflater.from(parent.context), parent, false
    ),
) : FeedViewHolder<FeedType.Media>(binding.root) {
    var feed: FeedType.Media? = null

    init {
        binding.coverContainer.cover.clipToOutline = true
        // TV: Right moves from the row into Play / more - see UiUtils.setTvRowButtons.
        binding.root.setTvRowButtons(listOf(binding.play, binding.more))
        binding.root.setOnClickListener {
            when (val item = feed?.item) {
                is Track -> {
                    if (item.isPlayable != Track.Playable.Yes) {
                        listener.onUnplayableClicked(item)
                        return@setOnClickListener
                    }
                    val (tracks, pos) = getAllTracks(feed!!)
                    listener.onTracksClicked(
                        it, feed?.extensionId, feed?.context, tracks, pos,
                        // [2026-12-26] Set only on a tab whose one row is drawn as a list: the Library label its cards give.
                        rowId = feed?.row?.id, rowTitle = feed?.row?.title,
                    )
                }

                else -> listener.onMediaClicked(it, feed?.extensionId, item, feed?.context)
            }
        }
        binding.root.setOnLongClickListener {
            listener.onMediaLongClicked(
                it, feed?.extensionId, feed?.item,
                feed?.context, feed?.tabId, bindingAdapterPosition
            )
            true
        }

        binding.more.setOnClickListener {
            listener.onMediaLongClicked(
                it, feed?.extensionId, feed?.item,
                feed?.context, feed?.tabId, bindingAdapterPosition
            )
        }
        binding.play.setOnClickListener {
            listener.onPlayClicked(
                it, feed?.extensionId, feed?.item, null, false
            )
        }
    }

    override fun bind(feed: FeedType.Media) {
        this.feed = feed
        binding.bind(feed.item, feed.number?.toInt(), showNotPlayable = false)
        // NOT inside ItemShelfMediaBinding.bind, even though that would cover this holder and
        // ThreeTracks in one line: ui/playlist/save/MediaItemAdapter calls that same extension, and
        // the save-to-playlist picker is not a surface this change was scoped to.
        dimIfUnplayable(feed.item, binding.coverContainer.root, binding.title, binding.subtitle)
    }

    override fun canBeSwiped() = feed?.item is Track
    override fun onSwipe() = feed

    override fun onCurrentChanged(current: PlayerState.Current?) {
        val isPlaying = current.isPlaying(feed?.item?.id)
        binding.coverContainer.isPlaying.isVisible = isPlaying
        (binding.coverContainer.isPlaying.icon as Animatable).start()
    }

    companion object {
        fun ItemShelfMediaBinding.bind(
            item: EchoMediaItem, index: Int? = null, showNotPlayable: Boolean = true
        ) {
            title.text = if (index == null) item.title
            else root.context.getString(R.string.n_dot_x, index + 1, item.title)
            val subtitleText = item.subtitle(root.context, showNotPlayable)
            subtitle.text = subtitleText
            subtitle.isVisible = !subtitleText.isNullOrBlank()
            coverContainer.run {
                // [2026-12-21] The row's cover is row_cover_size (72dp phone; TV's equals its collapsed_cover_size, no change).
                // The Dec 20 change widened only the box around it (item_shelf_media's include): the shared cover layout
                // kept 64dp, so the two list layers behind it, sized to the box, showed past the cover's right edge.
                cover.updateLayoutParams { width = root.resources.getDimensionPixelSize(R.dimen.row_cover_size) }
                applyCover(item, cover, listBg1, listBg2, icon)
                isPlaying.setBackgroundResource(
                    if (item is Artist) R.drawable.rounded_rectangle_cover_profile
                    else R.drawable.rounded_rectangle_cover
                )
            }
            play.isVisible = item !is Track
        }

        val EchoMediaItem.placeHolder
            get() = when (this) {
                is Track -> R.drawable.art_music
                is Artist -> R.drawable.art_artist
                is Album -> R.drawable.art_album
                is Playlist -> R.drawable.art_library_music
                is Radio -> R.drawable.art_sensors
            }

        val EchoMediaItem.icon
            get() = when (this) {
                is Track -> R.drawable.ic_music
                is Artist -> R.drawable.ic_artist
                is Album -> R.drawable.ic_album
                is Playlist -> R.drawable.ic_library_music
                is Radio -> R.drawable.ic_sensors
            }

        private val VIDEO_TYPES = setOf(Track.Type.Video, Track.Type.HorizontalVideo, Track.Type.VideoSong)

        // ?itemCorner (8dp phone, 12dp TV), the radius of the box's own background, rounded_rectangle_cover.
        private fun View.itemCornerPx(): Float {
            val typedValue = TypedValue()
            context.theme.resolveAttribute(R.attr.itemCorner, typedValue, true)
            return TypedValue.complexToDimension(typedValue.data, resources.displayMetrics)
        }

        fun applyCover(
            item: EchoMediaItem,
            cover: ImageView,
            listBg1: View,
            listBg2: View,
            icon: ImageView,
            card: Boolean = false,
            // [2026-12-30] A cover that needs its name written (FinishedCover) gets it on cards and grid tiles, not on rows.
            named: Boolean = card,
        ) {
            icon.isVisible = when (item) {
                is Track, is Artist, is Album -> false
                else -> true
            }
            icon.setImageResource(item.icon)
            // [2026-12-20] card = the carousel card (item_shelf_media_cover_big), rounded by @dimen/card_cover_corner (12dp
            // phone, TV's ?itemCorner on TV). The box's drawable and the fitted load's radius come from the same dimen, so they
            // cannot drift apart. Rows and grid tiles keep ?itemCorner. The radius is one resource read per bind, as before.
            cover.setBackgroundResource(
                if (item is Artist) R.drawable.rounded_rectangle_cover_profile
                else if (card) R.drawable.rounded_rectangle_cover_card
                else R.drawable.rounded_rectangle_cover
            )
            val bgVisible = item is EchoMediaItem.Lists
            listBg1.isVisible = bgVisible
            listBg2.isVisible = bgVisible
            // [2026-11-08] EVERY NON-VIDEO COVER IN A SQUARE BOX. Until now only artists were square and everything else took
            // the image's shape (adjustViewBounds in the cover layouts), so a tall cover pushed its text down past the
            // carousel row, whose height assumes a square cover (HorizontalListViewHolder.fixedRowHeightPx). Non-square
            // covers are fitted inside with rounded corners (FitSquareCoverTransformation); square ones look as before.
            // Videos keep their real shape and the plain load: in a carousel a video thumbnail comes through here too.
            // Artists keep the plain load and the round crop of their background.
            val isVideo = item is Track && item.type in VIDEO_TYPES
            cover.updateLayoutParams {
                height = if (isVideo) WRAP_CONTENT else width
            }
            if (item is Artist || isVideo) item.cover.loadInto(cover, item.placeHolder)
            // [2026-12-21] A playlist with a collage shows that instead; it is square, so the box's outline rounds it.
            else item.loadCollageOr(cover, item.placeHolder, ImageUtils.NAME_CARD_PX.takeIf { named }) {
                item.cover.loadFittedInto(
                    cover, item.placeHolder,
                    if (card) cover.resources.getDimension(R.dimen.card_cover_corner) else cover.itemCornerPx()
                )
            }
        }

        // showNotPlayable = false keeps the artist line on a Playable.No track (2026-10-30): the rows that
        // pass it are the UiUtils.dimIfUnplayable sites, where the dimming already marks the row and the tap
        // message (FeedClickListener.onUnplayableClicked) says why. Undimmed callers keep the default.
        // RegionLocked and Unreleased still replace it everywhere ("Releases on <date>" is information).
        // [2026-12-26] rowLine, not subtitleWithE: a podcast episode names its show where a song names its artists (PodcastShow).
        fun EchoMediaItem.subtitle(context: Context, showNotPlayable: Boolean = true) = when (this) {
            is Track -> (if (!showNotPlayable && isPlayable is Track.Playable.No) null
            else playableString(context)) ?: rowLine
            else -> secondLine(context)
        }

        // [2026-11-25] ALBUM AND PLAYLIST SECOND LINE, BUILT HERE FOR EVERY EXTENSION (the user's decision, matching
        // Spotify / Apple Music / Symfonium: the artist, and at most the release year).
        // - Album: its artists, then " • <year>" when it has a releaseDate. The extension's own line (song counts, full
        //   dates - Deezer's DeezerParser.toAlbum puts "N Songs • <date>" there) is DROPPED, because any subtitle replaces
        //   the SDK's artist default (Album.subtitleWithOutE) and that is how album rows ended up without an artist. An
        //   album with no named artists keeps the extension's line, as before.
        // - Playlist: its owner (Playlist.authors) when present, else the extension's line. Deezer's toPlaylist parses no
        //   authors, so Deezer playlists are unchanged.
        // - Everything else: subtitleWithE, unchanged.
        // A FeedSort relabel (GLADIX_SORT_LABEL) wins over the album rule: there the line IS the sort key on show (date,
        // track count, artist, album), and hiding it would hide what the list is sorted by.
        // Also used for Android Auto's browse tiles (AndroidAutoCallback's toMediaItem), so both surfaces agree.
        // Deezer's year is the RELEASE date: toAlbum's ORIGINAL_RELEASE_DATE ?: PHYSICAL_RELEASE_DATE, and
        // toAlbumFromRestApi's release_date - not a date-added field.
        // [CORRECTED 2026-12-24] The artist page's albums come from toDiscographyAlbum now, whose DIGITAL_RELEASE_DATE is that same date.
        // [CORRECTED 2026-11-25, same day] The playlist rule above was "the owner, else the extension's line". It is now:
        // the owner (Playlist.authors) only when the playlist is NOT editable, then " • N songs" when trackCount is known,
        // no dates; with neither, the extension's line as before. isEditable stands for "it's yours" (the user's
        // decision): a signed-in-user lookup was built and removed the same day, because it needed a collector on
        // currentUsersFlow in ExtensionLoader's init - startup code, where the 1108 lockout happened - and matched author
        // ids to user ids on an unverified premise. Deezer's toPlaylist parses no authors, so for Deezer this is
        // "N Songs" alone. The date the line no longer shows is still the playlist's Date sort key:
        // Playlist.creationDate (FeedSort.date), which Deezer's toPlaylist fills from DATE_MOD ?: DATE_ADD.
        // [CORRECTED 2026-12-06] "Deezer's toPlaylist parses no authors" (twice above) is no longer true: since 2026-11-26
        // DeezerParser.toPlaylist fills Playlist.authors with the owner (PARENT_USERNAME). Every place that read the owner
        // straight from authors then showed it on your own playlists too: the long-press sheet's header line
        // (MoreHeaderAdapter.ViewHolder.bind), its owner button (MediaMoreBottomSheet.getItemButtons) and the playlist page
        // header (MediaHeaderAdapter.getSpan). All of them now go through shownOwners, the same check as this line.
        // [CORRECTED 2026-12-07] Not the sheet any more: its header line and owner button show no owner for any playlist (the
        // user's decision, MediaMoreBottomSheet.getItemButtons). The page header and list lines still use shownOwners.
        const val GLADIX_SORT_LABEL = "gladix_sort_label"

        /**
         * [2026-12-06] The owners to SHOW for an item: none for your own playlist (isEditable stands for "it's yours", the 1189
         * decision above), otherwise its artists (a playlist's authors, an album's artists). The one "is it mine" check for every
         * place an owner is shown.
         */
        fun EchoMediaItem.Lists.shownOwners(): List<Artist> = if (this is Playlist && isEditable) emptyList() else artists
        const val EXPLICIT_MARK = "🅴 "

        fun EchoMediaItem.secondLine(context: Context): String? {
            fun names(list: List<Artist>) =
                list.map { it.name.trim() }.filter { it.isNotEmpty() }.joinToString(", ").ifEmpty { null }
            fun withE(text: String) = if (isExplicit) "$EXPLICIT_MARK$text" else text
            return when (this) {
                is Album -> {
                    val artistLine = names(artists)
                    if (artistLine == null || extras[GLADIX_SORT_LABEL] == "1") subtitleWithE
                    else withE(releaseDate?.let { "$artistLine • ${it.year}" } ?: artistLine)
                }
                is Playlist -> {
                    // A FeedSort relabel (Date, Tracks) wins here too, as for albums.
                    if (extras[GLADIX_SORT_LABEL] == "1") return subtitleWithE
                    val owner = names(shownOwners())
                    val songs = trackCount?.toInt()?.let {
                        context.unfuckedString(R.plurals.number_songs, R.string.n_songs, it)
                    }
                    listOfNotNull(owner, songs).joinToString(" • ").ifEmpty { null }?.let { withE(it) }
                        ?: subtitleWithE
                }
                else -> subtitleWithE
            }
        }

        // [2026-11-25] The display-only sort marker removed, for anything that leaves the feed (FeedClickListener).
        fun EchoMediaItem.withoutSortLabel(): EchoMediaItem =
            if (GLADIX_SORT_LABEL in extras) copyMediaItem(extras = extras - GLADIX_SORT_LABEL) else this
    }
}