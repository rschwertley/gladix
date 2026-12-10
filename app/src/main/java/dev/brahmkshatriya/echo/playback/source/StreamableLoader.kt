package dev.brahmkshatriya.echo.playback.source

import android.net.Uri
import android.util.Log
import androidx.media3.common.MediaItem
import dev.brahmkshatriya.echo.common.Extension
import dev.brahmkshatriya.echo.common.MusicExtension
import dev.brahmkshatriya.echo.common.models.NetworkConnection
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.common.models.Streamable.Source.Companion.toSource
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.di.App
import dev.brahmkshatriya.echo.download.Downloader
import dev.brahmkshatriya.echo.extensions.ExtensionUtils.getExtensionOrThrow
import dev.brahmkshatriya.echo.extensions.MediaState
import dev.brahmkshatriya.echo.extensions.cache.Cached
import dev.brahmkshatriya.echo.extensions.cache.Cached.loadStreamableMedia
import dev.brahmkshatriya.echo.playback.MediaItemUtils
import dev.brahmkshatriya.echo.playback.MediaItemUtils.backgroundIndex
import dev.brahmkshatriya.echo.playback.MediaItemUtils.downloaded
import dev.brahmkshatriya.echo.playback.MediaItemUtils.extensionId
import dev.brahmkshatriya.echo.playback.MediaItemUtils.isLoaded
import dev.brahmkshatriya.echo.playback.MediaItemUtils.serverIndex
import dev.brahmkshatriya.echo.playback.MediaItemUtils.state
import dev.brahmkshatriya.echo.playback.MediaItemUtils.subtitleIndex
import dev.brahmkshatriya.echo.playback.MediaItemUtils.track
import dev.brahmkshatriya.echo.playback.PlayerService.Companion.selectServerIndex
import dev.brahmkshatriya.echo.playback.exceptions.TrackUnavailableException
import dev.brahmkshatriya.echo.ui.media.MediaHeaderAdapter.Companion.playableString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException

class StreamableLoader(
    private val app: App,
    private val extensionListFlow: StateFlow<List<MusicExtension>>,
    private val downloadFlow: StateFlow<List<Downloader.Info>>,
    // Downloader.deleteDownload, for a download whose file is gone (see streamIfDownloadMissing).
    private val deleteDownload: ((trackId: String) -> Unit)? = null,
) {
    suspend fun load(mediaItem: MediaItem) = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        // [2026-12-09] No report when the budget runs out (it filed HealthMonitor.ExtensionResolutionTimeout, now removed). It
        // duplicated the stall report onPlayerError files for the same TimeoutCancellationException, its one extra field,
        // durationMs (always about 30 s), put a new key in the cooldown signature every time so the 1 h cooldown never held,
        // and the issue had been muted unread since June. The budget, the exception and the stall hold are unchanged.
        withTimeout(RESOLVE_BUDGET_MS) {
            extensionListFlow.first { it.isNotEmpty() }
            val new = streamIfDownloadMissing(
                if (mediaItem.isLoaded) mediaItem
                else MediaItemUtils.buildLoaded(
                    app, downloadFlow.value, mediaItem, loadTrack(mediaItem)
                )
            )

            val server = async { loadServer(new) }
            val background =
                async { if (new.backgroundIndex < 0) null else loadBackground(new).getOrNull() }
            val subtitle = async { if (new.subtitleIndex < 0) null else loadSubtitle(new).getOrNull() }

            val first = MediaItemUtils.buildWithBackgroundAndSubtitle(
                new, background.await(), subtitle.await()
            ) to server.await()
            // Normal path ends here unchanged; only a failed server reaches the safety net.
            if (first.second.isSuccess) {
                failedNets.set(0)
                first
            } else safetyNet(mediaItem, first, startMs)
        }
    }

    /**
     * ⚠⚠ ONE FRESH RELOAD PER RESOLVE, ON FAILURE, ONLINE - THE NET UNDER EVERY STORED COPY.
     * A cache hit in [loadTrack] (preferCache = true) serves whatever the media-state entry was
     * first written with, for ever - the 2026-10-27 Maria / Baby Beluga skips on 1151, which played
     * for good once the long-press sheet's preferCache = false load overwrote that entry. This runs
     * the SAME load the sheet does, which re-resolves through the extension AND overwrites the entry,
     * then retries the server once. Third instance of one flaw (1120 empty sources, 1151 feed tokens,
     * this); the structural fix was proposed and deliberately scaled back to this net for now.
     * ⚠️ SKIPPED ONLY WHEN THE STUB SAYS Playable.No. History and the saved queue RESET the verdict
     * (HistoryEntity.resetPlayable), so a No can only have come from a list load - a verdict this
     * reload could not change, and a marked dead track must stay at zero requests
     * (PlayerEventListener's skip-cost note). RegionLocked / Unreleased still get the reload.
     * ⚠️ OFFLINE IS UNCHANGED: no reload, the first failure is returned as before.
     * ⚠️ BOUNDED BY THE RESOLVE'S OWN 30 s BUDGET, not added to it: it gets what is left minus a
     * second, so running out returns the FIRST failure instead of tripping [load]'s timeout, which the
     * first attempt did not earn.
     * ⚠️ ONE PER RESOLVE BY CONSTRUCTION: it calls loadServer directly, never [load], so it cannot
     * re-enter itself. A later retry of the item (MediaItemUtils.withRetry) is a new resolve and gets
     * its own; the Unavailable family skips instead of retrying (onPlayerError), so a dead track
     * meets this once.
     * ⚠️ A RESCUED SONG IS NOT A SKIP: the skip budget and the catalogue-dead health check move only
     * when an error reaches PlayerEventListener.onPlayerError -> recordSkip, and a rescue returns a
     * working server, so nothing reaches it; STATE_READY then resets both as for any play.
     * ⚠️ [DECIDED 2026-12-04] KEPT FOR ZERO-SOURCE SONGS TOO, AT ~1.2 s EACH. A 1194 capture (Combine, Deezer streams)
     * showed songs with servers=[] spending ~1.2 s here between "loadTrack result" and the error: the first loadServer
     * fails with no I/O, and this reload repeats Combine's whole search. Skipping the net when a not-yet-loaded item
     * comes back empty was proposed (preferCache skips an empty cached state in Cached.loadMedia, so loadTrack had just asked)
     * and declined: Combine's findTrackInStreamExtension runs inside tryProvider, which turns any stream-extension
     * exception into null, so an empty answer can be a temporary search failure that this reload rescues (GitHub #2).
     * Re-propose only with evidence that empty answers here are never rescued.
     */
    private suspend fun safetyNet(
        original: MediaItem,
        first: Pair<MediaItem, Result<Streamable.Media.Server>>,
        startMs: Long,
    ): Pair<MediaItem, Result<Streamable.Media.Server>> {
        val cause = first.second.exceptionOrNull() ?: return first
        if (cause is CancellationException) throw cause
        if (app.networkFlow.value == NetworkConnection.NotConnected) return first
        if (original.track.isPlayable is Track.Playable.No) return first
        if (failedNets.get() >= MAX_FAILED_NETS) return first
        val remainingMs = RESOLVE_BUDGET_MS - (System.currentTimeMillis() - startMs) - 1_000L
        if (remainingMs <= 0) return first
        val retried = withTimeoutOrNull(remainingMs) {
            // A failed reload is a failed retry, never a new throw out of load(): the caller gets a
            // Result either way. Cancellation (including this block's own timeout, which loadMedia's
            // runCatching would otherwise capture) is rethrown.
            val state = withClient(original) { Cached.loadMedia(app, it, original.state) }
                .getOrElse {
                    if (it is CancellationException) throw it
                    return@withTimeoutOrNull first.first to Result.failure(it)
                }
            // Again here: downloadFlow may not show the dead record's removal yet, so the rebuild can pick the file.
            val reloaded = streamIfDownloadMissing(
                MediaItemUtils.buildLoaded(app, downloadFlow.value, original, state)
            )
            val server = loadServer(reloaded)
            val background = if (reloaded.backgroundIndex < 0) null
            else loadBackground(reloaded).getOrNull()
            val subtitle = if (reloaded.subtitleIndex < 0) null
            else loadSubtitle(reloaded).getOrNull()
            MediaItemUtils.buildWithBackgroundAndSubtitle(reloaded, background, subtitle) to server
        }
        if (retried?.second?.isSuccess == true) failedNets.set(0) else failedNets.incrementAndGet()
        return retried ?: first
    }

    /**
     * Consecutive safety nets that did not rescue. After [MAX_FAILED_NETS] the net is skipped until any
     * resolve succeeds - first attempt or rescue - which bounds what a run of dead songs can add.
     * ⚠️ WHY IT EXISTS: each net is one more loadStreamableMedia, and on Deezer that is up to 6 relay
     * calls typically and 12 at worst for a 320 user (3 ladder passes x 2 attempts, x2 when the relay
     * throws). The 320 relay is shared and has a ~1,000/day threshold, so an unmarked dead run - a
     * restored queue, where the verdict is reset - must not double its relay cost without limit.
     * With the cap a dead run adds at most +18..36 relay calls.
     * [CORRECTED 2026-11-07] "Shared and has a ~1,000/day threshold" is unverified: no source, never measured or published.
     * What is known: the relay is a third-party service with unknown limits, and whether every Gladix user goes through
     * one account there is not known either. That is still the reason to keep relay calls lean, and this cap stands.
     * [CORRECTED 2026-11-04] Those counts predate Deezer's relay128 rung. Per resolve at the worst, relay calls are now
     * 6 for a 128 user (it was 0), 12 for a 320 user and 18 for FLAC (3 passes x relay rungs x 2 attempts), doubled when
     * the relay throws. Three failed nets add +18..36 / +36..72 / +54..108. Atomic: loads run concurrently
     * (preloads, crossfade). The 3 is uncalibrated.
     * [CORRECTED 2026-11-04] Deezer's new ladder order (DeezerTrackClient.afterRung): 6 for a 128 user, 10 for 320 and 14
     * for FLAC, so three failed nets add +18 / +30 / +42 before any relay throw, which still adds to them.
     * [CORRECTED 2026-11-04] A throw no longer doubles anything; it repeats one rung. Every relay rung throwing: 8 for 128, 12
     * for 320 and 16 for FLAC, so three failed nets add at most +24 / +36 / +48.
     */
    private val failedNets = AtomicInteger(0)

    private suspend fun <T> withClient(
        mediaItem: MediaItem,
        block: suspend (Extension<*>) -> Result<T>
    ): Result<T> {
        val extension = extensionListFlow.getExtensionOrThrow(mediaItem.extensionId)
        // [2026-12-04] Combine with a provider after Deezer: Deezer gives up sooner on a refused song (GitHub #5). Covers
        // loadTrack's Cached.loadMedia and Cached.loadStreamableMedia, the two Combine calls. Null otherwise: unchanged.
        val hint = CombineFailFast.hintFor(app.context, extension, extensionListFlow.value)
            ?: return block(extension)
        return withContext(hint) { block(extension) }
    }

    private suspend fun loadTrack(item: MediaItem): MediaState.Loaded<Track> {
        val stub = item.state.item
        Log.d("GladixPlayback", "loadTrack stub: id=${stub.id} servers=${stub.servers.map { it.id }} extras=${stub.extras}")
        val track = withClient(item) {
            // preferCache = true: the ONLY caller that passes it. See Cached.loadMedia — this keeps a
            // restored queue resolving from cache instantly, which is what makes offline playback work,
            // and which was previously happening only as a side effect of UnifiedExtension.loadTrack
            // throwing on a missing extension_id.
            Cached.loadMedia(app, it, item.state, preferCache = true)
        }
        val result = track.getOrThrow()
        Log.d("GladixPlayback", "loadTrack result: id=${result.item.id} servers=${result.item.servers.map { it.id }}")
        return result
    }

    /**
     * [2026-12-09] A DOWNLOAD WHOSE FILE IS GONE PLAYS FROM THE SERVER INSTEAD, WHEN IT CAN.
     * Bbtoast on 1200 (Dec 9): the file in Download/Echo had been deleted outside Gladix, the record
     * stayed, and the song was still on the server (servers=[tr-1]). The item was built to play the file
     * (PlayerService.selectServerIndex picks servers.size whenever a record has a finalFile, and nothing
     * checks the file), so FileDataSource threw ENOENT and onPlayerError silently skipped it.
     * Now, before loadServer runs: if a file is missing, the track has servers and the app is online,
     * the item is rebuilt to stream (serverIndex re-picked, `downloaded` dropped) and the dead record
     * is removed, so the next queue build does not pick the file again.
     * Here and not in loadServer, because loadServer returns only the server; this item is what load()
     * returns, and StreamableMediaSource puts it in the queue (changeFlow), as for buildLoaded's own
     * serverIndex. No re-prepare: ShufflePlayer.onMediaItemChanged only swaps the list entry.
     * ⚠️ THE MAY 21 SKIP STILL APPLIES (8e0f1c7e, onPlayerError's isMissingFile): offline, and for a
     * downloaded-only song with no servers, this returns the item unchanged and the missing file skips
     * as before. Offline the record is kept too: the file is gone, but nothing here should change while
     * there is no way to check the server.
     */
    private fun streamIfDownloadMissing(item: MediaItem): MediaItem {
        val files = item.downloaded
        val servers = item.track.servers
        if (files.isNullOrEmpty() || servers.isEmpty() || item.serverIndex != servers.size) return item
        if (files.all { File(it).exists() }) return item
        if (app.networkFlow.value == NetworkConnection.NotConnected) return item
        deleteDownload?.invoke(item.track.id)
        return MediaItemUtils.buildWithoutDownloads(
            item, selectServerIndex(app, item.extensionId, servers, emptyList())
        )
    }

    private suspend fun loadServer(mediaItem: MediaItem): Result<Streamable.Media.Server> {
        val downloaded = mediaItem.downloaded
        val servers = mediaItem.track.servers
        val index = mediaItem.serverIndex
        if (!downloaded.isNullOrEmpty() && servers.size == index) {
            return runCatching {
                Streamable.Media.Server(
                    downloaded.map { Uri.fromFile(File(it)).toString().toSource() },
                    true
                )
            }
        }
        return withClient(mediaItem) {
            runCatching {
                val isPlayable = mediaItem.track.playableString(app.context)
                if (isPlayable != null) throw TrackUnavailableException(isPlayable)
                // serverIndex was chosen at build time against the stub's servers; if the freshly-loaded track
                // exposes fewer servers, that index is out of range. This is a DETERMINISTIC local mismatch —
                // re-resolving can never fix it (the generic-tail retry sets loaded=false and re-hits the
                // network each pass, which is what produced the back-to-back "Server not found" burst and can
                // feed a sub-extension rate-limit spiral). Throw the NON-retryable TrackUnavailableException so
                // onPlayerError skips this track ONCE (the "not available" skip family), with no re-resolution,
                // bounded by consecutiveUnavailableSkips — consistent with the 0-sources case just below.
                // ⚠⚠ TWO DIFFERENT FAULTS, SPLIT 2026-09-16 - THEY SHARED ONE STRING AND ONE OF
                // THEM WAS BEING MISREAD BECAUSE OF IT. The old text was "Server not found", which is
                // both WRONG for local playback (the Offline extension plays files; there is no server)
                // and jargon for everyone else. The word is gone from both branches.
                //   EMPTY         the track arrived carrying no playable sources at all. On a RESTORED
                //                 queue this is the toSlim contract being violated by that extension's
                //                 loadTrack - see the notes at HistoryEntity.toSlim and
                //                 OfflineExtension.loadTrack. Investigate THAT, not this line.
                //   OUT OF RANGE  the deterministic build-time index mismatch described above: the
                //                 freshly loaded track exposes fewer servers than the index chosen at
                //                 build time. Re-resolving can never fix it.
                // Both stay TrackUnavailableException (non-retryable) - the split is the MESSAGE and the
                // diagnosis, NOT the behaviour. Do not make either retryable without re-reading the
                // burst/rate-limit reasoning above.
                // ⚠️ [PARKED 2026-10-15] "RE-RESOLVING CAN NEVER FIX IT" ABOVE IS TRUE
                // ONLY BECAUSE THE RE-RESOLVE IS CACHE-SERVED, and nothing in that sentence says so.
                // The generic-tail retry does set loaded=false and does re-enter load() from the top -
                // but loadTrack above passes preferCache = true, so Cached.loadMedia returns the SAME
                // cached Track and the index mismatch is identical on every pass. With a FRESH resolve
                // the mismatch WOULD be fixable, because MediaItemUtils.buildLoaded recomputes
                // serverIndex from the newly loaded servers. The fix (option C) is parked, with its
                // risks and its build trigger, at MediaItemUtils.withRetry.
                // IF IT IS EVER BUILT, CORRECT THE SENTENCE ABOVE rather than leaving it to be read as
                // unconditional: the non-retryable throw is right today and would stop being right.
                val streamable = servers.getOrNull(index) ?: throw TrackUnavailableException(
                    if (servers.isEmpty()) "No playable source for this track"
                    else "Playable source no longer available"
                )
                loadStreamableMedia(
                    app, it, mediaItem.track, streamable
                ).getOrThrow() as Streamable.Media.Server
            }
        }
    }

    private suspend fun loadBackground(mediaItem: MediaItem): Result<Streamable.Media.Background> {
        val streams = mediaItem.track.backgrounds
        val index = mediaItem.backgroundIndex
        val streamable = streams[index]
        return withClient(mediaItem) {
            runCatching {
                loadStreamableMedia(
                    app, it, mediaItem.track, streamable
                ).getOrThrow() as Streamable.Media.Background
            }
        }
    }

    private suspend fun loadSubtitle(mediaItem: MediaItem): Result<Streamable.Media.Subtitle> {
        val streams = mediaItem.track.subtitles
        val index = mediaItem.subtitleIndex
        val streamable = streams[index]
        return withClient(mediaItem) {
            runCatching {
                loadStreamableMedia(
                    app, it, mediaItem.track, streamable
                ).getOrThrow() as Streamable.Media.Subtitle
            }
        }
    }

    private companion object {
        // The whole resolve's budget, shared by [load]'s timeout and [safetyNet]'s remainder.
        const val RESOLVE_BUDGET_MS = 30_000L

        // See [failedNets].
        const val MAX_FAILED_NETS = 3
    }
}