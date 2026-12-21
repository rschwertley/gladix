package dev.brahmkshatriya.echo.ui.feed.viewholders

import dev.brahmkshatriya.echo.utils.ui.UiUtils.setTvRowButtons
import android.graphics.drawable.Animatable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.databinding.ItemShelfVideoBinding
import dev.brahmkshatriya.echo.playback.PlayerState
import dev.brahmkshatriya.echo.playback.PlayerState.Current.Companion.isPlaying
import dev.brahmkshatriya.echo.ui.feed.FeedClickListener
import dev.brahmkshatriya.echo.ui.feed.FeedType
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.icon
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.placeHolder
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.subtitle
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadInto
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dimIfUnplayable
import dev.brahmkshatriya.echo.utils.ui.UiUtils.setTvRowRing
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import androidx.core.view.updatePadding
import androidx.core.view.updateLayoutParams

class VideoViewHolder(
    parent: ViewGroup,
    listener: FeedClickListener,
    getAllTracks: (FeedType) -> Pair<List<Track>, Int>,
    private val binding: ItemShelfVideoBinding = ItemShelfVideoBinding.inflate(
        LayoutInflater.from(parent.context), parent, false
    )
) : FeedViewHolder<FeedType.Video>(binding.root) {

    var feed: FeedType.Video? = null

    init {
        binding.artistCover.clipToOutline = true
        binding.cover.clipToOutline = true
        // [2026-12-21] TV: the row ring (UiUtils.setTvRowRing), with 12dp above and below so it clears the cover and the
        // text, and no -20dp side margins, as the TV item_shelf_media: they ran the row under its neighbour and hid the ring.
        if (binding.root.context.isTv()) binding.root.run {
            setTvRowRing()
            updatePadding(top = 12.dpToPx(context), bottom = 12.dpToPx(context))
            updateLayoutParams<ViewGroup.MarginLayoutParams> {
                marginStart = 0
                marginEnd = 0
            }
        }
        // TV: Right moves from the row into the more button - see UiUtils.setTvRowButtons.
        binding.root.setTvRowButtons(listOf(binding.more))
        binding.root.setOnClickListener {
            val track = feed?.item
            if (track?.isPlayable != Track.Playable.Yes) {
                listener.onUnplayableClicked(track)
                return@setOnClickListener
            }
            val (tracks, pos) = getAllTracks(feed!!)
            listener.onTracksClicked(it, feed?.extensionId, feed?.context, tracks, pos)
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
    }

    override fun bind(feed: FeedType.Video) = with(binding) {
        this@VideoViewHolder.feed = feed
        val track = feed.item
        title.text = track.title
        val sub = track.subtitle(root.context, showNotPlayable = false)
        subtitle.text = sub
        subtitle.isVisible = !sub.isNullOrBlank()
        track.cover.loadInto(binding.cover, track.placeHolder)
        val artist = track.artists.firstOrNull()
        artist?.cover.loadInto(binding.artistCover, artist?.icon)
        artistCover.isVisible = artist != null
        dimIfUnplayable(track, cover, artistCover, title, subtitle)
    }

    override fun onCurrentChanged(current: PlayerState.Current?) {
        val isPlaying = current.isPlaying(feed?.item?.id)
        binding.isPlaying.isVisible = isPlaying
        (binding.isPlaying.icon as Animatable).start()
    }
}