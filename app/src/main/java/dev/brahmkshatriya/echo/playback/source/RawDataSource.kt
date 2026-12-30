package dev.brahmkshatriya.echo.playback.source

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import dev.brahmkshatriya.echo.common.models.Streamable
import java.io.IOException
import java.io.InputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking

/**
 * [2026-12-18] SPLIT OPEN, for a Deezer song buffered ahead ([firstRangeBytes] > 0, built only by StreamableDataSource for
 * the main player's next song, see StreamableDataSource.Factory's boundsFirstRange). The open asks the provider for the
 * first range only (Deezer's InputProvider sends it as "Range: bytes=start-end"), and read() opens the rest (openRest)
 * when it reaches the range's end. open() still returns the whole length, so Media3 and the cache see one stream.
 * WHY: an open-ended request held by a parked preload keeps receiving until OkHttp's 16 MiB HTTP/2 stream window is full
 * (okhttp 5.5.1, Http2Connection.OKHTTP_CLIENT_WINDOW_SIZE), so it pulled most of the song into memory to play 20 s.
 * A bounded range ends on the server's side; the rest is opened after the tap, behind the ~20 s already buffered.
 * [firstRangeBytes] 0 (every other construction) opens exactly as before.
 */
@OptIn(UnstableApi::class)
class RawDataSource(private val firstRangeBytes: Long = 0) : BaseDataSource(true), ReopensInRead {

    class Factory(private val firstRangeBytes: Long = 0) : DataSource.Factory {
        override fun createDataSource() = RawDataSource(firstRangeBytes)
    }

    private var stream: InputStream? = null
    private var uri: Uri? = null
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    // [2026-12-18] For a split open (see the class note): the source, the file position of the next byte read returns,
    // the bytes left in the first range (C.LENGTH_UNSET when the open is not split, or once the rest is open), and whether
    // the provider stated the file's size.
    private var streamable: Streamable.Source.Raw? = null
    private var position = 0L
    private var rangeRemaining = C.LENGTH_UNSET.toLong()
    // [2026-12-22] Was rangeSizeKnown, private: StreamableDataSource.lengthOwed reads it too.
    var sizeKnown = false
        private set
    // [2026-12-18] Set by StreamableDataSource.open: the rest's open counts as an open in flight (ReopensInRead).
    override var reopenTracker: ((reopen: () -> Unit) -> Unit)? = null

    override fun open(dataSpec: DataSpec): Long {
        val streamable = dataSpec.customData as Streamable.Source.Raw
        Log.d("GladixPlayback", "RawDataSource.open: invoking InputProvider pos=${dataSpec.position} uri=${dataSpec.uri}")
        // [2026-12-18] Split in two when this source was built with a first range and the request runs past it: see the
        // class note. The total the provider returns is still the file's remainder from the position (Deezer's InputProvider).
        val split = firstRangeBytes > 0 &&
            (dataSpec.length == C.LENGTH_UNSET.toLong() || dataSpec.length > firstRangeBytes)
        val (source, total) = provide(streamable, dataSpec.position, if (split) firstRangeBytes else dataSpec.length)
        Log.d("GladixPlayback", "RawDataSource.open: stream ready total=$total pos=${dataSpec.position}")
        uri = dataSpec.uri
        stream = source
        bytesRemaining = dataSpec.length
        this.streamable = streamable
        position = dataSpec.position
        // A remainder that fits in the first range is one stream: there is nothing after it to open.
        rangeRemaining = if (split && (total < 0 || total > firstRangeBytes)) firstRangeBytes else C.LENGTH_UNSET.toLong()
        sizeKnown = total >= 0
        // The contract value: what this open can deliver, so the requested length when one is set (a shorter file
        // gives its own remainder). TeeDataSource takes it as its own byte budget (TeeDataSource.open).
        return if (dataSpec.length == C.LENGTH_UNSET.toLong() || total in 0 until dataSpec.length) total
        else dataSpec.length
    }

    // The provider call and its exception mapping, for open() and for the rest of a split open (openRest). Moved here
    // unchanged from open() on 2026-12-18, apart from taking the start and length as parameters.
    private fun provide(streamable: Streamable.Source.Raw, from: Long, length: Long): Pair<InputStream, Long> {
        return try {
            openOrClose(streamable, from, length)
        } catch (e: IOException) {
            throw e                     // already the recoverable type — pass through unchanged
        } catch (e: TimeoutCancellationException) {
            // ⚠⚠ A TIMEOUT IS A FAILURE WEARING CANCELLATION'S CLOTHES, AND THIS ARM IS THE WHOLE
            // DIFFERENCE BETWEEN ONE RETRY AND NONE. Without it, Deezer's getContentLength HEAD
            // (Utils.getContentLength) escaped open() as a CancellationException via the arm below,
            // and then:
            //   Loader.LoadTask.run (media3 1.11.0, Loader.java:470-475) catches any non-IOException and
            //     re-sends it as `new UnexpectedLoaderException(e)`;
            //   DefaultLoadErrorHandlingPolicy.isNonRetriableException (:174-181) LISTS
            //     UnexpectedLoaderException, and isAnyCauseNonRetriable (:163-171) walks the whole chain;
            //   so getRetryDelayMsFor returns C.TIME_UNSET, ProgressiveMediaPeriod.onLoadError (:889-890)
            //     returns Loader.DONT_RETRY_FATAL, and Loader.maybeThrowError (:347-348) throws it with no
            //     retry-count gate at all.
            // ONE 10-SECOND STALL THEREFORE COST A WHOLE TRACK, on the first occurrence, at every layer.
            // Three of those tripped the consecutive-skip breaker and stopped playback - measured, 2 users
            // x 4 reports, identical shape every time (timeout -> StuckBuffering -> StuckBuffering).
            //
            // ⚠⚠ WHY THE TYPE SPLIT IS RELIABLE AND NOT A HEURISTIC. media3 cancels a load by
            // THREAD INTERRUPT - Loader.java:409-428 does `loadable.cancelLoad(); executorThread
            // .interrupt()` - and runBlocking turns an interrupt into an InterruptedException, not a
            // cancellation: kotlinx-coroutines-core-jvm 1.11.0, jvmMain/Builders.kt:58, is
            // `if (Thread.interrupted()) cancelCoroutine(InterruptedException())`. This runBlocking also
            // has no parent Job, so nothing outside can cancel its coroutine. TimeoutCancellationException
            // is constructed ONLY by kotlinx's timeout machinery, so it can only have come from a
            // withTimeout INSIDE the provider. Real loader cancellation takes the InterruptedException arm
            // below, untouched, exactly as before.
            //
            // ⚠️ IT MUST PRECEDE THE CancellationException ARM: TimeoutCancellationException is a
            // SUBCLASS of it, so placed after, this arm is unreachable.
            // ⚠️ SocketTimeoutException RATHER THAN A BARE IOException, for two reasons: it is
            // honest about what happened, and PlayerEventListener's isTimeout / skipFamily both match that
            // type directly, so our own classification survives even if the cause chain is flattened. The
            // TimeoutCancellationException is kept as the CAUSE - verified safe, because the policy's
            // chain walk above tests for ParserException / FileNotFoundException /
            // CleartextNotPermittedException / UnexpectedLoaderException / position-out-of-range
            // DataSourceException, and a TimeoutCancellationException is none of those.
            // ⚠️ A TIMEOUT RACING A REAL CANCELLATION IS DISCARDED, NOT MISHANDLED: run()'s
            // IOException arm is gated on `if (!released)`, and handleMessage (:512-517) checks
            // `if (canceled)` and calls onLoadCanceled BEFORE the MSG_IO_EXCEPTION switch.
            //
            // ⚠⚠ [AMENDED 2026-10-03] THIS ARM IS NOW THE BELT, NOT THE MECHANISM, AND THAT
            // CHANGE IS WHY getContentLength's BACKSTOP MOVED TO 30s. At 10s our coroutine timeout
            // always beat okhttp's own readTimeout(10s) - it starts earlier, before connection acquire
            // and request write - and a coroutine cancel arms NO degraded ping, so a half-open HTTP/2
            // connection stayed pooled and every retry reused it. Raising the backstop above okhttp's
            // ceiling lets okhttp's stream timeout fire instead, which evicts the connection AND
            // arrives as a SocketTimeoutException - an IOException, so it takes the FIRST arm of this
            // when, not this one. Full derivation at Utils.getContentLength.
            // ⚠️ SO EXPECT THIS ARM TO FIRE RARELY OR NEVER NOW, and do not read that as dead
            // code: it still covers any extension whose provider runs its own withTimeout, and it is
            // the only thing standing between such a timeout and a non-retriable
            // UnexpectedLoaderException.
            throw SocketTimeoutException("Stream open timed out").apply { initCause(e) }
        } catch (e: CancellationException) {
            throw e                     // loader cancellation must propagate untouched (not an error)
        } catch (e: InterruptedException) {
            throw e                     // loader-thread interrupt must propagate untouched
        } catch (e: Exception) {
            // A failed extension stream-resolve throws AppException (wrapping the real UnknownHostException),
            // a NON-IOException. DataSource.open() is contracted to throw IOException, and Media3's Loader only
            // treats an IOException as a RECOVERABLE load error (→ onLoadError → onPlayerError → the existing
            // retry/error-skip). A non-IOException escapes uncaught and crashes (build-1013 fatal DNS crash).
            // Rewrap as IOException, preserving the real cause, so a Raw-stream network/DNS failure degrades
            // exactly like the HTTP DataSource path instead of crashing. (Error, e.g. OOM, still propagates.)
            throw IOException(e)
        }
    }

    /**
     * [2026-12-29] runBlocking throws away the provider's result when this thread was interrupted (a cancelled load: a skip, seek
     * or dropped preload) and the provider finished anyway, so the stream it opened was never closed and OkHttp kept up to 16 MiB
     * for it. Hence the var outside runBlocking. Measured on a local server with a provider that ignores cancellation: 43 of 43
     * interrupted opens stayed open. A stream lost INSIDE a provider (its own withContext) never reaches here, so the provider has
     * to close that one: see AudioStreamProvider.openStreamWithTotal.
     */
    private fun openOrClose(streamable: Streamable.Source.Raw, from: Long, length: Long): Pair<InputStream, Long> {
        var opened: InputStream? = null
        return try {
            runBlocking { streamable.streamProvider!!.provide(from, length).also { opened = it.first } }
        } catch (e: Throwable) {
            runCatching { opened?.close() }
            throw e
        }
    }

    /**
     * [2026-12-18] The rest of a split open, from the first byte after the first range, opened when read() reaches the
     * range's end. Inside read(), like ChunkedRangeDataSource's chunk edges, so StreamableDataSource's per-song open
     * counters count only the first request. A failure here reaches Media3 as a load error, which reopens through
     * open() from where the load got to.
     * [CORRECTED 2026-12-18] Not uncounted any more: it runs through [reopenTracker], so it holds the song's openInFlight
     * and stamps lastOpenEndMs like an open (ReopensInRead). openCount still counts only open().
     */
    private fun openRest() {
        stream?.close()
        stream = null
        rangeRemaining = C.LENGTH_UNSET.toLong()
        stream = provide(checkNotNull(streamable), position, bytesRemaining).first
    }

    /**
     * [2026-12-09] Never returns more than the opened DataSpec's length, then END_OF_INPUT (the media3 DataSource contract).
     * Before this it returned whatever the provider's stream held, to the end of the file: Deezer's provider ignores the
     * length and asks the CDN for `bytes=start-` (DeezerTrackClient.loadStreamableMedia's InputProvider). CacheDataSource
     * opens a cache gap that ends at later cached data with exactly the gap's length, and moves on to that data only
     * when this source ends (CacheDataSource.read, media3 1.11.1). Uncapped, the load ran past the gap's end, the cache
     * sink wrote outside the range it held the lock for, and SimpleCache.commitFile's
     * `checkState(cachedContent.isFullyLocked(...))` (SimpleCache.java:411, 1.11.1) failed. Inferred from source, not yet
     * seen in a capture; see the [CORRECTED 2026-12-09] note at PlayerEventListener's isDataSourceTeardownRace.
     * [CORRECTED 2026-12-18] Deezer's provider honours the length now: a bounded open asks the CDN for that range only.
     * The cap stays, for the bytes up to the end of the last stripe (AudioStreamProvider.openStreamWithTotal rounds the
     * range's end up to one) and for any other extension's provider that ignores the length.
     * The count is of the bytes read returns, so for Deezer after decryption and the stripe-alignment skip, which
     * produce exactly one output byte per file byte from the requested position (AudioStreamProvider's
     * StripeDecryptingInputStream and RangeSlicingInputStream). An unknown length is not capped.
     * Ending early closes the stream the same way a seek or a cancelled load always has (close below).
     */
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        if (rangeRemaining == 0L) reopenTracker?.invoke(::openRest) ?: openRest()
        var ask = if (bytesRemaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), bytesRemaining).toInt()
        if (rangeRemaining != C.LENGTH_UNSET.toLong()) ask = minOf(ask.toLong(), rangeRemaining).toInt()
        val read = stream!!.read(buffer, offset, ask)
        if (read < 0) {
            // [2026-12-18] A first range that ends short of its length, in a file known to go on, is a cut connection, not
            // the end of the song: EOFException, so Media3 retries from here (ChunkedRangeDataSource does the same).
            // [CORRECTED 2026-12-22] SocketException: Mp3Extractor reads an EOFException as the song's end (StreamableDataSource.read).
            if (rangeRemaining > 0 && sizeKnown)
                throw SocketException("First range ended $rangeRemaining bytes early at $position")
            return read
        }
        if (read > 0 && bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= read
        if (rangeRemaining != C.LENGTH_UNSET.toLong()) rangeRemaining -= read
        position += read
        return read
    }

    override fun getUri() = uri

    override fun close() {
        stream?.close()
        stream = null
        uri = null
        streamable = null
        rangeRemaining = C.LENGTH_UNSET.toLong()
    }

    companion object {
        private const val FIRST_RANGE_SECONDS = 25L

        /**
         * [2026-12-18] The first range for a Deezer song buffered ahead: ~25 s of audio at the rank's bitrate, plus one
         * check interval (the preload stops at its 20 s target plus up to CHECK_INTERVAL_BYTES). The rank is
         * Streamable.Source.quality as DeezerTrackClient.loadStreamableMedia sets it on its Raw source: 3 = MP3 128,
         * 6 = MP3 320, 9 = FLAC, sized at 1411 kbit/s (16-bit 44.1 kHz PCM, which 16-bit FLAC stays under). null for any
         * other rank, and then NextItemPreload.ResolveOnlyLoadControl does not buffer the song ahead.
         * ⚠️ 24-bit FLAC (the HiFi setting) can run above 1411 kbit/s, so its 25 s of bytes may hold under 20 s of audio.
         * The preload then reaches the end of the range and opens the rest while still preloading: the pre-split shape
         * (an open-ended request held parked), for those songs only.
         */
        fun deezerFirstRangeBytes(quality: Int): Long? {
            val kbps = when (quality) {
                3 -> 128
                6 -> 320
                9 -> 1411
                else -> return null
            }
            return FIRST_RANGE_SECONDS * kbps * 1000 / 8 + CHECK_INTERVAL_BYTES
        }
    }
}