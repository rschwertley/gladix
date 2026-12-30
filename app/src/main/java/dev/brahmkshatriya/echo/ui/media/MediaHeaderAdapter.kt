package dev.brahmkshatriya.echo.ui.media

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.LineHeightSpan
import android.text.style.StyleSpan
import android.text.method.LinkMovementMethod
import android.view.LayoutInflater
import androidx.core.text.HtmlCompat
import androidx.core.text.bold
import androidx.core.text.buildSpannedString
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePaddingRelative
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import android.icu.text.CompactDecimalFormat
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Album.Type.Book
import dev.brahmkshatriya.echo.common.models.Album.Type.Compilation
import dev.brahmkshatriya.echo.common.models.Album.Type.EP
import dev.brahmkshatriya.echo.common.models.Album.Type.LP
import dev.brahmkshatriya.echo.common.models.Album.Type.PreRelease
import dev.brahmkshatriya.echo.common.models.Album.Type.Show
import dev.brahmkshatriya.echo.common.models.Album.Type.Single
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.Date
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.databinding.ItemLineBinding
import dev.brahmkshatriya.echo.databinding.ItemMediaHeaderBinding
import dev.brahmkshatriya.echo.databinding.ItemShelfErrorBinding
import dev.brahmkshatriya.echo.common.helpers.MediaUnavailableException
import dev.brahmkshatriya.echo.extensions.MediaState
import dev.brahmkshatriya.echo.extensions.exceptions.AppException
import dev.brahmkshatriya.echo.ui.common.ExceptionUtils.getFinalTitle
import dev.brahmkshatriya.echo.ui.common.ExceptionUtils.getMessage
import dev.brahmkshatriya.echo.ui.common.FragmentUtils.openFragment
import dev.brahmkshatriya.echo.ui.common.GridAdapter
import dev.brahmkshatriya.echo.ui.feed.viewholders.MediaViewHolder.Companion.shownOwners
import dev.brahmkshatriya.echo.ui.media.MediaFragment.Companion.getBundle
import dev.brahmkshatriya.echo.ui.player.PlayerViewModel
import dev.brahmkshatriya.echo.utils.ui.SimpleItemSpan
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import dev.brahmkshatriya.echo.utils.ui.UiUtils.setTvFocusAfter
import dev.brahmkshatriya.echo.utils.ui.UiUtils.toCompactDurationString
import dev.brahmkshatriya.echo.utils.ui.UiUtils.toTimeString
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimRecyclerAdapter
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimViewHolder

class MediaHeaderAdapter(
    private val listener: Listener,
    private val fromPlayer: Boolean,
) : ScrollAnimRecyclerAdapter<MediaHeaderAdapter.ViewHolder>(), GridAdapter {

    interface Listener {
        fun onRetry(view: View)
        fun onError(view: View, error: Throwable?)
        fun onDescriptionClicked(view: View, extensionId: String?, item: EchoMediaItem?)
        fun openMediaItem(extensionId: String, item: EchoMediaItem)
        fun onFollowClicked(view: View, follow: Boolean)
        fun onSavedClicked(view: View, saved: Boolean)
        fun onLikeClicked(view: View, liked: Boolean)
        fun onPlayClicked(view: View)
        fun onRadioClicked(view: View)
        fun onShareClicked(view: View)
        fun onHideClicked(view: View, hidden: Boolean)
    }

    override val adapter = this
    override fun getSpanSize(position: Int, width: Int, count: Int) = count
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = when (viewType) {
        0 -> Success(parent, listener, fromPlayer)
        1 -> Error(parent, listener)
        2 -> Loading(parent)
        else -> throw IllegalArgumentException("Unknown view type: $viewType")
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        super.onBindViewHolder(holder, position)
        when (holder) {
            is Success -> {
                val state = result?.getOrNull() ?: return
                holder.bind(state, trackHeaderDate(state.extensionId, state.item, trackAlbumDate))
            }

            is Error -> {
                val error = result?.exceptionOrNull() ?: return
                holder.bind(error, extensionName, isAlbum)
            }

            is Loading -> {}
        }
    }

    override fun getItemCount() = 1
    override fun getItemViewType(position: Int) = when (result?.isSuccess) {
        true -> 0
        false -> 1
        null -> 2
    }

    var result: Result<MediaState.Loaded<*>>? = null
        set(value) {
            field = value
            notifyItemChanged(0)
        }

    // For the removed-item state only (Error.bind). Set by MediaDetailsFragment before [result], whose setter re-binds.
    var extensionName: String? = null
    var isAlbum = false

    var trackAlbumDate: Date? = null
        set(value) {
            if (field == value) return
            field = value
            notifyItemChanged(0)
        }

    sealed class ViewHolder(itemView: View) : ScrollAnimViewHolder(itemView)
    class Success(
        parent: ViewGroup,
        private val listener: Listener,
        private val fromPlayer: Boolean,
        private val binding: ItemMediaHeaderBinding = ItemMediaHeaderBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        ),
    ) : ViewHolder(binding.root) {
        // [2026-12-06] configureButtons gives the FIRST visible button in THIS list the text label, so this order picks the
        // labelled button. It is not the layout's order (item_media_header.xml has Save before Play) and is kept that way so
        // the label stays where it was. Hide moved to the end here and in the layout (the user's call).
        val buttons = binding.run {
            listOf(
                followButton, playButton, savedButton, likeButton,
                radioButton, shareButton, hideButton
            )
        }

        init {
            binding.followButton.setOnClickListener {
                listener.onFollowClicked(it, binding.followButton.isChecked)
                it.isEnabled = false
            }
            binding.savedButton.setOnClickListener {
                listener.onSavedClicked(it, binding.savedButton.isChecked)
                it.isEnabled = false
            }
            binding.likeButton.setOnClickListener {
                listener.onLikeClicked(it, binding.likeButton.isChecked)
                it.isEnabled = false
            }
            binding.hideButton.setOnClickListener {
                listener.onHideClicked(it, binding.hideButton.isChecked)
                it.isEnabled = false
            }
            binding.playButton.setOnClickListener {
                listener.onPlayClicked(it)
            }
            binding.radioButton.setOnClickListener {
                listener.onRadioClicked(it)
            }
            // ⚠⚠ SHARE DOES NOT DISABLE ITSELF, UNLIKE THE FOUR TOGGLES ABOVE, AND THE
            // DIFFERENCE IS NOT STYLISTIC. follow/saved/like/hide each fire a MUTATION whose result
            // comes back as new state, and that state refresh is what re-binds and re-enables them at
            // configureButtons(). Share mutates NOTHING, so no refresh follows a tap and no bind is
            // owed - the re-enable simply never runs. Disabling on tap (or on selection) therefore
            // greyed the icon out PERMANENTLY once the user came back from the chooser, which is what
            // was reported. Note playButton directly below is the same shape - non-toggle, no state
            // change - and has never disabled either.
            // ⚠️ AND NOTHING NEEDS THE GUARD NOW. The tap opens a MODAL dialog, so the rapid
            // double-tap it approximated cannot happen while it is up; afterwards a second tap is a
            // deliberate act. The worst a double tap costs is two chooser launches - no mutation, no
            // duplicate write, nothing to undo.
            // ⚠️ AND DO NOT "FIX" THIS BY RE-ENABLING WHEN THE SHARE FINISHES: onShare launches
            // on app.scope and returns immediately, so "finished" is not observable from here. A
            // re-enable right after the callback returns is identical to never disabling, while
            // plumbing a real completion signal back to a RecyclerView holder is disproportionate to a
            // cosmetic guard.
            binding.shareButton.setOnClickListener {
                listener.onShareClicked(it)
            }
        }


        fun configureButtons() {
            val visible = buttons.filter { it.isVisible }
            binding.buttonGroup.isVisible = visible.isNotEmpty()
            val isNotOne = visible.size > 1
            visible.forEachIndexed { index, button ->
                button.isEnabled = true
                if (index == 0 && isNotOne) button.run {
                    updatePaddingRelative(
                        start = if (icon != null) 16.dpToPx(context) else 24.dpToPx(context),
                        end = 24.dpToPx(context)
                    )
                    iconPadding = 8.dpToPx(context)
                    text = contentDescription
                } else button.run {
                    updatePaddingRelative(start = 12.dpToPx(context), end = 12.dpToPx(context))
                    iconPadding = 0
                    text = null
                }
            }
            binding.buttonGroup.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                width = if (isNotOne) ViewGroup.LayoutParams.MATCH_PARENT
                else ViewGroup.LayoutParams.WRAP_CONTENT
                bottomMargin = if (isNotOne) 0 else (-56).dpToPx(binding.root.context)
            }
            // [2026-12-27] A lone button sits beside the text: the -56dp above is its own 48dp plus the 8dp under it, so it adds no
            // height, and the row was only as tall as the text. One line is about 37dp on TV and 27dp on the phone, so the row cut
            // off the bottom of the button (1216, TV, a playlist with only Radio). At least the button's 48dp, which also holds its
            // focus ring; the list adds its usual 8dp below. Two lines of text were already taller, so those pages do not change.
            binding.root.minimumHeight = if (visible.size == 1) LONE_BUTTON_DP.dpToPx(binding.root.context) else 0
            binding.description.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                marginEnd = if (isNotOne) 0 else 48.dpToPx(binding.root.context)
            }
        }

        var clickEnabled = true
        var state: MediaState.Loaded<*>? = null

        fun bind(state: MediaState.Loaded<*>, trackDate: Date?) = with(binding) {
            this@Success.state = state
            followButton.isVisible = state.isFollowed != null
            followButton.isChecked = state.isFollowed ?: false
            followButton.contentDescription = root.context.getString(
                if (state.isFollowed == true) R.string.unfollow else R.string.follow
            )

            savedButton.isVisible = state.isSaved != null && !(state.item is Playlist && state.item.isEditable) && !fromPlayer
            savedButton.isChecked = state.isSaved ?: false
            savedButton.contentDescription = root.context.getString(
                if (state.isSaved == true) R.string.unsave else R.string.save
            )

            likeButton.isVisible = state.isLiked != null && !fromPlayer
            likeButton.isChecked = state.isLiked ?: false
            likeButton.contentDescription = root.context.getString(
                if (state.isLiked == true) R.string.unlike else R.string.like
            )

            hideButton.isVisible = state.isHidden != null
            hideButton.isChecked = state.isHidden ?: false
            hideButton.contentDescription = root.context.getString(
                if (state.isHidden == true) R.string.unhide else R.string.hide
            )

            playButton.isVisible = state.item is Track && !fromPlayer && state.item.isPlayable == Track.Playable.Yes
            radioButton.isVisible = state.showRadio && !fromPlayer
            // !root.context.isTv(): TV has no share targets, so the icon would open an empty
            // chooser. The More sheet's Share row is gated on the same isTv() check; between them
            // there is no way to reach a share action on TV. (fromPlayer already hid this icon on
            // the player, so this line is specifically about TV MEDIA PAGES.)
            shareButton.isVisible =
                state.showShare && !fromPlayer && !root.context.isTv()
            configureButtons()

            explicit.isVisible = state.item.isExplicit
            followers.isVisible = state.followers != null
            followers.text = state.followers?.let {
                val formatter = CompactDecimalFormat.getInstance()
                root.context.getString(R.string.x_followers, formatter.format(it))
            }
            val span =
                root.context.getSpan(true, state.extensionId, state.item, trackDate) { id, item ->
                    clickEnabled = false
                    listener.openMediaItem(id, item)
                    description.post { clickEnabled = true }
                }
            description.text = span
            description.isVisible = span.isNotEmpty()
        }

        init {
            binding.run {
                // TV: room for the focus ring (2026-11-04). The link movement method makes this block focusable, and at
                // its 4dp padding the ring crossed "Album" and the artist's name on 1166. 16dp padding with a -12dp margin
                // keeps the text where it was; the root stops clipping the ring, which now reaches outside it.
                // [CORRECTED 2026-12-22] The root's clipChildren never helped: it lets a child draw outside the CHILD's bounds, while
                // the list still clipped the root itself, so the ring lost its left 12dp (1211 photo). No negative margin now: the
                // box starts at the row's left edge, in line with the track rows' ring, and its text sits 16dp inside. The
                // follower count and Explicit label move with the text (14dp margin plus their own 2dp padding).
                if (root.context.isTv()) {
                    description.updatePaddingRelative(
                        start = 16.dpToPx(root.context), end = 16.dpToPx(root.context), top = 8.dpToPx(root.context)
                    )
                    listOf(followers, explicit).forEach {
                        it.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                            marginStart = 14.dpToPx(root.context)
                        }
                    }
                }
                description.movementMethod = LinkMovementMethod.getInstance()
                description.setOnClickListener {
                    if (clickEnabled) listener.onDescriptionClicked(
                        it,
                        state?.extensionId,
                        state?.item
                    )
                }
            }
        }
    }

    class Error(
        parent: ViewGroup,
        listener: Listener,
        private val binding: ItemShelfErrorBinding = ItemShelfErrorBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        ),
    ) : ViewHolder(binding.root) {
        var throwable: Throwable? = null

        init {
            binding.errorView.setTvFocusAfter(binding.retry)
            binding.errorView.setOnClickListener {
                listener.onError(binding.error, throwable)
            }
            binding.retry.setOnClickListener {
                listener.onRetry(it)
            }
        }

        /**
         * [2026-11-18] A removed item (MediaUnavailableException anywhere in the chain) gets a calm state: "Album not
         * available" / "Not available" and "It may have been removed from <extension>.", with View and Refresh hidden, since
         * neither can help. Every other error keeps the text and both buttons; both are set either way because the holder is
         * recycled. The name is the innermost AppException.Other's (for a Unified page that is the sub-extension, which
         * UnifiedExtension.client wraps first), falling back to [extensionName]. The snackbar path does not come here.
         */
        fun bind(throwable: Throwable, extensionName: String?, isAlbum: Boolean) {
            this.throwable = throwable
            val chain = generateSequence(throwable) { it.cause }.take(MAX_CAUSE_DEPTH).toList()
            val removed = chain.any { it is MediaUnavailableException }
            binding.errorView.isVisible = !removed
            binding.retry.isVisible = !removed
            binding.error.run {
                transitionName = throwable.hashCode().toString()
                text = if (!removed) context.getFinalTitle(throwable) else {
                    val name = chain.filterIsInstance<AppException.Other>().lastOrNull()?.extension?.name
                        ?: extensionName?.takeIf { it.isNotBlank() }
                    val title = context.getString(
                        if (isAlbum) R.string.album_not_available else R.string.not_available
                    )
                    buildSpannedString {
                        bold { append(title) }
                        if (name != null) append("\n").append(context.getString(R.string.may_have_been_removed_from_x, name))
                    }
                }
            }
        }

        private companion object {
            const val MAX_CAUSE_DEPTH = 16
        }
    }

    class Loading(
        parent: ViewGroup,
        binding: ItemLineBinding = ItemLineBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        ),
    ) : ViewHolder(binding.root) {
        init {
            itemView.alpha = 0f
        }
    }

    companion object {
        private const val MAX_DESC_TEXT = 144

        // A header button's full height with its insets (m3expressive_btn_min_height, Material 1.14.0).
        private const val LONE_BUTTON_DP = 48

        // [2026-12-20] A cut description ends "… More" ("..." before), and styleMore paints "More" bold in the accent colour.
        // Not a link: the tap still lands on the description's own click, onDescriptionClicked, which opens the full text in
        // a dialog. The no-break space keeps "More" on the ellipsis's line.
        private const val MORE_JOIN = "\u2026\u00A0"
        private fun String.ellipsize(more: String) = if (length > MAX_DESC_TEXT) {
            substring(0, MAX_DESC_TEXT).trimEnd() + MORE_JOIN + more
        } else this

        private fun Context.styleMore(span: SpannableString) {
            val more = getString(R.string.more)
            val at = span.indexOf(MORE_JOIN + more)
            if (at < 0) return
            val start = at + MORE_JOIN.length
            val end = start + more.length
            val accent = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary, 0)
            span.setSpan(ForegroundColorSpan(accent), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            span.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        /** Makes an empty line [heightPx] tall (LineHeightSpan.Standard needs API 29). */
        private class GapLineSpan(private val heightPx: Int) : LineHeightSpan {
            override fun chooseHeight(
                text: CharSequence, start: Int, end: Int, spanstartv: Int, lineHeight: Int, fm: Paint.FontMetricsInt
            ) {
                fm.ascent = -heightPx
                fm.top = -heightPx
                fm.descent = 0
                fm.bottom = 0
            }
        }

        private const val DIVIDER = " • "
        private fun String.parseHtml(): String {
            return HtmlCompat.fromHtml(this, HtmlCompat.FROM_HTML_MODE_COMPACT)
                .toString().trim()
        }

        /**
         * The date on a track's header. ⚠️ FOR DEEZER, ONLY THE LOADED ALBUM'S (2026-11-04): nothing while it loads or if it
         * fails, and never the song record's own date, which can be a reissue's. "What's the Dillio" read PHYSICAL
         * 2025-07-11 under an album dated 7/18/00, with no ORIGINAL_RELEASE_DATE on the song. Other extensions keep theirs.
         */
        fun trackHeaderDate(extensionId: String, item: EchoMediaItem, albumDate: Date?): Date? =
            if (item !is Track) null
            else if (extensionId == DEEZER_ID) albumDate
            else item.releaseDate

        private const val DEEZER_ID = "deezer"

        fun Context.getSpan(
            compact: Boolean,
            extensionId: String,
            item: EchoMediaItem,
            trackDate: Date? = (item as? Track)?.releaseDate,
            openMediaItem: (String, EchoMediaItem) -> Unit = { a, b -> },
        ): SpannableString = when (item) {
            is EchoMediaItem.Lists -> {
                // [2026-12-06] No owner on your own playlist's page (MediaViewHolder.shownOwners, the 1189 rule).
                val owners = item.shownOwners()
                val madeBy = owners.joinToString(", ") { it.name }
                // [2026-12-21] Where the blank line above an album's artist starts, so it can be shrunk below.
                var artistGapAt = -1
                val span = SpannableString(buildString {
                    val firstRow = when (item) {
                        is Playlist -> listOfNotNull(
                            getString(item.typeInt),
                            item.date?.toString(),
                            item.duration?.toCompactDurationString()
                        ).joinToString(DIVIDER)
                        else -> listOfNotNull(
                            getString(item.typeInt),
                            item.date?.toString(),
                        ).joinToString(DIVIDER)
                    }
                    val secondRow = when (item) {
                        is Album -> ""
                        is Playlist -> ""
                        else -> listOfNotNull(
                            item.toTrackString(this@getSpan),
                            item.duration?.toTimeString()
                        ).joinToString(DIVIDER)
                    }
                    if (firstRow.isNotEmpty()) appendLine(firstRow)
                    if (secondRow.isNotEmpty()) appendLine(secondRow)
                    val desc = item.description?.parseHtml()?.takeIf { it.isNotEmpty() }
                    if (desc != null) {
                        appendLine()
                        appendLine(if (compact) desc.ellipsize(getString(R.string.more)) else desc)
                    }
                    if (madeBy.isNotEmpty()) {
                        if (item is Album) {
                            artistGapAt = length
                            appendLine()
                        }
                        appendLine(madeBy)
                    }
                    if (item.label != null) {
                        appendLine()
                        appendLine(item.label)
                    }
                }.trimEnd('\n').trimStart('\n'))
                // [2026-12-21] Phone: that blank line (Jun 14, "album metadata" spacing) became a 22sp gap with the 16sp/22sp
                // text, so it is about 8dp now. The page header's lineHeight adds its own ~3sp to every line, this one too,
                // hence 5dp there and 8dp in the full-description dialog. TV keeps the whole line.
                // [CORRECTED 2026-12-26] TV has the same small gap now.
                if (artistGapAt >= 0) span.setSpan(
                    GapLineSpan((if (compact) 5 else 8).dpToPx(this)),
                    artistGapAt, artistGapAt + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                val madeByIndex = span.indexOf(madeBy)
                owners.forEach {
                    val start = span.indexOf(it.name, madeByIndex)
                    if (start != -1) {
                        val end = start + it.name.length
                        val clickableSpan = SimpleItemSpan(this) {
                            openMediaItem(extensionId, it)
                        }
                        span.setSpan(
                            clickableSpan, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                }
                span
            }

            is Artist -> {
                val desc = if (compact) item.bio?.parseHtml()?.ellipsize(getString(R.string.more))
                    else item.bio?.parseHtml()
                SpannableString(desc ?: "")
            }

            is Track -> {
                SpannableString(buildString {
                    val casualRow = listOfNotNull(
                        item.duration?.toTimeString(),
                        trackDate?.toString()
                    ).joinToString(DIVIDER)
                    if (casualRow.isNotEmpty()) appendLine(casualRow)

                    val notPlayable = item.playableString(this@getSpan)
                    if (!notPlayable.isNullOrEmpty()) {
                        appendLine()
                        appendLine(notPlayable)
                    }

                    val desc = item.description?.parseHtml()
                    if (desc != null) {
                        appendLine()
                        appendLine(if (compact) desc.ellipsize(getString(R.string.more)) else desc)
                    }

                    val writtenBy = item.extras["CONTRIB_AUTHOR"]
                    val contribs = listOf(
                        "CONTRIB_AUTHOR" to "WRITTEN BY",
                        "CONTRIB_COMPOSER" to "COMPOSED BY",
                        "CONTRIB_PRODUCER" to "PRODUCED BY",
                        "CONTRIB_ENGINEER" to "ENGINEER"
                    ).mapNotNull { (key, label) ->
                        val names = item.extras[key]
                        if (names.isNullOrEmpty()) return@mapNotNull null
                        if (key == "CONTRIB_COMPOSER" && names == writtenBy) return@mapNotNull null
                        label to names
                    }
                    if (contribs.isNotEmpty()) {
                        appendLine()
                        contribs.forEachIndexed { idx, (label, names) ->
                            if (idx > 0) appendLine()
                            appendLine(label)
                            appendLine(names)
                        }
                    }

                    val genres = item.genres.joinToString(", ")
                    val isrc = item.isrc
                    val albumLabel = item.album?.label
                    val discTrack = listOfNotNull(
                        item.albumDiscNumber?.let { getString(R.string.disc_number_n, it) },
                        item.albumOrderNumber?.let { getString(R.string.album_order_n, it) }
                    ).joinToString(DIVIDER)
                    val specs = listOfNotNull(
                        if (genres.isNotEmpty()) "GENRE" to genres else null,
                        if (isrc != null) "ISRC" to isrc else null,
                        if (albumLabel != null) "LABEL" to albumLabel else null,
                        if (discTrack.isNotEmpty()) "DISC / TRACK" to discTrack else null
                    )
                    if (specs.isNotEmpty()) {
                        appendLine()
                        specs.forEachIndexed { idx, (specLabel, specValue) ->
                            if (idx > 0) appendLine()
                            appendLine(specLabel)
                            appendLine(specValue)
                        }
                    }
                }.trimStart('\n').trimEnd('\n'))
            }
        }.also { if (compact) styleMore(it) }

        fun Context.unfuckedString(
            numberStringId: Int, nStringId: Int, count: Int,
        ) = runCatching {
            resources.getQuantityString(numberStringId, count, count)
        }.getOrNull() ?: getString(nStringId, count)

        fun Fragment.getMediaHeaderListener(viewModel: MediaDetailsViewModel) = object : Listener {
            override fun onRetry(view: View) {
                viewModel.refresh()
            }

            override fun onError(view: View, error: Throwable?) {
                error ?: return
                requireActivity().getMessage(error, view).action?.handler?.invoke()
            }

            override fun openMediaItem(extensionId: String, item: EchoMediaItem) {
                openFragment<MediaFragment>(null, getBundle(extensionId, item, false))
            }

            override fun onFollowClicked(view: View, follow: Boolean) {
                viewModel.followItem(follow)
            }

            override fun onSavedClicked(view: View, saved: Boolean) {
                // [2026-11-26] Deezer playlists and albums no longer come here: they have the heart (onLikeClicked), with no
                // confirm, by decision (Deezer's app unfavourites with one tap; the Oct 30 rule: the filled heart is the
                // confirmation). This confirm still applies to extensions whose playlists use Save.
                if (!saved) {
                    val item = viewModel.itemResultFlow.value?.getOrNull()?.item
                    if (item is Playlist && !item.isEditable) {
                        MaterialAlertDialogBuilder(requireContext())
                            .setMessage(getString(R.string.remove_from_library_confirm, item.title))
                            .setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.remove) { _, _ -> viewModel.saveToLibrary(false) }
                            .show()
                        return
                    }
                }
                viewModel.saveToLibrary(saved)
            }

            override fun onLikeClicked(view: View, liked: Boolean) {
                viewModel.likeItem(liked)
            }

            override fun onHideClicked(view: View, hidden: Boolean) {
                viewModel.hideItem(hidden)
            }

            override fun onPlayClicked(view: View) {
                val (extensionId, item, loaded) = viewModel.getItem() ?: return
                val vm by activityViewModels<PlayerViewModel>()
                vm.play(extensionId, item, loaded)
            }

            override fun onRadioClicked(view: View) {
                val (extensionId, item, loaded) = viewModel.getItem() ?: return
                val vm by activityViewModels<PlayerViewModel>()
                vm.radio(extensionId, item, loaded)
            }

            override fun onShareClicked(view: View) {
                // view.context is the Activity-backed context the header is attached to. No enabled-
                // state bookkeeping - see the click listener's note for why this button never disables.
                viewModel.shareWithChoice(view.context)
            }

            override fun onDescriptionClicked(
                view: View, extensionId: String?, item: EchoMediaItem?,
            ) {
                item ?: return
                extensionId ?: return
                val context = requireContext()
                var dialog: AlertDialog? = null
                val builder = MaterialAlertDialogBuilder(context)
                builder.setTitle(item.title)
                val date = trackHeaderDate(extensionId, item, viewModel.trackAlbumDate.value)
                builder.setMessage(context.getSpan(false, extensionId, item, date) { m, n ->
                    openMediaItem(m, n)
                    dialog?.dismiss()
                })
                builder.setPositiveButton(getString(R.string.okay)) { d, _ ->
                    d.dismiss()
                }
                dialog = builder.create()
                dialog.show()
                val text = dialog.findViewById<TextView>(android.R.id.message)!!
                text.movementMethod = LinkMovementMethod.getInstance()
            }
        }

        val EchoMediaItem.Lists.typeInt
            get() = when (this) {
                is Album -> when (type) {
                    PreRelease -> R.string.pre_release
                    Single -> R.string.single
                    EP -> R.string.ep
                    LP -> R.string.lp
                    Compilation -> R.string.compilation
                    Show -> R.string.show
                    Book -> R.string.book
                    null -> R.string.album
                }

                is Playlist -> R.string.playlist
                is Radio -> R.string.radio
            }

        fun EchoMediaItem.Lists.toTrackString(context: Context) = context.run {
            val tracks = trackCount?.toInt()
            if (tracks != null) {
                when (type) {
                    PreRelease, Single, EP, LP, Compilation -> unfuckedString(
                        R.plurals.number_songs, R.string.n_songs, tracks
                    )

                    Show -> unfuckedString(
                        R.plurals.number_episodes, R.string.n_episodes, tracks
                    )

                    Book -> unfuckedString(
                        R.plurals.number_chapters, R.string.n_chapters, tracks
                    )

                    null -> unfuckedString(
                        R.plurals.number_tracks, R.string.n_tracks, tracks
                    )
                }
            } else null
        }

        fun Track.playableString(context: Context) = when (val play = isPlayable) {
            is Track.Playable.No -> context.getString(R.string.not_playable_x, play.reason)
            Track.Playable.Yes -> null
            Track.Playable.RegionLocked -> context.getString(R.string.unavailable_in_your_region)
            Track.Playable.Unreleased -> if (releaseDate != null) context.getString(
                R.string.releases_on_x, releaseDate.toString()
            ) else context.getString(R.string.not_yet_released)
        }
    }
}