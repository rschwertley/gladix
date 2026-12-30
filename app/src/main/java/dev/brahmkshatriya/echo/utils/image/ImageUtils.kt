package dev.brahmkshatriya.echo.utils.image

import android.content.Context
import android.content.res.Resources
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.toColorInt
import androidx.lifecycle.findViewTreeLifecycleOwner
import coil3.Image
import coil3.asDrawable
import coil3.fetch.Fetcher
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.request.error
import coil3.request.lifecycle
import coil3.request.placeholder
import coil3.request.target
import coil3.request.transformations
import coil3.size.Precision
import coil3.size.Scale
import coil3.transform.CircleCropTransformation
import coil3.transform.Transformation
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.ImageHolder
import dev.brahmkshatriya.echo.common.models.ImageHolder.Companion.toImageHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers

object ImageUtils {

    private fun <T> tryWith(print: Boolean = false, block: () -> T): T? {
        return try {
            block()
        } catch (e: Throwable) {
            if (print) e.printStackTrace()
            null
        }
    }

    // CancellationException MUST propagate. Swallowing it (the old `catch (e: Throwable)` alone) breaks
    // structured concurrency: the suspension point returns null *normally* in an already-cancelled
    // coroutine, so the caller's tail keeps running after its scope died. That is exactly how
    // PlayerTvFragment.configureColors reached requireContext() on a fragment whose lifecycleScope had
    // already been cancelled by activity recreation (Fragment.performDestroy → DESTROYED → scope cancel
    // precedes performDetach → mHost = null, so the throw proves the resume happened post-cancellation).
    //
    // It also makes null MEANINGFUL again: callers can now treat null as "no image / load failed" — the
    // case that legitimately paints a default — without conflating it with "we were cancelled", which
    // previously let a dying fragment write nulls into activity-scoped state (uiViewModel.playerColors)
    // that outlives it.
    //
    // Secondary benefit: the old path also ran e.printStackTrace() on every cancellation (print defaults
    // to true and neither caller overrides it), so routine cancellations — feed scrolling, flow transforms
    // — spammed System.err with JobCancellationException lines carrying no stack (kotlinx sets an empty
    // stack unless kotlinx.coroutines.debug is on). That noise goes away.
    //
    // Deliberately NOT applied to the non-suspend tryWith above: no coroutine, nothing to cancel.
    private suspend fun <T> tryWithSuspend(print: Boolean = true, block: suspend () -> T): T? {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (print) e.printStackTrace()
            null
        }
    }

    private fun View.enqueue(builder: ImageRequest.Builder) =
        context.imageLoader.enqueue(builder.build())

    // [2026-11-29] [onError]: called when the load ends in an error (Coil's request listener), so a caller that loads once per
    // item can let the next update try again (MainActivity.setupTvMiniPlayer). Null for every other call site, which keeps them
    // unchanged. A null cover with a placeholder is not an error: createRequest makes the placeholder its data, so it succeeds.
    fun ImageHolder?.loadInto(
        imageView: ImageView, placeholder: Int? = null, errorDrawable: Int? = null,
        onError: (() -> Unit)? = null,
    ) = tryWith {
        val request = createRequest(imageView.context, placeholder, errorDrawable)
        if (onError != null) request.listener(onError = { _, _ -> onError() })
        request.target(imageView)
        imageView.enqueue(request)
    }

    // Rounds the DECODED bitmap on its ACTUAL edges after scaling the cover DOWN to FIT (see
    // FitRoundedCornersTransformation) — nothing is cropped, and the rounding lands on the cover itself
    // rather than the view rect. (A ShapeableImageView shape only rounds the view rect, so a
    // fitCenter/letterboxed cover would keep square corners with the shape rounding empty letterbox space;
    // and Coil's own RoundedCornersTransformation fills-and-crops. This does neither.) Used by the TV
    // full-screen cover (radius matches @style/TvCoverShape).
    // [2026-12-26] [standIn]: what the view shows until the cover arrives, and keeps if it fails, instead of [placeholder].
    // [onDone]: true once the cover is in, false on a failure; never for a load a newer one replaced (Coil cancels that).
    fun ImageHolder?.loadRoundedInto(
        imageView: ImageView, cornerRadiusDp: Float, placeholder: Int? = null,
        standIn: Drawable? = null, onDone: ((loaded: Boolean) -> Unit)? = null,
    ) = tryWith {
        val radiusPx = cornerRadiusDp * imageView.resources.displayMetrics.density
        val request = createRequest(
            imageView.context, placeholder, null, FitRoundedCornersTransformation(radiusPx)
        )
        if (standIn != null) request.placeholder(standIn).error(standIn)
        if (onDone != null) request.listener(
            onError = { _, _ -> onDone(false) },
            onSuccess = { _, _ -> onDone(true) },
        )
        request.target(imageView)
        imageView.enqueue(request)
    }

    // [2026-11-08] A feed cover in its square box: see FitSquareCoverTransformation. Used by MediaViewHolder.applyCover only.
    fun ImageHolder?.loadFittedInto(
        imageView: ImageView, placeholder: Int?, radiusPx: Float
    ) = tryWith {
        val request = createRequest(
            imageView.context, placeholder, null, FitSquareCoverTransformation(radiusPx)
        )
        request.target(imageView)
        imageView.enqueue(request)
    }

    /**
     * [2026-12-21] A playlist's 2x2 collage (CoverCollage) into its cover view, or [normalCover] when it has none or a tile
     * fails. The view rounds it like the cover it replaces: every caller's cover is clipped by its box, card or shape, so
     * there is no corner transformation here, and with none the memory-cache key carries no size (see playerCoverPx): a collage
     * is built once and then reused by every view of the same size or smaller.
     * RECYCLED ROWS: the target is the ImageView itself, so the next load for that view cancels this one, tiles included, and
     * a cancelled load calls neither the target nor onError (Coil 3.6.3, RealImageLoader.execute). So no tag is needed, unlike
     * loadWithThumb. [normalCover] must also load into [imageView] for the same reason.
     */
    // [2026-12-30] And a playlist's finished cover (FinishedCover), before either. [namePx]: for the big covers, the size its name is
    // written at (NAME_CARD_PX, NAME_PAGE_PX); null shows it without the name.
    fun EchoMediaItem.loadCollageOr(
        imageView: ImageView, placeholder: Int, namePx: Int? = null, normalCover: () -> Unit
    ) {
        FinishedCover.of(this)?.takeUnless { failedRecently(it.url) }?.let { finished ->
            tryWith {
                val request = finishedRequest(imageView.context, finished)
                val name = finished.name
                if (name != null && namePx != null)
                    request.size(namePx).precision(Precision.INEXACT)
                        .transformations(FinishedCover.NameTransformation(name, namePx))
                imageView.enqueue(
                    request.placeholder(placeholder).error(placeholder)
                        .listener(onError = { _, _ ->
                            failedCollages.put(finished.url, SystemClock.elapsedRealtime())
                            normalCover()
                        })
                        .target(imageView)
                )
            }
            return
        }
        val collage = CoverCollage.of(this)
        if (collage == null || failedRecently(collage.cacheKey)) return normalCover()
        tryWith {
            val factory = Fetcher.Factory<CoverCollage> { data, options, loader ->
                CoverCollage.CollageFetcher(data, options, loader)
            }
            imageView.enqueue(
                ImageRequest.Builder(imageView.context)
                    .data(collage)
                    .fetcherFactory(factory)
                    .memoryCacheKey(collage.cacheKey)
                    .placeholder(placeholder)
                    .error(placeholder)
                    .listener(onError = { _, _ ->
                        failedCollages.put(collage.cacheKey, SystemClock.elapsedRealtime())
                        normalCover()
                    })
                    .target(imageView)
            )
        }
    }

    // A collage that failed is not tried again on every bind, which would flash the placeholder each time.
    private val failedCollages = LruCache<String, Long>(64)
    private const val COLLAGE_RETRY_MS = 60_000L
    private fun failedRecently(key: String) =
        failedCollages.get(key)?.let { SystemClock.elapsedRealtime() - it < COLLAGE_RETRY_MS } == true

    const val NAME_CARD_PX = 540
    const val NAME_PAGE_PX = 1080

    // Both keys without the signature, so a new one finds the same image. A stored image is shown after the address has run out too.
    private fun finishedRequest(context: Context, cover: FinishedCover) =
        ImageRequest.Builder(context).data(cover.url).diskCacheKey(cover.key).memoryCacheKey(cover.key)

    /** [2026-12-30] The picture a page takes its gradient from: the finished cover, or the item's own background as before. */
    fun EchoMediaItem.loadBackdrop(view: View, onDrawable: (Drawable?) -> Unit) {
        fun usual() { background.loadWithThumb(view) { onDrawable(it) } }
        val finished = FinishedCover.of(this)?.takeUnless { failedRecently(it.url) } ?: return usual()
        tryWith {
            view.enqueue(
                finishedRequest(view.context, finished)
                    .size(BLUR_INPUT_PX).precision(Precision.INEXACT).memoryCachePolicy(CachePolicy.READ_ONLY)
                    .target({}, { usual() }, { onDrawable(it.asDrawable(view.resources)) })
            )
        }
    }

    // One tile, for CoverCollage.CollageFetcher only: built like any cover, so it finds the same image on disk.
    internal fun collageTile(context: Context, url: String, px: Int) =
        url.toImageHolder().createRequest(context, null, null)
            .size(px).scale(Scale.FILL).precision(Precision.INEXACT)
            .memoryCachePolicy(CachePolicy.READ_ONLY)
            .interceptorCoroutineContext(Dispatchers.IO)
            .build()

    /**
     * [2026-12-22] The first of [covers] already in the memory cache, at ANY size, or null. For the players' stand-in while the
     * full-size cover loads: the row just tapped usually has the song's cover, but under its own key (its transformations and
     * size are in Coil's key extras, 3.6.3 imageRequests.kt and MemoryCacheService.newCacheKey), so the player's request misses it.
     * So the entries are matched on the image's address alone and the largest one is taken.
     * ⚠ The blurred background and the round copies sit under the same address. Only the plain image, the square crop and the
     * feed's fitted cover are taken; any other transformation is skipped, a future one included.
     * A stand-in only: the player's own request still follows and replaces it. A file:// cover never matches (Coil puts the
     * file's date in its key), so it goes on to the next choice. Nothing is decoded here, so it is cheap on the main thread.
     */
    fun findInMemory(context: Context, vararg covers: ImageHolder?): Drawable? = runCatching {
        val cache = context.imageLoader.memoryCache ?: return@runCatching null
        val addresses = covers.mapNotNull { it?.address }.distinct()
        if (addresses.isEmpty()) return@runCatching null
        val entries = cache.keys.filter { it.key in addresses && it.isWholeCover() }
        addresses.firstNotNullOfOrNull { address ->
            entries.filter { it.key == address }.mapNotNull { cache[it]?.image }
                .maxByOrNull { it.width.toLong() * it.height }
        }?.asDrawable(context.resources)
    }.getOrNull()

    // What createRequest passes as data, as Coil's UriKeyer writes it into the key.
    private val ImageHolder.address
        get() = when (this) {
            is ImageHolder.NetworkRequestImageHolder -> request.url
            is ImageHolder.ResourceUriImageHolder -> uri
            else -> null
        }

    // "coil#transformations" holds "0:<cacheKey>, 1:<cacheKey>" (coil 3.6.3 imageRequests.kt:42-48); absent for a plain load.
    private fun MemoryCache.Key.isWholeCover() = extras["coil#transformations"].orEmpty().split(", ").all {
        val name = it.substringAfter(':')
        name.isEmpty() || name == squareCrop.cacheKey || FitSquareCoverTransformation.isKey(name)
    }

    fun ImageHolder.getCachedDrawable(context: Context): Drawable? {
        val key = diskId ?: return null
        return context.imageLoader.diskCache?.openSnapshot(key)?.use {
            Drawable.createFromPath(it.data.toFile().absolutePath)
        }
    }

    /**
     * [2026-12-07] ONE SIZE FOR EVERY PLAYER COVER REQUEST: the screen's long edge, at most PLAYER_COVER_MAX_PX. Passed as
     * sizePx by the full player (PlayerTrackAdapter), the mini bar (PlayerFragment.applyCurrent), the warm-up
     * (warmMemoryCache), Media3 (PlayerBitmapLoader) and the widget (PlayerCallback), so they share ONE memory-cache entry.
     * ⚠⚠ THEY MUST MOVE TOGETHER. Coil 3.6.3's memory-cache key carries no size unless the request has transformations
     * (MemoryCacheService.newCacheKey, MemoryCacheService.kt:60-66), so a sized and a full-size (SizeResolver.ORIGINAL)
     * request for one cover share ONE key: the full-size one rejects the smaller entry (isCacheValueValidForSize, :127 and
     * :190), decodes again at full size and replaces it, on every song. A leftover full-size player request undoes this.
     * A cover with ImageHolder.crop gets a square-crop transformation, so its key DOES carry the size: one more reason
     * every site uses the same number.
     * Before this, every player request was SizeResolver.ORIGINAL (the lambda target's default, see loadWithThumb), so a
     * 3000 px embedded or server cover decoded at 3000 px several times per song. allowHardware(false) puts those pixels
     * in native memory (MainApplication's memory-cache note).
     */
    // The DISPLAY's metrics (Resources.getSystem), not a context's: in split screen an Activity's metrics are its window's, so
    // the UI and the service would ask for different sizes and replace each other's entry.
    fun playerCoverPx(): Int {
        val metrics = Resources.getSystem().displayMetrics
        return minOf(maxOf(metrics.widthPixels, metrics.heightPixels), PLAYER_COVER_MAX_PX)
    }

    private const val PLAYER_COVER_MAX_PX = 1080

    // [2026-12-07] INEXACT, not the EXACT Coil picks for an explicit size with a lambda target (RequestService.android.kt:133-150):
    // EXACT upscales a smaller source to the size (BitmapFactoryDecoder.kt:154-157), so a Deezer cover at its default 480 px
    // would decode to 1080 px. INEXACT never upscales, and its cache rule (MemoryCacheService.kt:127, :190) lets one entry
    // at or above the size serve every request for it. Null leaves the request as it was (SizeResolver.ORIGINAL).
    private fun ImageRequest.Builder.playerSize(sizePx: Int?) = apply {
        if (sizePx != null) size(sizePx).precision(Precision.INEXACT)
    }

    fun <T : View> ImageHolder?.loadWithThumb(
        view: T, thumbnail: Drawable? = null,
        error: Int? = null,
        // [2026-12-07] playerCoverPx at the player's sites; null (full size) elsewhere. See playerCoverPx.
        sizePx: Int? = null,
        // Invoked ONLY for a real terminal outcome from Coil (success or error), never for the
        // synchronous thumbnail pre-set below. `onDrawable` cannot tell the two apart — it fires for
        // both — which is exactly how a caller ends up recording "this load completed" on the strength
        // of a cached thumbnail or a placeholder. A caller that keeps completion state (PlayerTrackAdapter
        // gates its cover block on lastBoundMediaId and its retry on coverDrawable) must key that state
        // off THIS callback. Null for every other call site, which keeps them byte-identical.
        // Note a cancelled request invokes NEITHER: RealImageLoader.execute passes request.target on the
        // success and error branches but not on the CancellationException branch, so a cancelled load
        // leaves the view untouched and no bookkeeping is recorded — which is the correct outcome, since
        // the caller's retry path must stay armed.
        onDelivered: (T.(Drawable?) -> Unit)? = null,
        onDrawable: T.(Drawable?) -> Unit
    ) = tryWith(true) {
        tryWith(false) { onDrawable(view, thumbnail) }
        val request = createRequest(view.context, null, error).playerSize(sizePx)
        fun setDrawable(image: Image?) {
            val drawable = image?.asDrawable(view.resources)
            tryWith(false) { onDrawable(view, drawable) }
            tryWith(false) { onDelivered?.invoke(view, drawable) }
        }
        request.target({}, ::setDrawable, ::setDrawable)
        // ⚠️ NO PER-VIEW COALESCING. This applies to EVERY loadWithThumb call site in the app.
        // Coil disposes the previous request for a view in ViewTargetRequestDelegate.start(), via
        // target.view.requestManager.setRequest(this) - that is what makes "last request wins" true for a
        // normal ImageView load. Our lambda target takes the LifecycleRequestDelegate branch instead,
        // which never touches requestManager. So multiple requests can target the SAME ImageView at once,
        // none cancels another, and DELIVERY ORDER IS NOT GUARANTEED: whichever finishes last paints.
        // This was an unweighed cost of choosing the lambda target for SizeResolver.ORIGINAL and to skip
        // ViewTargetRequestDelegate.assertActive()'s isAttachedToWindow check (see below) - both of which
        // we do want. Callers that reuse a view across items MUST guard their own paint callback against
        // a superseded load; PlayerTrackAdapter does this with pendingMediaId. If you add a call site that
        // paints into a recycled or reused view, it needs the same guard.
        // [CORRECTED 2026-11-13] "PlayerTrackAdapter does this" was the only guarded site, and one reused view was not: the
        // full-screen player's Ken Burns background (loadBlurred(cover), from PlayerFragment.loadCurrentBackground) has the
        // same lambda target and lifecycle, so every song change with the screen off parked a load and at wake the last to
        // finish painted, a previous song's art (1179, natural timeout). It is guarded now too: loadBlurred's shouldPaint,
        // passed `lastBlurredItemId == itemId`. The guarded call sites are PlayerTrackAdapter and that background.
        // [CORRECTED 2026-11-24] Two more are guarded: the mini bar cover (FragmentPlayerBinding.applyCurrent, a mediaId tag on
        // collapsedTrackCover; 1187, a song with no cover kept the previous song's art) and the full player's toolbar extension
        // icon (same function, the shownKey tag). loadAsCircle has the same lambda target and the same exposure. Four of its sites
        // paint into a reused view and are DELIBERATELY left unguarded (the user's decision, 2026-11-24): DownloadsAdapter's
        // extensionIcon, ExtensionsAddListAdapter, ExtensionAdapter and LyricsFragment's menu icon. They change only while on
        // screen, where a load finishes almost at once, and extension icons are cached. Add a guard if one shows a wrong icon.
        //
        // This load is ENQUEUED and its target is a lambda, NOT a ViewTarget, so
        // RequestService.requestDelegate takes the `request.lifecycle ?: findLifecycle()` branch and
        // findLifecycle resolves from the request CONTEXT (view.context -> the Activity).
        // RealImageLoader.execute then awaitStarted()s on that Lifecycle for every enqueued request, so
        // a cover enqueued while the Activity is STOPPED (screen off) does not execute at all until
        // ON_START — deferrals of several minutes were measured. Callers must not treat "enqueued" as
        // "will arrive soon"; that is what onDelivered above exists for.
        // The lambda target also means resolveSizeResolver() returns SizeResolver.ORIGINAL rather than
        // ViewSizeResolver(view), so these loads do NOT stall on a view that measures 0x0 (GONE or
        // not yet laid out) the way a ViewTarget load would.
        // [2026-12-07] With sizePx the resolver is a fixed size instead, which does not wait on the view either, so the
        // no-stall property holds. Only ORIGINAL's full-size decode is gone.
        view.enqueue(request)
    }

    private val circleCrop = CircleCropTransformation()
    private val squareCrop = SquareCropTransformation()
    fun <T : View> ImageHolder?.loadAsCircle(
        view: T,
        placeholder: Int? = null,
        error: Int? = null,
        onDrawable: (Drawable?) -> Unit
    ) = tryWith {
        val request = createRequest(view.context, placeholder, error, circleCrop)
        fun setDrawable(image: Image?) {
            val drawable = image?.asDrawable(view.resources)
            tryWith(false) { onDrawable(drawable) }
        }
        request.target(::setDrawable, ::setDrawable, ::setDrawable)
        view.enqueue(request)
    }

    // [2026-11-26] skipMemoryCacheForResources: PlayerBitmapLoader only. A resource image's memory-cache key is the resource
    // plus night mode, not the theme (coil 3.6.3 AndroidResourceUriKeyer), so the service's art_music, drawn with
    // PlayerService's Default theme, shared one entry with every no-cover art_music in the UI and turned History rows dark.
    suspend fun ImageHolder?.loadDrawable(
        context: Context,
        skipMemoryCacheForResources: Boolean = false,
        // [2026-12-07] playerCoverPx for Media3 (PlayerBitmapLoader) and the widget (PlayerCallback); null elsewhere.
        sizePx: Int? = null,
    ) = tryWithSuspend {
        // Headless (no view target): run Coil's interceptor chain off Main. execute() otherwise
        // coordinates on Dispatchers.Main.immediate by default (RealImageLoader wraps in async(main) +
        // withContext(EmptyCoroutineContext)), so decode/transform/cache land on Main. View-target loads
        // (loadInto/enqueue) are untouched and keep their Main callbacks.
        val request = createRequest(context, null, null)
            .playerSize(sizePx)
            .interceptorCoroutineContext(Dispatchers.IO)
        if (skipMemoryCacheForResources && this is ImageHolder.ResourceIdImageHolder)
            request.memoryCachePolicy(CachePolicy.DISABLED)
        context.imageLoader.execute(request.build()).image?.asDrawable(context.resources)
    }

    suspend fun ImageHolder?.loadAsCircleDrawable(
        context: Context
    ) = tryWithSuspend {
        // Headless: keep Coil's chain off Main (see loadDrawable). This is the AppShortcuts path.
        val request = createRequest(context, null, null, circleCrop)
            .interceptorCoroutineContext(Dispatchers.IO)
        context.imageLoader.execute(request.build()).image?.asDrawable(context.resources)
    }

    fun ImageView.loadBlurred(drawable: Drawable?, radius: Float, onLoaded: (() -> Unit)? = null) = tryWith {
        if (drawable == null) { setImageDrawable(null); return@tryWith }
        val builder = ImageRequest.Builder(context)
            .data(drawable)
            .transformations(BlurTransformation(context, radius))
            .lifecycle(findViewTreeLifecycleOwner())
            .target({}, {}) { image ->
                setImageDrawable(image.asDrawable(resources))
                onLoaded?.invoke()
            }
        enqueue(builder)
    }

    // Blur a cover by IDENTITY (ImageHolder) straight into the view — the background equivalent of the mini
    // bar's identity load. Unlike loadBlurred(Drawable), this doesn't need a pre-resolved page drawable, so
    // the Ken Burns background is no longer coupled to an attached ViewPager holder (which is null/detached
    // after a screen-off auto-advance). No crop transform, matching the existing full-bleed blurred look.
    // [2026-11-13] [shouldPaint]: read when the image arrives, and false means a newer load has superseded this one, so it
    // does not paint (the paint guard at loadWithThumb's coalescing note, which this lambda target needs as much).
    fun ImageView.loadBlurred(cover: ImageHolder?, radius: Float, shouldPaint: () -> Boolean = { true }) = tryWith {
        if (cover == null) { setImageDrawable(null); return@tryWith }
        val builder = ImageRequest.Builder(context)
        createRequest(cover, builder)
        // [2026-12-07] Decoded at BLUR_INPUT_PX, not full size: BlurTransformation draws its input into a 512 px wide bitmap
        // before blurring (BlurTransformation.blurred, MAX_WIDTH), so a bigger input only costs memory. Still loaded by
        // IDENTITY, not from the full player's delivered drawable as the 2026-12-07 cover design first said: the note above
        // records why this background must not depend on an attached ViewPager page. So it is one small decode of its own
        // per song, under its own key (a transformation puts the size in the key), and never replaces the shared entry.
        builder.playerSize(BLUR_INPUT_PX)
        builder.transformations(BlurTransformation(context, radius))
            .lifecycle(findViewTreeLifecycleOwner())
            .target({}, {}) { image -> if (shouldPaint()) setImageDrawable(image.asDrawable(resources)) }
        enqueue(builder)
    }

    private const val BLUR_INPUT_PX = 512

    private val ImageHolder.diskId
        get() = when (this) {
            is ImageHolder.NetworkRequestImageHolder -> request.toString().hashCode().toString()
            else -> null
        }

    private fun createRequest(
        imageHolder: ImageHolder,
        builder: ImageRequest.Builder,
    ) = imageHolder.run {
        builder.diskCacheKey(diskId)
        when (this) {
            is ImageHolder.ResourceUriImageHolder -> builder.data(uri)
            is ImageHolder.NetworkRequestImageHolder -> {
                val headerBuilder = NetworkHeaders.Builder()
                request.headers.forEach { (key, value) ->
                    headerBuilder[key] = value
                }
                builder.httpHeaders(headerBuilder.build())
                builder.data(request.url)
            }

            is ImageHolder.ResourceIdImageHolder -> builder.data(resId)
            is ImageHolder.HexColorImageHolder -> builder.data(hex.toColorInt().toDrawable())
        }
    }

    // Warm the memory cache for a cover, by IDENTITY, with NO target. Nothing is painted; the only effect
    // is that the decoded bitmap is in Coil's memory cache when somebody else asks for it.
    //
    // WHY IT MATCHES: the request is built by the SAME private createRequest(context, null, null) that
    // loadWithThumb uses (:119 passes a null error at both PlayerTrackAdapter call sites), so data,
    // diskCacheKey, headers and transformations are identical. With no target, Coil resolves Size.ORIGINAL,
    // which is also what loadWithThumb's LAMBDA target resolves - so the memory-cache keys agree. That key
    // agreement IS the mechanism; if createRequest ever diverges per call site, this stops working silently.
    //
    // ⚠️ PASS AN ACTIVITY/FRAGMENT CONTEXT, NOT applicationContext. Coil resolves
    // `request.lifecycle ?: findLifecycle(context)`; an Activity context parks this request on the Activity
    // lifecycle exactly like every other load in this file (see the note at :140), so it does NOT execute
    // while the screen is off - it sits AT THE GATE and is released at ON_START. That is deliberate, and it
    // is the property being tested. An applicationContext would escape the gate and decode while
    // backgrounded, which buys an earlier warm but costs decoding when the system is trying to reclaim, and
    // a request that is no longer cancelled when the Activity dies. It would also stop reproducing the
    // configuration that was actually observed to work.
    // [CORRECTED 2026-12-07] The match is no longer Size.ORIGINAL on both sides: both now use playerCoverPx (PlayerTrackAdapter
    // passes it as sizePx), INEXACT. Same agreement, same warning: if one side's size changes alone, this warms nothing, and
    // a full-size warm would replace the shared entry (see playerCoverPx). Player-only, so always sized.
    fun ImageHolder?.warmMemoryCache(context: Context) = tryWith {
        if (this == null) return@tryWith
        val request = createRequest(context, null, null).playerSize(playerCoverPx())
        context.imageLoader.enqueue(request.build())
    }

    private fun ImageHolder?.createRequest(
        context: Context,
        placeholder: Int?,
        errorDrawable: Int?,
        vararg transformations: Transformation
    ): ImageRequest.Builder {
        val builder = ImageRequest.Builder(context)
        var error = errorDrawable
        if (error == null) error = placeholder

        if (this == null) {
            // [2026-11-26] No memory cache for the no-cover placeholder: its key is the resource plus night mode, not the theme
            // (coil 3.6.3 AndroidResourceUriKeyer), so a bitmap drawn under one context's theme was served to every no-cover
            // row; a failing cover's error drawable is always drawn fresh from its own view, which is why ATC's History note was
            // lighter (1190). Still data(error), not fallback with no data: a null-data request fails in RealImageLoader.execute
            // before ViewTargetRequestDelegate.start, so it never cancels the view's previous load (a recycled row's late cover).
            // [2026-12-18] placeholder(error) and crossfade(false) stop the no-cover flash (pull-to-refresh on an OpenGonic folder
            // page, 1204). With the memory cache off, the result never counts as a memory hit, so Coil (3.6.3) blanked the view in
            // onStart (no placeholder) and CrossfadeTransition faded the placeholder back in on every rebind; a real cover is a
            // memory hit and has no fade. Now onStart paints the placeholder and the result replaces it with the same pixels.
            // Both are needed: the placeholder alone still fades, the crossfade off alone still blanks. The memory cache stays off
            // for the theme (above). Which item field makes unchanged rows rebind on a refresh was not looked for (the user's
            // decision): the redraw is invisible after this, and a refresh is user-started.
            if (error != null) builder.data(error).memoryCachePolicy(CachePolicy.DISABLED)
                .placeholder(error).crossfade(false)
            return builder
        }
        createRequest(this, builder)
        placeholder?.let { builder.placeholder(it) }
        error?.let { builder.error(it) }
        val list = if (crop) listOf(squareCrop, *transformations) else transformations.toList()
        if (list.isNotEmpty()) builder.transformations(list)
        return builder
    }
}