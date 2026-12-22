package dev.brahmkshatriya.echo.playback.source

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.playback.source.StreamableDataSource.Companion.uri
import java.io.IOException
import java.net.SocketException

/**
 * [2026-12-18] YouTube's media host (googlevideo.com): what the player does differently for it. Two things, both
 * modelled on R4, and both for an Http source on this host only. Every other source (Deezer's Raw, OpenGonic, other
 * hosts) is untouched.
 */
@OptIn(UnstableApi::class)
object GoogleVideo {

    fun isGoogleVideo(uri: Uri): Boolean {
        val host = uri.host?.lowercase() ?: return false
        return host == "googlevideo.com" || host.endsWith(".googlevideo.com")
    }

    /**
     * [2026-12-18] The SimpleCache key for a song's source: "gv:<mediaId>:<itag>:<clen>" for a googlevideo link carrying
     * both, the resolved URL otherwise (as before this date, so every other source keeps its key).
     * WHY: the URL carries an expiry and a signature, so every fresh link (the 403 retry, a re-resolve, the background
     * re-resolve of a refused preload) was a new key: the bytes already cached under the old link were never read again,
     * and the 403 retry's stop() threw away the buffer and downloaded it once more. Keyed by song and format, a fresh
     * link reads what is cached and fetches only the gaps (CacheDataSource.openNextSource reads a cached span, and opens
     * upstream with the NEW link for a hole, media3 1.11.1).
     * ⚠⚠ itag AND clen ARE WHAT KEEP TWO DIFFERENT FILES APART. itag names the format and clen its exact byte length, so a
     * re-resolve that lands on another format (another quality, another codec) gets another key. Without clen, a key
     * whose recorded content length differs would also fail SimpleCache.commitFile's
     * checkState(span.position + span.length <= contentLength) (SimpleCache.java:416, 1.11.1). R4 keys its own capture
     * cache the same way: song id, itag, mime type, codecs and size.
     * Every reader goes through StreamableResolver (which puts this in DataSpec.key, the key CacheDataSource uses when it
     * is set) or calls this directly (CacheOnlyTailSource.head and .gate), so the crossfade tail, the end look-ahead, the
     * Cast store and the local server all agree with the player by construction.
     */
    fun cacheKeyFor(mediaId: String, source: Streamable.Source): String {
        val uri = source.uri
        if (source !is Streamable.Source.Http || !isGoogleVideo(uri)) return uri.toString()
        val (itag, clen) = runCatching {
            uri.getQueryParameter("itag") to uri.getQueryParameter("clen")
        }.getOrNull() ?: return uri.toString()
        if (itag?.toIntOrNull() == null || clen?.toLongOrNull() == null) return uri.toString()
        return "gv:$mediaId:$itag:$clen"
    }
}

/**
 * [2026-12-18] Reads a googlevideo link in BOUNDED RANGES, the way R4 does, instead of one open-ended request. Sits in
 * StreamableDataSource's Http branch, BELOW CacheDataSource, so the cache and Media3 still see one continuous stream.
 * Each request is "Range: bytes=start-end": 64 KiB first, then double the last, up to 1 MiB (R4: a 64 KiB probe, then
 * up to 1 MiB or 60 s of audio). A seek or a new open starts again from 64 KiB. Sequential only: no request is made
 * before the previous one is read to its end (R4 prefetches up to 3 in parallel; not done here).
 * WHY: yt-dlp, mpv and R4 all fetch googlevideo in bounded pieces; R4 states no reason in its source. The 1202 and 1203
 * captures log no byte counts, so whether YouTube throttles an open-ended request harder is NOT KNOWN; this is a trial.
 * CONTRACT KEPT:
 *  - open() returns the FULL length (the request's own length, or the file's size from Content-Range minus the start),
 *    never a chunk's, so ProgressiveMediaPeriod gets the real stream length.
 *  - Content-Range is checked on every chunk: it must start where asked and end no later than asked. A mismatch throws
 *    an IOException, which Media3 retries as any load error.
 *  - A server that answers without Content-Range (it ignored the range) is read with one unbounded request from there
 *    on, as before this class.
 *  - A chunk that ends early throws EOFException, so Media3 retries from where it got to.
 *    [CORRECTED 2026-12-22] SocketException: Mp3Extractor reads an EOFException as the song's end (StreamableDataSource.read).
 *  - A 401/403/404/410 at a chunk edge is thrown from read() as the same InvalidResponseCodeException an open throws:
 *    RefusedLinkPolicy makes it fatal, PlayerEventListener.onPlayerError's retry fetches a fresh link, and
 *    StreamableDataSource.read reports it to onRefused for a preload.
 *  - Chunk reconnects happen inside read(), so StreamableDataSource's per-song open counters (openCount, openInFlight,
 *    lastOpenEndMs, read by the buffering watchdog's arm two) count only the first request of an open, as before.
 *    [CORRECTED 2026-12-18] openCount still does; openInFlight and lastOpenEndMs now cover each chunk's request too,
 *    through [reopenTracker] (ReopensInRead), so a slow chunk holds the watchdog's arm two like a slow open.
 */
@OptIn(UnstableApi::class)
class ChunkedRangeDataSource(private val http: HttpDataSource.Factory) : DataSource, ReopensInRead {

    private val listeners = mutableListOf<TransferListener>()
    private var inner: HttpDataSource? = null
    private var spec: DataSpec? = null
    private var position = 0L
    // Absolute end of this open, exclusive; C.LENGTH_UNSET until the first Content-Range gives the file size.
    private var end = C.LENGTH_UNSET.toLong()
    private var chunkEnd = 0L
    private var nextChunk = FIRST_CHUNK
    private var passThrough = false
    // [2026-12-18] Set by StreamableDataSource.open: a chunk edge's request counts as an open in flight (ReopensInRead).
    override var reopenTracker: ((reopen: () -> Unit) -> Unit)? = null

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
    }

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        position = dataSpec.position
        passThrough = false
        nextChunk = FIRST_CHUNK
        end = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.position + dataSpec.length
        else C.LENGTH_UNSET.toLong()
        val opened = openChunk()
        if (passThrough) return opened
        if (end == C.LENGTH_UNSET.toLong()) end = opened
        return end - dataSpec.position
    }

    /**
     * Opens the next chunk at [position]. Returns the file size from its Content-Range, or, when the server ignored the
     * range or gave no size, switches to one unbounded request and returns that request's length.
     */
    private fun openChunk(): Long {
        val base = checkNotNull(spec)
        val length = if (end == C.LENGTH_UNSET.toLong()) nextChunk else minOf(nextChunk, end - position)
        val source = newSource()
        inner = source
        source.open(base.buildUpon().setPosition(position).setLength(length).build())
        val range = contentRange(source.responseHeaders)
        if (range == null || (range.total == C.LENGTH_UNSET.toLong() && end == C.LENGTH_UNSET.toLong())) {
            source.close()
            passThrough = true
            val whole = newSource()
            inner = whole
            val rest = base.buildUpon().setPosition(position)
                .setLength(if (end == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else end - position)
                .build()
            return whole.open(rest)
        }
        if (range.start != position || range.last >= position + length)
            throw IOException("Content-Range ${range.start}-${range.last} does not match the request at $position+$length")
        chunkEnd = range.last + 1
        nextChunk = minOf(nextChunk * 2, MAX_CHUNK)
        return range.total
    }

    private fun newSource(): HttpDataSource =
        http.createDataSource().also { source -> listeners.forEach(source::addTransferListener) }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!passThrough) {
            if (end != C.LENGTH_UNSET.toLong() && position >= end) return C.RESULT_END_OF_INPUT
            if (position >= chunkEnd) {
                val reopen = { inner?.close(); openChunk(); Unit }
                reopenTracker?.invoke(reopen) ?: reopen()
            }
        }
        val source = checkNotNull(inner) { "ChunkedRangeDataSource is not open" }
        val read = source.read(buffer, offset, length)
        if (read == C.RESULT_END_OF_INPUT) {
            if (!passThrough && position < chunkEnd)
                throw SocketException("Chunk ended at $position, Content-Range promised up to $chunkEnd")
            return read
        }
        position += read
        return read
    }

    override fun getUri(): Uri? = inner?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = inner?.responseHeaders ?: emptyMap()

    override fun close() {
        val source = inner
        inner = null
        spec = null
        source?.close()
    }

    private class Range(val start: Long, val last: Long, val total: Long)

    private companion object {
        const val FIRST_CHUNK = 64L * 1024
        const val MAX_CHUNK = 1024L * 1024
        val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""")

        // HttpURLConnection keeps header names as the server sent them, and the status line has a null key.
        fun contentRange(headers: Map<String, List<String>>): Range? {
            val value = headers.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
                ?.value?.firstOrNull() ?: return null
            val match = CONTENT_RANGE.matchEntire(value.trim()) ?: return null
            val (start, last, total) = match.destructured
            return Range(start.toLong(), last.toLong(), total.toLongOrNull() ?: C.LENGTH_UNSET.toLong())
        }
    }
}
