package dev.brahmkshatriya.echo.playback.source

import android.content.ContentResolver
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.playback.source.StreamableResolver.Companion.copy
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@UnstableApi
class StreamableDataSource(
    private val defaultDataSourceFactory: Lazy<DefaultDataSource.Factory>,
    private val rawDataSourceFactory: Lazy<RawDataSource.Factory>,
    private val chunkedDataSourceFactory: Lazy<DataSource.Factory>,
    private val onRefused: ((mediaId: String) -> Unit)?,
    private val boundsFirstRange: ((mediaId: String) -> Boolean)?,
) : BaseDataSource(true) {

    /**
     * [onRefused]: [2026-12-17] told the song's mediaId when its link answers 401, 403, 404 or 410 at open, or
     * [2026-12-18] at a chunk edge in read() (see RefusedLinkPolicy, ChunkedRangeDataSource), and [2026-12-18] for a
     * Deezer stream answering 403 (RefusedLinkPolicy's DEEZER_STREAM_403_MESSAGE), at open or when its rest opens. Only
     * StreamableMediaSource.Factory passes one; the crossfade tail, Cast and local-server factories pass none.
     * [boundsFirstRange]: [2026-12-18] true for a song whose Raw stream is to be opened in two (RawDataSource's split
     * open): the main player's Deezer song buffered ahead, while it is not the current song. Only the main player's
     * StreamableMediaSource.Factory passes one.
     */
    class Factory(
        context: Context,
        private val onRefused: ((mediaId: String) -> Unit)? = null,
        private val boundsFirstRange: ((mediaId: String) -> Boolean)? = null,
    ) : DataSource.Factory {
        private val defaultDataSourceFactory = lazy {
            DefaultDataSource.Factory(context, defaultHttpDataSourceFactory.value)
        }
        private val defaultHttpDataSourceFactory = lazy {
            DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
        }
        private val rawDataSourceFactory = lazy { RawDataSource.Factory() }
        // [2026-12-18] googlevideo links only (GoogleVideo.isGoogleVideo). The same HTTP factory; each chunk's headers come
        // from its DataSpec (ChunkedRangeDataSource.openChunk builds every chunk from the open's spec).
        private val chunkedDataSourceFactory: Lazy<DataSource.Factory> = lazy {
            DataSource.Factory { ChunkedRangeDataSource(defaultHttpDataSourceFactory.value) }
        }
        override fun createDataSource() = StreamableDataSource(
            defaultDataSourceFactory, rawDataSourceFactory, chunkedDataSourceFactory, onRefused, boundsFirstRange
        )
    }

    private var source: DataSource? = null
    // [2026-12-17] The counts of the song this open belongs to, held for read(); null for a spec with no song id.
    private var counts: SongCounts? = null
    // [2026-12-18] The song this open belongs to, for a refusal reported from read() (ChunkedRangeDataSource's chunk edge).
    private var mediaId: String? = null
    // [2026-12-22] Bytes this open still owes, or C.LENGTH_UNSET when nobody stated a length ([lengthOwed]).
    private var owed = C.LENGTH_UNSET.toLong()

    override fun getUri() = source?.uri

    /**
     * [2026-12-22] A NETWORK STREAM THAT ENDS BEFORE ITS OPENED LENGTH THROWS A SocketException, never END_OF_INPUT (1210: a
     * song skipped when its server stopped, where the next one was held; that it ended this way is inferred, no capture has it).
     * CacheDataSource.read takes an early end for the end of the file and stores the short length for good
     * (setNoBytesRemainingAndMaybeStoreLength, CacheDataSource.java:654, 1.11.2), and the player moves on with no error.
     * Thrown here, below the cache, neither happens: Media3 asks again from this byte, and a server that is down answers with
     * an error the server hold knows (PlayerEventListener.holdForServer).
     * NOT AN EOFException, and one from the source with bytes still owed is turned into this too: Mp3Extractor takes an
     * EOFException at a frame header for the end of the song (Mp3Extractor.java:505, 1.11.2).
     */
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = try {
            source?.read(buffer, offset, length) ?: throw Exception("Source not opened")
        } catch (e: IOException) {
            // [2026-12-18] Any IOException, not only InvalidResponseCodeException: a Deezer 403 arrives wrapped (RefusedLinkPolicy).
            mediaId?.let { if (RefusedLinkPolicy.isRefusedLink(e)) onRefused?.invoke(it) }
            if (e is EOFException && owed > 0) throw endedEarly(e)
            throw e
        }
        if (read == C.RESULT_END_OF_INPUT && owed > 0) throw endedEarly(null)
        if (read > 0 && owed != C.LENGTH_UNSET.toLong()) owed -= read
        // `> 0` because C.RESULT_END_OF_INPUT is -1 and a 0-length read is not progress; only real bytes
        // count, so the delta means "bytes actually delivered".
        if (read > 0) counts?.run {
            bytesRead.addAndGet(read.toLong())
            noBytesSinceMs.set(0L)
        }
        return read
    }

    private fun endedEarly(cause: EOFException?) =
        SocketException("Stream ended $owed bytes early").also { if (cause != null) it.initCause(cause) }

    /**
     * [2026-12-22] What THIS request has to deliver, never the song's length: a cache gap, a resume and a bounded Deezer range each
     * owe only their own bytes. [opened] is what the source's open returned.
     * - Raw: that value, if the provider stated a size (RawDataSource.sizeKnown). A split open counts as one stream.
     * - Chunked: that value; ChunkedRangeDataSource returns the whole request's length, not a chunk's.
     * - Http, no length asked: that value, which is what the server stated. Unset for a transcode without a length.
     * - Http, a length asked: DefaultHttpDataSource returns the length asked for whatever the server says, so the response
     *   decides, when it states less. Neither header (a transcode) is no length, as is a 416 at the exact end ("bytes *" and
     *   the file size), where Content-Length is the error page's.
     * - A file or anything else local: none. Nothing was cut off there, and a SocketException would say the server was.
     */
    private fun lengthOwed(source: DataSource, spec: DataSpec, opened: Long): Long {
        val none = C.LENGTH_UNSET.toLong()
        return when {
            opened <= 0 -> none
            source is RawDataSource -> if (source.sizeKnown) opened else none
            source is ChunkedRangeDataSource -> opened
            spec.uri.scheme?.lowercase() !in setOf("http", "https") -> none
            spec.length == none -> opened
            else -> statedLength(source.responseHeaders, spec.position)?.let { minOf(opened, it) } ?: none
        }
    }

    private fun statedLength(headers: Map<String, List<String>>, position: Long): Long? {
        // The status line has a null key (ChunkedRangeDataSource.contentRange).
        fun header(name: String) =
            headers.entries.firstOrNull { name.equals(it.key, ignoreCase = true) }?.value?.firstOrNull()
        val range = header("Content-Range") ?: return header("Content-Length")?.trim()?.toLongOrNull()
            // No Content-Range is a 200: the whole file, of which the source skips the part before position.
            ?.let { (it - position).coerceAtLeast(0L) }
        val (start, last) = SENT_RANGE.find(range)?.destructured ?: return null
        return last.toLong() - start.toLong() + 1
    }

    override fun close() {
        source?.close()
        source = null
        counts = null
        mediaId = null
        owed = C.LENGTH_UNSET.toLong()
    }

    override fun open(dataSpec: DataSpec): Long {
        val resolved = dataSpec.customData as? StreamableResolver.Resolved
        val counts = resolved?.let { countsForOpen(it.mediaId) }
        this.counts = counts
        mediaId = resolved?.mediaId
        counts?.openCount?.incrementAndGet()
        // ⚠⚠ SCHEME + HASH, NEVER THE URI. At this point the RESOLVER HAS ALREADY RUN
        // (StreamableResolver is above this in the chain), so dataSpec.uri is the RESOLVED one -
        // for Streamable.Source.Http that is the extension's signed CDN URL, with its token and
        // expiry in the query string. This line printed it in full on every open until
        // 2026-10-17. The scheme is kept because it is the diagnostically useful half (raw:// vs
        // https vs file:// tells you which arm of the `when` below was taken) and carries nothing
        // secret; the hash makes repeat opens of the same resource comparable across lines.
        val probeUri = dataSpec.uri.toString()
        Log.d(
            "GladixPlayback", "StreamableDataSource.open: " +
                (dataSpec.uri.scheme ?: "?") + ":" + Integer.toHexString(probeUri.hashCode())
        )
        val result = resolved?.source
        val (factory, spec) = when (result) {
            null -> defaultDataSourceFactory to dataSpec
            else -> when (val streamable = result.getOrThrow()) {
                is Streamable.Source.Raw -> {
                    // [2026-12-18] A Deezer song buffered ahead opens in two (RawDataSource's class note); everything else
                    // as before. The rank decides the first range's size; boundsFirstRange decides whether this open is that song's.
                    val firstRange = mediaId?.takeIf { boundsFirstRange?.invoke(it) == true }
                        ?.let { RawDataSource.deezerFirstRangeBytes(streamable.quality) }
                    (if (firstRange != null) lazyOf(RawDataSource.Factory(firstRange)) else rawDataSourceFactory) to
                            dataSpec.copy(uri = streamable.uri, customData = streamable)
                }

                is Streamable.Source.Http -> {
                    // [2026-12-18] Headers go with this request only (DataSpec.httpRequestHeaders), never on the shared
                    // factory. Until this date they were also written into defaultHttpDataSourceFactory's default request
                    // properties (upstream 42951263, 2025-06-01, which gives no reason). That factory serves every song
                    // and every ChunkedRangeDataSource chunk, so one song's headers reached the next song's requests.
                    // Nothing is lost: DefaultHttpDataSource.makeConnection sends dataSpec.httpRequestHeaders on the
                    // first request and on every redirect it follows (DefaultHttpDataSource.java:536 and :552, 1.11.1).
                    val spec = streamable.request.run {
                        dataSpec.copy(uri = url.toUri(), httpRequestHeaders = headers)
                    }
                    // [2026-12-18] Bounded ranges for googlevideo only (ChunkedRangeDataSource's note).
                    if (GoogleVideo.isGoogleVideo(spec.uri)) chunkedDataSourceFactory to spec
                    else defaultDataSourceFactory to spec
                }
            }
        }
        val source = factory.value.createDataSource()
        this.source = source
        // [2026-12-18] Requests the source makes inside read() count as opens in flight for this song (ReopensInRead).
        (source as? ReopensInRead)?.reopenTracker = counts?.let { songCounts -> { reopen -> songCounts.inFlight(reopen) } }
        // See openInFlight below. Wrapped around the DELEGATE call, not around this whole function: the
        // factory selection above is synchronous and allocation-only, while everything that can BLOCK -
        // the Deezer HEAD, the ranged GET, an HTTP connect - is inside source.open.
        counts?.openInFlight?.incrementAndGet()
        counts?.noBytesSinceMs?.compareAndSet(0L, System.currentTimeMillis())
        return try {
            source.open(spec).also { owed = lengthOwed(source, spec, it) }
        } catch (e: IOException) {
            // [2026-12-18] Any IOException, not only InvalidResponseCodeException: a Deezer 403 arrives wrapped (RefusedLinkPolicy).
            if (resolved != null && RefusedLinkPolicy.isRefusedLink(e)) onRefused?.invoke(resolved.mediaId)
            throw e
        } finally {
            counts?.openInFlight?.decrementAndGet()
            counts?.lastOpenEndMs?.set(System.currentTimeMillis())
        }
    }

    /**
     * [2026-12-17] One song's counters, keyed by mediaId in [songCounts]. They were process wide until now, and that stopped
     * being safe once NextItemPreload buffers the next song ahead: the preload's open is a real open, so a global
     * openInFlight / lastOpenEndMs would hold the watchdog's arm two for a stuck CURRENT song (the 2026-12-04 rule, already
     * applied to resolves by PlayerState.resolvesFor). Keyed by the song the bytes are for: a preload counts for the next
     * song, the crossfade tail (CacheOnlyTailSource) for the outgoing one. The notes on each field below are the original
     * process-wide ones; everything they say holds per song.
     */
    class SongCounts {
        val openCount = AtomicInteger(0)
        val bytesRead = AtomicLong(0)
        val openInFlight = AtomicInteger(0)
        val lastOpenEndMs = AtomicLong(0L)
        // [2026-12-22] When the first open since the last delivered byte began, 0 while bytes arrive. Media3's own retries do not
        // move it, so it is how long opens have hung (PlayerEventListener.armBufferingWatchdog, OPEN_RETRY_MS).
        val noBytesSinceMs = AtomicLong(0L)
        @Volatile var touchedMs = SystemClock.elapsedRealtime()

        /**
         * [2026-12-18] Runs a reopen made inside read() as an open in flight: openInFlight up while it runs, lastOpenEndMs
         * stamped when it returns or throws, as open() does around the delegate's open. openCount is NOT bumped: it
         * counts open() calls, and the watchdog's report reads it that way.
         */
        fun inFlight(reopen: () -> Unit) {
            openInFlight.incrementAndGet()
            noBytesSinceMs.compareAndSet(0L, System.currentTimeMillis())
            try {
                reopen()
            } finally {
                openInFlight.decrementAndGet()
                lastOpenEndMs.set(System.currentTimeMillis())
            }
        }
    }

    companion object {
        /**
         * [2026-12-17] Bounded at [SONG_COUNTS_MAX] like PlayerState.markResolved's map: the least recently opened entry is
         * dropped, never one with an open in flight. A dropped song starts again from zero, which its readers already
         * tolerate (PlayerEventListener's deltas are coerceAtLeast(0)); the current song is opened and read far more
         * recently than 32 others, so in practice it is never the one dropped.
         */
        private val songCounts = ConcurrentHashMap<String, SongCounts>()
        private const val SONG_COUNTS_MAX = 32

        private fun countsForOpen(mediaId: String): SongCounts {
            songCounts[mediaId]?.let { it.touchedMs = SystemClock.elapsedRealtime(); return it }
            if (songCounts.size >= SONG_COUNTS_MAX)
                songCounts.entries.filter { it.value.openInFlight.get() == 0 }
                    .minByOrNull { it.value.touchedMs }?.let { songCounts.remove(it.key, it.value) }
            return songCounts.computeIfAbsent(mediaId) { SongCounts() }
        }

        fun openCountFor(mediaId: String) = songCounts[mediaId]?.openCount?.get() ?: 0
        fun bytesReadFor(mediaId: String) = songCounts[mediaId]?.bytesRead?.get() ?: 0L
        fun openInFlightFor(mediaId: String) = songCounts[mediaId]?.openInFlight?.get() ?: 0
        fun lastOpenEndMsFor(mediaId: String) = songCounts[mediaId]?.lastOpenEndMs?.get() ?: 0L
        fun noBytesSinceMsFor(mediaId: String) = songCounts[mediaId]?.noBytesSinceMs?.get() ?: 0L

        private val SENT_RANGE = Regex("""^\s*bytes (\d+)-(\d+)/""", RegexOption.IGNORE_CASE)

        // [CORRECTED 2026-12-17] The four notes below were written for process-wide counters. They are per song now
        // (SongCounts above), read through openCountFor / bytesReadFor / openInFlightFor / lastOpenEndMsFor.
        // PROBE (2026-08-29). Counts every entry into open() above, process wide.
        // WHY A COUNTER AND NOT A LOG: ProgressiveMediaPeriod.prepare() reaches startLoading() with no
        // LoadControl, allocator or state gate in between (ProgressiveMediaPeriod:286-304 -> :1079-1102),
        // so a load starting is a faithful proxy for "prepare() was invoked on the period". Nine periods
        // were created and never opened in the 1059 captures; logcat showed it and Crashlytics could not,
        // because the main buffer rolls in minutes. PlayerEventListener diffs this against a per-item
        // snapshot and puts the delta in the consecutive-skip report, so the answer survives the buffer.
        // Process wide and static ON PURPOSE: only deltas are read, there is exactly one player process,
        // and a static needs no constructor change on either Factory. It survives service recreation,
        // which is correct - the ExoPlayer instance does too.
        // LIVES IN THIS COMPANION, not its own: Kotlin allows exactly ONE companion per class, and this
        // one already existed for Streamable.Source.uri below. Adding a second made BOTH invalid, which
        // also unresolved the uri reference in open() - the failure reads as two unrelated errors.
        // ⚠⚠ PROMOTED TO PERMANENT 2026-09-12 - THESE OUTLIVED THE PROBE THEY WERE BUILT FOR
        // AND NOW BELONG TO THE BUFFERING WATCHDOG. The note here used to read "REMOVE WITH THE PROBE. This
        // is diagnostic scaffolding, not a feature." That is no longer true of either counter:
        //   PlayerEventListener.armBufferingWatchdog snapshots both per item (openCountAtItemStart,
        //     bytesReadAtItemStart) and reports the deltas, so they are wired into a live mechanism rather
        //     than into a one-off capture;
        //   and the `opens=0 bytes=0` pair has come back POPULATED in two Crashlytics reports in one week -
        //     it is what established that a stall never made a connection at all, which no other field says.
        // A counter whose consumer is a shipped watchdog is instrumentation, not scaffolding. Do not strip
        // these with the temporary trace lines elsewhere in the tree.

        // PROBE (2026-09-01). Total bytes DELIVERED through read(), process wide, same rationale and
        // lifetime as openCount above — diffed against a per-item snapshot by PlayerEventListener.
        // WHY: `opens` alone cannot separate the two stalls that look identical in a report. A connection
        // that opens and then delivers nothing, and a stream that opens and delivers fine while the player
        // never prepares, both produce loaded=true loads=0 buf=0 opens=2+. Bytes is the field that splits
        // them: ProgressiveMediaPeriod cannot set `prepared` until the extractor calls endTracks(), emits a
        // seekMap and gives every SampleQueue a Format (ProgressiveMediaPeriod.maybeFinishPrepare), all of
        // which are driven from inside the read loop — so bytes arriving in quantity with nothing prepared
        // puts the fault downstream of delivery, and near-zero bytes puts it at the connection.
        // Long, not Int: a single track is megabytes and this is process-wide across a session.
        // PERMANENT - see the note at openCount above. The "REMOVE WITH THE PROBE" that stood here was
        // retired 2026-09-12: the field's own rationale above (bytes is what splits the two stalls that
        // look identical in a report) is a description of a permanent diagnostic, not a temporary one.

        /*
         * Number of open() calls currently blocked in the delegate, process wide. NOT a probe - the
         * buffering watchdog's second suppression arm reads it (PlayerEventListener.armBufferingWatchdog,
         * OPEN_GRACE_MS). Do not remove with the diagnostic counters above it.
         *
         * ⚠⚠ IT EXISTS BECAUSE activeLoadCount CANNOT SEE A DATASOURCE-LEVEL RETRY, AND THAT
         * BLINDNESS WAS DEFEATING THE A1 FIX. activeLoadCount tracks StreamableMediaSource's RESOLVE job,
         * which has long completed by the time media3's Loader starts retrying open() - so the watchdog's
         * resolve-in-flight gate read 0, fired at BUFFERING_WATCHDOG_MS (5s), and did stop() + prepare(),
         * which tears the Loader down and resets its errorCount to 0. media3 would never have reached its
         * second attempt. This counter is the only signal that an open is pending.
         * ⚠️ A COUNTER RATHER THAN A FLAG, because concurrent opens are normal (ExoPlayer prepares
         * the next period while the current one plays), and a flag would be cleared by whichever finished
         * first while another was still blocked.
         * ⚠️ INCREMENT-THEN-try/finally, NOT try/finally-around-both: the increment has no
         * suspension or throw between it and the try, so the finally cannot be skipped.
         */

        /*
         * Epoch ms at which the most recent open() call RETURNED OR THREW, 0 if none has yet. Read with
         * [openInFlight] by the buffering watchdog's second suppression arm.
         *
         * ⚠⚠ IT EXISTS FOR THE GAPS BETWEEN MEDIA3's RETRIES, WHICH ARE INVISIBLE TO
         * openInFlight. DefaultLoadErrorHandlingPolicy.getRetryDelayMsFor is
         * min((errorCount - 1) * 1000, 5000), so between attempts the Loader sleeps with NO open
         * outstanding and openInFlight reads 0. The watchdog ticks every BUFFERING_WATCHDOG_MS (5s), so
         * a tick landing in one of those gaps would see an idle counter, fall through, and tear down the
         * very ladder the arm exists to protect - roughly 3s of gap in a ~43s ladder, i.e. it would
         * misfire a small fraction of the time, silently, reproducing the exact defect being fixed.
         * ⚠️ A TIMESTAMP RATHER THAN A SECOND COUNTER, because the question is "was an open
         * active RECENTLY", which a monotonic count cannot answer without the reader keeping its own
         * previous sample - and the watchdog Job is recreated on every arm, so it has nowhere to keep
         * one.
         * Stamped in the finally beside the decrement, so it covers a throw as well as a return.
         */

        val Streamable.Source.uri
            get() = when (this) {
                is Streamable.Source.Http -> request.url.toUri()
                is Streamable.Source.Raw -> "raw://${id.hashCode()}".toUri()
            }

        /**
         * [2026-12-30] An ordinary file already on this device: file://, content:// or a plain path (Util.isLocalFileUri, the test
         * DefaultDataSource itself makes), not HLS or DASH. The ONE check for it: such a file is read directly, never through the
         * player cache, by the player (StreamableMediaSource.getFactory) and by the crossfade (CacheOnlyTailSource). Until this date
         * every one was copied into the cache as it played: a second copy that pushed streamed songs out, and that went on playing
         * the old audio after the file at that path was replaced. A Raw source that reads a file cannot be told apart, so it stays
         * cached. DECIDED: no clean-up of copies made before. Nothing reads them now, and they go as the cache fills.
         */
        val Streamable.Source.isLocalFile
            get() = this is Streamable.Source.Http && type == Streamable.SourceType.Progressive &&
                    uri.let { Util.isLocalFileUri(it) || it.scheme == ContentResolver.SCHEME_CONTENT }
    }
}

/**
 * [2026-12-18] A data source that makes further requests inside read(): RawDataSource's rest of a split open and
 * ChunkedRangeDataSource's chunk edges. StreamableDataSource.open sets [reopenTracker] to the song's
 * SongCounts.inFlight before opening it, so those requests hold the buffering watchdog's arm two
 * (PlayerEventListener.armBufferingWatchdog, OPEN_GRACE_MS) the way an open does. Without it a slow reopen after the
 * tap looked like no open at all, and the watchdog could stop and re-prepare through Media3's own retries: the case
 * the open-in-flight arm exists for (dbe877a9, 2026-10-03). Per song, like the counts: a reopen counts for the song
 * whose bytes it fetches. Null (no song id, or a source not built by StreamableDataSource): the reopen runs untracked.
 */
interface ReopensInRead {
    var reopenTracker: ((reopen: () -> Unit) -> Unit)?
}
