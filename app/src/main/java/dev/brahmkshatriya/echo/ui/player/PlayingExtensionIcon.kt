package dev.brahmkshatriya.echo.ui.player

import android.widget.ImageView
import androidx.core.content.res.ResourcesCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.MusicExtension
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadAsCircle
import kotlinx.coroutines.launch

/**
 * [2026-12-25] Shows in [icon] the icon of the extension [item] plays from (a Unified song's stamped sub-extension, see
 * PlayerViewModel.getPlayingExtension), or [fallback] when it has none. Shared by both full-screen players; moved here unchanged
 * from PlayerFragment.applyCurrent. [onExtension] gets the extension, null when it is not installed, on every call that is still
 * for the current song: the phone makes the icon tappable there, TV does not use it.
 *
 * The view's tag drops a lookup that finishes after the next song's.
 */
fun Fragment.showPlayingExtension(
    icon: ImageView,
    viewModel: PlayerViewModel,
    item: MediaItem,
    fallback: Int,
    onExtension: (MusicExtension?) -> Unit = {},
) {
    icon.tag = item.mediaId
    lifecycleScope.launch {
        val extension = viewModel.getPlayingExtension(item.extensionId, item.track)
        if (icon.tag != item.mediaId) return@launch
        onExtension(extension)
        // [2026-11-09] Not reloaded when the extension shown is the same one (every play/pause re-runs this). Coil
        // delivers the 32dp placeholder before the image (coil 3.6.3 RealImageLoader.execute, onStart before the
        // chain), so a reload swapped the drawable's size twice, and ImageView.setImageDrawable requests a layout on a
        // size change. That re-measured the toolbar, which re-measures the centred "Playing from" subtitle at two widths
        // (MaterialToolbar 1.14.0 layoutTitleCenteredHorizontally) and restarted its marquee. Keyed on the resolved
        // extension, so a Unified stamp or a song from another extension still reloads; a view tag, so a recreated
        // view starts empty. The placeholder stays: it is what resets the slot for an extension with no icon.
        val shownKey = extension?.id ?: ""
        if (icon.getTag(R.id.extensionIcon) == shownKey) return@launch
        icon.setTag(R.id.extensionIcon, shownKey)
        extension?.metadata?.icon.loadAsCircle(icon, fallback) {
            // Only overwrite on a real image: a null delivery must leave the XML fallback in place
            // rather than blanking the slot.
            // [CORRECTED 2026-11-24] A null delivery now paints the fallback rather than leaving the slot as it is, which could be
            // a previous extension's icon (it never blanks the slot either). And a late load for a different extension does not
            // paint: loadAsCircle's lambda target is never cancelled by a newer load, the same last-one-paints shape as the mini
            // bar cover in PlayerFragment.applyCurrent, and this view changes with the extension while the app can be in the
            // background. Keyed on the shownKey tag above, so a load for the extension still shown paints as before.
            if (icon.getTag(R.id.extensionIcon) != shownKey) return@loadAsCircle
            icon.setImageDrawable(it ?: ResourcesCompat.getDrawable(icon.resources, fallback, icon.context.theme))
        }
    }
}
