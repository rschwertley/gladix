package dev.brahmkshatriya.echo.playback.renderer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.graphics.drawable.toBitmapOrNull
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.ListenableFuture
import dev.brahmkshatriya.echo.common.models.ImageHolder
import dev.brahmkshatriya.echo.utils.CoroutineUtils.futureCatching
import dev.brahmkshatriya.echo.utils.Serializer.toData
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadDrawable
import dev.brahmkshatriya.echo.utils.image.ImageUtils.playerCoverPx
import kotlinx.coroutines.CoroutineScope

@UnstableApi
class PlayerBitmapLoader(
    val context: Context,
    private val scope: CoroutineScope
) : BitmapLoader {

    override fun supportsMimeType(mimeType: String) = true

    // [2026-12-07] Embedded art (an ID3 APIC picture: Media3's BitmapLoader.loadBitmapFromMetadata prefers artworkData over
    // artworkUri) decoded at most playerCoverPx on its long edge, by a power-of-two inSampleSize. Was decodeByteArray with no
    // options, so a 3000 px picture decoded at 3000 px; MediaSession's SizeLimited loader scales only AFTER this decode.
    // Not through Coil, so no memory-cache key to share; just bounded. See ImageUtils.playerCoverPx.
    override fun decodeBitmap(data: ByteArray) = scope.futureCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        val target = playerCoverPx()
        var sample = 1
        while (longest / sample > target) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: error("Failed to decode bitmap")
    }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> = scope.futureCatching {
        val cover = uri.getQueryParameter("actual_data")!!.toData<ImageHolder>().getOrThrow()
        // [2026-11-26] A resource image (the art_music placeholder, MediaItemUtils.toMetaData) skips Coil's memory cache: its key
        // ignores the theme, so this service-themed note was served to the UI's no-cover rows (dark on History). Drawn the
        // same way as before, so the car, notification and lock screen look unchanged. Network covers are cached as before.
        // [CORRECTED 2026-11-29] The placeholder is art_music_session now, with fixed colours and no theme attribute, so the
        // theme leak cannot happen with it. The skip stays for any other resource image.
        cover.loadDrawable(context, skipMemoryCacheForResources = true, sizePx = playerCoverPx())?.toBitmapOrNull()
            ?: error("Failed to load bitmap of $cover")
    }
}